package com.ai.cs.job.task;

import com.ai.cs.job.support.JobLockService;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 系统健康检查定时任务：每 5 分钟探测数据库与 Redis，连续失败达阈值时输出告警，
 * 并把每轮结果写入操作日志表。
 *
 * @author huangrenhui
 * @date 2026/7/20
 */
@Slf4j
@Component
public class HealthCheckTask {

    private static final String LOCK_KEY = "job:lock:health-check";
    private static final String REDIS_PROBE_KEY = "job:health:probe";
    private static final String INSERT_LOG = "INSERT INTO cs_operation_log "
            + "(module,operation,status,error_msg,duration,create_time) VALUES (?,?,?,?,?,?)";

    @Resource
    private JdbcTemplate jdbcTemplate;

    @Resource(name = "stringRedisTemplate")
    private StringRedisTemplate redisTemplate;

    @Resource
    private JobLockService jobLockService;

    /** 健康检查开关 */
    @Value("${job.health-check:true}")
    private boolean healthCheckEnabled;

    /** 连续失败次数（线程安全，多实例各计各的） */
    private final AtomicInteger consecutiveDbFailures = new AtomicInteger(0);
    private final AtomicInteger consecutiveRedisFailures = new AtomicInteger(0);
    /** 连续失败告警阈值：达到该次数才输出 ERROR，避免瞬时抖动误报 */
    private static final int MAX_CONSECUTIVE_FAILURES = 3;

    /**
     * 系统健康检查：SELECT 1 探数据库、写入后读回探 Redis；结果写审计日志。
     */
    @Scheduled(fixedRate = 300000)
    public void healthCheck() {
        if (!healthCheckEnabled) {
            return;
        }
        if (!jobLockService.tryLock(LOCK_KEY, Duration.ofSeconds(60))) {
            return;
        }
        long start = System.currentTimeMillis();
        boolean dbOk = false;
        boolean redisOk = false;
        StringBuilder errors = new StringBuilder();
        try {
            try {
                Integer result = jdbcTemplate.queryForObject("SELECT 1", Integer.class);
                dbOk = result != null && result == 1;
            } catch (Exception e) {
                errors.append("DB:").append(e.getClass().getSimpleName()).append(' ');
            }
            try {
                String token = String.valueOf(System.currentTimeMillis());
                redisTemplate.opsForValue().set(REDIS_PROBE_KEY, token, Duration.ofSeconds(30));
                redisOk = token.equals(redisTemplate.opsForValue().get(REDIS_PROBE_KEY));
            } catch (Exception e) {
                errors.append("Redis:").append(e.getClass().getSimpleName()).append(' ');
            }
            alert(dbOk, "数据库", consecutiveDbFailures);
            alert(redisOk, "Redis", consecutiveRedisFailures);
        } finally {
            try {
                jdbcTemplate.update(INSERT_LOG, "health_check", "probe",
                        dbOk && redisOk ? 1 : 0,
                        errors.length() == 0 ? null : errors.toString().trim(),
                        System.currentTimeMillis() - start,
                        Timestamp.valueOf(LocalDateTime.now()));
            } catch (Exception e) {
                log.warn("健康检查结果写审计失败: {}", e.getMessage());
            }
            jobLockService.unlock(LOCK_KEY);
        }
    }

    /** 成功清零连续失败计数；失败达阈值输出 ERROR 告警 */
    private void alert(boolean ok, String target, AtomicInteger counter) {
        if (ok) {
            if (counter.get() > 0) {
                log.info("{}健康检查恢复", target);
            }
            counter.set(0);
            return;
        }
        int failures = counter.incrementAndGet();
        if (failures >= MAX_CONSECUTIVE_FAILURES) {
            log.error("[告警] {}连续失败 {} 次（阈值 {}）", target, failures, MAX_CONSECUTIVE_FAILURES);
        } else {
            log.warn("{}健康检查失败，连续 {} 次", target, failures);
        }
    }
}
