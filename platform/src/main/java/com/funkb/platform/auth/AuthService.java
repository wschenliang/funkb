package com.funkb.platform.auth;

import com.auth0.jwt.JWT;
import com.auth0.jwt.algorithms.Algorithm;
import com.auth0.jwt.exceptions.JWTVerificationException;
import com.auth0.jwt.interfaces.DecodedJWT;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.funkb.platform.web.ApiException;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.Date;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AuthService {

    private static final String REFRESH_PREFIX = "funkb:refresh:";
    private static final String USER_REFRESH_PREFIX = "funkb:user-refresh:";
    private static final String REVOKED_PREFIX = "funkb:jwt:revoked:";

    private static final RowMapper<UserRow> USER_ROW = (rs, rowNum) -> new UserRow(
            rs.getObject("id", UUID.class),
            rs.getString("username"),
            rs.getString("email"),
            rs.getString("password_hash"),
            (Long) rs.getObject("tenant_id"),
            rs.getBoolean("is_active"),
            rs.getBoolean("is_system_admin"),
            rs.getObject("created_at", OffsetDateTime.class),
            rs.getObject("updated_at", OffsetDateTime.class));

    private final JdbcTemplate jdbc;
    private final StringRedisTemplate redis;
    private final AuthProperties properties;
    private final BCryptPasswordEncoder passwords = new BCryptPasswordEncoder();
    private final SecureRandom random = new SecureRandom();
    private final Algorithm algorithm;

    public AuthService(JdbcTemplate jdbc, StringRedisTemplate redis, AuthProperties properties) {
        this.jdbc = jdbc;
        this.redis = redis;
        this.properties = properties;
        if (properties.jwtSecret() == null || properties.jwtSecret().length() < 32) {
            throw new IllegalStateException("funkb.auth.jwt-secret must be at least 32 characters");
        }
        this.algorithm = Algorithm.HMAC256(properties.jwtSecret());
    }

    @Transactional
    public Registered register(String username, String email, String password) {
        String cleanName = requireUsername(username);
        String cleanEmail = requireEmail(email);
        requirePassword(password);
        try {
            Long tenantId = jdbc.queryForObject(
                    "INSERT INTO tenants (name) VALUES (?) RETURNING id",
                    Long.class,
                    cleanName + "'s workspace");
            boolean systemAdmin = Boolean.TRUE.equals(jdbc.queryForObject(
                    "SELECT NOT EXISTS (SELECT 1 FROM users WHERE is_system_admin AND deleted_at IS NULL)",
                    Boolean.class));
            UUID userId = jdbc.queryForObject(
                    """
                    INSERT INTO users (username, email, password_hash, tenant_id, is_active, is_system_admin)
                    VALUES (?, ?, ?, ?, TRUE, ?)
                    RETURNING id
                    """,
                    UUID.class,
                    cleanName,
                    cleanEmail,
                    passwords.encode(password),
                    tenantId,
                    systemAdmin);
            jdbc.update(
                    """
                    INSERT INTO tenant_members (tenant_id, user_id, role, status)
                    VALUES (?, ?, 'owner', 'active')
                    """,
                    tenantId,
                    userId);
            UserView user = requireUserView(userId);
            TenantView tenant = requireTenant(tenantId);
            return new Registered(user, tenant);
        } catch (DataIntegrityViolationException ex) {
            throw ApiException.conflict("邮箱或用户名已存在");
        }
    }

    public LoginResult login(String email, String password) {
        if (email == null || email.isBlank() || password == null || password.isBlank()) {
            throw ApiException.badRequest("邮箱和密码不能为空");
        }
        List<UserRow> rows = jdbc.query(
                """
                SELECT id, username, email, password_hash, tenant_id, is_active, is_system_admin, created_at, updated_at
                FROM users
                WHERE lower(email) = ? AND deleted_at IS NULL
                """,
                USER_ROW,
                email.trim().toLowerCase(Locale.ROOT));
        if (rows.isEmpty() || !rows.get(0).active() || !passwords.matches(password, rows.get(0).passwordHash())) {
            throw ApiException.unauthorized("邮箱或密码错误");
        }
        UserRow user = rows.get(0);
        return issue(user);
    }

    public TokenPair refresh(String refreshToken) {
        if (refreshToken == null || refreshToken.isBlank()) {
            throw ApiException.badRequest("缺少 refreshToken");
        }
        String userId = redis.opsForValue().get(REFRESH_PREFIX + refreshToken.trim());
        if (userId == null || userId.isBlank()) {
            throw ApiException.unauthorized("刷新令牌无效或已过期");
        }
        UserRow user = findUser(UUID.fromString(userId));
        if (user == null || !user.active()) {
            throw ApiException.unauthorized("刷新令牌无效或已过期");
        }
        revokeRefresh(user.id(), refreshToken.trim());
        String access = accessToken(user);
        String nextRefresh = storeRefresh(user.id());
        return new TokenPair(access, nextRefresh);
    }

    public void logout(String accessToken) {
        DecodedJWT jwt = verify(accessToken);
        UUID userId = UUID.fromString(jwt.getSubject());
        Date expiresAt = jwt.getExpiresAt();
        long seconds = 60;
        if (expiresAt != null) {
            seconds = Math.max(1, ChronoUnit.SECONDS.between(Instant.now(), expiresAt.toInstant()));
        }
        redis.opsForValue().set(REVOKED_PREFIX + jwt.getId(), "1", Duration.ofSeconds(seconds));
        Set<String> tokens = redis.opsForSet().members(USER_REFRESH_PREFIX + userId);
        if (tokens != null) {
            for (String token : tokens) {
                redis.delete(REFRESH_PREFIX + token);
            }
        }
        redis.delete(USER_REFRESH_PREFIX + userId);
    }

    public CurrentUser authenticate(String accessToken, String tenantHeader) {
        DecodedJWT jwt = verify(accessToken);
        if (Boolean.TRUE.equals(redis.hasKey(REVOKED_PREFIX + jwt.getId()))) {
            throw ApiException.unauthorized("未登录或登录已过期");
        }
        UserRow user = findUser(UUID.fromString(jwt.getSubject()));
        if (user == null || !user.active()) {
            throw ApiException.unauthorized("未登录或登录已过期");
        }
        long tenantId = user.tenantId() == null ? 0 : user.tenantId();
        if (tenantHeader != null && !tenantHeader.isBlank()) {
            try {
                long requested = Long.parseLong(tenantHeader.trim());
                if (requested > 0 && isActiveMember(user.id(), requested)) {
                    tenantId = requested;
                }
            } catch (NumberFormatException ignored) {
                // 非法头回退到用户自己的空间。
            }
        }
        return new CurrentUser(user.id(), user.username(), user.email(), user.tenantId(), tenantId);
    }

    public boolean isSystemAdmin(UUID userId) {
        try {
            Boolean value = jdbc.queryForObject(
                    "SELECT is_system_admin FROM users WHERE id = ? AND deleted_at IS NULL",
                    Boolean.class,
                    userId);
            return Boolean.TRUE.equals(value);
        } catch (org.springframework.dao.EmptyResultDataAccessException ex) {
            return false;
        }
    }

    public UserView requireUserView(UUID userId) {
        UserRow user = findUser(userId);
        if (user == null) {
            throw ApiException.unauthorized("未登录或登录已过期");
        }
        return toView(user);
    }

    public TenantView requireTenant(long tenantId) {
        List<TenantView> rows = jdbc.query(
                """
                SELECT t.id, t.name, t.status, t.storage_quota, t.storage_used, t.created_at, t.updated_at,
                       (
                         SELECT owner.user_id
                         FROM tenant_members owner
                         WHERE owner.tenant_id = t.id AND owner.role = 'owner' AND owner.status = 'active'
                         ORDER BY owner.id
                         LIMIT 1
                       ) AS owner_id
                FROM tenants t
                WHERE t.id = ? AND t.deleted_at IS NULL
                """,
                (rs, rowNum) -> new TenantView(
                        rs.getLong("id"),
                        rs.getString("name"),
                        rs.getObject("owner_id", UUID.class),
                        rs.getString("status"),
                        rs.getLong("storage_quota"),
                        rs.getLong("storage_used"),
                        rs.getObject("created_at", OffsetDateTime.class),
                        rs.getObject("updated_at", OffsetDateTime.class)),
                tenantId);
        if (rows.isEmpty()) {
            throw ApiException.notFound("租户不存在");
        }
        return rows.get(0);
    }

    public List<MembershipView> memberships(UUID userId) {
        return jdbc.query(
                """
                SELECT tm.tenant_id, tm.role, t.name
                FROM tenant_members tm
                JOIN tenants t ON t.id = tm.tenant_id
                WHERE tm.user_id = ?
                  AND tm.status = 'active'
                  AND t.deleted_at IS NULL
                  AND t.status = 'active'
                ORDER BY tm.id
                """,
                (rs, rowNum) -> new MembershipView(rs.getLong("tenant_id"), rs.getString("name"), rs.getString("role")),
                userId);
    }

    @Transactional
    public TenantView createTenant(UUID userId, String name) {
        String trimmed = requireUsername(name);
        Long tenantId = jdbc.queryForObject(
                "INSERT INTO tenants (name) VALUES (?) RETURNING id",
                Long.class,
                trimmed);
        jdbc.update(
                """
                INSERT INTO tenant_members (tenant_id, user_id, role, status)
                VALUES (?, ?, 'owner', 'active')
                ON CONFLICT (user_id, tenant_id) DO UPDATE
                SET role = 'owner', status = 'active', updated_at = CURRENT_TIMESTAMP
                """,
                tenantId,
                userId);
        return requireTenant(tenantId);
    }

    public boolean isActiveMember(UUID userId, long tenantId) {
        Integer count = jdbc.queryForObject(
                """
                SELECT count(*)
                FROM tenant_members tm
                JOIN tenants t ON t.id = tm.tenant_id
                WHERE tm.user_id = ?
                  AND tm.tenant_id = ?
                  AND tm.status = 'active'
                  AND t.deleted_at IS NULL
                  AND t.status = 'active'
                """,
                Integer.class,
                userId,
                tenantId);
        return count != null && count > 0;
    }

    private LoginResult issue(UserRow user) {
        String access = accessToken(user);
        String refresh = storeRefresh(user.id());
        TenantView tenant = user.tenantId() == null ? null : requireTenant(user.tenantId());
        return new LoginResult(toView(user), tenant, memberships(user.id()), access, refresh);
    }

    private String accessToken(UserRow user) {
        int hours = properties.accessTokenHours() > 0 ? properties.accessTokenHours() : 24;
        Instant now = Instant.now();
        return JWT.create()
                .withSubject(user.id().toString())
                .withJWTId(UUID.randomUUID().toString())
                .withIssuedAt(Date.from(now))
                .withExpiresAt(Date.from(now.plus(hours, ChronoUnit.HOURS)))
                .sign(algorithm);
    }

    private String storeRefresh(UUID userId) {
        int days = properties.refreshTokenDays() > 0 ? properties.refreshTokenDays() : 7;
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        String token = HexFormat.of().formatHex(bytes);
        Duration ttl = Duration.ofDays(days);
        redis.opsForValue().set(REFRESH_PREFIX + token, userId.toString(), ttl);
        String userKey = USER_REFRESH_PREFIX + userId;
        redis.opsForSet().add(userKey, token);
        redis.expire(userKey, ttl);
        return token;
    }

    private void revokeRefresh(UUID userId, String refreshToken) {
        redis.delete(REFRESH_PREFIX + refreshToken);
        redis.opsForSet().remove(USER_REFRESH_PREFIX + userId, refreshToken);
    }

    private DecodedJWT verify(String accessToken) {
        if (accessToken == null || accessToken.isBlank()) {
            throw ApiException.unauthorized("未登录或登录已过期");
        }
        try {
            return JWT.require(algorithm).build().verify(accessToken.trim());
        } catch (JWTVerificationException ex) {
            throw ApiException.unauthorized("未登录或登录已过期");
        }
    }

    private UserRow findUser(UUID userId) {
        List<UserRow> rows = jdbc.query(
                """
                SELECT id, username, email, password_hash, tenant_id, is_active, is_system_admin, created_at, updated_at
                FROM users
                WHERE id = ? AND deleted_at IS NULL
                """,
                USER_ROW,
                userId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private static UserView toView(UserRow user) {
        return new UserView(
                user.id(),
                user.username(),
                user.email(),
                user.tenantId(),
                user.active(),
                false,
                user.systemAdmin(),
                user.createdAt(),
                user.updatedAt());
    }

    private static String requireUsername(String username) {
        if (username == null || username.isBlank()) {
            throw ApiException.badRequest("用户名不能为空");
        }
        String trimmed = username.trim();
        if (trimmed.length() > 100) {
            throw ApiException.badRequest("用户名不能超过 100 个字符");
        }
        return trimmed;
    }

    private static String requireEmail(String email) {
        if (email == null || !email.contains("@") || email.length() > 255) {
            throw ApiException.badRequest("邮箱格式无效");
        }
        return email.trim().toLowerCase(Locale.ROOT);
    }

    private static void requirePassword(String password) {
        if (password == null || password.length() < 8 || password.length() > 72) {
            throw ApiException.badRequest("密码长度需为 8 到 72 个字符");
        }
    }

    public record Registered(UserView user, TenantView tenant) {
    }

    public record LoginResult(
            UserView user,
            TenantView activeTenant,
            List<MembershipView> memberships,
            String token,
            String refreshToken) {
    }

    public record TokenPair(String accessToken, String refreshToken) {
    }

    public record UserView(
            UUID id,
            String username,
            String email,
            Long tenantId,
            @JsonProperty("is_active") boolean isActive,
            @JsonProperty("can_access_all_tenants") boolean canAccessAllTenants,
            @JsonProperty("is_system_admin") boolean isSystemAdmin,
            OffsetDateTime createdAt,
            OffsetDateTime updatedAt) {
    }

    public record TenantView(
            long id,
            String name,
            UUID ownerId,
            String status,
            long storageQuota,
            long storageUsed,
            OffsetDateTime createdAt,
            OffsetDateTime updatedAt) {
    }

    public record MembershipView(long tenantId, String tenantName, String role) {
    }

    private record UserRow(
            UUID id,
            String username,
            String email,
            String passwordHash,
            Long tenantId,
            boolean active,
            boolean systemAdmin,
            OffsetDateTime createdAt,
            OffsetDateTime updatedAt) {
    }
}
