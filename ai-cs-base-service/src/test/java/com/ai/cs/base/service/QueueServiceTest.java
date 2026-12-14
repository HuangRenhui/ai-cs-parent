package com.ai.cs.base.service;

import com.ai.cs.base.entity.Agent;
import com.ai.cs.base.entity.ChatMsg;
import com.ai.cs.base.entity.ChatSession;
import com.ai.cs.base.entity.Customer;
import com.ai.cs.base.mapper.AgentMapper;
import com.ai.cs.base.mapper.ChatMsgMapper;
import com.ai.cs.base.mapper.ChatSessionMapper;
import com.ai.cs.base.mapper.CustomerMapper;
import com.ai.cs.common.enums.AgentStatusEnum;
import com.ai.cs.common.enums.SessionStatusEnum;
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
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * 排队列表与监控指标：租户过滤、字段映射与统计口径。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("QueueService")
class QueueServiceTest {

    private static final String TENANT = "tenant-a";

    @Mock
    private ChatSessionMapper chatSessionMapper;
    @Mock
    private AgentMapper agentMapper;
    @Mock
    private ChatMsgMapper chatMsgMapper;
    @Mock
    private CustomerMapper customerMapper;
    @Mock
    private SkillGroupService skillGroupService;

    @InjectMocks
    private QueueService service;

    @BeforeAll
    static void initTableInfo() {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), ChatSession.class);
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), Agent.class);
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), ChatMsg.class);
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), Customer.class);
    }

    @BeforeEach
    void setUp() {
        JwtContext.setCurrentUser(1L, "tester", TENANT);
        org.mockito.Mockito.lenient().when(skillGroupService.resolveCode(any()))
                .thenAnswer(invocation -> {
                    String value = invocation.getArgument(0);
                    return value == null || value.isBlank() ? SkillGroupService.DEFAULT_GROUP_CODE : value;
                });
        org.mockito.Mockito.lenient().when(skillGroupService.groupName(anyString(), anyString()))
                .thenReturn(SkillGroupService.DEFAULT_GROUP_NAME);
    }

    @AfterEach
    void clear() {
        JwtContext.clear();
    }

    @Test
    @DisplayName("排队列表映射会话字段并按令牌租户过滤")
    void queueItemsMapsWaitingSessions() {
        ChatSession anonymous = queued("s1", 0L, 40);
        ChatSession known = queued("s2", 5L, 10);
        when(chatSessionMapper.selectList(any(Wrapper.class))).thenReturn(List.of(anonymous, known));
        Customer customer = new Customer();
        customer.setId(5L);
        customer.setNickname("张三");
        when(customerMapper.selectList(any(Wrapper.class))).thenReturn(List.of(customer));
        ChatMsg msg = new ChatMsg();
        msg.setMsgContent("在吗");
        when(chatMsgMapper.selectOne(any(Wrapper.class))).thenReturn(msg);

        List<Map<String, Object>> items = service.queueItems();

        assertEquals(2, items.size());
        assertEquals("s1", items.get(0).get("sessionId"));
        assertEquals("访客", items.get(0).get("customerName"));
        assertEquals("在吗", items.get(0).get("lastMessage"));
        assertEquals("综合客服", items.get(0).get("skillGroup"));
        assertEquals(0, items.get(0).get("priority"));
        assertTrue(((Long) items.get(0).get("waitSeconds")) >= 35L);
        assertTrue(((String) items.get(0).get("enqueueTime")).matches("\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}"));
        assertEquals("张三", items.get(1).get("customerName"));

        ArgumentCaptor<Wrapper> captor = ArgumentCaptor.forClass(Wrapper.class);
        verify(chatSessionMapper).selectList(captor.capture());
        String sql = ((AbstractWrapper<?, ?, ?>) captor.getValue()).getSqlSegment();
        assertTrue(sql.toLowerCase().contains("tenant"), sql);
    }

    @Test
    @DisplayName("监控指标计算等待时长、坐席负载与今日统计")
    void monitorComputesMetrics() {
        ChatSession waiting = queued("s1", 0L, 40);
        ChatSession another = queued("s2", 0L, 10);
        when(chatSessionMapper.selectList(any(Wrapper.class)))
                .thenReturn(List.of(waiting, another), List.of(heldBy(1L)));
        when(agentMapper.selectList(any(Wrapper.class))).thenReturn(List.of(
                agent(1L, AgentStatusEnum.ONLINE.getCode()),
                agent(2L, AgentStatusEnum.ONLINE.getCode())));
        when(chatSessionMapper.selectCount(any(Wrapper.class))).thenReturn(12L, 3L);

        Map<String, Object> result = service.monitor();

        assertEquals(2, result.get("waiting"));
        long avg = ((Number) result.get("avgWaitSeconds")).longValue();
        assertTrue(avg >= 20L && avg <= 30L, "平均等待应接近 25 秒，实际 " + avg);
        long max = ((Number) result.get("maxWaitSeconds")).longValue();
        assertTrue(max >= 35L && max <= 45L, "最长等待应接近 40 秒，实际 " + max);
        assertEquals(2, result.get("onlineAgents"));
        assertEquals(1, result.get("busyAgents"));
        assertEquals(1, result.get("idleAgents"));
        assertEquals(12, result.get("assignToday"));
        assertEquals(3, result.get("abandonToday"));
    }

    @Test
    @DisplayName("平台账号不带租户条件，可查看全量排队")
    void platformAccountSeesAllTenants() {
        JwtContext.clear();
        when(chatSessionMapper.selectList(any(Wrapper.class))).thenReturn(List.of(queued("s1", 0L, 5)));

        assertEquals(1, service.queueItems().size());

        ArgumentCaptor<Wrapper> captor = ArgumentCaptor.forClass(Wrapper.class);
        verify(chatSessionMapper).selectList(captor.capture());
        String sql = ((AbstractWrapper<?, ?, ?>) captor.getValue()).getSqlSegment();
        assertFalse(sql.toLowerCase().contains("tenant"), sql);
    }

    private ChatSession queued(String sessionId, Long customerId, long waitedSeconds) {
        ChatSession session = new ChatSession();
        session.setId((long) sessionId.charAt(1) - '0');
        session.setSessionId(sessionId);
        session.setTenantCode(TENANT);
        session.setCustomerId(customerId);
        session.setSessionType(2);
        session.setSessionStatus(SessionStatusEnum.ONGOING.getCode());
        session.setStartTime(LocalDateTime.now().minusSeconds(waitedSeconds));
        return session;
    }

    private ChatSession heldBy(Long agentId) {
        ChatSession session = new ChatSession();
        session.setAgentId(agentId);
        return session;
    }

    private Agent agent(Long id, Integer status) {
        Agent agent = new Agent();
        agent.setId(id);
        agent.setTenantCode(TENANT);
        agent.setAgentStatus(status);
        return agent;
    }
}
