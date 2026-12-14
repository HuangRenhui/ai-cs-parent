package com.ai.cs.base.service;

import com.ai.cs.base.entity.Agent;
import com.ai.cs.base.entity.ChatMsg;
import com.ai.cs.base.entity.ChatSession;
import com.ai.cs.base.mapper.ChatMsgMapper;
import com.ai.cs.base.mapper.ChatSessionMapper;
import com.ai.cs.base.support.OpenWebhookClient;
import com.ai.cs.common.constant.RedisKeyConst;
import com.ai.cs.common.dto.AttachmentDTO;
import com.ai.cs.common.dto.SessionDTO;
import com.ai.cs.common.dto.SessionSnapshotDTO;
import com.ai.cs.common.dto.TransferResultDTO;
import com.ai.cs.common.enums.AgentStatusEnum;
import com.ai.cs.common.enums.MsgTypeEnum;
import com.ai.cs.common.enums.SessionStatusEnum;
import com.ai.cs.common.exception.BusinessException;
import com.ai.cs.common.result.PageResult;
import com.ai.cs.common.security.JwtContext;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.event.EventListener;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import jakarta.annotation.Resource;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * 聊天会话与消息业务逻辑
 *
 * @author huangrenhui
 */
@Slf4j
@Service
public class ChatSessionService extends ServiceImpl<ChatSessionMapper, ChatSession> {

    @Resource
    private ChatMsgMapper chatMsgMapper;
    @Resource
    private AgentService agentService;
    @Resource
    private SkillGroupService skillGroupService;
    @Autowired(required = false)
    private OpenWebhookClient openWebhookClient;
    @Autowired(required = false)
    private StringRedisTemplate redisTemplate;

    /**
     * 确保会话存在：已存在则直接返回，不存在则按入参创建一条进行中的会话
     *
     * @param dto 会话入参（sessionId 必填）
     * @return 已存在或新建的会话
     */
    public ChatSession ensureSession(SessionDTO dto) {
        if (dto == null || !StringUtils.hasText(dto.getSessionId())) {
            throw new BusinessException("会话ID不能为空");
        }
        // 匿名访客身份只认令牌，请求体里的 visitorRef 不可信
        String tokenVisitorRef = currentVisitorRef();
        // 租户同样只认令牌；内部调用经 ServletJwtAuthFilter 绑定 X-Tenant-Id 后也能取到
        String tenant = JwtContext.resolveTenantCode(null);
        // 幂等处理：同一 sessionId 重复进入直接复用旧会话
        ChatSession existing = this.getOne(new LambdaQueryWrapper<ChatSession>()
                .eq(ChatSession::getSessionId, dto.getSessionId())
                .last("limit 1"));
        if (existing != null) {
            if (tokenVisitorRef != null) {
                // 访客只能进入自己的会话，防跨访客读写
                if (StringUtils.hasText(existing.getVisitorRef())
                        && !tokenVisitorRef.equals(existing.getVisitorRef())) {
                    throw new BusinessException(403, "无权访问该会话");
                }
                if (!StringUtils.hasText(existing.getVisitorRef())) {
                    existing.setVisitorRef(tokenVisitorRef);
                    this.updateById(existing);
                }
            } else if (!StringUtils.hasText(existing.getVisitorRef()) && StringUtils.hasText(dto.getVisitorRef())) {
                // 旧会话缺少 visitorRef 时补写，保证后续匿名合并能定位到本访客
                existing.setVisitorRef(dto.getVisitorRef().trim());
                this.updateById(existing);
            }
            // 旧会话缺租户时只给已验证归属的访客回填，避免坐席用自己租户抢占历史会话
            if (!StringUtils.hasText(existing.getTenantCode()) && tokenVisitorRef != null
                    && tokenVisitorRef.equals(existing.getVisitorRef())) {
                existing.setTenantCode(tenant);
                this.updateById(existing);
            }
            return existing;
        }
        ChatSession session = new ChatSession();
        session.setSessionId(dto.getSessionId());
        session.setTenantCode(tenant);
        if (tokenVisitorRef != null) {
            // 访客不能指定 customerId，避免把匿名会话挂到他人客户档案
            session.setCustomerId(0L);
        } else {
            // 未登录访客没有客户ID，用 0 占位
            session.setCustomerId(dto.getCustomerId() == null ? 0L : dto.getCustomerId());
        }
        // 记录访客标识，登录后才能精确合并本访客的匿名会话
        session.setVisitorRef(tokenVisitorRef != null ? tokenVisitorRef
                : (StringUtils.hasText(dto.getVisitorRef()) ? dto.getVisitorRef().trim() : null));
        session.setAgentId(dto.getAgentId());
        session.setSkillGroupCode(skillGroupService.resolveCode(dto.getSkillGroupCode()));
        // 默认 AI 会话
        session.setSessionType(dto.getSessionType() == null ? 1 : dto.getSessionType());
        session.setSessionStatus(SessionStatusEnum.ONGOING.getCode());
        session.setStartTime(LocalDateTime.now());
        try {
            this.save(session);
        } catch (DuplicateKeyException e) {
            ChatSession raced = getBySessionId(dto.getSessionId());
            if (raced != null) {
                return raced;
            }
            throw e;
        }
        fireWebhook("session_start", session);
        return session;
    }

    /**
     * 按 sessionId 查询会话，不存在返回 null
     */
    public ChatSession getBySessionId(String sessionId) {
        if (!StringUtils.hasText(sessionId)) {
            return null;
        }
        return this.getOne(new LambdaQueryWrapper<ChatSession>()
                .eq(ChatSession::getSessionId, sessionId)
                .last("limit 1"));
    }

    /**
     * 当前请求的匿名访客标识（仅访客令牌有值）。
     * 令牌里的 username 形如 {@code visitor:<visitorRef>}，以此作为归属判断依据。
     */
    private String currentVisitorRef() {
        if (!JwtContext.isVisitor()) {
            return null;
        }
        String username = JwtContext.getCurrentUsername();
        if (!StringUtils.hasText(username)) {
            return null;
        }
        String prefix = "visitor:";
        return username.startsWith(prefix) ? username.substring(prefix.length()) : username;
    }

    /**
     * 校验当前用户是否有权读取该会话的消息。
     *
     * <p>访客只能读自己 visitorRef 的会话；双方都有 tenant_code 时还须租户一致。
     * 平台级账号（令牌无租户）不做租户过滤。会话不存在时按空结果处理。</p>
     */
    public void assertReadableByCurrentUser(String sessionId) {
        ChatSession session = getBySessionId(sessionId);
        if (session == null) {
            return;
        }
        if (JwtContext.isVisitor()) {
            String visitorRef = currentVisitorRef();
            if (!StringUtils.hasText(visitorRef) || !visitorRef.equals(session.getVisitorRef())) {
                throw new BusinessException(403, "无权访问该会话");
            }
        }
        String currentTenant = JwtContext.getCurrentTenantCode();
        if (StringUtils.hasText(currentTenant) && StringUtils.hasText(session.getTenantCode())
                && !currentTenant.equals(session.getTenantCode())) {
            throw new BusinessException(403, "无权访问该会话");
        }
    }

    /**
     * 组装跨服务会话快照
     */
    public SessionSnapshotDTO toSnapshot(ChatSession session) {
        if (session == null) {
            return null;
        }
        SessionSnapshotDTO dto = new SessionSnapshotDTO();
        dto.setSessionId(session.getSessionId());
        dto.setCustomerId(session.getCustomerId());
        dto.setVisitorRef(session.getVisitorRef());
        dto.setAgentId(session.getAgentId());
        dto.setSkillGroupCode(StringUtils.hasText(session.getSkillGroupCode())
                ? session.getSkillGroupCode() : DEFAULT_SKILL_GROUP);
        dto.setSessionType(session.getSessionType());
        dto.setSessionStatus(session.getSessionStatus());
        return dto;
    }

    /**
     * 保存一条聊天消息（消息落库前先确保会话存在）
     */
    @Transactional(rollbackFor = Exception.class)
    public void saveMessage(SessionDTO dto) {
        if (dto == null || !StringUtils.hasText(dto.getSessionId())) {
            throw new BusinessException("会话ID不能为空");
        }
        // 访客只能提交用户消息，禁止伪造「坐席/AI 已回复」的聊天记录
        if (JwtContext.isVisitor() && dto.getSenderType() != null
                && !MsgTypeEnum.USER.getCode().equals(dto.getSenderType())) {
            throw new BusinessException(403, "访客只能提交用户消息");
        }
        // 允许「纯附件消息」：文本与附件至少有一项即可
        boolean hasAttachment = dto.getAttachments() != null && !dto.getAttachments().isEmpty();
        if (!StringUtils.hasText(dto.getMsgContent()) && !hasAttachment) {
            throw new BusinessException("消息内容不能为空");
        }
        // 消息依附于会话，先兜底建会话
        ensureSession(dto);
        ChatMsg msg = new ChatMsg();
        msg.setSessionId(dto.getSessionId());
        msg.setMsgContent(StringUtils.hasText(dto.getMsgContent()) ? dto.getMsgContent() : "");
        // 未指明发送方时按用户消息处理
        msg.setMsgType(dto.getSenderType() == null ? MsgTypeEnum.USER.getCode() : dto.getSenderType());
        msg.setAttachments(toAttachmentMaps(dto.getAttachments()));
        chatMsgMapper.insert(msg);
    }

    /**
     * 同一事务写入用户消息与回复。任一条失败则两条一起回滚。
     */
    @Transactional(rollbackFor = Exception.class)
    public void saveTurn(SessionDTO userMsg, SessionDTO aiMsg) {
        saveMessage(userMsg);
        saveMessage(aiMsg);
    }

    /**
     * 把附件 DTO 转为存库用的 Map 列表。
     * <p>只保留前端渲染与后续解析所需的字段，避免把冗余信息写进 JSON 列。</p>
     */
    private List<Map<String, Object>> toAttachmentMaps(List<AttachmentDTO> attachments) {
        if (attachments == null || attachments.isEmpty()) {
            return null;
        }
        List<Map<String, Object>> list = new ArrayList<>(attachments.size());
        for (AttachmentDTO att : attachments) {
            if (att == null) {
                continue;
            }
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("fileId", att.getFileId());
            row.put("url", att.getUrl());
            row.put("fileName", att.getFileName());
            row.put("category", att.getCategory());
            row.put("contentType", att.getContentType());
            row.put("fileSize", att.getFileSize());
            list.add(row);
        }
        return list.isEmpty() ? null : list;
    }

    /**
     * 查询全部会话（按开始时间倒序，最新的在前；兜底最多 200 条）
     */
    public List<ChatSession> listSessions() {
        LambdaQueryWrapper<ChatSession> wrapper = new LambdaQueryWrapper<>();
        applyTenantFilter(wrapper);
        return this.list(wrapper
                .orderByDesc(ChatSession::getStartTime)
                .last("limit 200"));
    }

    /**
     * 分页查询会话，支持状态、类型与时间范围过滤。
     */
    public PageResult<ChatSession> pageSessions(int pageNum, int pageSize, Integer sessionStatus,
                                                Integer sessionType, LocalDateTime startTime, LocalDateTime endTime) {
        int size = Math.min(Math.max(pageSize, 1), 100);
        int page = Math.max(pageNum, 1);
        LambdaQueryWrapper<ChatSession> wrapper = new LambdaQueryWrapper<>();
        applyTenantFilter(wrapper);
        if (sessionStatus != null) {
            wrapper.eq(ChatSession::getSessionStatus, sessionStatus);
        }
        if (sessionType != null) {
            wrapper.eq(ChatSession::getSessionType, sessionType);
        }
        if (startTime != null) {
            wrapper.ge(ChatSession::getStartTime, startTime);
        }
        if (endTime != null) {
            wrapper.le(ChatSession::getStartTime, endTime);
        }
        wrapper.orderByDesc(ChatSession::getStartTime);
        Page<ChatSession> result = this.page(new Page<>(page, size), wrapper);
        return PageResult.of(result.getRecords(), result.getTotal(), page, size);
    }

    /** 令牌带租户时按租户过滤；平台级账号（令牌无租户）保持全量视角 */
    private void applyTenantFilter(LambdaQueryWrapper<ChatSession> wrapper) {
        String tenant = JwtContext.getCurrentTenantCode();
        if (StringUtils.hasText(tenant)) {
            wrapper.eq(ChatSession::getTenantCode, tenant);
        }
    }

    /**
     * 查询某会话的消息记录（按时间正序，还原对话顺序）
     */
    public List<ChatMsg> listMessages(String sessionId) {
        if (!StringUtils.hasText(sessionId)) {
            throw new BusinessException("会话ID不能为空");
        }
        return chatMsgMapper.selectList(new LambdaQueryWrapper<ChatMsg>()
                .eq(ChatMsg::getSessionId, sessionId)
                .orderByAsc(ChatMsg::getCreateTime));
    }

    /**
     * 结束会话：状态置为已结束并记录结束时间
     */
    public void endSession(String sessionId) {
        ChatSession session = this.getOne(new LambdaQueryWrapper<ChatSession>()
                .eq(ChatSession::getSessionId, sessionId)
                .last("limit 1"));
        if (session == null) {
            throw new BusinessException("会话不存在");
        }
        session.setSessionStatus(SessionStatusEnum.ENDED.getCode());
        session.setEndTime(LocalDateTime.now());
        this.updateById(session);
        fireWebhook("session_end", session);
    }

    /** 转人工分配锁的 TTL（秒）：只覆盖一次「选人 + 条件更新」，避免异常时长期阻塞 */
    private static final long TRANSFER_LOCK_TTL_SECONDS = 5L;
    /** 单次坐席上线最多补派的排队会话数，避免一次请求占用过长 */
    private static final int QUEUE_BATCH_LIMIT = 20;
    /** 默认技能组编码：转人工未指定组时沿用原有「综合客服」口径 */
    private static final String DEFAULT_SKILL_GROUP = SkillGroupService.DEFAULT_GROUP_CODE;
    /** 按 value 比对释放锁，防止锁超时后误删其他请求的锁 */
    private static final DefaultRedisScript<Long> UNLOCK_SCRIPT = new DefaultRedisScript<>(
            "if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('del', KEYS[1]) else return 0 end",
            Long.class);

    /**
     * 转人工：会话类型改为人工，按「同租户 + 在线 + 当前接待数最少」分配坐席。
     *
     * <p>无在线坐席时仍改类型，agentId 留空由班长后续手动派单；已分配的会话重复调用直接返回原坐席，
     * 不重复累加负载。Redis 仅用于串行化选人；Redis 不可用时降级为无锁执行，由条件更新兜底。</p>
     *
     * @param sessionId 会话标识
     * @return 已分配时带坐席工号/姓名，排队时只带默认技能组
     */
    public TransferResultDTO markTransferred(String sessionId) {
        return markTransferred(sessionId, null);
    }

    /**
     * 转人工：会话类型改为人工，按「同租户 + 同技能组 + 在线 + 当前接待数最少」分配坐席。
     *
     * <p>请求未指定技能组时沿用会话已有组，仍为空则走默认组；无在线坐席时仅改类型并排队。</p>
     */
    public TransferResultDTO markTransferred(String sessionId, String requestedGroupCode) {
        if (!StringUtils.hasText(sessionId)) {
            throw new BusinessException("会话ID不能为空");
        }
        String tenant = JwtContext.resolveTenantCode(null);
        String lockKey = RedisKeyConst.TRANSFER_ASSIGN_LOCK + tenant;
        String lockValue = UUID.randomUUID().toString();
        boolean locked = tryLock(lockKey, lockValue);
        try {
            SessionDTO dto = new SessionDTO();
            dto.setSessionId(sessionId);
            ChatSession session = ensureSession(dto);
            // 访客只能转自己的会话；ensureSession 会先补写旧会话的 visitorRef
            assertReadableByCurrentUser(sessionId);
            // 已有租户的会话不能被平台级账号改写成 default
            String sessionTenant = StringUtils.hasText(session.getTenantCode()) ? session.getTenantCode() : tenant;
            String groupCode = skillGroupService.resolveCode(StringUtils.hasText(requestedGroupCode)
                    ? requestedGroupCode : session.getSkillGroupCode());

            // 已派单：重复点击不换坐席，避免负载被重复计算
            if (Integer.valueOf(2).equals(session.getSessionType()) && session.getAgentId() != null) {
                return toTransferResult(session.getAgentId(), sessionTenant, groupCode, 0);
            }

            Long agentId = pickLeastBusyOnlineAgent(sessionTenant, groupCode, Collections.emptyMap());
            if (agentId == null) {
                // 无在线坐席：只改会话类型与路由组，agentId 留空供后续派单
                int rows = this.getBaseMapper().update(null, new LambdaUpdateWrapper<ChatSession>()
                        .eq(ChatSession::getSessionId, sessionId)
                        .set(ChatSession::getTenantCode, sessionTenant)
                        .set(ChatSession::getSkillGroupCode, groupCode)
                        .set(ChatSession::getSessionType, 2)
                        .set(ChatSession::getSessionStatus, SessionStatusEnum.ONGOING.getCode()));
                if (rows == 0) {
                    throw new BusinessException("会话更新失败");
                }
            } else {
                // 条件更新保证同一会话只派一人；并发下抢输的请求按库里真实坐席返回
                int rows = this.getBaseMapper().update(null, new LambdaUpdateWrapper<ChatSession>()
                        .eq(ChatSession::getSessionId, sessionId)
                        .and(w -> w.isNull(ChatSession::getAgentId).or().eq(ChatSession::getAgentId, 0L))
                        .set(ChatSession::getTenantCode, sessionTenant)
                        .set(ChatSession::getAgentId, agentId)
                        .set(ChatSession::getSkillGroupCode, groupCode)
                        .set(ChatSession::getSessionType, 2)
                        .set(ChatSession::getSessionStatus, SessionStatusEnum.ONGOING.getCode()));
                if (rows == 0) {
                    session = getBySessionId(sessionId);
                    return toTransferResult(session == null ? null : session.getAgentId(), sessionTenant, groupCode, 0);
                }
            }

            session = getBySessionId(sessionId);
            fireWebhook("transfer_agent", session);
            log.info("转人工分配 sessionId={} tenant={} group={} agentId={}", sessionId, sessionTenant, groupCode,
                    session == null ? null : session.getAgentId());
            return toTransferResult(session == null ? null : session.getAgentId(), sessionTenant, groupCode, 0);
        } finally {
            if (locked) {
                unlock(lockKey, lockValue);
            }
        }
    }

    /**
     * 坐席切为在线后补派同租户的排队会话。
     *
     * <p>监听方不抛异常，避免补派失败回滚坐席状态；补派结果由日志与后续再次上线重试兜底。</p>
     */
    @EventListener
    public void onAgentOnline(AgentService.AgentOnlineEvent event) {
        if (event == null || !StringUtils.hasText(event.tenantCode())) {
            return;
        }
        try {
            assignQueuedSessions(event.tenantCode());
        } catch (Exception e) {
            log.warn("坐席上线补派失败 tenant={} agentId={}: {}", event.tenantCode(), event.agentId(), e.getMessage());
        }
    }

    /**
     * 把同租户排队中的人工会话按「在线且负载最少」补派给坐席。
     *
     * <p>排队态是 session_type=2、session_status=1 且 agent_id 为空；与转人工共用租户短锁，
     * Redis 不可用时降级无锁并由条件更新兜底。单批最多处理 {@link #QUEUE_BATCH_LIMIT} 条。</p>
     *
     * @param tenant 租户编码
     * @return 本批成功补派的会话数
     */
    public int assignQueuedSessions(String tenant) {
        if (!StringUtils.hasText(tenant)) {
            return 0;
        }
        String lockKey = RedisKeyConst.TRANSFER_ASSIGN_LOCK + tenant;
        String lockValue = UUID.randomUUID().toString();
        boolean locked = tryLock(lockKey, lockValue);
        try {
            List<ChatSession> queued = this.list(new LambdaQueryWrapper<ChatSession>()
                    .eq(ChatSession::getTenantCode, tenant)
                    .eq(ChatSession::getSessionType, 2)
                    .eq(ChatSession::getSessionStatus, SessionStatusEnum.ONGOING.getCode())
                    .and(w -> w.isNull(ChatSession::getAgentId).or().eq(ChatSession::getAgentId, 0L))
                    .orderByAsc(ChatSession::getId)
                    .last("limit " + QUEUE_BATCH_LIMIT));
            if (queued.isEmpty()) {
                return 0;
            }
            // 本批已分派的负载单独累计，避免同一坐席被连续选中
            Map<Long, Long> extraLoad = new HashMap<>();
            int assigned = 0;
            for (ChatSession waiting : queued) {
                String groupCode = skillGroupService.resolveCode(waiting.getSkillGroupCode());
                Long agentId = pickLeastBusyOnlineAgent(tenant, groupCode, extraLoad);
                if (agentId == null) {
                    break;
                }
                int rows = this.getBaseMapper().update(null, new LambdaUpdateWrapper<ChatSession>()
                        .eq(ChatSession::getId, waiting.getId())
                        .eq(ChatSession::getTenantCode, tenant)
                        .and(w -> w.isNull(ChatSession::getAgentId).or().eq(ChatSession::getAgentId, 0L))
                        .set(ChatSession::getAgentId, agentId));
                if (rows == 0) {
                    continue;
                }
                extraLoad.merge(agentId, 1L, Long::sum);
                assigned++;
                fireWebhook("transfer_agent", getBySessionId(waiting.getSessionId()));
            }
            if (assigned > 0) {
                log.info("坐席上线补派完成 tenant={} queued={} assigned={}", tenant, queued.size(), assigned);
            }
            return assigned;
        } finally {
            if (locked) {
                unlock(lockKey, lockValue);
            }
        }
    }

    /**
     * 在当前租户的在线坐席里选「进行中人工会话数最少」的一位；数量相同时 ID 小的优先。
     */
    Long pickLeastBusyOnlineAgent(String tenant) {
        return pickLeastBusyOnlineAgent(tenant, DEFAULT_SKILL_GROUP, Collections.emptyMap());
    }

    Long pickLeastBusyOnlineAgent(String tenant, Map<Long, Long> extraLoad) {
        return pickLeastBusyOnlineAgent(tenant, DEFAULT_SKILL_GROUP, extraLoad);
    }

    /** 按技能组选人，额外计入本批刚分派的负载，防止连续命中同一坐席 */
    Long pickLeastBusyOnlineAgent(String tenant, String groupCode, Map<Long, Long> extraLoad) {
        String code = skillGroupService.resolveCode(groupCode);
        List<Long> groupAgentIds = skillGroupService.onlineAgentIds(tenant, code);
        LambdaQueryWrapper<Agent> wrapper = new LambdaQueryWrapper<Agent>()
                .eq(Agent::getTenantCode, tenant)
                .eq(Agent::getAgentStatus, AgentStatusEnum.ONLINE.getCode())
                .orderByAsc(Agent::getId);
        // 正常实现返回空集合表示组内无人；null 仅出现在未注入依赖的测试场景，按不限制兼容
        if (groupAgentIds != null) {
            if (groupAgentIds.isEmpty()) {
                return null;
            }
            wrapper.in(Agent::getId, groupAgentIds);
        }
        List<Agent> online = agentService.list(wrapper);
        if (online == null || online.isEmpty()) {
            return null;
        }
        List<Long> candidateIds = online.stream().map(Agent::getId).toList();
        List<ChatSession> ongoing = this.list(new LambdaQueryWrapper<ChatSession>()
                .select(ChatSession::getId, ChatSession::getAgentId)
                .in(ChatSession::getAgentId, candidateIds)
                .eq(ChatSession::getSessionType, 2)
                .eq(ChatSession::getSessionStatus, SessionStatusEnum.ONGOING.getCode()));
        Map<Long, Long> loadByAgent = ongoing.stream()
                .filter(item -> item.getAgentId() != null)
                .collect(Collectors.groupingBy(ChatSession::getAgentId, Collectors.counting()));
        Long bestId = null;
        long bestLoad = Long.MAX_VALUE;
        for (Agent agent : online) {
            long load = loadByAgent.getOrDefault(agent.getId(), 0L)
                    + extraLoad.getOrDefault(agent.getId(), 0L);
            if (load < bestLoad) {
                bestLoad = load;
                bestId = agent.getId();
            }
        }
        return bestId;
    }

    /**
     * 尝试获取租户维度的分配短锁；Redis 不可用或锁被占用时返回 false（降级无锁，由条件更新兜底）。
     */
    private boolean tryLock(String lockKey, String lockValue) {
        if (redisTemplate == null) {
            return false;
        }
        try {
            Boolean ok = redisTemplate.opsForValue().setIfAbsent(
                    lockKey, lockValue, Duration.ofSeconds(TRANSFER_LOCK_TTL_SECONDS));
            return Boolean.TRUE.equals(ok);
        } catch (Exception e) {
            log.warn("转人工分配锁获取失败，降级为无锁执行: {}", e.getMessage());
            return false;
        }
    }

    /** 只释放自己持有的锁，避免锁超时后误删他人锁 */
    private void unlock(String lockKey, String lockValue) {
        if (redisTemplate == null) {
            return;
        }
        try {
            redisTemplate.execute(UNLOCK_SCRIPT, Collections.singletonList(lockKey), lockValue);
        } catch (Exception e) {
            log.debug("转人工分配锁释放失败: {}", e.getMessage());
        }
    }

    private TransferResultDTO toTransferResult(Long agentId, String tenant, int waitSeconds) {
        return toTransferResult(agentId, tenant, DEFAULT_SKILL_GROUP, waitSeconds);
    }

    /** 已分配的会话转成前端接待卡字段，技能组展示名从真实技能组读取 */
    private TransferResultDTO toTransferResult(Long agentId, String tenant, String groupCode, int waitSeconds) {
        TransferResultDTO result = new TransferResultDTO();
        String code = skillGroupService.resolveCode(groupCode);
        result.setSkillGroupCode(code);
        result.setSkill(skillGroupService.groupName(tenant, code));
        result.setWaitSeconds(waitSeconds);
        if (agentId == null) {
            return result;
        }
        result.setAgentId(agentId);
        result.setAgentNo(TransferResultDTO.toAgentNo(agentId));
        Agent agent = agentService.getOne(new LambdaQueryWrapper<Agent>()
                .eq(Agent::getId, agentId)
                .eq(Agent::getTenantCode, tenant)
                .last("limit 1"));
        if (agent != null) {
            result.setAgentAccount(agent.getAgentAccount());
            result.setAgentName(agent.getAgentName());
        }
        return result;
    }

    /**
     * 把指定访客的匿名会话合并到已登录客户。
     * 只更新 visitor_ref 匹配且 customer_id 为空或 0 的行，避免误伤其他访客。
     *
     * @param visitorRef 外部访客标识
     * @param customerId 登录后的内部客户 ID
     * @return 更新行数
     */
    public int mergeAnonymousSessions(String visitorRef, Long customerId) {
        if (!StringUtils.hasText(visitorRef) || customerId == null || customerId <= 0L) {
            throw new BusinessException("访客标识和客户ID不能为空");
        }
        LambdaUpdateWrapper<ChatSession> wrapper = new LambdaUpdateWrapper<ChatSession>()
                .eq(ChatSession::getVisitorRef, visitorRef.trim())
                .and(w -> w.eq(ChatSession::getCustomerId, 0L).or().isNull(ChatSession::getCustomerId));
        String tenant = JwtContext.getCurrentTenantCode();
        if (StringUtils.hasText(tenant)) {
            wrapper.eq(ChatSession::getTenantCode, tenant);
        }
        int rows = this.getBaseMapper().update(null, wrapper.set(ChatSession::getCustomerId, customerId));
        log.info("匿名会话合并 visitorRef={} customerId={} updated={}", visitorRef, customerId, rows);
        return rows;
    }

    /**
     * 异步触发出站 Webhook（占位）
     *
     * <p>TODO 后续实现：组装 sessionId/customerId/agentId/sessionType/sessionStatus 事件负载，
     * 异步推送给订阅方；失败只记日志，不回滚会话状态。</p>
     *
     * @param eventType 事件类型
     * @param session   会话
     */
    @Async
    public void fireWebhook(String eventType, ChatSession session) {
        log.info("[占位] 触发出站 Webhook eventType={} sessionId={}",
                eventType, session == null ? null : session.getSessionId());
    }
}
