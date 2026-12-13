package com.ai.cs.common.util;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.ExpiredJwtException;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import lombok.extern.slf4j.Slf4j;
import org.springframework.util.StringUtils;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * JWT 工具。密钥优先读 {@code JWT_SECRET} / {@link #configure}。
 *
 * <p>默认 fail-closed：未配置密钥时拒绝签发/校验；仅 dev/local/test 由启动类显式打开演示密钥回退。</p>
 */
@Slf4j
public class JwtUtil {

    /** token 类型 claim 键名 */
    public static final String CLAIM_TYP = "typ";
    /** 员工(管理端) token 类型 */
    public static final String TYP_STAFF = "staff";
    /** 访客(C 端聊窗) token 类型 */
    public static final String TYP_VISITOR = "visitor";

    /** 租户 claim：令牌绑定租户后，服务端一律以令牌租户为准，防止改请求参数跨租户读写 */
    public static final String CLAIM_TENANT = "tenant";
    /** 角色 claim：角色编码列表 */
    public static final String CLAIM_ROLES = "roles";
    /** 权限 claim：权限标识列表（取值口径与 cs_menu.perms 一致，如 system:user:list） */
    public static final String CLAIM_PERMS = "perms";
    /** 超管通配权限：持有它即视为具备任意权限（超管兜底，避免权限点未配置时把自己锁死） */
    public static final String WILDCARD_PERMISSION = "*:*:*";

    /** 内置演示密钥：仅限 dev/local/test 环境兜底，生产与空 profile 必须显式配置 JWT_SECRET */
    static final String DEV_DEFAULT_SECRET = "AiCsSystemJwtSecretKey2026ForTokenGenerationAndValidation";

    /** 员工 token 默认有效期：24 小时 */
    private static final long DEFAULT_EXPIRE = 24 * 60 * 60 * 1000L;
    /** 访客 token 默认有效期：2 小时 */
    private static final long DEFAULT_VISITOR_EXPIRE = 2 * 60 * 60 * 1000L;
    private static final String TOKEN_PREFIX = "Bearer ";

    // 运行期由 JwtSettings 注入；volatile 保证多线程可见
    private static volatile String configuredSecret;
    private static volatile long staffExpireMs = DEFAULT_EXPIRE;
    private static volatile long visitorExpireMs = DEFAULT_VISITOR_EXPIRE;
    /**
     * 是否允许回退到内置演示密钥。默认关闭（fail-closed），
     * 由 JwtSettings / GatewayJwtConfig 在 dev/local/test profile 下显式打开。
     */
    private static volatile boolean allowDevFallback = false;

    /** 工具类禁止实例化 */
    private JwtUtil() {
    }

    /**
     * 注入密钥与有效期（由 {@code JwtSettings} 启动时调用）。
     * 空值/非正值忽略，保留原配置。
     */
    public static void configure(String secret, Long staffExpire, Long visitorExpire) {
        // 未显式声明环境时按严格模式处理，避免调用方忘了传 devFallback 就拿到演示密钥
        configure(secret, staffExpire, visitorExpire, false);
    }

    /**
     * 注入密钥与有效期，并显式指定是否允许回退到内置演示密钥。
     *
     * @param secret           签名密钥；空值表示未配置
     * @param staffExpire      员工令牌有效期（毫秒）
     * @param visitorExpire    访客令牌有效期（毫秒）
     * @param devFallback      是否允许 dev/local/test 环境回退到内置演示密钥；
     *                         false 时未配置密钥将在首次签名/验签时抛异常
     */
    public static void configure(String secret, Long staffExpire, Long visitorExpire, boolean devFallback) {
        allowDevFallback = devFallback;
        if (StringUtils.hasText(secret)) {
            configuredSecret = secret.trim();
        }
        if (staffExpire != null && staffExpire > 0) {
            staffExpireMs = staffExpire;
        }
        if (visitorExpire != null && visitorExpire > 0) {
            visitorExpireMs = visitorExpire;
        }
    }

    /**
     * 判断给定密钥是否为仓库内公开的演示密钥，供启动时拒绝误用。
     */
    public static boolean isInsecureSecret(String secret) {
        return StringUtils.hasText(secret) && DEV_DEFAULT_SECRET.equals(secret.trim());
    }

    /**
     * 解析密钥：注入值 → 环境变量 JWT_SECRET → 系统属性 ai.jwt.secret → 内置演示密钥。
     *
     * <p>严格模式下不存在「兜底」：未配置时直接抛异常，避免用仓库里公开的默认串给线上签令牌。</p>
     */
    static String resolveSecret() {
        if (StringUtils.hasText(configuredSecret)) {
            return configuredSecret;
        }
        String env = System.getenv("JWT_SECRET");
        if (StringUtils.hasText(env)) {
            return env.trim();
        }
        String prop = System.getProperty("ai.jwt.secret");
        if (StringUtils.hasText(prop)) {
            return prop.trim();
        }
        if (allowDevFallback) {
            return DEV_DEFAULT_SECRET;
        }
        throw new IllegalStateException("未配置 JWT_SECRET / ai.jwt.secret，拒绝使用内置默认密钥签发或校验令牌");
    }

    /** 构造 HMAC-SHA 签名密钥；不足 32 字节时右侧补零，满足 HS256 最小密钥长度要求 */
    private static SecretKey getKey() {
        byte[] keyBytes = resolveSecret().getBytes(StandardCharsets.UTF_8);
        if (keyBytes.length < 32) {
            byte[] paddedKey = new byte[32];
            System.arraycopy(keyBytes, 0, paddedKey, 0, keyBytes.length);
            keyBytes = paddedKey;
        }
        return Keys.hmacShaKeyFor(keyBytes);
    }

    /** 生成员工 token（默认员工有效期） */
    public static String generateToken(Long userId, String username) {
        return generateToken(userId, username, staffExpireMs);
    }

    /** 生成员工 token（自定义有效期） */
    public static String generateToken(Long userId, String username, long expireMs) {
        return buildToken(userId, username, TYP_STAFF, expireMs, null);
    }

    /** 生成员工 token（附带额外 claim） */
    public static String generateToken(Long userId, String username, Map<String, Object> claims) {
        return buildToken(userId, username, TYP_STAFF, staffExpireMs, claims);
    }

    /** 生成访客 token（C 端聊窗用，有效期更短） */
    public static String generateVisitorToken(Long userId, String username) {
        return buildToken(userId, username, TYP_VISITOR, visitorExpireMs, null);
    }

    /**
     * 生成员工 token（带租户 + 授权信息）。
     *
     * <p>把租户、角色、权限一并写进令牌：下游服务无需回查数据库即可做租户隔离与接口级鉴权
     * （{@code @RequirePermission} 依赖这些 claim）；代价是授权变更需重新登录或等令牌过期，
     * 这是网关方案的常见取舍，换来的是「零额外查询 + 无法被请求参数篡改」。</p>
     *
     * @param tenantCode  绑定租户；平台级账号（可跨租户运营）传 null 或空串
     * @param roles       角色编码列表，可空
     * @param permissions 权限标识列表，可空
     */
    public static String generateToken(Long userId, String username, String tenantCode,
                                       List<String> roles, List<String> permissions) {
        Map<String, Object> claims = new LinkedHashMap<>();
        claims.put(CLAIM_TENANT, tenantCode == null ? "" : tenantCode.trim());
        claims.put(CLAIM_ROLES, roles == null ? List.of() : roles);
        claims.put(CLAIM_PERMS, permissions == null ? List.of() : permissions);
        return buildToken(userId, username, TYP_STAFF, staffExpireMs, claims, true);
    }

    /** 生成访客 token（绑定租户：下游据此隔离该访客的会话与知识检索范围） */
    public static String generateVisitorToken(Long userId, String username, String tenantCode) {
        return buildToken(userId, username, TYP_VISITOR, visitorExpireMs,
                Map.of(CLAIM_TENANT, tenantCode == null ? "" : tenantCode.trim()), true);
    }

    /**
     * 组装 JWT：subject=userId，附带 username 与 typ(员工/访客) 两个标准 claim。
     * 额外 claim 不允许覆盖这三个保留键，防止调用方篡改身份字段。
     */
    private static String buildToken(Long userId, String username, String typ, long expireMs,
                                     Map<String, Object> extraClaims) {
        return buildToken(userId, username, typ, expireMs, extraClaims, false);
    }

    /** allowAuthorizationClaims 仅由专用签发入口开启，防止通用 Map 入口覆盖身份与授权字段 */
    private static String buildToken(Long userId, String username, String typ, long expireMs,
                                     Map<String, Object> extraClaims, boolean allowAuthorizationClaims) {
        Date now = new Date();
        Date expiration = new Date(now.getTime() + expireMs);
        // userId 为空时写 0，避免 subject 为 null 触发 jjwt 异常
        var builder = Jwts.builder()
                .subject(String.valueOf(userId == null ? 0L : userId))
                .claim("username", username)
                .claim(CLAIM_TYP, typ)
                .issuedAt(now)
                .expiration(expiration);
        if (extraClaims != null) {
            extraClaims.forEach((key, value) -> {
                // 仅专用签发入口可写 tenant/roles/perms；通用 Map 入口仍禁止覆盖身份与授权字段
                boolean authorizationClaim = allowAuthorizationClaims
                        && (CLAIM_TENANT.equals(key) || CLAIM_ROLES.equals(key) || CLAIM_PERMS.equals(key));
                if (authorizationClaim
                        || (!"username".equals(key) && !"sub".equals(key) && !isReservedClaim(key))) {
                    builder.claim(key, value);
                }
            });
        }
        return builder.signWith(getKey()).compact();
    }

    /**
     * 解析并校验 token。兼容带 "Bearer " 前缀的入参。
     *
     * @return 有效则返回 Claims；过期/签名错误/格式错误均返回 null（不抛异常，便于过滤器统一按未登录处理）
     */
    public static Claims parseToken(String token) {
        if (token == null || token.isBlank()) {
            return null;
        }
        if (token.startsWith(TOKEN_PREFIX)) {
            token = token.substring(TOKEN_PREFIX.length());
        }
        try {
            return Jwts.parser()
                    .verifyWith(getKey())
                    .build()
                    .parseSignedClaims(token)
                    .getPayload();
        } catch (ExpiredJwtException e) {
            log.warn("JWT Token已过期: {}", e.getMessage());
            return null;
        } catch (JwtException e) {
            log.warn("JWT Token解析失败: {}", e.getMessage());
            return null;
        }
    }

    /** 从 token 取用户ID（subject），无效返回 null */
    public static Long getUserId(String token) {
        return getUserId(parseToken(token));
    }

    /** 从已解析 claims 取用户ID；subject 非数字时按无效身份处理，避免把 NumberFormatException 抛到过滤器 */
    public static Long getUserId(Claims claims) {
        if (claims == null || claims.getSubject() == null) {
            return null;
        }
        try {
            return Long.parseLong(claims.getSubject());
        } catch (NumberFormatException e) {
            log.warn("JWT subject 不是合法用户ID: {}", claims.getSubject());
            return null;
        }
    }

    /** 从 token 取用户名，无效返回 null */
    public static String getUsername(String token) {
        return getUsername(parseToken(token));
    }

    public static String getUsername(Claims claims) {
        return claims == null ? null : claims.get("username", String.class);
    }

    /** 从 token 取类型(staff/visitor)；旧 token 无 typ 字段时按 staff 处理 */
    public static String getTokenType(String token) {
        return getTokenType(parseToken(token));
    }

    public static String getTokenType(Claims claims) {
        if (claims == null) {
            return null;
        }
        String typ = claims.get(CLAIM_TYP, String.class);
        return StringUtils.hasText(typ) ? typ : TYP_STAFF;
    }

    /** 从 token 取绑定租户；平台级账号（未绑定租户）或旧令牌返回 null */
    public static String getTenantCode(String token) {
        return getTenantCode(parseToken(token));
    }

    public static String getTenantCode(Claims claims) {
        if (claims == null) {
            return null;
        }
        String tenant = claims.get(CLAIM_TENANT, String.class);
        return StringUtils.hasText(tenant) ? tenant : null;
    }

    /** 从 token 取角色编码列表；无则返回空列表（不返回 null，避免调用方 NPE） */
    public static List<String> getRoles(String token) {
        return getStringList(parseToken(token), CLAIM_ROLES);
    }

    public static List<String> getRoles(Claims claims) {
        return getStringList(claims, CLAIM_ROLES);
    }

    /** 从 token 取权限标识列表；无则返回空列表 */
    public static List<String> getPermissions(String token) {
        return getStringList(parseToken(token), CLAIM_PERMS);
    }

    public static List<String> getPermissions(Claims claims) {
        return getStringList(claims, CLAIM_PERMS);
    }

    /** 是否为内部保留 claim（身份/授权字段，不允许通过 extraClaims 注入） */
    private static boolean isReservedClaim(String key) {
        return CLAIM_TYP.equals(key) || CLAIM_TENANT.equals(key)
                || CLAIM_ROLES.equals(key) || CLAIM_PERMS.equals(key);
    }

    /**
     * 读取列表型 claim：jjwt 反序列化后是 {@code List<?>}，这里统一转成「去空 + 去空白」的字符串列表
     */
    private static List<String> getStringList(Claims claims, String claimKey) {
        if (claims == null) {
            return List.of();
        }
        Object value = claims.get(claimKey);
        if (!(value instanceof List<?> raw)) {
            return List.of();
        }
        List<String> list = new ArrayList<>(raw.size());
        for (Object item : raw) {
            String text = item == null ? null : String.valueOf(item).trim();
            if (StringUtils.hasText(text)) {
                list.add(text);
            }
        }
        return list;
    }

    /** 是否访客 token */
    public static boolean isVisitor(String token) {
        return TYP_VISITOR.equals(getTokenType(token));
    }

    /** token 是否有效（未过期且签名正确） */
    public static boolean validateToken(String token) {
        return parseToken(token) != null;
    }

    /** 取 token 过期时间，无效返回 null */
    public static Date getExpiration(String token) {
        Claims claims = parseToken(token);
        return claims != null ? claims.getExpiration() : null;
    }
}
