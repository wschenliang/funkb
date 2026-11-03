package com.funkb.platform.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.funkb.platform.auth.CurrentUser;
import com.funkb.platform.security.SecretCipher;
import com.funkb.platform.web.ApiException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

@Service
public class McpOAuthService {

    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;
    private final SecretCipher secrets;
    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(3))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();

    public McpOAuthService(JdbcTemplate jdbc, ObjectMapper objectMapper, SecretCipher secrets) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
        this.secrets = secrets;
    }

    public Map<String, Object> authorize(CurrentUser user, String serviceId, String redirectUri, String frontendRedirect) {
        UUID id = parseService(serviceId);
        Service service = requireOAuth(user.tenantId(), id);
        String callback = requireCallback(redirectUri);
        String next = safeFrontend(frontendRedirect);
        Metadata metadata = discover(service);
        service = ensureClient(user.tenantId(), id, service, metadata, callback);
        String attempt = UUID.randomUUID().toString();
        String state = UUID.randomUUID().toString().replace("-", "");
        jdbc.update(
                """
                INSERT INTO mcp_oauth_attempts (id, tenant_id, user_id, service_id, redirect_uri, frontend_redirect, state)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """,
                attempt,
                user.tenantId(),
                user.id(),
                id,
                callback,
                next,
                state);
        String clientId = service.clientId;
        String url = metadata.authorizationEndpoint
                + (metadata.authorizationEndpoint.contains("?") ? "&" : "?")
                + "response_type=code"
                + "&client_id=" + encode(clientId)
                + "&redirect_uri=" + encode(callback)
                + "&state=" + encode(state)
                + (service.scopes.isBlank() ? "" : "&scope=" + encode(service.scopes));
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("authorization_url", url);
        body.put("authorization_attempt", attempt);
        return body;
    }

    public String callback(String code, String state) {
        if (code == null || code.isBlank() || state == null || state.isBlank()) {
            return "/";
        }
        List<Attempt> rows = jdbc.query(
                """
                SELECT id, tenant_id, user_id, service_id, redirect_uri, frontend_redirect, state
                FROM mcp_oauth_attempts
                WHERE state = ?
                """,
                (rs, row) -> new Attempt(
                        rs.getString("id"),
                        rs.getLong("tenant_id"),
                        rs.getObject("user_id", UUID.class),
                        rs.getObject("service_id", UUID.class),
                        rs.getString("redirect_uri"),
                        rs.getString("frontend_redirect")),
                state);
        if (rows.isEmpty()) {
            return "/";
        }
        Attempt attempt = rows.get(0);
        jdbc.update("DELETE FROM mcp_oauth_attempts WHERE id = ?", attempt.id);
        try {
            Service service = requireOAuth(attempt.tenantId, attempt.serviceId);
            Metadata metadata = discover(service);
            Token token = exchange(metadata.tokenEndpoint, code, attempt.redirectUri, service);
            jdbc.update(
                    """
                    INSERT INTO mcp_oauth_tokens (
                        tenant_id, user_id, service_id, access_token, refresh_token, expires_at, attempt
                    ) VALUES (?, ?, ?, ?, ?, ?, ?)
                    ON CONFLICT (tenant_id, user_id, service_id)
                    DO UPDATE SET access_token = EXCLUDED.access_token, refresh_token = EXCLUDED.refresh_token,
                                  expires_at = EXCLUDED.expires_at, attempt = EXCLUDED.attempt,
                                  updated_at = CURRENT_TIMESTAMP
                    """,
                    attempt.tenantId,
                    attempt.userId,
                    attempt.serviceId,
                    secrets.encrypt(token.accessToken),
                    token.refreshToken.isBlank() ? "" : secrets.encrypt(token.refreshToken),
                    token.expiresAt,
                    attempt.id);
        } catch (RuntimeException ex) {
            return browserTarget(attempt.redirectUri, attempt.frontendRedirect);
        }
        return browserTarget(attempt.redirectUri, attempt.frontendRedirect);
    }

    private static String browserTarget(String redirectUri, String frontendRedirect) {
        String path = frontendRedirect == null || frontendRedirect.isBlank() ? "/" : frontendRedirect;
        if (path.startsWith("http://") || path.startsWith("https://")) {
            return path;
        }
        if (!path.startsWith("/") || path.startsWith("//")) {
            path = "/";
        }
        try {
            java.net.URI uri = java.net.URI.create(redirectUri == null ? "" : redirectUri);
            if (uri.getScheme() == null || uri.getHost() == null) {
                return path;
            }
            int port = uri.getPort();
            return uri.getScheme() + "://" + uri.getHost() + (port > 0 ? ":" + port : "") + path;
        } catch (IllegalArgumentException ex) {
            return path;
        }
    }

    public Map<String, Object> status(CurrentUser user, String serviceId, String attempt) {
        UUID id = parseService(serviceId);
        List<TokenRow> rows = jdbc.query(
                """
                SELECT attempt, expires_at, refresh_token
                FROM mcp_oauth_tokens
                WHERE tenant_id = ? AND user_id = ? AND service_id = ?
                """,
                (rs, row) -> new TokenRow(
                        rs.getString("attempt"),
                        rs.getObject("expires_at", OffsetDateTime.class),
                        rs.getString("refresh_token")),
                user.tenantId(),
                user.id(),
                id);
        Map<String, Object> body = new LinkedHashMap<>();
        if (rows.isEmpty()) {
            body.put("authorized", false);
            body.put("state", "reauth_required");
            body.put("refresh_available", false);
            return body;
        }
        TokenRow token = rows.get(0);
        boolean freshAttempt = attempt == null || attempt.isBlank() || attempt.equals(token.attempt);
        boolean expired = token.expiresAt != null && token.expiresAt.isBefore(OffsetDateTime.now());
        boolean refreshable = expired && token.refreshToken != null && !token.refreshToken.isBlank();
        boolean authorized = freshAttempt && !expired;
        body.put("authorized", authorized);
        body.put("state", authorized ? "authorized" : (refreshable ? "refreshable" : "reauth_required"));
        body.put("refresh_available", refreshable);
        if (token.expiresAt != null) {
            body.put("expires_at", token.expiresAt.toString());
        }
        return body;
    }

    public void revoke(CurrentUser user, String serviceId) {
        jdbc.update(
                "DELETE FROM mcp_oauth_tokens WHERE tenant_id = ? AND user_id = ? AND service_id = ?",
                user.tenantId(),
                user.id(),
                parseService(serviceId));
    }

    private Token exchange(String endpoint, String code, String redirectUri, Service service) {
        String clientId = service.clientId;
        String form = "grant_type=authorization_code"
                + "&code=" + encode(code)
                + "&redirect_uri=" + encode(redirectUri)
                + "&client_id=" + encode(clientId)
                + (service.clientSecret.isBlank() ? "" : "&client_secret=" + encode(service.clientSecret));
        try {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(endpoint))
                    .timeout(Duration.ofSeconds(15))
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .header("Accept", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(form))
                    .build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw ApiException.badRequest("换取访问令牌失败");
            }
            JsonNode body = objectMapper.readTree(response.body());
            String access = body.path("access_token").asText("");
            if (access.isBlank()) {
                throw ApiException.badRequest("授权服务器没有返回访问令牌");
            }
            int expiresIn = body.path("expires_in").asInt(3600);
            return new Token(access, body.path("refresh_token").asText(""), OffsetDateTime.now().plusSeconds(Math.max(60, expiresIn)));
        } catch (ApiException ex) {
            throw ex;
        } catch (Exception ex) {
            throw ApiException.unavailable("换取访问令牌失败");
        }
    }

    private Metadata discover(Service service) {
        String metadataUrl = service.metadataUrl;
        if (metadataUrl.isBlank()) {
            URI uri = URI.create(service.url);
            metadataUrl = uri.getScheme() + "://" + uri.getAuthority() + "/.well-known/oauth-authorization-server";
        }
        try {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(metadataUrl))
                    .timeout(Duration.ofSeconds(8))
                    .header("Accept", "application/json")
                    .GET()
                    .build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw ApiException.badRequest("找不到授权服务器");
            }
            JsonNode body = objectMapper.readTree(response.body());
            String authorization = body.path("authorization_endpoint").asText("");
            String token = body.path("token_endpoint").asText("");
            if (authorization.isBlank() || token.isBlank()) {
                throw ApiException.badRequest("授权服务器信息不完整");
            }
            return new Metadata(authorization, token, body.path("registration_endpoint").asText(""));
        } catch (ApiException ex) {
            throw ex;
        } catch (Exception ex) {
            throw ApiException.unavailable("找不到授权服务器");
        }
    }

    private Service ensureClient(long tenantId, UUID serviceId, Service service, Metadata metadata, String callback) {
        if (!service.clientId.isBlank()) {
            return service;
        }
        if (metadata.registrationEndpoint == null || metadata.registrationEndpoint.isBlank()) {
            throw ApiException.badRequest("授权服务器不支持动态注册，请填写 Client ID");
        }
        try {
            ObjectNode body = objectMapper.createObjectNode();
            body.put("client_name", "funKB");
            body.putArray("redirect_uris").add(callback);
            body.putArray("grant_types").add("authorization_code");
            body.putArray("response_types").add("code");
            body.put("token_endpoint_auth_method", "client_secret_post");
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(metadata.registrationEndpoint))
                    .timeout(Duration.ofSeconds(10))
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body)))
                    .build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw ApiException.badRequest("动态注册客户端失败");
            }
            JsonNode registered = objectMapper.readTree(response.body());
            String clientId = registered.path("client_id").asText("");
            String clientSecret = registered.path("client_secret").asText("");
            if (clientId.isBlank()) {
                throw ApiException.badRequest("动态注册没有返回 Client ID");
            }
            ObjectNode stored = objectMapper.createObjectNode();
            stored.put("client_id", clientId);
            if (!clientSecret.isBlank()) {
                stored.put("client_secret", secrets.encrypt(clientSecret));
            }
            jdbc.update(
                    """
                    UPDATE mcp_services
                    SET auth_config = auth_config || CAST(? AS jsonb), updated_at = CURRENT_TIMESTAMP
                    WHERE id = ? AND tenant_id = ? AND deleted_at IS NULL
                    """,
                    objectMapper.writeValueAsString(stored),
                    serviceId,
                    tenantId);
            return new Service(service.url, service.authType, clientId, clientSecret, service.scopes, service.metadataUrl);
        } catch (ApiException ex) {
            throw ex;
        } catch (Exception ex) {
            throw ApiException.unavailable("动态注册客户端失败");
        }
    }

    private Service requireOAuth(long tenantId, UUID serviceId) {
        List<Service> rows = jdbc.query(
                """
                SELECT url, auth_config::text AS auth_config
                FROM mcp_services
                WHERE id = ? AND tenant_id = ? AND deleted_at IS NULL
                """,
                (rs, row) -> readService(rs.getString("url"), rs.getString("auth_config")),
                serviceId,
                tenantId);
        if (rows.isEmpty()) {
            throw ApiException.notFound("MCP 服务不存在");
        }
        Service service = rows.get(0);
        if (!"oauth".equals(service.authType)) {
            throw ApiException.badRequest("这个 MCP 服务没有打开 OAuth");
        }
        if (service.url == null || service.url.isBlank()) {
            throw ApiException.badRequest("OAuth 需要填写服务地址");
        }
        return service;
    }

    private Service readService(String url, String authJson) {
        try {
            JsonNode auth = objectMapper.readTree(authJson == null ? "{}" : authJson);
            String secret = auth.path("client_secret").asText("");
            return new Service(
                    url,
                    auth.path("auth_type").asText(""),
                    auth.path("client_id").asText(""),
                    secret.startsWith("enc:v1:") ? secrets.decrypt(secret) : secret,
                    String.join(" ", textList(auth.path("scopes"))),
                    auth.path("auth_server_metadata_url").asText(""));
        } catch (ApiException ex) {
            throw ex;
        } catch (Exception ex) {
            throw ApiException.badRequest("MCP 授权配置无效");
        }
    }

    private static List<String> textList(JsonNode node) {
        if (node == null || !node.isArray()) {
            return List.of();
        }
        java.util.ArrayList<String> values = new java.util.ArrayList<>();
        node.forEach(item -> {
            String text = item.asText("").trim();
            if (!text.isBlank()) {
                values.add(text);
            }
        });
        return values;
    }

    private static String requireCallback(String redirectUri) {
        if (redirectUri == null || !redirectUri.startsWith("http") || !redirectUri.endsWith("/api/v1/mcp-oauth/callback")) {
            throw ApiException.badRequest("回调地址无效");
        }
        return redirectUri;
    }

    private static String safeFrontend(String path) {
        if (path == null || !path.startsWith("/") || path.startsWith("//") || path.contains("\\")) {
            return "/";
        }
        return path.length() > 200 ? "/" : path;
    }

    private static UUID parseService(String id) {
        try {
            return UUID.fromString(id);
        } catch (IllegalArgumentException ex) {
            throw ApiException.notFound("MCP 服务不存在");
        }
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private record Service(String url, String authType, String clientId, String clientSecret, String scopes, String metadataUrl) {
    }

    private record Metadata(String authorizationEndpoint, String tokenEndpoint, String registrationEndpoint) {
    }

    private record Attempt(String id, long tenantId, UUID userId, UUID serviceId, String redirectUri, String frontendRedirect) {
    }

    private record Token(String accessToken, String refreshToken, OffsetDateTime expiresAt) {
    }

    private record TokenRow(String attempt, OffsetDateTime expiresAt, String refreshToken) {
    }
}
