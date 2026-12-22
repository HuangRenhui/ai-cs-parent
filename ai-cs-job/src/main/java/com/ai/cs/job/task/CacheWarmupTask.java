package com.ai.cs.job.task;

import com.ai.cs.job.support.JobLockService;
import com.alibaba.fastjson2.JSON;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 缓存预热定时任务：早高峰前把热点 FAQ、系统配置、工单状态统计提前加载进 Redis，
 * 避免早高峰大量缓存 miss 回源数据库。仅写带 TTL 的缓存键，不修改业务数据。
 *
 * @author huangrenhui
 * @date 2026/7/20
 */
@Slf4j
@Component
public class CacheWarmupTask {

    private static final String LOCK_KEY = "job:lock:cache-warmup";
    private static final String FAQ_HOT_PREFIX = "faq:hot:";
    private static final String SYS_CONFIG_PREFIX = "sys:config:";
    private static final String WORKORDER_STAT_KEY = "workorder:status:stat";
    private static final Duration FAQ_TTL = Duration.ofHours(1);
    private static final Duration CONFIG_TTL = Duration.ofHours(2);
    private static final Duration STAT_TTL = Duration.ofMinutes(30);
    private static final int FAQ_TOP_N = 100;

    /** 查询启用+已发布+未删除的 FAQ，按热度降序 */
    private static final String FAQ_SQL = "SELECT tenant_code,question,answer,category,view_count,like_count "
            + "FROM cs_knowledge_faq WHERE status=1 AND audit_status=2 AND del_flag=0 ORDER BY view_count DESC, like_count DESC LIMIT 2000";
    private static final String CONFIG_SQL = "SELECT config_key,config_value,config_type FROM cs_sys_config WHERE status=1";
    private static final String WO_STAT_SQL = "SELECT order_status, COUNT(*) AS cnt FROM cs_work_order GROUP BY order_status";

    @Resource
    private JdbcTemplate jdbcTemplate;

    @Resource(name = "stringRedisTemplate")
    private StringRedisTemplate redisTemplate;

    @Resource
    private JobLockService jobLockService;

    /** 缓存预热开关 */
    @Value("${job.cache-warmup:true}")
    private boolean warmupEnabled;

    /**
     * 缓存预热入口：每天凌晨 3 点执行，单类失败只记日志、不中断其余预热。
     */
    @Scheduled(cron = "0 0 3 * * ?")
    public void warmupCache() {
        if (!warmupEnabled) {
            return;
        }
        if (!jobLockService.tryLock(LOCK_KEY, Duration.ofMinutes(30))) {
            return;
        }
        try {
            int faqKeys = warmupHotFaqs();
            int configKeys = warmupSysConfig();
            boolean woOk = warmupWorkorderStat();
            log.info("缓存预热完成 faq租户数={} 配置项数={} 工单统计={}", faqKeys, configKeys, woOk ? "成功" : "失败");
        } catch (Exception e) {
            log.warn("缓存预热任务异常: {}", e.getMessage(), e);
        } finally {
            jobLockService.unlock(LOCK_KEY);
        }
    }

    /** 热门 FAQ：按租户取前 100，JSON 序列化写入 faq:hot:<tenant> */
    private int warmupHotFaqs() {
        List<Map<String, Object>> rows;
        try {
            rows = jdbcTemplate.queryForList(FAQ_SQL);
        } catch (Exception e) {
            log.warn("预热热门 FAQ 失败（读库）: {}", e.getMessage());
            return 0;
        }
        Map<String, List<Map<String, Object>>> byTenant = new LinkedHashMap<>();
        for (Map<String, Object> row : rows) {
            Object tenant = row.get("tenant_code");
            String tenantCode = tenant == null ? "default" : String.valueOf(tenant);
            List<Map<String, Object>> list = byTenant.computeIfAbsent(tenantCode, k -> new ArrayList<>());
            if (list.size() < FAQ_TOP_N) {
                list.add(row);
            }
        }
        int written = 0;
        for (Map.Entry<String, List<Map<String, Object>>> entry : byTenant.entrySet()) {
            try {
                redisTemplate.opsForValue().set(FAQ_HOT_PREFIX + entry.getKey(),
                        JSON.toJSONString(entry.getValue()), FAQ_TTL);
                written++;
            } catch (Exception e) {
                log.warn("预热热门 FAQ 失败（写缓存） tenant={}: {}", entry.getKey(), e.getMessage());
            }
        }
        return written;
    }

    /** 系统配置：逐条写入 sys:config:<key> */
    private int warmupSysConfig() {
        List<Map<String, Object>> rows;
        try {
            rows = jdbcTemplate.queryForList(CONFIG_SQL);
        } catch (Exception e) {
            log.warn("预热系统配置失败（读库）: {}", e.getMessage());
            return 0;
        }
        int written = 0;
        for (Map<String, Object> row : rows) {
            Object key = row.get("config_key");
            Object value = row.get("config_value");
            if (key == null || value == null) {
                continue;
            }
            try {
                redisTemplate.opsForValue().set(SYS_CONFIG_PREFIX + key, String.valueOf(value), CONFIG_TTL);
                written++;
            } catch (Exception e) {
                log.warn("预热系统配置失败（写缓存） key={}: {}", key, e.getMessage());
            }
        }
        return written;
    }

    /** 工单状态统计：JSON 写入单一 key */
    private boolean warmupWorkorderStat() {
        try {
            List<Map<String, Object>> rows = jdbcTemplate.queryForList(WO_STAT_SQL);
            redisTemplate.opsForValue().set(WORKORDER_STAT_KEY, JSON.toJSONString(rows), STAT_TTL);
            return true;
        } catch (Exception e) {
            log.warn("预热工单状态统计失败: {}", e.getMessage());
            return false;
        }
    }
}
