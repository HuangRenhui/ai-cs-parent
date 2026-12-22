package com.ai.cs.base.service;

import com.ai.cs.base.entity.OperationLog;
import com.ai.cs.common.dto.AccessAnalysisDTO;
import com.ai.cs.common.dto.AccessAnalysisDTO.IpStat;
import com.ai.cs.common.dto.AccessAnalysisDTO.ModuleStat;
import com.ai.cs.common.dto.AccessAnalysisDTO.TrendPoint;

import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 把操作审计列表聚成流量趋势、IP 排行和模块分布，便于页面图表展示。
 */
public final class AccessAnalysisSupport {

    private static final DateTimeFormatter HOUR = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:00");
    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    /** 失败占比达到该值且次数足够时，列入风险 IP */
    private static final double RISK_FAIL_RATIO = 0.3;
    private static final long RISK_MIN_COUNT = 3;
    /** 未知 IP / 模块 / 时间的归一化展示值 */
    private static final String UNKNOWN = "未知";
    private static final String UNKNOWN_MODULE = "unknown";

    private AccessAnalysisSupport() {
    }

    /**
     * 聚合审计记录为流量趋势、IP 排行、模块分布与风险 IP。
     * 空列表或 null 返回全 0 结果，不抛异常，列表字段均为非 null 集合。
     */
    public static AccessAnalysisDTO from(List<OperationLog> rows) {
        AccessAnalysisDTO dto = new AccessAnalysisDTO();
        if (rows == null || rows.isEmpty()) {
            return dto;
        }

        // 按小时聚合：bucket → [count, fail]
        Map<String, long[]> byHour = new LinkedHashMap<>();
        // 按 IP 聚合：ip → [count, fail, lastTimeEpoch]
        Map<String, long[]> byIp = new LinkedHashMap<>();
        // 按模块聚合：module → [count, fail]
        Map<String, long[]> byModule = new LinkedHashMap<>();

        long total = 0;
        long success = 0;
        long fail = 0;
        long durationSum = 0;
        long durationCount = 0;

        for (OperationLog row : rows) {
            if (row == null) {
                continue;
            }
            total++;
            boolean failed = Integer.valueOf(0).equals(row.getStatus());
            if (failed) {
                fail++;
            } else {
                success++;
            }
            if (row.getDuration() != null) {
                durationSum += row.getDuration();
                durationCount++;
            }

            String bucket = row.getCreateTime() == null ? UNKNOWN : HOUR.format(row.getCreateTime());
            long[] hourStat = byHour.computeIfAbsent(bucket, k -> new long[2]);
            hourStat[0]++;
            if (failed) hourStat[1]++;

            String ip = normalizeIp(row.getIp());
            long[] ipStat = byIp.computeIfAbsent(ip, k -> new long[3]);
            ipStat[0]++;
            if (failed) ipStat[1]++;
            long ts = row.getCreateTime() == null ? 0
                    : row.getCreateTime().atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
            if (ts > ipStat[2]) ipStat[2] = ts;

            String module = row.getModule() == null || row.getModule().isBlank()
                    ? UNKNOWN_MODULE : row.getModule().trim();
            long[] moduleStat = byModule.computeIfAbsent(module, k -> new long[2]);
            moduleStat[0]++;
            if (failed) moduleStat[1]++;
        }

        dto.setTotal(total);
        dto.setSuccess(success);
        dto.setFail(fail);
        dto.setAvgDurationMs(durationCount == 0 ? 0 : durationSum / durationCount);

        // 时间桶按 bucket 升序，未知归末尾
        List<TrendPoint> traffic = new ArrayList<>();
        byHour.forEach((bucket, stat) -> traffic.add(trend(bucket, stat[0], stat[1])));
        traffic.sort(Comparator.comparing(TrendPoint::getBucket,
                Comparator.nullsLast((a, b) -> UNKNOWN.equals(a) ? 1 : UNKNOWN.equals(b) ? -1 : a.compareTo(b))));
        dto.setTraffic(traffic);

        // IP 排行按次数降序取前 20
        List<IpStat> topIps = new ArrayList<>();
        byIp.forEach((ip, stat) -> topIps.add(ipStat(ip, stat)));
        topIps.sort(Comparator.comparingLong(IpStat::getCount).reversed());
        dto.setTopIps(topIps.size() > 20 ? new ArrayList<>(topIps.subList(0, 20)) : topIps);

        // 模块分布按次数降序
        List<ModuleStat> modules = new ArrayList<>();
        byModule.forEach((module, stat) -> {
            ModuleStat item = new ModuleStat();
            item.setModule(module);
            item.setCount(stat[0]);
            item.setFail(stat[1]);
            modules.add(item);
        });
        modules.sort(Comparator.comparingLong(ModuleStat::getCount).reversed());
        dto.setModules(modules);

        // 独立 IP 数不计「未知」这一档
        dto.setUniqueIps(byIp.keySet().stream().filter(ip -> !UNKNOWN.equals(ip)).count());

        // 风险 IP：失败占比达标且次数足够，排除「未知」，按失败次数降序取前 10
        List<IpStat> riskIps = new ArrayList<>();
        for (Map.Entry<String, long[]> entry : byIp.entrySet()) {
            long[] stat = entry.getValue();
            if (UNKNOWN.equals(entry.getKey()) || stat[0] < RISK_MIN_COUNT) {
                continue;
            }
            if ((double) stat[1] / stat[0] >= RISK_FAIL_RATIO) {
                riskIps.add(ipStat(entry.getKey(), stat));
            }
        }
        riskIps.sort(Comparator.comparingLong(IpStat::getFail).reversed());
        dto.setRiskIps(riskIps.size() > 10 ? new ArrayList<>(riskIps.subList(0, 10)) : riskIps);

        return dto;
    }

    private static String normalizeIp(String ip) {
        return ip == null || ip.isBlank() ? UNKNOWN : ip.trim();
    }

    private static TrendPoint trend(String bucket, long count, long fail) {
        TrendPoint point = new TrendPoint();
        point.setBucket(bucket);
        point.setCount(count);
        point.setFail(fail);
        return point;
    }

    private static IpStat ipStat(String ip, long[] stat) {
        IpStat item = new IpStat();
        item.setIp(ip);
        item.setCount(stat[0]);
        item.setFail(stat[1]);
        item.setLastTime(stat[2] == 0 ? null : TS.format(java.time.Instant.ofEpochMilli(stat[2])
                .atZone(ZoneId.systemDefault()).toLocalDateTime()));
        return item;
    }
}
