package com.ai.cs.base.entity;

import com.ai.cs.common.entity.BaseEntity;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableLogic;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 租户实体
 *
 * @author huangrenhui
 */
@Data
@TableName("cs_tenant")
public class Tenant extends BaseEntity {

    @TableId(type = IdType.AUTO)
    private Long id;

    private String tenantCode;

    private String tenantName;

    private String planCode;

    /** 状态：0-停用 1-启用 */
    private Integer status;

    private LocalDateTime expireTime;

    @TableLogic
    private Integer delFlag;
}
