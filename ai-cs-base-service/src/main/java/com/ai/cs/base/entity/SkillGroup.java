package com.ai.cs.base.entity;

import com.ai.cs.common.entity.BaseEntity;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableLogic;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.util.List;

/**
 * 技能组实体
 *
 * @author huangrenhui
 */
@Data
@TableName("cs_skill_group")
public class SkillGroup extends BaseEntity {

    @TableId(type = IdType.AUTO)
    private Long id;

    /** 所属租户编码：由服务端按令牌写入，客户端传值仅对平台级账号生效 */
    private String tenantCode;

    /** 租户内唯一的技能组编码，转人工路由按此字段匹配 */
    private String groupCode;

    /** 技能组名称，展示用 */
    private String groupName;

    /** 技能描述 */
    private String skillDesc;

    /** 数据范围：ALL / TENANT / GROUP / SELF */
    private String dataScope;

    /** 状态：0-停用 1-启用 */
    private Integer status;

    @TableLogic
    private Integer delFlag;

    /** 关联坐席数，列表展示用，不落库 */
    @TableField(exist = false)
    private Integer agentCount;

    /** 关联坐席 ID 集合，编辑页回显与保存用，不落库 */
    @TableField(exist = false)
    private List<Long> agentIds;
}
