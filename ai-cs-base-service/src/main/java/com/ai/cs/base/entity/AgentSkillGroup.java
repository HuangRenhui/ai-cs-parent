package com.ai.cs.base.entity;

import com.ai.cs.common.entity.BaseEntity;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

/**
 * 坐席-技能组关联实体
 *
 * <p>关联采用物理删除：技能组可反复解绑/重绑，唯一键 (tenant_code, agent_id, group_id) 不留历史行。</p>
 *
 * @author huangrenhui
 */
@Data
@TableName("cs_agent_skill_group")
public class AgentSkillGroup extends BaseEntity {

    @TableId(type = IdType.AUTO)
    private Long id;

    private String tenantCode;

    private Long agentId;

    private Long groupId;

    private Integer delFlag;
}
