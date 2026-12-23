package com.ai.cs.job.task;

import com.ai.cs.common.llm.ModelUsageEvent;
import com.ai.cs.common.llm.ModelUsageRecorder;
import com.ai.cs.job.support.JobLockService;
import com.alibaba.fastjson2.JSON;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.connection.stream.StreamReadOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;

/**
 * 模型用量消费任务：从 Redis Stream 批量消费用量事件并落库 cs_model_usage；
 * 近 5 分钟失败数超过阈值时输出告警日志（供日志采集/ELK 告警，也为运维台告警提供同源数据）。
 *
 * <p>落库成功即删除该条 Stream 记录（手动 ACK）；单条失败保留待重试，不阻塞其余记录。</p>
 *
 * @author ai-cs
 */
@Slf4j
@Component
public class ModelUsageConsumeTask {

    /** 落库 create_time 字段的时间格式 */
    private static final DateTimeFormatter FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    /** 每轮从 Redis Stream 批量读取的最大条数，防止单次任务过大拖垮数据库 */
    private static final int BATCH = 200;
    private static final String LOCK_KEY = "job:lock:model-usage-consume";

    private static final String INSERT_SQL = "INSERT INTO cs_model_usage "
            + "(model_id,model_name,model_type,provider,session_id,prompt_tokens,completion_tokens,total_tokens,"
            + "latency_ms,cost,success,error_msg,create_time) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)";

    @Resource(name = "stringRedisTemplate")
    private StringRedisTemplate redisTemplate;

    @Resource
    private JdbcTemplate jdbcTemplate;

    @Resource
    private JobLockService jobLockService;

    /** 消费开关：配置为 false 时任务空转，便于线上应急止血 */
    @Value("${job.model-usage-consume:true}")
    private boolean consumeEnabled;

    /** 近 5 分钟模型调用失败次数的告警阈值 */
    @Value("${job.model-fail-alert-threshold:5}")
    private int failAlertThreshold;

    /**
     * 消费模型用量事件：从 Stream 头部批量读取，反序列化后落库，成功即删除该条。
     */
    @Scheduled(fixedDelay = 5000)
    public void consume() {
        if (!consumeEnabled) {
            return;
        }
        if (!jobLockService.tryLock(LOCK_KEY, Duration.ofMinutes(1))) {
            return;
        }
        try {
            List<MapRecord<String, Object, Object>> records = redisTemplate.opsForStream().read(
                    StreamReadOptions.empty().count(BATCH),
                    StreamOffset.create(ModelUsageRecorder.STREAM_KEY, ReadOffset.from("0-0")));
            if (records == null || records.isEmpty()) {
                return;
            }
            int inserted = 0;
            int failed = 0;
            for (MapRecord<String, Object, Object> record : records) {
                if (insertOne(record)) {
                    inserted++;
                    // 落库成功即 ACK：删除该条 Stream 记录
                    try {
                        redisTemplate.opsForStream().delete(ModelUsageRecorder.STREAM_KEY, record.getId().getValue());
                    } catch (Exception e) {
                        log.warn("删除已落库的用量 Stream 记录失败 id={}: {}", record.getId(), e.getMessage());
                    }
                } else {
                    failed++;
                }
            }
            log.debug("模型用量消费完成 读取={} 落库={} 失败={}", records.size(), inserted, failed);
        } catch (Exception e) {
            log.warn("模型用量消费任务异常: {}", e.getMessage(), e);
        } finally {
            try {
                // 每轮无条件复核近 5 分钟失败数（含空消费轮次），避免持续超限无人告警
                alertIfTooManyFailures();
            } finally {
                jobLockService.unlock(LOCK_KEY);
            }
        }
    }

    /** 解析单条记录并落库；任何异常返回 false（该条保留待重试） */
    private boolean insertOne(MapRecord<String, Object, Object> record) {
        try {
            Object raw = record.getValue().get("event");
            if (raw == null) {
                log.warn("用量 Stream 记录缺少 event 字段，跳过 id={}", record.getId());
                return false;
            }
            ModelUsageEvent event = JSON.parseObject(String.valueOf(raw), ModelUsageEvent.class);
            if (event == null) {
                return false;
            }
            jdbcTemplate.update(INSERT_SQL,
                    event.getModelId(),
                    trim(event.getModelName(), 100),
                    trim(event.getModelType(), 32),
                    trim(event.getProvider(), 32),
                    trim(event.getSessionId(), 64),
                    nvl(event.getPromptTokens()),
                    nvl(event.getCompletionTokens()),
                    nvl(event.getTotalTokens()),
                    nvl(event.getLatencyMs() != null ? event.getLatencyMs().intValue() : null),
                    event.getCost() == null ? null : event.getCost().setScale(6, BigDecimal.ROUND_HALF_UP),
                    event.getSuccess() == null ? 1 : event.getSuccess(),
                    trim(event.getErrorMsg(), 500),
                    Timestamp.valueOf(toLocalDateTime(event.getTs())));
            return true;
        } catch (Exception e) {
            log.warn("用量事件落库失败，保留待重试 id={}: {}", record.getId(), e.getMessage());
            return false;
        }
    }

    /** 近 5 分钟失败数超阈值时输出 ERROR 告警日志 */
    private void alertIfTooManyFailures() {
        try {
            LocalDateTime since = LocalDateTime.now().minusMinutes(5);
            Integer failures = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM cs_model_usage WHERE success = 0 AND create_time >= ?",
                    Integer.class, Timestamp.valueOf(since));
            if (failures != null && failures >= failAlertThreshold) {
                log.error("[告警] 近5分钟模型调用失败 {} 次，达到阈值 {}", failures, failAlertThreshold);
            }
        } catch (Exception e) {
            log.warn("统计近5分钟模型失败数失败: {}", e.getMessage());
        }
    }

    private LocalDateTime toLocalDateTime(Long ts) {
        long millis = ts == null ? System.currentTimeMillis() : ts;
        return LocalDateTime.ofInstant(Instant.ofEpochMilli(millis), ZoneId.systemDefault());
    }

    private String trim(String value, int max) {
        if (value == null) {
            return null;
        }
        return value.length() <= max ? value : value.substring(0, max);
    }

    /** 数值字段空值兜底 0（表字段 NOT NULL 语义/报表求和需要） */
    private int nvl(Integer value) {
        return value == null ? 0 : value;
    }
}
