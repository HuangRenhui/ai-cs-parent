package com.ai.cs.base.controller;

import com.ai.cs.base.service.QueueService;
import com.ai.cs.common.result.Result;
import jakarta.annotation.Resource;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/**
 * 排队与转接控制器
 *
 * <p>排队列表、监控指标与转接来自 {@link QueueService}；手动分配、咨询与移出仍为演示桩。</p>
 *
 * @author huangrenhui
 */
@RestController
@RequestMapping("/queue")
public class QueueController {

    @Resource
    private QueueService queueService;

    /** 排队列表 */
    @GetMapping("/list")
    public Result<List<Map<String, Object>>> list() {
        return Result.success(queueService.queueItems());
    }

    /** 排队监控指标 */
    @GetMapping("/monitor")
    public Result<Map<String, Object>> monitor() {
        return Result.success(queueService.monitor());
    }

    /** 手动分配坐席（演示桩） */
    @PutMapping("/{sessionId}/assign")
    public Result<String> assign(@PathVariable String sessionId, @RequestParam Long agentId) {
        return Result.success("已分配坐席（演示）");
    }

    /** 转接会话：校验技能组与坐席归属后真实写入会话 */
    @PutMapping("/{sessionId}/transfer")
    public Result<String> transfer(@PathVariable String sessionId,
                                   @RequestParam(required = false) String skillGroup,
                                   @RequestParam(required = false) Long agentId) {
        queueService.transferSession(sessionId, skillGroup, agentId);
        return Result.success("已转接");
    }

    /** 发起咨询（演示桩） */
    @PutMapping("/{sessionId}/consult")
    public Result<String> consult(@PathVariable String sessionId, @RequestParam Long agentId) {
        return Result.success("已发起咨询（演示）");
    }

    /** 移出排队（演示桩） */
    @DeleteMapping("/{sessionId}")
    public Result<String> remove(@PathVariable String sessionId) {
        return Result.success("已移出排队（演示）");
    }
}
