package com.anindra.path.admin;

import com.anindra.path.api.ApiException;
import com.anindra.path.config.GatewayProperties;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;

/** GitHub OAuth web flow. State is signed so the callback needs no server-side session. */
@Service
@Slf4j
public class GithubOAuthService {

    private static final String AUTHORIZE = "https://github.com/login/oauth/authorize";
    private static final String TOKEN = "https://github.com/login/oauth/access_token";
    private static final String USER = "https://api.github.com/user";
    private static final String EMAILS = "https://api.github.com/user/emails";
    private static final long STATE_TTL_SECONDS = 600;

    private final GatewayProperties props;
    private final ObjectMapper mapper;
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();
    private final byte[] stateKey;

    public GithubOAuthService(GatewayProperties props, ObjectMapper mapper) {
        this.props = props;
        this.mapper = mapper;
        String master = props.getMasterKey();
        if (master != null && !master.isBlank()) {
            this.stateKey = master.getBytes(StandardCharsets.UTF_8);
        } else {
            byte[] random = new byte[32];
            new SecureRandom().nextBytes(random);
            this.stateKey = random;
        }
    }

    public String authorizeUrl() {
        requireConfigured();
        String state = signedState();
        return AUTHORIZE + "?client_id=" + enc(props.getGithub().getClientId())
                + "&redirect_uri=" + enc(props.getGithub().getRedirectUri())
                + "&scope=" + enc("read:user user:email")
                + "&state=" + enc(state);
    }

    public AdminAuthService.GithubProfile callback(String code, String state) {
        requireConfigured();
        verifyState(state);
        if (code == null || code.isBlank()) {
            throw ApiException.badRequest("Missing GitHub authorization code.", "code");
        }
        String token = exchange(code);
        JsonNode user = get(USER, token);
        String id = user.path("id").asText(null);
        String login = user.path("login").asText(null);
        if (id == null || login == null) {
            throw new ApiException(502, "upstream_error", "github_oauth_failed",
                    "GitHub did not return a user.");
        }
        String email = user.path("email").asText(null);
        if (email == null || email.isBlank()) {
            email = primaryEmail(token);
        }
        return new AdminAuthService.GithubProfile(id, login, email);
    }

    private String exchange(String code) {
        String form = "client_id=" + enc(props.getGithub().getClientId())
                + "&client_secret=" + enc(props.getGithub().getClientSecret())
                + "&code=" + enc(code)
                + "&redirect_uri=" + enc(props.getGithub().getRedirectUri());
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(TOKEN))
                    .timeout(Duration.ofSeconds(15))
                    .header("Accept", "application/json")
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString(form))
                    .build();
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() / 100 != 2) {
                throw oauthFailure("token exchange returned HTTP " + response.statusCode());
            }
            JsonNode body = mapper.readTree(response.body());
            String token = body.path("access_token").asText(null);
            if (token == null) {
                throw oauthFailure("GitHub rejected the authorization code");
            }
            return token;
        } catch (ApiException e) {
            throw e;
        } catch (Exception e) {
            log.warn("GitHub token exchange failed: {}", e.getMessage());
            throw oauthFailure("Could not reach GitHub");
        }
    }

    private JsonNode get(String url, String token) {
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(15))
                    .header("Accept", "application/vnd.github+json")
                    .header("Authorization", "Bearer " + token)
                    .header("User-Agent", "path-gateway")
                    .GET()
                    .build();
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() / 100 != 2) {
                throw oauthFailure("GitHub API returned HTTP " + response.statusCode());
            }
            return mapper.readTree(response.body());
        } catch (ApiException e) {
            throw e;
        } catch (Exception e) {
            log.warn("GitHub API call failed: {}", e.getMessage());
            throw oauthFailure("Could not reach GitHub");
        }
    }

    private String primaryEmail(String token) {
        JsonNode emails = get(EMAILS, token);
        for (JsonNode email : emails) {
            if (email.path("primary").asBoolean(false) && email.path("verified").asBoolean(false)) {
                return email.path("email").asText(null);
            }
        }
        return null;
    }

    private void requireConfigured() {
        if (props.getGithub().getClientId() == null || props.getGithub().getClientId().isBlank()
                || props.getGithub().getClientSecret() == null
                || props.getGithub().getClientSecret().isBlank()) {
            throw new ApiException(501, "invalid_request_error", "github_not_configured",
                    "GitHub login is not configured on this gateway.");
        }
    }

    private String signedState() {
        String payload = Instant.now().getEpochSecond() + "." + random(16);
        String signature = hmac(payload);
        return Base64.getUrlEncoder().withoutPadding()
                .encodeToString((payload + "." + signature).getBytes(StandardCharsets.UTF_8));
    }

    private void verifyState(String state) {
        if (state == null || state.isBlank()) {
            throw ApiException.badRequest("Missing OAuth state.", "state");
        }
        try {
            String decoded = new String(Base64.getUrlDecoder().decode(state), StandardCharsets.UTF_8);
            int split = decoded.lastIndexOf('.');
            String payload = decoded.substring(0, split);
            String signature = decoded.substring(split + 1);
            if (!MessageDigest.isEqual(hmac(payload).getBytes(StandardCharsets.UTF_8),
                    signature.getBytes(StandardCharsets.UTF_8))) {
                throw ApiException.badRequest("Invalid OAuth state.", "state");
            }
            long timestamp = Long.parseLong(payload.substring(0, payload.indexOf('.')));
            if (Instant.now().getEpochSecond() - timestamp > STATE_TTL_SECONDS) {
                throw ApiException.badRequest("OAuth state expired.", "state");
            }
        } catch (ApiException e) {
            throw e;
        } catch (RuntimeException e) {
            throw ApiException.badRequest("Invalid OAuth state.", "state");
        }
    }

    private String hmac(String payload) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(stateKey, "HmacSHA256"));
            byte[] out = mac.doFinal(payload.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : out) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (Exception e) {
            throw new IllegalStateException("HMAC is unavailable", e);
        }
    }

    private static String enc(String value) {
        return URLEncoder.encode(value == null ? "" : value, StandardCharsets.UTF_8);
    }

    private static String random(int length) {
        byte[] bytes = new byte[length];
        new SecureRandom().nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static ApiException oauthFailure(String message) {
        return new ApiException(502, "upstream_error", "github_oauth_failed", message);
    }
}
