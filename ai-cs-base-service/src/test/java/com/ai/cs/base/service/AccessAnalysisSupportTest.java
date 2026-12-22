package com.ai.cs.base.service;

import com.ai.cs.base.entity.OperationLog;
import com.ai.cs.common.dto.AccessAnalysisDTO;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

@DisplayName("AccessAnalysisSupport")
class AccessAnalysisSupportTest {

    @Test
    @DisplayName("按小时/IP/模块聚合，统计总量、成功失败、独立IP、平均耗时")
    void aggregatesRows() {
        LocalDateTime t = LocalDateTime.of(2026, 9, 11, 20, 10);
        AccessAnalysisDTO dto = AccessAnalysisSupport.from(List.of(
                log("10.0.0.8", 1, t, "auth", 10L),
                log("10.0.0.8", 0, t.plusMinutes(1), "auth", 20L),
                log("10.0.0.8", 0, t.plusMinutes(2), "auth", 30L),
                log("10.0.0.9", 1, t.plusHours(1), "chat", 40L),
                log(null, 1, t, "", 50L)));

        assertEquals(5, dto.getTotal());
        assertEquals(3, dto.getSuccess());
        assertEquals(2, dto.getFail());
        assertEquals(30, dto.getAvgDurationMs()); // (10+20+30+40+50)/5
        assertEquals(2, dto.getUniqueIps());       // 10.0.0.8 / 10.0.0.9，未知不计
        assertEquals(2, dto.getTraffic().size());  // 20:00 与 21:00 两个桶
        assertEquals(4, dto.getTraffic().get(0).getCount());
        assertEquals(2, dto.getTraffic().get(0).getFail());

        assertEquals(3, dto.getTopIps().size());
        assertEquals("10.0.0.8", dto.getTopIps().get(0).getIp());
        assertEquals(3, dto.getTopIps().get(0).getCount());
        assertNotNull(dto.getTopIps().get(0).getLastTime());

        assertEquals(3, dto.getModules().size());
        assertEquals(1, dto.getRiskIps().size());  // 10.0.0.8：失败 2/3 ≥ 30%
        assertEquals("10.0.0.8", dto.getRiskIps().get(0).getIp());
    }

    @Test
    @DisplayName("空列表与 null 返回全 0 结果，列表不为 null")
    void emptyRowsReturnsEmpty() {
        AccessAnalysisDTO empty = AccessAnalysisSupport.from(List.of());
        assertEquals(0, empty.getTotal());
        assertNotNull(empty.getTraffic());
        assertTrue(empty.getTraffic().isEmpty());
        assertNotNull(AccessAnalysisSupport.from(null));
    }

    private static OperationLog log(String ip, int status, LocalDateTime time, String module, Long duration) {
        OperationLog row = new OperationLog();
        row.setIp(ip);
        row.setStatus(status);
        row.setCreateTime(time);
        row.setModule(module);
        row.setDuration(duration);
        return row;
    }
}
