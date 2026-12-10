package com.anindra.path.admin;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.io.ByteArrayInputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Scheduled off-site backups against a stub S3 server running on loopback:
 * settings round-trip (masked), connection test, a real snapshot PUT whose
 * zip is inspected, retention sweeping, and presigned downloads.
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:gwtest-s3;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
        "spring.jpa.hibernate.ddl-auto=validate",
        "gateway.admin-token=test-admin",
        "gateway.bootstrap-demo-key=false",
        "gateway.seed-defaults=true",
        "gateway.master-key-path=./target/test-master-s3.key"
})
class S3BackupServiceTest {

    @Autowired
    private S3BackupService backups;

    private HttpServer s3;
    private int port;
    private final AtomicReference<byte[]> putBody = new AtomicReference<>();
    private final AtomicReference<String> putPath = new AtomicReference<>();
    private final AtomicReference<String> putAuth = new AtomicReference<>();
    private final List<String> deletedKeys = new ArrayList<>();

    @BeforeEach
    void startStubS3() throws Exception {
        s3 = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        s3.createContext("/", exchange -> {
            String method = exchange.getRequestMethod();
            String path = exchange.getRequestURI().getPath();
            String query = exchange.getRequestURI().getRawQuery() == null ? "" : exchange.getRequestURI().getRawQuery();
            try {
                switch (method) {
                    case "HEAD" -> exchange.sendResponseHeaders(200, -1);
                    case "PUT" -> {
                        putPath.set(path);
                        putAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
                        putBody.set(exchange.getRequestBody().readAllBytes());
                        exchange.sendResponseHeaders(200, -1);
                    }
                    case "DELETE" -> {
                        deletedKeys.add(path);
                        exchange.sendResponseHeaders(204, -1);
                    }
                    case "GET" -> {
                        if (!query.contains("list-type=2")) {
                            byte[] zip = putBody.get() == null ? new byte[0] : putBody.get();
                            exchange.sendResponseHeaders(200, zip.length);
                            exchange.getResponseBody().write(zip);
                        } else {
                            String xml = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
                                    + "<ListBucketResult xmlns=\"http://s3.amazonaws.com/doc/2006-03-01/\">"
                                    + "<Name>test-bucket</Name><Prefix>path-backups/</Prefix>"
                                    + "<IsTruncated>false</IsTruncated>"
                                    + "<Contents><Key>path-backups/path-backup-20200101T000000Z.zip</Key>"
                                    + "<LastModified>" + Instant.now().minus(30, ChronoUnit.DAYS) + "</LastModified>"
                                    + "<Size>123</Size></Contents>"
                                    + "</ListBucketResult>";
                            byte[] bytes = xml.getBytes(StandardCharsets.UTF_8);
                            exchange.getResponseHeaders().set("Content-Type", "application/xml");
                            exchange.sendResponseHeaders(200, bytes.length);
                            exchange.getResponseBody().write(bytes);
                        }
                    }
                    default -> exchange.sendResponseHeaders(405, -1);
                }
            } finally {
                exchange.close();
            }
        });
        s3.start();
        port = s3.getAddress().getPort();
    }

    @AfterEach
    void stopAndDisable() {
        backups.save(new S3BackupService.BackupStorageInput(null, null, null, null, null, null, null, null, false));
        if (s3 != null) {
            s3.stop(0);
        }
    }

    private S3BackupService.BackupStorageInput settingsInput() {
        return new S3BackupService.BackupStorageInput(
                "http://127.0.0.1:" + port, "auto", "test-bucket", "path-backups",
                "AKIATESTMOCK", "secret-test-key", null, 1, true);
    }

    @Test
    void saveMasksCredentialsAndTestConnects() {
        Map<String, Object> saved = backups.save(settingsInput());
        assertThat(saved.get("configured")).isEqualTo(true);
        assertThat(saved.get("has_access_key")).isEqualTo(true);
        assertThat(saved.get("has_secret_key")).isEqualTo(true);
        assertThat(saved.containsKey("access_key")).isFalse();
        assertThat(saved.containsKey("secret_key")).isFalse();

        Map<String, Object> test = backups.test(null);
        assertThat(test.get("ok")).isEqualTo(true);
    }

    @Test
    void runUploadsSignedZipAndSweepsRetention() throws Exception {
        backups.save(settingsInput());
        Map<String, Object> run = backups.runBackup("manual");
        assertThat(run.get("status")).isEqualTo("success");
        assertThat(String.valueOf(run.get("object_key"))).startsWith("path-backups/path-backup-");
        assertThat(putPath.get()).contains("path-backup-");
        assertThat(putAuth.get()).startsWith("AWS4-HMAC-SHA256 Credential=AKIATESTMOCK/");

        Map<String, byte[]> entries = unzip(putBody.get());
        assertThat(entries.keySet()).contains("manifest.json", "dump.sql", "tables.json");
        String dump = new String(entries.get("dump.sql"), StandardCharsets.UTF_8);
        assertThat(dump.toLowerCase()).contains("insert into \"providers\"");
        assertThat(dump.toLowerCase()).doesNotContain("into \"prompt_logs\"");
        assertThat(dump.toLowerCase()).doesNotContain("delete from \"prompt_logs\"");

        JsonNode manifest = new ObjectMapper().readTree(entries.get("manifest.json"));
        assertThat(manifest.get("excluded_tables").toString()).contains("prompt_logs");

        // retention sweep deleted the stub's 30-day-old object
        assertThat(deletedKeys).anySatisfy(k -> assertThat(k).contains("path-backup-20200101"));

        long runId = ((Number) run.get("id")).longValue();
        byte[] downloaded;
        try (var in = backups.download(runId).body()) {
            downloaded = in.readAllBytes();
        }
        assertThat(downloaded).startsWith((byte) 'P', (byte) 'K');
    }

    private static Map<String, byte[]> unzip(byte[] zip) throws Exception {
        Map<String, byte[]> out = new LinkedHashMap<>();
        try (ZipInputStream zin = new ZipInputStream(new ByteArrayInputStream(zip))) {
            ZipEntry e;
            while ((e = zin.getNextEntry()) != null) {
                out.put(e.getName(), zin.readAllBytes());
            }
        }
        return out;
    }
}
