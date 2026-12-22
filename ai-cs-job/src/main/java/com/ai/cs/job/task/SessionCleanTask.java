package com.ai.cs.job.task;

import com.ai.cs.job.support.JobLockService;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.LocalDateTime;
import java.sql.Timestamp;
import java.util.List;

/**
 * 会话清理定时任务：每天凌晨 2 点物理删除已结束且超过保留天数的会话及其聊天消息。
 *
 * <p>cs_chat_session / cs_chat_msg 无 del_flag 列，采用物理删除；每轮限量避免大事务，
 * 进行中的会话（session_status != 2）不受影响。删除不可逆，靠保留天数兜底。</p>
 *
 * @author huangrenhui
 * @date 2026/7/20
 */
@Slf4j
@Component
public class SessionCleanTask {

    private static final String LOCK_KEY = "job:lock:session-clean";
    /** 每轮最多清理的会话数，避免单轮大事务 */
    private static final int BATCH = 500;

    @Resource
    private JdbcTemplate jdbcTemplate;

    @Resource
    private JobLockService jobLockService;

    /** 会话保留天数：结束时间超过该天数的会话将被清理（默认 7 天） */
    @Value("${job.session-expire-days:7}")
    private int sessionExpireDays;

    /** 清理开关 */
    @Value("${job.clean-expired-session:true}")
    private boolean cleanEnabled;

    /**
     * 清理过期会话：受开关与分布式锁控制；先取待删会话 session_id，
     * 再以这些 id 为范围级联删除消息，最后删除会话，避免全量扫描历史。
     */
    @Scheduled(cron = "0 0 2 * * ?")
    public void cleanExpiredSessions() {
        if (!cleanEnabled) {
            return;
        }
        if (!jobLockService.tryLock(LOCK_KEY, Duration.ofMinutes(30))) {
            return;
        }
        try {
            LocalDateTime cutoff = LocalDateTime.now().minusDays(sessionExpireDays);
            List<String> expiredIds = jdbcTemplate.queryForList(
                    "SELECT session_id FROM cs_chat_session "
                            + "WHERE session_status=2 AND end_time IS NOT NULL AND end_time<? "
                            + "ORDER BY end_time ASC LIMIT " + BATCH,
                    String.class, Timestamp.valueOf(cutoff));
            if (expiredIds == null || expiredIds.isEmpty()) {
                log.info("过期会话清理：无待清理会话 cutoff={}", cutoff);
                return;
            }
            int msgDeleted = deleteBySessionIds(
                    "DELETE FROM cs_chat_msg WHERE session_id IN (" + placeholders(expiredIds.size()) + ")",
                    expiredIds);
            int sessionDeleted = deleteBySessionIds(
                    "DELETE FROM cs_chat_session WHERE session_id IN (" + placeholders(expiredIds.size()) + ")",
                    expiredIds);
            log.info("过期会话清理完成 候选={} 删除会话={} 删除消息={} cutoff={}",
                    expiredIds.size(), sessionDeleted, msgDeleted, cutoff);
        } catch (Exception e) {
            log.warn("过期会话清理任务异常: {}", e.getMessage(), e);
        } finally {
            jobLockService.unlock(LOCK_KEY);
        }
    }

    private int deleteBySessionIds(String sql, List<String> sessionIds) {
        return jdbcTemplate.update(sql, sessionIds.toArray());
    }

    private String placeholders(int count) {
        StringBuilder sb = new StringBuilder(count * 2);
        for (int i = 0; i < count; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append('?');
        }
        return sb.toString();
    }
}
