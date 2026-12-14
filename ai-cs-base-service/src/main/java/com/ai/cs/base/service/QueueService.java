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
import com.ai.cs.common.exception.BusinessException;
import com.ai.cs.common.security.JwtContext;
import com.ai.cs.common.util.JwtUtil;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 排队列表与监控指标
 *
 * <p>排队态由会话表字段派生：人工会话、进行中、未分配坐席。数据按当前令牌租户过滤，
 * 平台级账号保持全量视角；手动分配等写操作仍由 QueueController 的演示桩提供。</p>
 *
 * @author huangrenhui
 */
@Slf4j
@Service
public class QueueService {

    private static final int HUMAN_SESSION_TYPE = 2;
    /** 未指定技能组的兜底编码，与转人工分配保持一致 */
    private static final String DEFAULT_SKILL_GROUP = SkillGroupService.DEFAULT_GROUP_CODE;
    private static final DateTimeFormatter TIME_FORMATTER = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    @Resource
    private ChatSessionMapper chatSessionMapper;
    @Resource
    private AgentMapper agentMapper;
    @Resource
    private ChatMsgMapper chatMsgMapper;
    @Resource
    private CustomerMapper customerMapper;
    @Resource
    private SkillGroupService skillGroupService;

    /** 排队会话列表：按开始时间升序，字段口径与原有 /queue/list 保持一致 */
    public List<Map<String, Object>> queueItems() {
        List<ChatSession> queued = queuedSessions();
        if (queued.isEmpty()) {
            return new ArrayList<>();
        }
        Map<Long, String> customerNames = customerNames(queued);
        LocalDateTime now = LocalDateTime.now();
        List<Map<String, Object>> items = new ArrayList<>(queued.size());
        for (ChatSession session : queued) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("sessionId", session.getSessionId());
            row.put("customerName", customerName(session, customerNames));
            row.put("lastMessage", lastMessage(session.getSessionId()));
            String groupCode = skillGroupService.resolveCode(session.getSkillGroupCode());
            row.put("skillGroupCode", groupCode);
            row.put("skillGroup", skillGroupService.groupName(session.getTenantCode(), groupCode));
            row.put("waitSeconds", waitSeconds(session.getStartTime(), now));
            row.put("priority", 0);
            row.put("enqueueTime", session.getStartTime() == null ? "" : session.getStartTime().format(TIME_FORMATTER));
            items.add(row);
        }
        return items;
    }

    /** 排队监控指标：等待时长、坐席负载与今日分配/放弃量 */
    public Map<String, Object> monitor() {
        List<ChatSession> queued = queuedSessions();
        LocalDateTime now = LocalDateTime.now();
        List<Long> waits = queued.stream()
                .map(session -> waitSeconds(session.getStartTime(), now))
                .toList();
        long avgWait = waits.isEmpty() ? 0L
                : Math.round(waits.stream().mapToLong(Long::longValue).average().orElse(0.0));
        long maxWait = waits.isEmpty() ? 0L : Collections.max(waits);

        List<Agent> online = onlineAgents();
        Set<Long> onlineIds = online.stream().map(Agent::getId).collect(Collectors.toSet());
        int busy = busyAgentCount(onlineIds);

        LocalDateTime todayStart = LocalDate.now().atStartOfDay();
        LambdaQueryWrapper<ChatSession> assigned = humanWrapper()
                .isNotNull(ChatSession::getAgentId)
                .ne(ChatSession::getAgentId, 0L)
                .ge(ChatSession::getStartTime, todayStart);
        LambdaQueryWrapper<ChatSession> abandoned = humanWrapper()
                .eq(ChatSession::getSessionStatus, SessionStatusEnum.ENDED.getCode())
                .and(w -> w.isNull(ChatSession::getAgentId).or().eq(ChatSession::getAgentId, 0L))
                .ge(ChatSession::getEndTime, todayStart);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("waiting", queued.size());
        result.put("avgWaitSeconds", avgWait);
        result.put("maxWaitSeconds", maxWait);
        result.put("onlineAgents", online.size());
        result.put("busyAgents", busy);
        result.put("idleAgents", Math.max(0, online.size() - busy));
        result.put("assignToday", count(assigned));
        result.put("abandonToday", count(abandoned));
        result.put("bySkillGroup", groupMetrics(queued, now));
        return result;
    }

    /**
     * 手动转接排队会话：目标技能组必须存在，目标坐席必须属于该组且同租户。
     * 租户级账号不能跨租户改会话，平台级账号（含超管）不受此限制。
     */
    public void transferSession(String sessionId, String groupCode, Long agentId) {
        if (!StringUtils.hasText(sessionId) || agentId == null) {
            throw new BusinessException("会话与坐席不能为空");
        }
        ChatSession session = chatSessionMapper.selectOne(new LambdaQueryWrapper<ChatSession>()
                .eq(ChatSession::getSessionId, sessionId)
                .last("limit 1"));
        if (session == null) {
            throw new BusinessException("会话不存在");
        }
        String tenant = StringUtils.hasText(session.getTenantCode())
                ? session.getTenantCode() : JwtContext.resolveTenantCode(null);
        String callerTenant = JwtContext.getCurrentTenantCode();
        if (StringUtils.hasText(callerTenant) && !callerTenant.equals(tenant)
                && !JwtContext.hasPermission(JwtUtil.WILDCARD_PERMISSION)) {
            throw new BusinessException(403, "无权转接其他租户的会话");
        }
        String code = skillGroupService.resolveCode(groupCode);
        skillGroupService.requireByCode(tenant, code);
        Agent agent = agentMapper.selectOne(new LambdaQueryWrapper<Agent>()
                .eq(Agent::getId, agentId)
                .eq(Agent::getTenantCode, tenant)
                .last("limit 1"));
        if (agent == null) {
            throw new BusinessException("坐席不存在或无权操作");
        }
        if (!skillGroupService.agentInGroup(tenant, agentId, code)) {
            throw new BusinessException("目标坐席不属于该技能组");
        }
        int rows = chatSessionMapper.update(null, new LambdaUpdateWrapper<ChatSession>()
                .eq(ChatSession::getSessionId, sessionId)
                .set(ChatSession::getTenantCode, tenant)
                .set(ChatSession::getSkillGroupCode, code)
                .set(ChatSession::getAgentId, agentId)
                .set(ChatSession::getSessionType, HUMAN_SESSION_TYPE)
                .set(ChatSession::getSessionStatus, SessionStatusEnum.ONGOING.getCode()));
        if (rows == 0) {
            throw new BusinessException("会话转接失败");
        }
    }

    /** 按技能组拆分的排队指标；原字段保持不变，新增 bySkillGroup 供分组视图使用 */
    private List<Map<String, Object>> groupMetrics(List<ChatSession> queued, LocalDateTime now) {
        Map<String, List<ChatSession>> grouped = new LinkedHashMap<>();
        for (ChatSession session : queued) {
            String code = skillGroupService.resolveCode(session.getSkillGroupCode());
            grouped.computeIfAbsent(code, ignored -> new ArrayList<>()).add(session);
        }
        List<Map<String, Object>> metrics = new ArrayList<>(grouped.size());
        for (Map.Entry<String, List<ChatSession>> entry : grouped.entrySet()) {
            List<ChatSession> sessions = entry.getValue();
            long avg = Math.round(sessions.stream()
                    .mapToLong(item -> waitSeconds(item.getStartTime(), now))
                    .average().orElse(0.0));
            String tenant = sessions.get(0).getTenantCode();
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("skillGroupCode", entry.getKey());
            row.put("skillGroup", skillGroupService.groupName(tenant, entry.getKey()));
            row.put("waiting", sessions.size());
            row.put("avgWaitSeconds", avg);
            metrics.add(row);
        }
        return metrics;
    }

    /** 同租户、人工类型的基础条件；租户为空时由平台账号看全量 */
    private LambdaQueryWrapper<ChatSession> humanWrapper() {
        LambdaQueryWrapper<ChatSession> wrapper = new LambdaQueryWrapper<ChatSession>()
                .eq(ChatSession::getSessionType, HUMAN_SESSION_TYPE);
        applyTenant(wrapper);
        return wrapper;
    }

    private List<ChatSession> queuedSessions() {
        LambdaQueryWrapper<ChatSession> wrapper = humanWrapper()
                .eq(ChatSession::getSessionStatus, SessionStatusEnum.ONGOING.getCode())
                .and(w -> w.isNull(ChatSession::getAgentId).or().eq(ChatSession::getAgentId, 0L))
                .orderByAsc(ChatSession::getStartTime);
        List<ChatSession> sessions = chatSessionMapper.selectList(wrapper);
        return sessions == null ? List.of() : sessions;
    }

    private List<Agent> onlineAgents() {
        LambdaQueryWrapper<Agent> wrapper = new LambdaQueryWrapper<Agent>()
                .eq(Agent::getAgentStatus, AgentStatusEnum.ONLINE.getCode());
        String tenant = JwtContext.getCurrentTenantCode();
        if (StringUtils.hasText(tenant)) {
            wrapper.eq(Agent::getTenantCode, tenant);
        }
        List<Agent> agents = agentMapper.selectList(wrapper);
        return agents == null ? List.of() : agents;
    }

    private int busyAgentCount(Set<Long> onlineIds) {
        if (onlineIds.isEmpty()) {
            return 0;
        }
        LambdaQueryWrapper<ChatSession> wrapper = humanWrapper()
                .select(ChatSession::getAgentId)
                .eq(ChatSession::getSessionStatus, SessionStatusEnum.ONGOING.getCode())
                .in(ChatSession::getAgentId, onlineIds)
                .groupBy(ChatSession::getAgentId);
        List<ChatSession> busyAgents = chatSessionMapper.selectList(wrapper);
        return busyAgents == null ? 0 : busyAgents.size();
    }

    private Map<Long, String> customerNames(List<ChatSession> sessions) {
        Set<Long> ids = sessions.stream()
                .map(ChatSession::getCustomerId)
                .filter(id -> id != null && id > 0L)
                .collect(Collectors.toSet());
        if (ids.isEmpty()) {
            return Map.of();
        }
        List<Customer> customers = customerMapper.selectList(new LambdaQueryWrapper<Customer>().in(Customer::getId, ids));
        if (customers == null) {
            return Map.of();
        }
        return customers.stream().collect(Collectors.toMap(Customer::getId,
                customer -> StringUtils.hasText(customer.getNickname()) ? customer.getNickname() : "客户",
                (first, ignored) -> first));
    }

    private String customerName(ChatSession session, Map<Long, String> names) {
        if (session.getCustomerId() == null || session.getCustomerId() <= 0L) {
            return "访客";
        }
        return names.getOrDefault(session.getCustomerId(), "客户");
    }

    private String lastMessage(String sessionId) {
        if (!StringUtils.hasText(sessionId)) {
            return "";
        }
        ChatMsg msg = chatMsgMapper.selectOne(new LambdaQueryWrapper<ChatMsg>()
                .eq(ChatMsg::getSessionId, sessionId)
                .orderByDesc(ChatMsg::getId)
                .last("limit 1"));
        return msg == null || msg.getMsgContent() == null ? "" : msg.getMsgContent();
    }

    private long waitSeconds(LocalDateTime start, LocalDateTime now) {
        if (start == null) {
            return 0L;
        }
        return Math.max(0L, Duration.between(start, now).getSeconds());
    }

    private int count(LambdaQueryWrapper<ChatSession> wrapper) {
        Long total = chatSessionMapper.selectCount(wrapper);
        return total == null ? 0 : total.intValue();
    }

    private void applyTenant(LambdaQueryWrapper<ChatSession> wrapper) {
        String tenant = JwtContext.getCurrentTenantCode();
        if (StringUtils.hasText(tenant)) {
            wrapper.eq(ChatSession::getTenantCode, tenant);
        }
    }
}
