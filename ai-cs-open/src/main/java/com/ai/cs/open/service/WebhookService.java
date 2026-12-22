package com.ai.cs.open.service;

import com.ai.cs.common.exception.BusinessException;
import com.ai.cs.common.util.HmacSignUtil;
import com.ai.cs.common.util.SecretCipherUtil;
import com.ai.cs.open.entity.InboundWebhook;
import com.ai.cs.open.entity.OutboundWebhook;
import com.ai.cs.open.mapper.InboundWebhookMapper;
import com.ai.cs.open.mapper.OutboundWebhookMapper;
import com.ai.cs.open.util.ConnectorUrlGuard;
import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import org.springframework.web.client.RestTemplate;

import jakarta.annotation.Resource;
import java.util.List;
import java.util.Map;

/**
 * Webhook 服务：处理入站和出站 Webhook，含 HMAC/Token 鉴权与出站 SSRF 防护。
 */
@Slf4j
@Service
public class WebhookService extends ServiceImpl<InboundWebhookMapper, InboundWebhook> {

    @Resource
    private InboundWebhookMapper inboundWebhookMapper;
    @Resource
    private OutboundWebhookMapper outboundWebhookMapper;

    // ==================== 入站 Webhook ====================

    /**
     * 查询全部入站 Webhook，按 ID 倒序返回。
     */
    public List<InboundWebhook> listInboundWebhooks() {
        return inboundWebhookMapper.selectList(new LambdaQueryWrapper<InboundWebhook>()
                .orderByDesc(InboundWebhook::getId));
    }

    /**
     * 按租户查询入站 Webhook。
     */
    public List<InboundWebhook> listInboundWebhooksByTenant(String tenantCode) {
        return inboundWebhookMapper.selectList(new LambdaQueryWrapper<InboundWebhook>()
                .eq(InboundWebhook::getTenantCode, tenantCode)
                .orderByDesc(InboundWebhook::getId));
    }

    /**
     * 新增或更新入站 Webhook。
     */
    public void saveInboundWebhook(InboundWebhook webhook) {
        if (webhook == null || !StringUtils.hasText(webhook.getName())) {
            throw new BusinessException("Webhook 名称不能为空");
        }
        if (!StringUtils.hasText(webhook.getPath())) {
            throw new BusinessException("Webhook 路径不能为空");
        }
        if (!StringUtils.hasText(webhook.getEventType())) {
            throw new BusinessException("事件类型不能为空");
        }
        // 路径统一格式化，确保以 / 开头
        if (!webhook.getPath().startsWith("/")) {
            webhook.setPath("/" + webhook.getPath());
        }
        encryptAuthConfig(webhook::getAuthConfig, webhook::setAuthConfig);
        if (webhook.getEnabled() == null) {
            webhook.setEnabled(1);
        }
        if (webhook.getId() == null) {
            inboundWebhookMapper.insert(webhook);
        } else {
            inboundWebhookMapper.updateById(webhook);
        }
    }

    /**
     * 删除入站 Webhook（逻辑删除）。
     */
    public void deleteInboundWebhook(Long id) {
        inboundWebhookMapper.deleteById(id);
    }

    /**
     * 启用/停用入站 Webhook。
     */
    public void setInboundWebhookEnabled(Long id, Integer enabled) {
        InboundWebhook webhook = inboundWebhookMapper.selectById(id);
        if (webhook == null) {
            throw new BusinessException("入站 Webhook 不存在");
        }
        webhook.setEnabled(enabled != null && enabled == 1 ? 1 : 0);
        inboundWebhookMapper.updateById(webhook);
    }

    /**
     * 根据路径查找启用的入站 Webhook。
     */
    public InboundWebhook findInboundWebhookByPath(String path) {
        String normalized = path == null ? "" : path;
        if (!normalized.startsWith("/")) {
            normalized = "/" + normalized;
        }
        return inboundWebhookMapper.selectOne(new LambdaQueryWrapper<InboundWebhook>()
                .eq(InboundWebhook::getPath, normalized)
                .eq(InboundWebhook::getEnabled, 1)
                .last("limit 1"));
    }

    /**
     * 接收入站事件：按 path 匹配配置 → 校验鉴权 → 返回事件类型供上游处理。
     *
     * @return 匹配到的入站配置
     */
    public InboundWebhook receiveInbound(String path, Map<String, String> headers, String body) {
        InboundWebhook webhook = findInboundWebhookByPath(path);
        if (webhook == null) {
            throw new BusinessException("未注册的入站 Webhook 路径");
        }
        if (!validateInboundWebhookAuth(webhook, headers, body)) {
            throw new BusinessException(401, "入站 Webhook 鉴权失败");
        }
        log.info("入站 Webhook 已接收 path={} eventType={} tenant={}", path, webhook.getEventType(), webhook.getTenantCode());
        return webhook;
    }

    /**
     * 验证入站 Webhook 请求的鉴权。
     *
     * <p>按 authType 分支：none 直接通过；signature 对 raw body 计算 HMAC-SHA256 并常量时间比对
     * X-Signature / X-Hub-Signature-256；token 比对 Authorization: Bearer 或 X-Webhook-Token。
     * 配置缺失、解密失败或解析失败一律返回 false（失败关闭）。</p>
     *
     * @param webhook 入站配置
     * @param headers 请求头（大小写不敏感，内部归一为小写后查找）
     * @param body    原始请求体（签名基于原始字节对应的字符串）
     * @return 是否通过鉴权
     */
    public boolean validateInboundWebhookAuth(InboundWebhook webhook, Map<String, String> headers, String body) {
        if (webhook == null) {
            return false;
        }
        Map<String, String> safeHeaders = headers == null ? Map.of() : headers;
        String authType = StringUtils.hasText(webhook.getAuthType())
                ? webhook.getAuthType().trim().toLowerCase() : "none";
        try {
            String config = decryptConfig(webhook.getAuthConfig());
            switch (authType) {
                case "none":
                    return true;
                case "signature": {
                    String secret = secretOf(parseConfig(config));
                    if (!StringUtils.hasText(secret) || body == null) {
                        return false;
                    }
                    String expected = HmacSignUtil.hmacSha256Hex(secret, body);
                    String sig1 = header(safeHeaders, "X-Signature", "x-signature");
                    String sig2 = header(safeHeaders, "X-Hub-Signature-256", "x-hub-signature-256");
                    String sig3 = header(safeHeaders, "X-Content-Signature", "x-content-signature");
                    // 兼容 sha256= 前缀
                    sig1 = stripPrefix(sig1);
                    sig2 = stripPrefix(sig2);
                    sig3 = stripPrefix(sig3);
                    return HmacSignUtil.equalsQuietly(expected, sig1)
                            || HmacSignUtil.equalsQuietly(expected, sig2)
                            || HmacSignUtil.equalsQuietly(expected, sig3);
                }
                case "token": {
                    String token = tokenOf(parseConfig(config));
                    if (!StringUtils.hasText(token)) {
                        return false;
                    }
                    String bearer = header(safeHeaders, "Authorization", "authorization");
                    String bearerValue = StringUtils.hasText(bearer) && bearer.regionMatches(true, 0, "Bearer ", 0, 7)
                            ? bearer.substring(7).trim() : null;
                    String customToken = header(safeHeaders, "X-Webhook-Token", "x-webhook-token");
                    return HmacSignUtil.equalsQuietly(token, bearerValue)
                            || HmacSignUtil.equalsQuietly(token, customToken);
                }
                default:
                    log.warn("入站 Webhook 未知鉴权类型 authType={}，失败关闭", authType);
                    return false;
            }
        } catch (Exception e) {
            log.warn("入站 Webhook 鉴权处理失败，失败关闭 eventType={}: {}",
                    webhook.getEventType(), e.getMessage());
            return false;
        }
    }

    // ==================== 出站 Webhook ====================

    /**
     * 查询全部出站 Webhook，按 ID 倒序返回。
     */
    public List<OutboundWebhook> listOutboundWebhooks() {
        return outboundWebhookMapper.selectList(new LambdaQueryWrapper<OutboundWebhook>()
                .orderByDesc(OutboundWebhook::getId));
    }

    /**
     * 按租户查询出站 Webhook。
     */
    public List<OutboundWebhook> listOutboundWebhooksByTenant(String tenantCode) {
        return outboundWebhookMapper.selectList(new LambdaQueryWrapper<OutboundWebhook>()
                .eq(OutboundWebhook::getTenantCode, tenantCode)
                .orderByDesc(OutboundWebhook::getId));
    }

    /**
     * 按事件类型查询启用的出站 Webhook。
     */
    public List<OutboundWebhook> listOutboundWebhooksByEventType(String eventType, String tenantCode) {
        return outboundWebhookMapper.selectList(new LambdaQueryWrapper<OutboundWebhook>()
                .eq(OutboundWebhook::getEventType, eventType)
                .eq(OutboundWebhook::getTenantCode, tenantCode)
                .eq(OutboundWebhook::getEnabled, 1));
    }

    /**
     * 新增或更新出站 Webhook。
     */
    public void saveOutboundWebhook(OutboundWebhook webhook) {
        if (webhook == null || !StringUtils.hasText(webhook.getName())) {
            throw new BusinessException("Webhook 名称不能为空");
        }
        if (!StringUtils.hasText(webhook.getCallbackUrl())) {
            throw new BusinessException("回调 URL 不能为空");
        }
        if (!StringUtils.hasText(webhook.getEventType())) {
            throw new BusinessException("事件类型不能为空");
        }
        ConnectorUrlGuard.assertSafe(webhook.getCallbackUrl(), webhook.getTenantCode());
        encryptAuthConfig(webhook::getAuthConfig, webhook::setAuthConfig);
        if (webhook.getEnabled() == null) {
            webhook.setEnabled(1);
        }
        if (webhook.getId() == null) {
            outboundWebhookMapper.insert(webhook);
        } else {
            outboundWebhookMapper.updateById(webhook);
        }
    }

    /**
     * 删除出站 Webhook（逻辑删除）。
     */
    public void deleteOutboundWebhook(Long id) {
        outboundWebhookMapper.deleteById(id);
    }

    /**
     * 启用/停用出站 Webhook。
     */
    public void setOutboundWebhookEnabled(Long id, Integer enabled) {
        OutboundWebhook webhook = outboundWebhookMapper.selectById(id);
        if (webhook == null) {
            throw new BusinessException("出站 Webhook 不存在");
        }
        webhook.setEnabled(enabled != null && enabled == 1 ? 1 : 0);
        outboundWebhookMapper.updateById(webhook);
    }

    /**
     * 触发出站 Webhook，向订阅方推送事件。
     *
     * <p>按事件类型查启用配置；每条先用 {@code ConnectorUrlGuard} 复校 URL 防 SSRF，
     * 再用禁止重定向的客户端 POST JSON（防 302 跳内网）；signature 写 X-Signature 的 HMAC，
     * token 写 Authorization: Bearer。单条失败只记日志，不抛给调用方、不影响其余订阅方。</p>
     *
     * @param eventType  事件类型
     * @param tenantCode 租户编码，为空时按 default 处理
     * @param payload    事件负载
     */
    public void triggerOutboundWebhook(String eventType, String tenantCode, Map<String, Object> payload) {
        if (!StringUtils.hasText(eventType)) {
            return;
        }
        String tenant = StringUtils.hasText(tenantCode) ? tenantCode.trim() : "default";
        List<OutboundWebhook> hooks = listOutboundWebhooksByEventType(eventType, tenant);
        if (hooks == null || hooks.isEmpty()) {
            return;
        }
        String body = JSON.toJSONString(payload == null ? Map.of() : payload);
        for (OutboundWebhook hook : hooks) {
            try {
                ConnectorUrlGuard.assertSafe(hook.getCallbackUrl(), hook.getTenantCode());
                HttpHeaders headers = new HttpHeaders();
                headers.setContentType(MediaType.APPLICATION_JSON);
                applyOutboundAuth(headers, hook, body);
                RestTemplate client = noRedirectClient();
                ResponseEntity<String> response = client.exchange(
                        hook.getCallbackUrl(), HttpMethod.POST, new HttpEntity<>(body, headers), String.class);
                if (response.getStatusCode().is2xxSuccessful()) {
                    log.info("出站 Webhook 推送成功 eventType={} hookId={}", eventType, hook.getId());
                } else {
                    log.warn("出站 Webhook 推送返回非2xx eventType={} hookId={} status={}",
                            eventType, hook.getId(), response.getStatusCode().value());
                }
            } catch (Exception e) {
                log.warn("出站 Webhook 推送失败 eventType={} hookId={}: {}",
                        eventType, hook.getId(), e.getMessage());
            }
        }
    }

    /** 按 authType 给出站请求加鉴权头 */
    private void applyOutboundAuth(HttpHeaders headers, OutboundWebhook hook, String body) {
        String authType = StringUtils.hasText(hook.getAuthType())
                ? hook.getAuthType().trim().toLowerCase() : "none";
        if ("none".equals(authType)) {
            return;
        }
        String config = decryptConfig(hook.getAuthConfig());
        JSONObject json = parseConfig(config);
        if (json == null) {
            return;
        }
        if ("signature".equals(authType)) {
            String secret = secretOf(json);
            if (StringUtils.hasText(secret)) {
                headers.set("X-Signature", HmacSignUtil.hmacSha256Hex(secret, body));
            }
        } else if ("token".equals(authType)) {
            String token = tokenOf(json);
            if (StringUtils.hasText(token)) {
                headers.set(HttpHeaders.AUTHORIZATION, "Bearer " + token);
            }
        }
    }

    /** 禁止自动重定向的 RestTemplate，防止 302 跳内网绕过 SSRF 校验 */
    private RestTemplate noRedirectClient() {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory() {
            @Override
            protected void prepareConnection(java.net.HttpURLConnection connection, String httpMethod) throws java.io.IOException {
                super.prepareConnection(connection, httpMethod);
                connection.setInstanceFollowRedirects(false);
            }
        };
        factory.setConnectTimeout(800);
        factory.setReadTimeout(3000);
        return new RestTemplate(factory);
    }

    /** 解密 authConfig（加密串原样存库，解密失败返回 null） */
    private String decryptConfig(String cipherText) {
        if (!StringUtils.hasText(cipherText)) {
            return null;
        }
        try {
            return SecretCipherUtil.decrypt(cipherText);
        } catch (Exception e) {
            log.warn("Webhook authConfig 解密失败: {}", e.getMessage());
            return null;
        }
    }

    /** 解析 authConfig JSON；非 JSON 明文按历史兼容口径回退为 secret */
    private JSONObject parseConfig(String json) {
        if (!StringUtils.hasText(json)) {
            return null;
        }
        try {
            JSONObject obj = JSON.parseObject(json);
            if (obj != null) {
                return obj;
            }
        } catch (Exception ignored) {
            // 非 JSON：兼容历史明文密钥
        }
        JSONObject fallback = new JSONObject();
        fallback.put("secret", json.trim());
        return fallback;
    }

    /** 读取密钥：secret 为空时回退 token（兼容历史配置字段互换） */
    private String secretOf(JSONObject json) {
        if (json == null) {
            return null;
        }
        String secret = json.getString("secret");
        return StringUtils.hasText(secret) ? secret : json.getString("token");
    }

    /** 读取令牌：token 为空时回退 secret */
    private String tokenOf(JSONObject json) {
        if (json == null) {
            return null;
        }
        String token = json.getString("token");
        return StringUtils.hasText(token) ? token : json.getString("secret");
    }

    /** 大小写容错读取请求头：先把所有 key 归一为小写再查 */
    private String header(Map<String, String> headers, String primary, String lower) {
        if (headers == null || headers.isEmpty()) {
            return null;
        }
        String direct = headers.get(primary);
        if (direct != null) {
            return direct;
        }
        String targetKey = (primary != null ? primary : lower).toLowerCase();
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            if (entry.getKey() != null && targetKey.equals(entry.getKey().toLowerCase())) {
                return entry.getValue();
            }
        }
        return headers.get(lower);
    }

    /** 去掉签名值的 sha256= 前缀 */
    private String stripPrefix(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.regionMatches(true, 0, "sha256=", 0, 7) ? trimmed.substring(7) : trimmed;
    }

    /** 加密 authConfig 后回写，避免明文落库 */
    private static void encryptAuthConfig(java.util.function.Supplier<String> getter,
                                          java.util.function.Consumer<String> setter) {
        String raw = getter.get();
        if (StringUtils.hasText(raw)) {
            setter.accept(SecretCipherUtil.encrypt(raw));
        }
    }
}
