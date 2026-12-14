package com.ai.cs.base.entity;

/**
 *
 * @author huangrenhui
 * @date 2026/6/11 18:11
 * @description 会话实体
 */

import com.ai.cs.common.entity.BaseEntity;
import com.baomidou.mybatisplus.annotation.*;
import lombok.Data;
import java.time.LocalDateTime;

@Data
@TableName("cs_chat_session")
public class ChatSession extends BaseEntity {
    /** 主键ID */
    @TableId(type = IdType.AUTO)
    private Long id;
    /** 会话唯一标识（UUID） */
    private String sessionId;
    /** 租户编码：由服务端按登录令牌写入，客户端传入值不生效 */
    private String tenantCode;
    /** 客户ID（匿名访客为 0） */
    private Long customerId;
    /** 外部访客标识，匿名会话合并时按此字段定位，禁止把全部 customerId=0 的会话并给同一人 */
    private String visitorRef;
    /** 接待坐席ID（AI 会话时为空） */
    private Long agentId;
    /** 转人工路由的技能组编码，默认 DEFAULT_GROUP */
    private String skillGroupCode;
    /** 会话类型：1-AI会话 2-人工会话 */
    private Integer sessionType;
    /** 会话状态：1-进行中 2-已结束 */
    private Integer sessionStatus;
    /** 会话开始时间 */
    private LocalDateTime startTime;
    /** 会话结束时间 */
    private LocalDateTime endTime;
}
