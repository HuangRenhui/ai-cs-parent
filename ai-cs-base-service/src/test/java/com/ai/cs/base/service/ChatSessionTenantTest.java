package com.ai.cs.base.service;

import com.ai.cs.base.entity.ChatSession;
import com.ai.cs.common.dto.SessionDTO;
import com.ai.cs.common.enums.SessionStatusEnum;
import com.ai.cs.common.exception.BusinessException;
import com.ai.cs.common.security.JwtContext;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.AbstractWrapper;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 会话租户隔离：新建写入、访客回填、跨租户拒绝与列表过滤。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("ChatSessionService 租户隔离")
class ChatSessionTenantTest {

    private static final String TENANT_A = "tenant-a";
    private static final String TENANT_B = "tenant-b";

    @Mock
    private AgentService agentService;
    @Mock
    private SkillGroupService skillGroupService;

    @Spy
    @InjectMocks
    private ChatSessionService service;

    @BeforeAll
    static void initTableInfo() {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), ChatSession.class);
    }

    @BeforeEach
    void setUp() {
        JwtContext.setCurrentUser(1L, "tester", TENANT_A);
        lenient().when(skillGroupService.resolveCode(any()))
                .thenAnswer(invocation -> {
                    String value = invocation.getArgument(0);
                    return value == null || value.isBlank() ? SkillGroupService.DEFAULT_GROUP_CODE : value;
                });
    }

    @AfterEach
    void clear() {
        JwtContext.clear();
    }

    @Test
    @DisplayName("新建会话写入令牌中的租户")
    void newSessionUsesTokenTenant() {
        doReturn(null).when(service).getOne(any(Wrapper.class));
        doReturn(true).when(service).save(any(ChatSession.class));
        SessionDTO dto = new SessionDTO();
        dto.setSessionId("s-new");

        service.ensureSession(dto);

        ArgumentCaptor<ChatSession> captor = ArgumentCaptor.forClass(ChatSession.class);
        verify(service).save(captor.capture());
        assertEquals(TENANT_A, captor.getValue().getTenantCode());
    }

    @Test
    @DisplayName("访客身份匹配时回填旧会话的空白租户")
    void visitorBackfillsBlankTenant() {
        JwtContext.clear();
        JwtContext.setCurrentUser(0L, "visitor:v1", TENANT_A);
        JwtContext.setTokenType("visitor");
        ChatSession existing = session("v1", null);
        doReturn(existing).when(service).getOne(any(Wrapper.class));
        lenient().doReturn(true).when(service).updateById(any(ChatSession.class));
        SessionDTO dto = new SessionDTO();
        dto.setSessionId("s1");

        service.ensureSession(dto);

        assertEquals(TENANT_A, existing.getTenantCode());
    }

    @Test
    @DisplayName("双方租户都有值且不一致时拒绝读取")
    void crossTenantReadIsRejected() {
        ChatSession session = session(null, TENANT_B);
        doReturn(session).when(service).getOne(any(Wrapper.class));

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.assertReadableByCurrentUser("s1"));

        assertEquals(403, ex.getCode());
    }

    @Test
    @DisplayName("带租户调用方的会话列表按租户过滤")
    void tenantBoundListIsFiltered() {
        doReturn(List.of()).when(service).list(any(Wrapper.class));

        service.listSessions();

        ArgumentCaptor<Wrapper> captor = ArgumentCaptor.forClass(Wrapper.class);
        verify(service).list(captor.capture());
        AbstractWrapper<?, ?, ?> wrapper = (AbstractWrapper<?, ?, ?>) captor.getValue();
        assertTrue(wrapper.getSqlSegment().contains("tenant_code"));
        assertTrue(wrapper.getParamNameValuePairs().containsValue(TENANT_A));
    }

    @Test
    @DisplayName("平台级账号（令牌无租户）看全量会话")
    void platformAccountSeesAllSessions() {
        JwtContext.clear();
        JwtContext.setCurrentUser(9L, "admin");
        doReturn(List.of()).when(service).list(any(Wrapper.class));

        service.listSessions();

        ArgumentCaptor<Wrapper> captor = ArgumentCaptor.forClass(Wrapper.class);
        verify(service).list(captor.capture());
        assertFalse(captor.getValue().getSqlSegment().contains("tenant_code"));
    }

    private ChatSession session(String visitorRef, String tenantCode) {
        ChatSession session = new ChatSession();
        session.setId(1L);
        session.setSessionId("s1");
        session.setVisitorRef(visitorRef);
        session.setTenantCode(tenantCode);
        session.setCustomerId(0L);
        session.setSessionType(1);
        session.setSessionStatus(SessionStatusEnum.ONGOING.getCode());
        return session;
    }
}
