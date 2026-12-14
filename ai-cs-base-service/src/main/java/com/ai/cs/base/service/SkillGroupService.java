package com.ai.cs.base.service;

import com.ai.cs.base.entity.Agent;
import com.ai.cs.base.entity.AgentSkillGroup;
import com.ai.cs.base.entity.SkillGroup;
import com.ai.cs.base.mapper.AgentMapper;
import com.ai.cs.base.mapper.AgentSkillGroupMapper;
import com.ai.cs.base.mapper.SkillGroupMapper;
import com.ai.cs.common.enums.AgentStatusEnum;
import com.ai.cs.common.exception.BusinessException;
import com.ai.cs.common.result.PageResult;
import com.ai.cs.common.security.JwtContext;
import com.ai.cs.common.util.JwtUtil;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import jakarta.annotation.Resource;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 技能组与坐席绑定：转人工路由的底座。
 *
 * <p>查询按令牌租户过滤，平台级账号（令牌无租户）看全量；写入的租户一律以令牌为准，
 * 避免改请求参数把技能组写到别的租户。默认组 {@link #DEFAULT_GROUP_CODE} 不允许删除。</p>
 *
 * @author huangrenhui
 */
@Service
public class SkillGroupService extends ServiceImpl<SkillGroupMapper, SkillGroup> {

    /** 转人工未指定技能组时的兜底组编码，与数据库种子数据一致 */
    public static final String DEFAULT_GROUP_CODE = "DEFAULT_GROUP";
    /** 兜底组展示名，保留原有接待卡口径 */
    public static final String DEFAULT_GROUP_NAME = "综合客服";

    private static final Set<String> DATA_SCOPES = Set.of("ALL", "TENANT", "GROUP", "SELF");

    @Resource
    private AgentSkillGroupMapper agentSkillGroupMapper;
    @Resource
    private AgentMapper agentMapper;

    /** 请求里的组编码为空时按默认组处理 */
    public String resolveCode(String groupCode) {
        return StringUtils.hasText(groupCode) ? groupCode.trim() : DEFAULT_GROUP_CODE;
    }

    /** 组名展示：查不到组时，默认组回「综合客服」，其余回编码本身，不吞掉路由信息 */
    public String groupName(String tenantCode, String groupCode) {
        String code = resolveCode(groupCode);
        SkillGroup group = findByCode(tenantCode, code);
        if (group != null && StringUtils.hasText(group.getGroupName())) {
            return group.getGroupName();
        }
        return DEFAULT_GROUP_CODE.equals(code) ? DEFAULT_GROUP_NAME : code;
    }

    /** 按编码取本租户的技能组（不要求启用，供管理页编辑回显） */
    public SkillGroup getByCode(String tenantCode, String groupCode) {
        if (!StringUtils.hasText(tenantCode)) {
            return null;
        }
        return this.getOne(new LambdaQueryWrapper<SkillGroup>()
                .eq(SkillGroup::getTenantCode, tenantCode)
                .eq(SkillGroup::getGroupCode, resolveCode(groupCode))
                .last("limit 1"));
    }

    /** 按编码取本租户的启用技能组，手动转接时做归属校验 */
    public SkillGroup requireByCode(String tenantCode, String groupCode) {
        String code = resolveCode(groupCode);
        SkillGroup group = findByCode(tenantCode, code);
        if (group == null) {
            throw new BusinessException("技能组不存在或已停用");
        }
        return group;
    }

    /** 指定坐席是否属于目标技能组 */
    public boolean agentInGroup(String tenantCode, Long agentId, String groupCode) {
        SkillGroup group = findByCode(tenantCode, resolveCode(groupCode));
        if (group == null || group.getId() == null || agentId == null) {
            return false;
        }
        Long count = agentSkillGroupMapper.selectCount(new LambdaQueryWrapper<AgentSkillGroup>()
                .eq(AgentSkillGroup::getTenantCode, tenantCode)
                .eq(AgentSkillGroup::getAgentId, agentId)
                .eq(AgentSkillGroup::getGroupId, group.getId())
                .eq(AgentSkillGroup::getDelFlag, 0));
        return count != null && count > 0;
    }

    /** 按租户 + 组编码查在线坐席：先取组内关联，再按在线状态过滤，ID 升序便于稳定选人 */
    public List<Long> onlineAgentIds(String tenantCode, String groupCode) {
        String code = resolveCode(groupCode);
        SkillGroup group = findByCode(tenantCode, code);
        if (group == null || group.getId() == null) {
            return List.of();
        }
        List<AgentSkillGroup> links = agentSkillGroupMapper.selectList(new LambdaQueryWrapper<AgentSkillGroup>()
                .eq(AgentSkillGroup::getTenantCode, tenantCode)
                .eq(AgentSkillGroup::getGroupId, group.getId())
                .eq(AgentSkillGroup::getDelFlag, 0));
        if (links == null || links.isEmpty()) {
            return List.of();
        }
        List<Long> agentIds = links.stream().map(AgentSkillGroup::getAgentId)
                .filter(id -> id != null).distinct().toList();
        if (agentIds.isEmpty()) {
            return List.of();
        }
        List<Agent> agents = agentMapper.selectList(new LambdaQueryWrapper<Agent>()
                .select(Agent::getId)
                .eq(Agent::getTenantCode, tenantCode)
                .in(Agent::getId, agentIds)
                .eq(Agent::getAgentStatus, AgentStatusEnum.ONLINE.getCode())
                .orderByAsc(Agent::getId));
        if (agents == null || agents.isEmpty()) {
            return List.of();
        }
        return agents.stream().map(Agent::getId).toList();
    }

    /** 技能组分页（真实数据库分页） */
    public PageResult<SkillGroup> page(int pageNum, int pageSize) {
        LambdaQueryWrapper<SkillGroup> wrapper = visibleWrapper();
        wrapper.orderByAsc(SkillGroup::getId);
        Page<SkillGroup> page = this.page(new Page<>(pageNum, pageSize), wrapper);
        List<SkillGroup> records = page.getRecords() == null ? List.of() : page.getRecords();
        for (SkillGroup group : records) {
            group.setAgentCount(agentCount(group));
        }
        return PageResult.of(records, page.getTotal(), page.getCurrent(), page.getSize());
    }

    /** 下拉列表；平台级账号看全量，其他账号只看本租户 */
    public List<SkillGroup> listVisible() {
        return this.list(visibleWrapper().orderByAsc(SkillGroup::getId));
    }

    /** 保存或更新，组编码在租户内唯一 */
    public void saveGroup(SkillGroup group) {
        if (group == null) {
            throw new BusinessException("技能组信息不能为空");
        }
        String code = StringUtils.hasText(group.getGroupCode()) ? group.getGroupCode().trim() : null;
        String name = StringUtils.hasText(group.getGroupName()) ? group.getGroupName().trim() : null;
        if (code == null || name == null) {
            throw new BusinessException("技能组编码和名称不能为空");
        }
        if (!DATA_SCOPES.contains(group.getDataScope())) {
            throw new BusinessException("数据范围不合法");
        }
        String tenant = JwtContext.resolveTenantCode(group.getTenantCode());
        group.setTenantCode(tenant);
        group.setGroupCode(code);
        group.setGroupName(name);
        if (group.getStatus() == null) {
            group.setStatus(1);
        }
        LambdaQueryWrapper<SkillGroup> check = new LambdaQueryWrapper<SkillGroup>()
                .eq(SkillGroup::getTenantCode, tenant)
                .eq(SkillGroup::getGroupCode, code);
        if (group.getId() != null) {
            SkillGroup existing = requireGroup(group.getId(), tenant);
            if (!existing.getGroupCode().equals(code)) {
                throw new BusinessException("技能组编码不允许修改");
            }
            check.ne(SkillGroup::getId, group.getId());
        }
        if (this.count(check) > 0) {
            throw new BusinessException("技能组编码已存在");
        }
        if (group.getId() == null) {
            this.save(group);
        } else {
            group.setDelFlag(null);
            this.updateById(group);
        }
        if (group.getAgentIds() != null) {
            replaceAgentGroups(group.getId(), tenant, group.getAgentIds());
        }
    }

    /** 删除技能组：默认组不可删，同时清理坐席关联 */
    public void deleteGroup(Long id) {
        SkillGroup group = requireGroup(id, JwtContext.resolveTenantCode(null));
        if (DEFAULT_GROUP_CODE.equals(group.getGroupCode())) {
            throw new BusinessException("默认技能组不可删除");
        }
        agentSkillGroupMapper.delete(new LambdaQueryWrapper<AgentSkillGroup>()
                .eq(AgentSkillGroup::getTenantCode, group.getTenantCode())
                .eq(AgentSkillGroup::getGroupId, id));
        this.removeById(id);
    }

    /** 按当前租户校验技能组存在，避免跨租户操作 */
    public SkillGroup requireGroup(Long id, String tenantCode) {
        SkillGroup group = id == null ? null : this.getOne(new LambdaQueryWrapper<SkillGroup>()
                .eq(SkillGroup::getId, id)
                .eq(SkillGroup::getTenantCode, tenantCode)
                .last("limit 1"));
        if (group == null) {
            throw new BusinessException("技能组不存在或无权操作");
        }
        return group;
    }

    /** 重建坐席-技能组关联：先校验组归属，再物理删除旧关联，避免留下失效行 */
    public void replaceAgentGroups(Long agentId, String tenant, List<Long> groupIds) {
        if (agentId == null) {
            return;
        }
        LinkedHashSet<Long> distinct = new LinkedHashSet<>();
        if (groupIds != null) {
            groupIds.stream().filter(id -> id != null).forEach(distinct::add);
        }
        if (!distinct.isEmpty()) {
            long valid = this.count(new LambdaQueryWrapper<SkillGroup>()
                    .eq(SkillGroup::getTenantCode, tenant)
                    .in(SkillGroup::getId, distinct));
            if (valid != distinct.size()) {
                throw new BusinessException("技能组不存在或不属于当前租户");
            }
        }
        agentSkillGroupMapper.delete(new LambdaQueryWrapper<AgentSkillGroup>()
                .eq(AgentSkillGroup::getTenantCode, tenant)
                .eq(AgentSkillGroup::getAgentId, agentId));
        for (Long groupId : distinct) {
            AgentSkillGroup link = new AgentSkillGroup();
            link.setTenantCode(tenant);
            link.setAgentId(agentId);
            link.setGroupId(groupId);
            link.setDelFlag(0);
            agentSkillGroupMapper.insert(link);
        }
    }

    /** 坐席所属技能组 ID，编辑页回显用 */
    public List<Long> groupIdsOfAgent(Long agentId, String tenant) {
        if (agentId == null) {
            return List.of();
        }
        List<AgentSkillGroup> links = agentSkillGroupMapper.selectList(new LambdaQueryWrapper<AgentSkillGroup>()
                .eq(AgentSkillGroup::getTenantCode, tenant)
                .eq(AgentSkillGroup::getAgentId, agentId)
                .eq(AgentSkillGroup::getDelFlag, 0));
        if (links == null || links.isEmpty()) {
            return List.of();
        }
        return links.stream().map(AgentSkillGroup::getGroupId).collect(Collectors.toList());
    }

    /** 坐席所属技能组编码，坐席上线事件与队列展示用 */
    public List<String> groupCodesOfAgent(Long agentId, String tenant) {
        List<Long> ids = groupIdsOfAgent(agentId, tenant);
        if (ids.isEmpty()) {
            return List.of();
        }
        List<SkillGroup> groups = this.list(new LambdaQueryWrapper<SkillGroup>()
                .select(SkillGroup::getId, SkillGroup::getGroupCode)
                .eq(SkillGroup::getTenantCode, tenant)
                .in(SkillGroup::getId, ids));
        if (groups == null || groups.isEmpty()) {
            return List.of();
        }
        return groups.stream().map(SkillGroup::getGroupCode).filter(StringUtils::hasText).toList();
    }

    private SkillGroup findByCode(String tenantCode, String code) {
        if (!StringUtils.hasText(tenantCode)) {
            return null;
        }
        return this.getOne(new LambdaQueryWrapper<SkillGroup>()
                .eq(SkillGroup::getTenantCode, tenantCode)
                .eq(SkillGroup::getGroupCode, code)
                .eq(SkillGroup::getStatus, 1)
                .last("limit 1"));
    }

    private LambdaQueryWrapper<SkillGroup> visibleWrapper() {
        LambdaQueryWrapper<SkillGroup> wrapper = new LambdaQueryWrapper<>();
        String tenant = JwtContext.getCurrentTenantCode();
        if (StringUtils.hasText(tenant) && !JwtContext.hasPermission(JwtUtil.WILDCARD_PERMISSION)) {
            wrapper.eq(SkillGroup::getTenantCode, tenant);
        }
        return wrapper;
    }

    private int agentCount(SkillGroup group) {
        if (group.getId() == null) {
            return 0;
        }
        Long count = agentSkillGroupMapper.selectCount(new LambdaQueryWrapper<AgentSkillGroup>()
                .eq(AgentSkillGroup::getTenantCode, group.getTenantCode())
                .eq(AgentSkillGroup::getGroupId, group.getId())
                .eq(AgentSkillGroup::getDelFlag, 0));
        return count == null ? 0 : count.intValue();
    }
}
