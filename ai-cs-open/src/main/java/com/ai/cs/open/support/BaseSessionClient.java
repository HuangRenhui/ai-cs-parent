package com.ai.cs.open.support;

import com.ai.cs.common.security.InternalAuthProperties;
import com.alibaba.fastjson2.JSON;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestTemplate;

import jakarta.annotation.Resource;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 调用基础服务做匿名会话合并。
 *
 * <p>向 {@code {feign.base-service.url}/session/merge-anonymous} POST
 * {@code {visitorRef, customerId}}，带内部鉴权头 {@code X-Internal-Token}；
 * 失败只记日志，不阻断 Widget 初始化。不用 Feign 是为避免 open 模块依赖 ai-cs-api。</p>
 */
@Slf4j
@Component
public class BaseSessionClient {

    @Value("${feign.base-service.url:http://localhost:8084}")
    private String baseUrl;

    @Resource
    private InternalAuthProperties internalAuthProperties;

    private final RestTemplate restTemplate = new RestTemplate(
            new org.springframework.http.client.SimpleClientHttpRequestFactory() {{
                setConnectTimeout(800);
                setReadTimeout(2000);
            }});

    /**
     * 把 visitorRef 下 customerId=0 的会话挂到已登录客户；失败降级只记日志。
     *
     * @param visitorRef 外部访客标识
     * @param customerId 登录后的内部客户 ID
     */
    public void mergeAnonymous(String visitorRef, Long customerId) {
        // 非法入参直接短路，避免发起注定被下游拒绝的无效请求
        if (!org.springframework.util.StringUtils.hasText(visitorRef)
                || customerId == null || customerId <= 0L) {
            return;
        }
        String normalizedRef = visitorRef.trim();
        try {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("visitorRef", normalizedRef);
            body.put("customerId", customerId);
            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.APPLICATION_JSON);
            headers.set(InternalAuthProperties.HEADER, internalAuthProperties.resolveToken());
            // 去除 baseUrl 末尾斜杠，避免拼出 //session 被网关拒绝
            String url = baseUrl.replaceAll("/$", "") + "/session/merge-anonymous";
            restTemplate.postForEntity(url, new HttpEntity<>(JSON.toJSONString(body), headers), String.class);
            log.info("匿名会话自动合并完成 visitorRef={} customerId={}", normalizedRef, customerId);
        } catch (Exception e) {
            log.warn("匿名会话自动合并失败（不阻断初始化） visitorRef={} customerId={}: {}",
                    visitorRef, customerId, e.getMessage());
        }
    }
}
