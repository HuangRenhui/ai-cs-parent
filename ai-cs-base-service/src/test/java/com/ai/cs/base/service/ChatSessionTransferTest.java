package com.ai.cs.base.service;

import com.ai.cs.base.entity.Agent;
import com.ai.cs.base.entity.ChatSession;
import com.ai.cs.base.mapper.ChatSessionMapper;
import com.ai.cs.common.dto.TransferResultDTO;
import com.ai.cs.common.enums.AgentStatusEnum;
import com.ai.cs.common.enums.SessionStatusEnum;
import com.ai.cs.common.security.JwtContext;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 转人工坐席分配：同租户在线、最少负载、幂等与 Redis 降级。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("ChatSessionService.markTransferred")
class ChatSessionTransferTest {

    private static final String TENANT = "tenant-a";

    @Mock
    private AgentService agentService;
    @Mock
    private SkillGroupService skillGroupService;
    @Mock
    private ChatSessionMapper chatSessionMapper;
    @Mock
    private StringRedisTemplate redisTemplate;
    @Mock
    private ValueOperations<String, String> valueOperations;

    @Spy
    @InjectMocks
    private ChatSessionService service;

    @BeforeAll
    static void initTableInfo() {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), ChatSession.class);
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), Agent.class);
    }

    @BeforeEach
    void setUp() {
        JwtContext.setCurrentUser(1L, "tester", TENANT);
        lenient().doReturn(chatSessionMapper).when(service).getBaseMapper();
        lenient().when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        lenient().when(valueOperations.setIfAbsent(anyString(), anyString(), any(Duration.class))).thenReturn(false);
        lenient().when(skillGroupService.resolveCode(any())).thenAnswer(invocation -> {
            String value = invocation.getArgument(0);
            return value == null || value.isBlank() ? SkillGroupService.DEFAULT_GROUP_CODE : value;
        });
        lenient().when(skillGroupService.groupName(anyString(), anyString()))
                .thenReturn(SkillGroupService.DEFAULT_GROUP_NAME);
    }

    @AfterEach
    void clear() {
        JwtContext.clear();
    }

    @Test
    @DisplayName("同租户在线坐席中选择进行中人工会话最少的一位")
    void picksLeastBusyOnlineAgent() {
        when(agentService.list(any(Wrapper.class))).thenReturn(List.of(
                agent(1L, "a001", "小李", AgentStatusEnum.ONLINE.getCode()),
                agent(2L, "a002", "小王", AgentStatusEnum.ONLINE.getCode())));
        doReturn(List.of(held(1L), held(1L), held(2L))).when(service).list(any(Wrapper.class));
        when(skillGroupService.onlineAgentIds(eq(TENANT), anyString())).thenReturn(List.of(1L, 2L));

        assertEquals(2L, service.pickLeastBusyOnlineAgent(TENANT));
    }

    @Test
    @DisplayName("无在线坐席时保持排队，不写入坐席")
    void noOnlineAgentStaysQueued() {
        ChatSession session = session(null, 1);
        doReturn(session).when(service).getOne(any(Wrapper.class));
        when(skillGroupService.onlineAgentIds(eq(TENANT), anyString())).thenReturn(List.of());
        when(chatSessionMapper.update(any(), any(Wrapper.class))).thenReturn(1);

        TransferResultDTO result = service.markTransferred("s1");

        assertNull(result.getAgentId());
        assertEquals("综合客服", result.getSkill());
        assertEquals(0, result.getWaitSeconds());
        verify(chatSessionMapper).update(any(), any(Wrapper.class));
    }

    @Test
    @DisplayName("分配到坐席后按工号与姓名回填接待卡")
    void assignedAgentIsReturned() {
        ChatSession session = session(null, 1);
        doReturn(session).when(service).getOne(any(Wrapper.class));
        when(agentService.list(any(Wrapper.class))).thenReturn(List.of(
                agent(1L, "a001", "小李", AgentStatusEnum.ONLINE.getCode()),
                agent(2L, "a002", "小王", AgentStatusEnum.ONLINE.getCode())));
        doReturn(List.of(held(1L), held(1L))).when(service).list(any(Wrapper.class));
        when(skillGroupService.onlineAgentIds(eq(TENANT), anyString())).thenReturn(List.of(1L, 2L));
        doAnswer(invocation -> {
            session.setAgentId(2L);
            return 1;
        }).when(chatSessionMapper).update(any(), any(Wrapper.class));
        when(agentService.getOne(any(Wrapper.class))).thenReturn(
                agent(2L, "a002", "小王", AgentStatusEnum.ONLINE.getCode()));

        TransferResultDTO result = service.markTransferred("s1");

        assertEquals(2L, result.getAgentId());
        assertEquals("A002", result.getAgentNo());
        assertEquals("a002", result.getAgentAccount());
        assertEquals("小王", result.getAgentName());
    }

    @Test
    @DisplayName("已分配会话重复转接时直接返回原坐席，不重复写库")
    void repeatedTransferKeepsOriginalAgent() {
        ChatSession session = session(7L, 2);
        doReturn(session).when(service).getOne(any(Wrapper.class));
        when(agentService.getOne(any(Wrapper.class))).thenReturn(
                agent(7L, "a007", "老坐席", AgentStatusEnum.ONLINE.getCode()));

        TransferResultDTO result = service.markTransferred("s1");

        assertEquals(7L, result.getAgentId());
        assertEquals("a007", result.getAgentAccount());
        verify(chatSessionMapper, never()).update(any(), any(Wrapper.class));
        verify(agentService, never()).list(any(Wrapper.class));
    }

    @Test
    @DisplayName("Redis 不可用时降级为无锁分配，不阻断转人工")
    void redisFailureDegradesToNoLock() {
        when(redisTemplate.opsForValue()).thenThrow(new RuntimeException("redis down"));
        ChatSession session = session(null, 1);
        doReturn(session).when(service).getOne(any(Wrapper.class));
        when(agentService.list(any(Wrapper.class))).thenReturn(List.of(
                agent(1L, "a001", "小李", AgentStatusEnum.ONLINE.getCode())));
        doReturn(List.of()).when(service).list(any(Wrapper.class));
        when(skillGroupService.onlineAgentIds(eq(TENANT), anyString())).thenReturn(List.of(1L));
        doAnswer(invocation -> {
            session.setAgentId(1L);
            return 1;
        }).when(chatSessionMapper).update(any(), any(Wrapper.class));
        when(agentService.getOne(any(Wrapper.class))).thenReturn(
                agent(1L, "a001", "小李", AgentStatusEnum.ONLINE.getCode()));

        TransferResultDTO result = service.markTransferred("s1");

        assertEquals(1L, result.getAgentId());
        verify(chatSessionMapper).update(any(), any(Wrapper.class));
    }

    @Test
    @DisplayName("坐席上线后按负载把排队会话补派给不同在线坐席")
    void assignQueuedSessionsSpreadsWaitingSessions() {
        ChatSession first = queued(11L, "s11");
        ChatSession second = queued(12L, "s12");
        AtomicInteger listCalls = new AtomicInteger();
        // 第 1 次 list 取排队会话，后续 list 是 pickLeastBusyOnlineAgent 统计负载
        doAnswer(invocation -> listCalls.getAndIncrement() == 0
                ? List.of(first, second)
                : List.of(held(1L), held(2L))).when(service).list(any(Wrapper.class));
        when(agentService.list(any(Wrapper.class))).thenReturn(List.of(
                agent(1L, "a001", "小李", AgentStatusEnum.ONLINE.getCode()),
                agent(2L, "a002", "小王", AgentStatusEnum.ONLINE.getCode())));
        when(skillGroupService.onlineAgentIds(eq(TENANT), anyString())).thenReturn(List.of(1L, 2L));
        when(chatSessionMapper.update(any(), any(Wrapper.class))).thenReturn(1);
        doReturn(first).when(service).getOne(any(Wrapper.class));

        assertEquals(2, service.assignQueuedSessions(TENANT));
        verify(chatSessionMapper, times(2)).update(any(), any(Wrapper.class));

        // 本批已派一单给坐席 1，再选人时应轮到坐席 2
        Map<Long, Long> extraLoad = new HashMap<>();
        extraLoad.put(1L, 1L);
        assertEquals(2L, service.pickLeastBusyOnlineAgent(TENANT, extraLoad));
    }

    @Test
    @DisplayName("无在线坐席时排队会话保持未分配")
    void assignQueuedSessionsKeepsQueueWithoutOnlineAgent() {
        AtomicInteger listCalls = new AtomicInteger();
        doAnswer(invocation -> listCalls.getAndIncrement() == 0
                ? List.of(queued(13L, "s13"))
                : List.of()).when(service).list(any(Wrapper.class));
        when(skillGroupService.onlineAgentIds(eq(TENANT), anyString())).thenReturn(List.of());

        assertEquals(0, service.assignQueuedSessions(TENANT));
        verify(chatSessionMapper, never()).update(any(), any(Wrapper.class));
    }

    @Test
    @DisplayName("上线事件按事件租户补派，空租户不处理")
    void agentOnlineEventBackfillsEventTenant() {
        lenient().doReturn(0).when(service).assignQueuedSessions(TENANT);
        lenient().doReturn(0).when(service).assignQueuedSessions("other-tenant");

        service.onAgentOnline(new AgentService.AgentOnlineEvent(9L, "  "));
        service.onAgentOnline(new AgentService.AgentOnlineEvent(9L, "other-tenant"));
        service.onAgentOnline(new AgentService.AgentOnlineEvent(9L, TENANT));

        verify(service, never()).assignQueuedSessions("  ");
        verify(service).assignQueuedSessions("other-tenant");
        verify(service).assignQueuedSessions(TENANT);
    }

    @Test
    @DisplayName("按技能组过滤候选坐席，目标组无人时保持排队")
    void picksOnlyAgentsOfRequestedGroup() {
        when(agentService.list(any(Wrapper.class))).thenReturn(List.of(
                agent(1L, "a001", "小李", AgentStatusEnum.ONLINE.getCode()),
                agent(2L, "a002", "小王", AgentStatusEnum.ONLINE.getCode())));
        when(skillGroupService.onlineAgentIds(TENANT, "GROUP_AFTER_SALE")).thenReturn(List.of(2L));
        when(skillGroupService.onlineAgentIds(TENANT, "GROUP_EMPTY")).thenReturn(List.of());
        doReturn(List.of(held(1L), held(1L))).when(service).list(any(Wrapper.class));

        assertEquals(2L, service.pickLeastBusyOnlineAgent(TENANT, "GROUP_AFTER_SALE", Map.of()));
        assertNull(service.pickLeastBusyOnlineAgent(TENANT, "GROUP_EMPTY", Map.of()));
    }

    private ChatSession queued(Long id, String sessionId) {
        ChatSession session = session(null, 2);
        session.setId(id);
        session.setSessionId(sessionId);
        session.setTenantCode(TENANT);
        return session;
    }

    private Agent agent(Long id, String account, String name, int status) {
        Agent agent = new Agent();
        agent.setId(id);
        agent.setTenantCode(TENANT);
        agent.setAgentAccount(account);
        agent.setAgentName(name);
        agent.setAgentStatus(status);
        return agent;
    }

    private ChatSession session(Long agentId, Integer sessionType) {
        ChatSession session = new ChatSession();
        session.setId(1L);
        session.setSessionId("s1");
        session.setVisitorRef("v1");
        session.setCustomerId(0L);
        session.setAgentId(agentId);
        session.setSessionType(sessionType);
        session.setSessionStatus(SessionStatusEnum.ONGOING.getCode());
        return session;
    }

    private ChatSession held(Long agentId) {
        ChatSession session = new ChatSession();
        session.setId(agentId == null ? 0L : agentId + 100L);
        session.setAgentId(agentId);
        session.setSessionType(2);
        session.setSessionStatus(SessionStatusEnum.ONGOING.getCode());
        return session;
    }
}
