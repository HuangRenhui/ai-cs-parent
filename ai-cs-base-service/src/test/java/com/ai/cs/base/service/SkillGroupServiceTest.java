package com.ai.cs.base.service;

import com.ai.cs.base.entity.Agent;
import com.ai.cs.base.entity.AgentSkillGroup;
import com.ai.cs.base.entity.SkillGroup;
import com.ai.cs.base.mapper.AgentMapper;
import com.ai.cs.base.mapper.AgentSkillGroupMapper;
import com.ai.cs.base.mapper.SkillGroupMapper;
import com.ai.cs.common.enums.AgentStatusEnum;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.AbstractWrapper;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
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
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.when;

/**
 * 技能组路由底座：默认组兜底、组内在线坐席查询。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("SkillGroupService")
class SkillGroupServiceTest {

    private static final String TENANT = "tenant-a";

    @Mock
    private SkillGroupMapper skillGroupMapper;
    @Mock
    private AgentSkillGroupMapper agentSkillGroupMapper;
    @Mock
    private AgentMapper agentMapper;

    @Spy
    @InjectMocks
    private SkillGroupService service;

    @BeforeAll
    static void initTableInfo() {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), SkillGroup.class);
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), AgentSkillGroup.class);
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), Agent.class);
    }

    @org.junit.jupiter.api.BeforeEach
    void setUp() {
        lenient().doReturn(skillGroupMapper).when(service).getBaseMapper();
    }

    @Test
    @DisplayName("空组编码回落到默认组")
    void resolveCodeFallsBack() {
        assertEquals(SkillGroupService.DEFAULT_GROUP_CODE, service.resolveCode(null));
        assertEquals(SkillGroupService.DEFAULT_GROUP_CODE, service.resolveCode("  "));
        assertEquals("GROUP_A", service.resolveCode(" GROUP_A "));
    }

    @Test
    @DisplayName("只返回指定技能组内在线的坐席")
    void onlineAgentIdsFiltersByGroupAndStatus() {
        when(skillGroupMapper.selectOne(any(Wrapper.class), anyBoolean())).thenReturn(group(7L, "GROUP_A"));
        when(agentSkillGroupMapper.selectList(any(Wrapper.class))).thenReturn(List.of(link(1L, 7L)));
        when(agentMapper.selectList(any(Wrapper.class))).thenReturn(List.of(agent(1L), agent(2L)));

        assertEquals(List.of(1L, 2L), service.onlineAgentIds(TENANT, "GROUP_A"));

        // Mockito 不解析 Wrapper，断言查询条件确实带了组内 ID 与在线状态
        ArgumentCaptor<Wrapper> captor = ArgumentCaptor.forClass(Wrapper.class);
        org.mockito.Mockito.verify(agentMapper).selectList(captor.capture());
        String sql = ((AbstractWrapper<?, ?, ?>) captor.getValue()).getSqlSegment().toLowerCase();
        assertTrue(sql.contains("in"), sql);
        assertTrue(sql.contains("agent_status"), sql);
    }

    @Test
    @DisplayName("组内没有在线坐席时返回空集合，不跨组补位")
    void onlineAgentIdsEmptyWhenNobodyOnline() {
        when(skillGroupMapper.selectOne(any(Wrapper.class), anyBoolean())).thenReturn(group(7L, "GROUP_A"));
        when(agentSkillGroupMapper.selectList(any(Wrapper.class))).thenReturn(List.of(link(1L, 7L)));
        when(agentMapper.selectList(any(Wrapper.class))).thenReturn(List.of());

        assertTrue(service.onlineAgentIds(TENANT, "GROUP_A").isEmpty());
    }

    private SkillGroup group(Long id, String code) {
        SkillGroup group = new SkillGroup();
        group.setId(id);
        group.setTenantCode(TENANT);
        group.setGroupCode(code);
        group.setGroupName(code);
        group.setStatus(1);
        return group;
    }

    private AgentSkillGroup link(Long agentId, Long groupId) {
        AgentSkillGroup link = new AgentSkillGroup();
        link.setTenantCode(TENANT);
        link.setAgentId(agentId);
        link.setGroupId(groupId);
        link.setDelFlag(0);
        return link;
    }

    private Agent agent(Long id) {
        Agent agent = new Agent();
        agent.setId(id);
        agent.setTenantCode(TENANT);
        agent.setAgentStatus(AgentStatusEnum.ONLINE.getCode());
        return agent;
    }
}
