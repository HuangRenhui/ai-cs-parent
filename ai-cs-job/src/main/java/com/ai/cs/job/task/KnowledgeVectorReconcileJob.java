package com.ai.cs.job.task;

import com.ai.cs.api.feign.KnowledgeFeign;
import com.ai.cs.common.result.Result;
import com.ai.cs.job.support.JobLockService;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;
import java.util.Map;

/**
 * 知识库向量一致性对账任务（补录侧）：定时检测「已发布且启用」但缺少向量的 FAQ，
 * 调 knowledge 的批量状态接口取差集，逐条补录向量。每 10 分钟执行，多实例互斥。
 *
 * <p>补偿删除侧（消费 kb:vector:pending-delete）因 knowledge 尚无「按 id 删向量」接口，
 * 本类暂不实现，保留后续接入点。</p>
 */
@Slf4j
@Component
public class KnowledgeVectorReconcileJob {

    private static final String LOCK_KEY = "job:lock:knowledge-vector-reconcile";
    /** 每批状态查询/补录的 FAQ 数，避免一次 IN 太多、embed 配额被打满 */
    private static final int BATCH = 500;

    /** 查询已启用、已发布、未删除的租户清单 */
    private static final String TENANTS_SQL = "SELECT DISTINCT tenant_code FROM cs_knowledge_faq "
            + "WHERE status=1 AND audit_status=2 AND del_flag=0";
    /** 按租户分页取 FAQ id */
    private static final String FAQ_IDS_SQL = "SELECT id FROM cs_knowledge_faq "
            + "WHERE tenant_code=? AND status=1 AND audit_status=2 AND del_flag=0 ORDER BY id LIMIT ? OFFSET ?";

    @Resource
    private JdbcTemplate jdbcTemplate;
    @Resource
    private JobLockService jobLockService;
    @Resource
    private KnowledgeFeign knowledgeFeign;

    /** 对账开关 */
    @Value("${job.knowledge-vector-reconcile:true}")
    private boolean reconcileEnabled;

    /**
     * 向量对账：补录缺失向量。批次内单条失败只记日志，不打断整轮。
     */
    @Scheduled(cron = "0 */10 * * * ?")
    public void reconcile() {
        if (!reconcileEnabled) {
            return;
        }
        if (!jobLockService.tryLock(LOCK_KEY, Duration.ofMinutes(8))) {
            return;
        }
        long start = System.currentTimeMillis();
        int filled = 0;
        int failed = 0;
        try {
            List<String> tenants = jdbcTemplate.queryForList(TENANTS_SQL, String.class);
            if (tenants == null || tenants.isEmpty()) {
                return;
            }
            for (String tenant : tenants) {
                int offset = 0;
                while (true) {
                    List<Long> ids = jdbcTemplate.queryForList(FAQ_IDS_SQL, Long.class, tenant, BATCH, offset);
                    if (ids == null || ids.isEmpty()) {
                        break;
                    }
                    Result<Map<String, Object>> statusResult = knowledgeFeign.vectorizeStatus(tenant, ids);
                    if (statusResult == null || !statusResult.isOk() || statusResult.getData() == null) {
                        log.warn("向量化状态查询失败 tenant={} offset={}，跳过本批（避免误补录）", tenant, offset);
                        failed += ids.size();
                        offset += BATCH;
                        continue;
                    }
                    // available=false 表示向量库不可用、状态未知，禁止据此全量补录
                    Object available = statusResult.getData().get("available");
                    if (available instanceof Boolean && !((Boolean) available)) {
                        log.warn("向量库不可用，跳过本批 tenant={} offset={}", tenant, offset);
                        failed += ids.size();
                        offset += BATCH;
                        continue;
                    }
                    Object raw = statusResult.getData().get("vectorizedIds");
                    // vectorizedIds 缺失/类型异常视为状态未知，禁止当空集全量补录（否则打满 embed 配额）
                    if (!(raw instanceof List)) {
                        log.warn("向量化状态缺少 vectorizedIds，状态未知跳过本批 tenant={} offset={}", tenant, offset);
                        failed += ids.size();
                        offset += BATCH;
                        continue;
                    }
                    List<?> vectorized = (List<?>) raw;
                    for (Long id : ids) {
                        if (containsId(vectorized, id)) {
                            continue;
                        }
                        try {
                            Result<String> r = knowledgeFeign.vectorizeById(id);
                            if (r != null && r.isOk()) {
                                filled++;
                            } else {
                                failed++;
                                log.warn("FAQ 向量补录失败 id={} tenant={}", id, tenant);
                            }
                        } catch (Exception e) {
                            failed++;
                            log.warn("FAQ 向量补录异常 id={} tenant={}: {}", id, tenant, e.getMessage());
                        }
                    }
                    if (ids.size() < BATCH) {
                        break;
                    }
                    offset += BATCH;
                }
            }
            log.info("知识库向量对账完成 补录={} 失败={} 耗时={}ms", filled, failed, System.currentTimeMillis() - start);
            if (failed >= 50) {
                log.error("[告警] 知识库向量对账失败数 {} 达阈值 50", failed);
            }
        } catch (Exception e) {
            log.warn("知识库向量对账任务异常: {}", e.getMessage(), e);
        } finally {
            jobLockService.unlock(LOCK_KEY);
        }
    }

    private boolean containsId(List<?> ids, Long target) {
        for (Object id : ids) {
            if (id instanceof Number && ((Number) id).longValue() == target) {
                return true;
            }
            if (target != null && target.toString().equals(String.valueOf(id))) {
                return true;
            }
        }
        return false;
    }
}
