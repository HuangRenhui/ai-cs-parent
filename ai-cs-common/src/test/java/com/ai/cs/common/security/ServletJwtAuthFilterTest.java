package com.ai.cs.common.security;

import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 内部令牌调用的租户透传：Feign 没有用户身份，但仍需把 X-Tenant-Id 带入下游业务。
 */
@DisplayName("ServletJwtAuthFilter")
class ServletJwtAuthFilterTest {

    private static final String INTERNAL_TOKEN = "test-internal-token-0123456789";

    private ServletJwtAuthFilter filter;

    @BeforeEach
    void setUp() {
        InternalAuthProperties properties = new InternalAuthProperties();
        properties.setActiveProfile("test");
        properties.setToken(INTERNAL_TOKEN);
        properties.init();
        filter = new ServletJwtAuthFilter(properties);
        JwtContext.clear();
    }

    @AfterEach
    void clear() {
        JwtContext.clear();
    }

    @Test
    @DisplayName("内部令牌 + 仅租户头：放行并在下游链路中绑定租户")
    void internalCallBindsTenantWithoutUser() throws Exception {
        MockHttpServletRequest request = request();
        request.addHeader(InternalAuthProperties.HEADER, INTERNAL_TOKEN);
        request.addHeader("X-Tenant-Id", "tenant-a");
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicInteger chainCalls = new AtomicInteger();
        AtomicReference<String> tenantInChain = new AtomicReference<>();
        FilterChain chain = (req, res) -> {
            chainCalls.incrementAndGet();
            tenantInChain.set(JwtContext.getCurrentTenantCode());
        };

        filter.doFilter(request, response, chain);

        assertEquals(1, chainCalls.get());
        assertEquals("tenant-a", tenantInChain.get());
        assertNull(JwtContext.getCurrentUserId());
    }

    @Test
    @DisplayName("无内部令牌 + 租户头：拒绝且不进入下游链路")
    void tenantHeaderWithoutInternalTokenIsRejected() throws Exception {
        MockHttpServletRequest request = request();
        request.addHeader("X-Tenant-Id", "tenant-b");
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicInteger chainCalls = new AtomicInteger();

        filter.doFilter(request, response, (req, res) -> chainCalls.incrementAndGet());

        assertEquals(401, response.getStatus());
        assertEquals(0, chainCalls.get());
    }

    private MockHttpServletRequest request() {
        MockHttpServletRequest request = new MockHttpServletRequest("PUT", "/session/s1/transfer");
        request.setRequestURI("/session/s1/transfer");
        return request;
    }
}
