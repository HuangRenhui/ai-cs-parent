package com.ai.cs.job.task;

import com.ai.cs.job.support.JobLockService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import jakarta.annotation.Resource;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.function.Supplier;

/**
 * 数据统计定时任务：按小时/按天汇总会话、工单、客户与坐席数据，写入 cs_statistics。
 * 依赖表唯一键 (stat_date, stat_type, stat_key) 做 UPSERT，重复执行幂等。
 *
 * @author huangrenhui
 * @date 2026/7/20
 */
@Slf4j
@Component
public class StatisticsTask {

    private static final DateTimeFormatter HOUR_FMT = DateTimeFormatter.ofPattern("HH");
    /** 按 (stat_date,stat_type,stat_key) 幂等写入；stat_value 用计数填充，stat_count 同值 */
    private static final String UPSERT = "INSERT INTO cs_statistics (stat_date,stat_type,stat_key,stat_value,stat_count,remark) "
            + "VALUES (?,?,?,?,?,?) ON DUPLICATE KEY UPDATE stat_value=VALUES(stat_value),stat_count=VALUES(stat_count),remark=VALUES(remark)";

    @Resource
    private JdbcTemplate jdbcTemplate;

    @Resource
    private JobLockService jobLockService;

    /** 每小时统计开关 */
    @Value("${job.statistics-hourly:true}")
    private boolean hourlyEnabled;

    /** 每日统计开关 */
    @Value("${job.statistics-daily:true}")
    private boolean dailyEnabled;

    /**
     * 每小时统计：当前小时新增的会话数、工单数、客户数。
     *
     * <p>整点触发，统计上一整点区间 [hour-1, hour)；以 stat_key=chat_sessions_HH 等区分维度。</p>
     */
    @Scheduled(cron = "0 0 * * * ?")
    public void hourlyStatistics() {
        if (!hourlyEnabled) {
            return;
        }
        String lockKey = "job:lock:stats-hourly";
        if (!jobLockService.tryLock(lockKey, Duration.ofMinutes(10))) {
            return;
        }
        try {
            LocalDateTime now = LocalDateTime.now();
            LocalDateTime hourStart = now.withMinute(0).withSecond(0).withNano(0).minusHours(1);
            LocalDateTime hourEnd = hourStart.plusHours(1);
            String hourKey = hourStart.format(HOUR_FMT);
            LocalDate statDate = hourStart.toLocalDate();
            safeUpsert(statDate, "chat", "sessions_hour_" + hourKey,
                    () -> countBetween("SELECT COUNT(*) FROM cs_chat_session WHERE create_time>=? AND create_time<?", hourStart, hourEnd),
                    "每小时新增会话数 " + hourKey + "时");
            safeUpsert(statDate, "workorder", "orders_hour_" + hourKey,
                    () -> countBetween("SELECT COUNT(*) FROM cs_work_order WHERE create_time>=? AND create_time<?", hourStart, hourEnd),
                    "每小时新增工单数 " + hourKey + "时");
            safeUpsert(statDate, "customer", "customers_hour_" + hourKey,
                    () -> countBetween("SELECT COUNT(*) FROM cs_customer WHERE del_flag=0 AND create_time>=? AND create_time<?", hourStart, hourEnd),
                    "每小时新增客户数 " + hourKey + "时");
            log.info("每小时统计完成 hour={} date={}", hourKey, statDate);
        } catch (Exception e) {
            log.warn("每小时统计任务异常: {}", e.getMessage(), e);
        } finally {
            jobLockService.unlock(lockKey);
        }
    }

    /**
     * 每日统计：汇总前一天的会话总数、工单总数、已完成工单数、新增客户数、活跃坐席数。
     */
    @Scheduled(cron = "0 5 0 * * ?")
    public void dailyStatistics() {
        if (!dailyEnabled) {
            return;
        }
        String lockKey = "job:lock:stats-daily";
        if (!jobLockService.tryLock(lockKey, Duration.ofMinutes(20))) {
            return;
        }
        try {
            LocalDate yesterday = LocalDate.now().minusDays(1);
            LocalDateTime dayStart = yesterday.atStartOfDay();
            LocalDateTime dayEnd = yesterday.plusDays(1).atStartOfDay();
            safeUpsert(yesterday, "chat", "sessions_day",
                    () -> countBetween("SELECT COUNT(*) FROM cs_chat_session WHERE create_time>=? AND create_time<?", dayStart, dayEnd),
                    "每日会话总数");
            safeUpsert(yesterday, "workorder", "orders_day",
                    () -> countBetween("SELECT COUNT(*) FROM cs_work_order WHERE create_time>=? AND create_time<?", dayStart, dayEnd),
                    "每日工单总数");
            // 已完成工单按完成时间（update_time）统计，而非创建时间
            safeUpsert(yesterday, "workorder", "orders_done_day",
                    () -> countBetween("SELECT COUNT(*) FROM cs_work_order WHERE order_status=3 AND update_time>=? AND update_time<?", dayStart, dayEnd),
                    "每日已完成工单数");
            safeUpsert(yesterday, "customer", "customers_day",
                    () -> countBetween("SELECT COUNT(*) FROM cs_customer WHERE del_flag=0 AND create_time>=? AND create_time<?", dayStart, dayEnd),
                    "每日新增客户数");
            // 活跃坐席 = 昨日实际接待过会话的坐席（cs_chat_session 无 del_flag 列）
            safeUpsert(yesterday, "chat", "agents_active_day",
                    () -> countBetween("SELECT COUNT(DISTINCT agent_id) FROM cs_chat_session WHERE create_time>=? AND create_time<? AND agent_id IS NOT NULL AND agent_id>0", dayStart, dayEnd),
                    "每日活跃坐席数");
            log.info("每日统计完成 date={}", yesterday);
        } catch (Exception e) {
            log.warn("每日统计任务异常: {}", e.getMessage(), e);
        } finally {
            jobLockService.unlock(lockKey);
        }
    }

    private long countBetween(String sql, LocalDateTime from, LocalDateTime to) {
        Long count = jdbcTemplate.queryForObject(sql, Long.class,
                java.sql.Timestamp.valueOf(from), java.sql.Timestamp.valueOf(to));
        return count == null ? 0 : count;
    }

    /** 单个指标的查询+写入失败只记日志，不影响同一轮其余指标 */
    private void safeUpsert(LocalDate statDate, String type, String key, Supplier<Long> valueSupplier, String remark) {
        try {
            long value = valueSupplier.get();
            jdbcTemplate.update(UPSERT, java.sql.Date.valueOf(statDate), type, key, value, value, remark);
        } catch (Exception e) {
            log.warn("统计指标写入失败 statDate={} key={}: {}", statDate, key, e.getMessage());
        }
    }
}
