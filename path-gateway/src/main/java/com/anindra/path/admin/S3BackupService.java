package com.anindra.path.admin;

import com.anindra.path.api.ApiException;
import com.anindra.path.domain.BackupRun;
import com.anindra.path.domain.BackupStorageSettings;
import com.anindra.path.repo.BackupRunRepository;
import com.anindra.path.repo.BackupStorageSettingsRepository;
import com.anindra.path.secret.SecretCipher;
import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.PageRequest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.support.CronExpression;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import javax.sql.DataSource;
import javax.xml.parsers.DocumentBuilderFactory;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Scheduled off-site backups to any S3-compatible bucket (AWS S3, Cloudflare R2,
 * MinIO). A run snapshots every table except the recreatable/sensitive ones
 * ({@code prompt_logs} — user prompts at rest — and {@code response_cache_entries})
 * into a zip of manifest + SQL dump + JSON rows and PUTs it with SigV4-signed
 * REST calls generated here, so the gateway carries no AWS SDK dependency.
 * Credentials live in the singleton settings row, AES-GCM encrypted like
 * provider keys, and are never returned by the API. Runs are recorded in
 * {@code backup_runs}; the zip can be downloaded back through a presigned URL
 * for an out-of-band restore with psql.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class S3BackupService {

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record BackupStorageInput(String endpoint, String region, String bucket, String prefix,
                                     @JsonAlias("accessKey") String accessKey,
                                     @JsonAlias("secretKey") String secretKey,
                                     @JsonAlias("scheduleCron") String scheduleCron,
                                     @JsonAlias("retentionDays") Integer retentionDays,
                                     Boolean enabled) {
    }

    private record Resolved(String endpoint, String region, String bucket, String prefix,
                            String accessKey, String secretKey) {
    }

    private record Snapshot(byte[] zip, int tableCount, long rowCount) {
    }

    /** Tables intentionally left out of every snapshot. */
    static final List<String> EXCLUDED_TABLES = List.of("prompt_logs", "response_cache_entries");

    private static final DateTimeFormatter AMZ_DATE =
            DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC);
    private static final DateTimeFormatter STAMP =
            DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC);
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10)).build();

    private final BackupStorageSettingsRepository settings;
    private final BackupRunRepository runs;
    private final SecretCipher cipher;
    private final ObjectMapper mapper;
    private final DataSource dataSource;
    private final AuditService audit;

    private final AtomicBoolean running = new AtomicBoolean();
    private final Instant bootedAt = Instant.now();
    private volatile String lastBadCron;

    // ------------------------------------------------------------- settings

    public BackupStorageSettings current() {
        return settings.findAll().stream().findFirst().orElse(null);
    }

    public Map<String, Object> view() {
        BackupStorageSettings s = current();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("configured", s != null && s.getEndpoint() != null && s.getBucket() != null);
        out.put("enabled", s != null && s.isEnabled());
        out.put("endpoint", s == null ? null : s.getEndpoint());
        out.put("region", s == null ? null : s.getRegion());
        out.put("bucket", s == null ? null : s.getBucket());
        out.put("prefix", s == null ? null : s.getPrefix());
        out.put("has_access_key", s != null && s.getAccessKeyCipher() != null && !s.getAccessKeyCipher().isBlank());
        out.put("has_secret_key", s != null && s.getSecretKeyCipher() != null && !s.getSecretKeyCipher().isBlank());
        out.put("schedule_cron", s == null ? null : s.getScheduleCron());
        out.put("retention_days", s == null ? null : s.getRetentionDays());
        out.put("updated_at", s == null || s.getUpdatedAt() == null ? null : s.getUpdatedAt().toString());
        return out;
    }

    @Transactional
    public Map<String, Object> save(BackupStorageInput in) {
        BackupStorageSettings s = current();
        if (s == null) {
            s = new BackupStorageSettings();
            s.setEnabled(in.enabled() == null || in.enabled());
            s.setRegion("auto");
            s.setPrefix("path-backups");
        }
        if (in.endpoint() != null) {
            String ep = blankToNull(in.endpoint());
            if (ep != null && !ep.startsWith("http://") && !ep.startsWith("https://")) {
                throw ApiException.badRequest("endpoint must start with http:// or https://", "endpoint");
            }
            s.setEndpoint(ep);
        }
        if (in.region() != null) {
            s.setRegion(blankToNull(in.region()));
        }
        if (in.bucket() != null) {
            s.setBucket(blankToNull(in.bucket()));
        }
        if (in.prefix() != null) {
            s.setPrefix(blankToNull(in.prefix()));
        }
        if (in.accessKey() != null && !in.accessKey().isBlank()) {
            s.setAccessKeyCipher("-".equals(in.accessKey().trim()) ? null : cipher.encrypt(in.accessKey().trim()));
        }
        if (in.secretKey() != null && !in.secretKey().isBlank()) {
            s.setSecretKeyCipher("-".equals(in.secretKey().trim()) ? null : cipher.encrypt(in.secretKey().trim()));
        }
        if (in.scheduleCron() != null) {
            String cron = blankToNull(in.scheduleCron());
            if (cron != null) {
                try {
                    CronExpression.parse(cron);
                } catch (Exception e) {
                    throw ApiException.badRequest(
                            "schedule_cron is not a valid Spring cron expression (second minute hour day month weekday), e.g. \"0 0 3 * * *\".",
                            "schedule_cron");
                }
            }
            s.setScheduleCron(cron);
        }
        if (in.retentionDays() != null) {
            if (in.retentionDays() < 0) {
                throw ApiException.badRequest("retention_days cannot be negative", "retention_days");
            }
            s.setRetentionDays(in.retentionDays());
        }
        if (in.enabled() != null) {
            s.setEnabled(in.enabled());
        }
        s.setUpdatedAt(Instant.now());
        settings.save(s);
        return view();
    }

    // --------------------------------------------------------------- runs

    public List<Map<String, Object>> listRuns(int limit) {
        int capped = Math.max(1, Math.min(limit <= 0 ? 20 : limit, 100));
        List<Map<String, Object>> out = new ArrayList<>();
        for (BackupRun r : runs.findAllByOrderByStartedAtDesc(PageRequest.of(0, capped))) {
            out.add(runView(r));
        }
        return out;
    }

    private Map<String, Object> runView(BackupRun r) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", r.getId());
        out.put("started_at", r.getStartedAt().toString());
        out.put("finished_at", r.getFinishedAt() == null ? null : r.getFinishedAt().toString());
        out.put("status", r.getStatus());
        out.put("object_key", r.getObjectKey());
        out.put("bucket", r.getBucket());
        out.put("size_bytes", r.getSizeBytes());
        out.put("table_count", r.getTableCount());
        out.put("row_count", r.getRowCount());
        out.put("error", r.getError());
        return out;
    }

    /** Runs one backup now. Returns the finished run row as a view map. */
    public Map<String, Object> runBackup(String trigger) {
        if (!running.compareAndSet(false, true)) {
            throw new ApiException(409, "invalid_request_error", "backup_running",
                    "A backup is already running.");
        }
        BackupRun run = new BackupRun();
        run.setStartedAt(Instant.now());
        runs.save(run);
        Resolved resolved = null;
        try {
            BackupStorageSettings s = current();
            resolved = resolve(s);
            if (resolved == null) {
                throw ApiException.badRequest(
                        "No backup bucket is configured. Set an endpoint and bucket first.", "backup");
            }
            run.setBucket(resolved.bucket());
            Snapshot snapshot = snapshot();
            String key = prefixOf(resolved) + "path-backup-" + STAMP.format(run.getStartedAt()) + ".zip";
            putObject(resolved, key, snapshot.zip(), "application/zip");
            int retentionDeleted = sweepRetention(resolved, s.getRetentionDays());
            run.setStatus("success");
            run.setFinishedAt(Instant.now());
            run.setObjectKey(key);
            run.setSizeBytes((long) snapshot.zip().length);
            run.setTableCount(snapshot.tableCount());
            run.setRowCount(snapshot.rowCount());
            runs.save(run);
            audit.record("backup.run", key, Map.of("trigger", trigger, "status", "success",
                    "size_bytes", snapshot.zip().length, "retention_deleted", retentionDeleted));
            Map<String, Object> out = runView(run);
            out.put("retention_deleted", retentionDeleted);
            return out;
        } catch (Exception e) {
            log.error("Backup run {} failed", run.getId(), e);
            run.setStatus("failed");
            run.setFinishedAt(Instant.now());
            run.setError(safe(e, resolved));
            runs.save(run);
            audit.record("backup.run", "backup", Map.of("trigger", trigger, "status", "failed",
                    "error", run.getError()));
            if (e instanceof ApiException api) {
                throw api;
            }
            throw new ApiException(502, "api_error", "backup_failed",
                    "Backup failed: " + run.getError());
        } finally {
            running.set(false);
        }
    }

    /** Cron tick: runs a scheduled backup when the configured expression is due. */
    public void tick() {
        if (running.get()) {
            return;
        }
        BackupStorageSettings s = current();
        if (s == null || !s.isEnabled() || s.getScheduleCron() == null || s.getScheduleCron().isBlank()) {
            return;
        }
        CronExpression expr;
        try {
            expr = CronExpression.parse(s.getScheduleCron().trim());
        } catch (Exception e) {
            if (!s.getScheduleCron().equals(lastBadCron)) {
                log.warn("Backup schedule_cron '{}' is invalid: {}", s.getScheduleCron(), e.getMessage());
                lastBadCron = s.getScheduleCron();
            }
            return;
        }
        Instant anchor = runs.findTopByOrderByStartedAtDesc().map(BackupRun::getStartedAt).orElse(bootedAt);
        Instant next = expr.next(anchor);
        if (next != null && !next.isAfter(Instant.now())) {
            try {
                runBackup("scheduled");
            } catch (Exception e) {
                log.warn("Scheduled backup failed: {}", e.getMessage());
            }
        }
    }

    /** A finished run's object, streamed through this gateway (see Download). */
    public record Download(String objectKey, InputStream body, long contentLength) {
    }

    /**
     * Streams a finished run's object back through the gateway, so the console's
     * header-based auth applies and no bucket CORS is needed for the download.
     */
    public Download download(long runId) throws Exception {
        BackupRun run = runs.findById(runId).orElseThrow(() ->
                ApiException.notFound("No backup run with id " + runId, "backup_run_not_found"));
        if (run.getObjectKey() == null) {
            throw ApiException.badRequest("That run produced no object to download.", "backup");
        }
        Resolved resolved = resolve(current());
        if (resolved == null) {
            throw new ApiException(409, "invalid_request_error", "backup_not_configured",
                    "No backup bucket is configured.");
        }
        HttpResponse<InputStream> resp = sendSigned(resolved, "GET",
                "/" + enc(resolved.bucket()) + "/" + encKey(run.getObjectKey()),
                Map.of(), Map.of(), sha256Hex(new byte[0]),
                HttpRequest.newBuilder().GET(), Duration.ofMinutes(10),
                HttpResponse.BodyHandlers.ofInputStream());
        if (resp.statusCode() != 200) {
            resp.body().close();
            throw new ApiException(502, "api_error", "backup_download_failed",
                    "Downloading the backup object failed with HTTP " + resp.statusCode() + ".");
        }
        long length = resp.headers().firstValueAsLong("Content-Length").orElse(-1);
        return new Download(run.getObjectKey(), resp.body(), length);
    }

    // ------------------------------------------------------------- connection test

    public Map<String, Object> test(BackupStorageInput in) {
        Resolved r = resolveDraft(in);
        if (r == null) {
            throw ApiException.badRequest("Set an endpoint and bucket before testing.", "backup");
        }
        long started = System.nanoTime();
        int status;
        try {
            status = headBucket(r);
        } catch (Exception e) {
            throw ApiException.badRequest("Could not reach the bucket: " + safe(e, r), "backup");
        }
        if (status == 404) {
            throw ApiException.badRequest("Bucket '" + r.bucket() + "' was not found (or is not visible to these credentials).", "backup");
        }
        if (status != 200) {
            throw ApiException.badRequest("Bucket check failed with HTTP " + status + ".", "backup");
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("latency_ms", (System.nanoTime() - started) / 1_000_000);
        out.put("message", "Connected. Bucket is reachable with these credentials.");
        return out;
    }

    // --------------------------------------------------------------- snapshot

    private Snapshot snapshot() throws Exception {
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        List<String> tables = jdbc.execute((org.springframework.jdbc.core.ConnectionCallback<List<String>>) con -> {
            List<String> names = new ArrayList<>();
            DatabaseMetaData md = con.getMetaData();
            try (ResultSet rs = md.getTables(null, null, "%", new String[]{"TABLE"})) {
                while (rs.next()) {
                    String schema = rs.getString("TABLE_SCHEM");
                    String name = rs.getString("TABLE_NAME");
                    String lower = name.toLowerCase(Locale.ROOT);
                    if (schema != null && !schema.equalsIgnoreCase("PUBLIC") && !schema.equalsIgnoreCase("public")) {
                        continue;
                    }
                    if (lower.startsWith("pg_") || lower.startsWith("sys_") || EXCLUDED_TABLES.contains(lower)) {
                        continue;
                    }
                    names.add(name);
                }
            }
            names.sort(String.CASE_INSENSITIVE_ORDER);
            return names;
        });
        Map<String, List<Map<String, Object>>> data = new LinkedHashMap<>();
        Map<String, Long> counts = new LinkedHashMap<>();
        long totalRows = 0;
        StringBuilder dump = new StringBuilder();
        dump.append("-- Path gateway backup (generated snapshot; not a pg_dump)\n");
        dump.append("-- RESTORE IS DESTRUCTIVE: it replaces the contents of every table below.\n");
        dump.append("-- Restore with: psql \"$DATABASE_URL\" -f dump.sql\n\n");
        for (String table : tables) {
            List<Map<String, Object>> rows = jdbc.queryForList("select * from " + quoted(table));
            List<Map<String, Object>> normalized = new ArrayList<>(rows.size());
            for (Map<String, Object> row : rows) {
                Map<String, Object> n = new LinkedHashMap<>();
                row.forEach((col, val) -> n.put(col, normalize(val)));
                normalized.add(n);
            }
            data.put(table, normalized);
            counts.put(table, (long) rows.size());
            totalRows += rows.size();
            dump.append("delete from ").append(quoted(table)).append(";\n");
            for (Map<String, Object> row : rows) {
                List<String> cols = new ArrayList<>();
                row.keySet().forEach(c -> cols.add(quoted(c)));
                dump.append("insert into ").append(quoted(table)).append(" (")
                        .append(String.join(", ", cols)).append(") values (");
                List<String> lits = new ArrayList<>();
                row.values().forEach(v -> lits.add(sqlLiteral(v)));
                dump.append(String.join(", ", lits)).append(");\n");
            }
            dump.append("\n");
        }
        Map<String, Object> manifest = new LinkedHashMap<>();
        manifest.put("format", 1);
        manifest.put("created_at", Instant.now().toString());
        manifest.put("gateway_version", version());
        manifest.put("tables", counts);
        manifest.put("row_count", totalRows);
        manifest.put("excluded_tables", EXCLUDED_TABLES);
        manifest.put("note", "Restore with psql -f dump.sql against the target database (destructive: replaces contents). tables.json mirrors dump.sql for inspection/tooling.");

        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(baos)) {
            addEntry(zip, "manifest.json", mapper.writeValueAsBytes(manifest));
            addEntry(zip, "dump.sql", dump.toString().getBytes(StandardCharsets.UTF_8));
            addEntry(zip, "tables.json", mapper.writeValueAsBytes(data));
        }
        return new Snapshot(baos.toByteArray(), tables.size(), totalRows);
    }

    private static void addEntry(ZipOutputStream zip, String name, byte[] bytes) throws Exception {
        ZipEntry e = new ZipEntry(name);
        e.setTime(System.currentTimeMillis());
        zip.putNextEntry(e);
        zip.write(bytes);
        zip.closeEntry();
    }

    /** Double-quoted identifier exactly as the database stores it (case-sensitive). */
    private static String quoted(String identifier) {
        return "\"" + identifier.replace("\"", "\"\"") + "\"";
    }

    private static Object normalize(Object v) {
        if (v == null) {
            return null;
        }
        if (v instanceof Timestamp ts) {
            return ts.toInstant().toString();
        }
        if (v instanceof java.sql.Date || v instanceof java.sql.Time) {
            return v.toString();
        }
        if (v instanceof java.sql.Clob clob) {
            try {
                return clob.getSubString(1, (int) clob.length());
            } catch (Exception e) {
                return String.valueOf(v);
            }
        }
        return v;
    }

    private static String sqlLiteral(Object v) {
        if (v == null) {
            return "NULL";
        }
        if (v instanceof Number || v instanceof Boolean) {
            return v.toString();
        }
        if (v instanceof byte[] bytes) {
            return "'\\x" + HexFormat.of().formatHex(bytes) + "'";
        }
        String s;
        try {
            s = String.valueOf(normalize(v));
        } catch (Exception e) {
            s = String.valueOf(v);
        }
        return "'" + s.replace("'", "''") + "'";
    }

    // --------------------------------------------------------------- S3 / SigV4

    private void putObject(Resolved r, String key, byte[] body, String contentType) throws Exception {
        String payloadHash = sha256Hex(body);
        HttpResponse<String> resp = sendSigned(r, "PUT", "/" + enc(r.bucket()) + "/" + encKey(key),
                Map.of(), Map.of("content-type", contentType), payloadHash,
                HttpRequest.newBuilder().PUT(HttpRequest.BodyPublishers.ofByteArray(body)), Duration.ofMinutes(10),
                HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() != 200 && resp.statusCode() != 204) {
            throw new IllegalStateException("PUT returned HTTP " + resp.statusCode());
        }
    }

    private int headBucket(Resolved r) throws Exception {
        HttpResponse<String> resp = sendSigned(r, "HEAD", "/" + enc(r.bucket()), Map.of(), Map.of(),
                sha256Hex(new byte[0]),
                HttpRequest.newBuilder().method("HEAD", HttpRequest.BodyPublishers.noBody()),
                Duration.ofSeconds(30), HttpResponse.BodyHandlers.ofString());
        return resp.statusCode();
    }

    private int sweepRetention(Resolved r, Integer retentionDays) throws Exception {
        if (retentionDays == null || retentionDays <= 0) {
            return 0;
        }
        Instant cutoff = Instant.now().minus(Duration.ofDays(retentionDays));
        int deletedCount = 0;
        String prefix = prefixOf(r);
        String continuation = null;
        for (int page = 0; page < 10; page++) {
            Map<String, String> query = new TreeMap<>();
            query.put("list-type", "2");
            query.put("max-keys", "1000");
            query.put("prefix", prefix);
            if (continuation != null) {
                query.put("continuation-token", continuation);
            }
            HttpResponse<String> resp = sendSigned(r, "GET", "/" + enc(r.bucket()), query, Map.of(),
                    sha256Hex(new byte[0]), HttpRequest.newBuilder().GET(), Duration.ofSeconds(60), HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() != 200) {
                throw new IllegalStateException("list returned HTTP " + resp.statusCode());
            }
            Document doc = parseXml(resp.body());
            NodeList contents = doc.getElementsByTagNameNS("*", "Contents");
            for (int i = 0; i < contents.getLength(); i++) {
                Element el = (Element) contents.item(i);
                String key = childText(el, "Key");
                String lastModified = childText(el, "LastModified");
                if (key == null || lastModified == null) {
                    continue;
                }
                try {
                    if (Instant.parse(lastModified).isBefore(cutoff)) {
                        deleteObject(r, key);
                        deletedCount++;
                    }
                } catch (Exception ignored) {
                    // one unparsable timestamp must not abort the sweep
                }
            }
            String truncated = childText(doc.getDocumentElement(), "IsTruncated");
            continuation = "true".equalsIgnoreCase(truncated) ? childText(doc.getDocumentElement(), "NextContinuationToken") : null;
            if (continuation == null) {
                break;
            }
        }
        return deletedCount;
    }

    private void deleteObject(Resolved r, String key) throws Exception {
        HttpResponse<String> resp = sendSigned(r, "DELETE", "/" + enc(r.bucket()) + "/" + encKey(key),
                Map.of(), Map.of(), sha256Hex(new byte[0]),
                HttpRequest.newBuilder().DELETE(), Duration.ofSeconds(60), HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() != 204 && resp.statusCode() != 200 && resp.statusCode() != 404) {
            throw new IllegalStateException("DELETE returned HTTP " + resp.statusCode());
        }
    }

    private <T> HttpResponse<T> sendSigned(Resolved r, String method, String canonicalUri,
                                            Map<String, String> query, Map<String, String> extraHeaders,
                                            String payloadHash, HttpRequest.Builder builder, Duration timeout,
                                            HttpResponse.BodyHandler<T> handler) throws Exception {
        Instant now = Instant.now();
        String amzDate = AMZ_DATE.format(now);
        String dateStamp = amzDate.substring(0, 8);
        String scope = dateStamp + "/" + regionOf(r) + "/s3/aws4_request";
        TreeMap<String, String> headers = new TreeMap<>();
        headers.put("host", hostOf(r));
        headers.put("x-amz-content-sha256", payloadHash);
        headers.put("x-amz-date", amzDate);
        extraHeaders.forEach((k, v) -> headers.put(k.toLowerCase(Locale.ROOT), v));
        String signedHeaders = String.join(";", headers.keySet());
        StringBuilder canonicalHeaders = new StringBuilder();
        headers.forEach((k, v) -> canonicalHeaders.append(k).append(':').append(v.trim()).append('\n'));
        String canonicalRequest = method + "\n" + canonicalUri + "\n" + canonicalQuery(query) + "\n"
                + canonicalHeaders + "\n" + signedHeaders + "\n" + payloadHash;
        String stringToSign = "AWS4-HMAC-SHA256\n" + amzDate + "\n" + scope + "\n"
                + sha256Hex(canonicalRequest.getBytes(StandardCharsets.UTF_8));
        String signature = HexFormat.of().formatHex(hmac(signingKey(r.secretKey(), dateStamp, regionOf(r)), stringToSign));
        String authorization = "AWS4-HMAC-SHA256 Credential=" + r.accessKey() + "/" + scope
                + ", SignedHeaders=" + signedHeaders + ", Signature=" + signature;
        String url = r.endpoint().replaceAll("/+$", "") + canonicalUri
                + (query.isEmpty() ? "" : "?" + canonicalQuery(query));
        builder.uri(URI.create(url)).timeout(timeout)
                .header("x-amz-content-sha256", payloadHash)
                .header("x-amz-date", amzDate)
                .header("Authorization", authorization);
        extraHeaders.forEach((k, v) -> builder.header(k, v));
        if (method.equals("HEAD")) {
            builder.method("HEAD", HttpRequest.BodyPublishers.noBody());
        }
        HttpRequest request = builder.build();
        return HTTP.send(request, handler);
    }

    // ----------------------------------------------------------------- helpers

    private Resolved resolve(BackupStorageSettings s) {
        if (s == null || s.getEndpoint() == null || s.getBucket() == null) {
            return null;
        }
        String access = s.getAccessKeyCipher() == null || s.getAccessKeyCipher().isBlank()
                ? null : cipher.decrypt(s.getAccessKeyCipher());
        String secret = s.getSecretKeyCipher() == null || s.getSecretKeyCipher().isBlank()
                ? null : cipher.decrypt(s.getSecretKeyCipher());
        if (access == null || secret == null) {
            return null;
        }
        return new Resolved(s.getEndpoint(), blankToNull(s.getRegion()), s.getBucket(),
                blankToNull(s.getPrefix()), access, secret);
    }

    private Resolved resolveDraft(BackupStorageInput in) {
        BackupStorageSettings stored = current();
        BackupStorageSettings draft = new BackupStorageSettings();
        draft.setEndpoint(in != null && in.endpoint() != null ? in.endpoint() : stored == null ? null : stored.getEndpoint());
        draft.setRegion(in != null && in.region() != null ? in.region() : stored == null ? "auto" : stored.getRegion());
        draft.setBucket(in != null && in.bucket() != null ? in.bucket() : stored == null ? null : stored.getBucket());
        draft.setPrefix(in != null && in.prefix() != null ? in.prefix() : stored == null ? null : stored.getPrefix());
        Resolved base = resolveForDraft(draft, stored, in);
        return base;
    }

    private Resolved resolveForDraft(BackupStorageSettings draft, BackupStorageSettings stored, BackupStorageInput in) {
        if (draft.getEndpoint() == null || draft.getBucket() == null) {
            return null;
        }
        String access = in != null && in.accessKey() != null && !in.accessKey().isBlank()
                && !"-".equals(in.accessKey().trim())
                ? in.accessKey().trim()
                : stored == null || stored.getAccessKeyCipher() == null ? null : cipher.decrypt(stored.getAccessKeyCipher());
        String secret = in != null && in.secretKey() != null && !in.secretKey().isBlank()
                && !"-".equals(in.secretKey().trim())
                ? in.secretKey().trim()
                : stored == null || stored.getSecretKeyCipher() == null ? null : cipher.decrypt(stored.getSecretKeyCipher());
        if (in != null && in.accessKey() != null && "-".equals(in.accessKey().trim())) {
            access = null;
        }
        if (in != null && in.secretKey() != null && "-".equals(in.secretKey().trim())) {
            secret = null;
        }
        if (access == null || secret == null) {
            return null;
        }
        return new Resolved(draft.getEndpoint(), blankToNull(draft.getRegion()), draft.getBucket(),
                blankToNull(draft.getPrefix()), access, secret);
    }

    private static String prefixOf(Resolved r) {
        String p = r.prefix() == null || r.prefix().isBlank() ? "path-backups" : r.prefix().trim();
        return p.endsWith("/") ? p : p + "/";
    }

    private static String regionOf(Resolved r) {
        return r.region() == null || r.region().isBlank() ? "auto" : r.region().trim();
    }

    private static String hostOf(Resolved r) {
        URI uri = URI.create(r.endpoint());
        String host = uri.getHost() == null ? "" : uri.getHost();
        return uri.getPort() > 0 ? host + ":" + uri.getPort() : host;
    }

    private static String enc(String s) {
        return encodeSegment(s);
    }

    private static String encKey(String key) {
        String[] parts = key.split("/", -1);
        List<String> out = new ArrayList<>();
        for (String p : parts) {
            out.add(encodeSegment(p));
        }
        return String.join("/", out);
    }

    private static String encodeSegment(String s) {
        StringBuilder sb = new StringBuilder();
        for (byte b : s.getBytes(StandardCharsets.UTF_8)) {
            int c = b & 0xff;
            boolean unreserved = (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')
                    || c == '-' || c == '.' || c == '_' || c == '~';
            if (unreserved) {
                sb.append((char) c);
            } else {
                sb.append('%').append(String.format("%02X", c));
            }
        }
        return sb.toString();
    }

    private static String canonicalQuery(Map<String, String> query) {
        List<String> parts = new ArrayList<>();
        new TreeMap<>(query).forEach((k, v) -> parts.add(encodeSegment(k) + "=" + encodeSegment(v)));
        return String.join("&", parts);
    }

    static String sha256Hex(byte[] data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static byte[] hmac(byte[] key, String data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static byte[] signingKey(String secret, String dateStamp, String region) {
        byte[] k = hmac(("AWS4" + secret).getBytes(StandardCharsets.UTF_8), dateStamp);
        k = hmac(k, region);
        k = hmac(k, "s3");
        return hmac(k, "aws4_request");
    }

    private static Document parseXml(String xml) throws Exception {
        DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
        f.setNamespaceAware(true);
        f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        try (InputStream in = new java.io.ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8))) {
            return f.newDocumentBuilder().parse(in);
        }
    }

    private static String childText(Element parent, String local) {
        NodeList nl = parent.getElementsByTagNameNS("*", local);
        if (nl.getLength() == 0) {
            return null;
        }
        String text = nl.item(0).getTextContent();
        return text == null || text.isBlank() ? null : text.trim();
    }

    private String safe(Exception e, Resolved r) {
        String msg = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
        if (r != null && r.secretKey() != null && !r.secretKey().isBlank()) {
            msg = msg.replace(r.secretKey(), "***");
        }
        return msg.length() > 500 ? msg.substring(0, 500) : msg;
    }

    private static String version() {
        String v = S3BackupService.class.getPackage().getImplementationVersion();
        return v == null ? "dev" : v;
    }

    private static String blankToNull(String v) {
        return v == null || v.isBlank() ? null : v.trim();
    }
}
