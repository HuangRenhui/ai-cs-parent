package com.ai.cs.job.task;

import com.ai.cs.common.event.AuditEventPublisher;
import com.ai.cs.job.support.JobLockService;
import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

/**
 * 操作审计消费任务（占位）
 *
 * <p>TODO 后续实现：从 Redis 列表批量弹出审计事件并写入 cs_operation_log。</p>
 */
@Slf4j
@Component
public class AuditLogConsumeTask {

    private static final DateTimeFormatter FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final int BATCH = 100;

    @Resource(name = "stringRedisTemplate")
    private StringRedisTemplate redisTemplate;
    @Resource
    private JdbcTemplate jdbcTemplate;
    @Resource
    private JobLockService jobLockService;

    @Value("${job.audit-log-consume:true}")
    private boolean consumeEnabled;

    /**
     * 消费一批审计事件：从 Redis 队列批量弹出并落库 cs_operation_log。
     * 单条失败只记日志、不回队列，避免毒消息死循环。
     */
    @Scheduled(fixedDelay = 3000)
    public void consume() {
        if (!consumeEnabled) {
            return;
        }
        String lockKey = "job:lock:audit-log-consume";
        if (!jobLockService.tryLock(lockKey, Duration.ofSeconds(30))) {
            return;
        }
        try {
            for (int i = 0; i < BATCH; i++) {
                String raw = redisTemplate.opsForList().rightPop(AuditEventPublisher.QUEUE_KEY, Duration.ofSeconds(1));
                if (raw == null) {
                    break;
                }
                try {
                    JSONObject e = JSON.parseObject(raw);
                    jdbcTemplate.update(
                            "INSERT INTO cs_operation_log (user_id,username,module,operation,method,request_url,request_method,request_params,ip,duration,status,error_msg,create_time) "
                                    + "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)",
                            e.getLong("userId"), e.getString("username"), e.getString("module"),
                            e.getString("operation"), e.getString("method"), e.getString("requestUrl"),
                            e.getString("requestMethod"), e.getString("requestParams"), e.getString("ip"),
                            e.getLongValue("duration"), e.getIntValue("status"), e.getString("errorMsg"),
                            java.sql.Timestamp.valueOf(java.time.LocalDateTime.now()));
                } catch (Exception ex) {
                    log.warn("审计事件落库失败，丢弃该条: {}", raw, ex);
                }
            }
        } finally {
            jobLockService.unlock(lockKey);
        }
    }
}
