package com.ai.cs.ops.support;

import com.ai.cs.ops.dto.OpsLogEntryVO;
import com.ai.cs.ops.dto.OpsTraceSpanVO;
import com.ai.cs.ops.dto.OpsTraceVO;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("OpsCallTreeBuilder 调用树")
class OpsCallTreeBuilderTest {

    @Test
    @DisplayName("fromLogs 聚合成服务→类→方法三层树，带耗时与排障提示")
    void fromLogsBuildsTree() {
        OpsLogEntryVO a = log("tr-1", "gateway", "com.ai.cs.gateway.AuthFilter", "doFilter",
                "2026-12-17 10:00:00.000", 120L, "INFO", "进入网关");
        OpsLogEntryVO b = log("tr-1", "ai-cs-agent", "com.ai.cs.aiagent.service.AiAgentService", "chatDetail",
                "2026-12-17 10:00:00.120", 880L, "ERROR", "调用下游 timeout");

        OpsTraceVO trace = OpsCallTreeBuilder.fromLogs("tr-1", List.of(a, b));

        assertEquals("tr-1", trace.getTraceId());
        assertEquals("2026-12-17 10:00:00.000", trace.getStartTime());
        assertEquals("2026-12-17 10:00:00.120", trace.getEndTime());
        assertEquals(2, trace.getSpans().size());
        assertEquals(2, trace.getSpanCount());
        OpsTraceSpanVO agent = trace.getSpans().get(1);
        assertEquals("ai-cs-agent", agent.getService());
        assertEquals("service", agent.getNodeType());
        OpsTraceSpanVO cls = agent.getChildren().get(0);
        assertEquals("AiAgentService", cls.getName());
        OpsTraceSpanVO method = cls.getChildren().get(0);
        assertEquals("chatDetail", method.getMethodName());
        assertEquals("ERROR", method.getLevel());
        assertTrue(method.getAnalysis().contains("timeout"));
        assertNotNull(trace.getShareText());
        assertTrue(trace.getShareText().contains("链路 tr-1"));
    }

    @Test
    @DisplayName("groupByTrace 按 traceId 分组，跳过空 traceId，最新链路排前")
    void groupByTraceGroupsCorrectly() {
        List<OpsTraceVO> traces = OpsCallTreeBuilder.groupByTrace(List.of(
                log("tr-a", "gateway", "A", "m1", "2026-12-17 10:00:00.000", 10L, "INFO", "x"),
                log("tr-b", "open", "B", "m2", "2026-12-17 10:00:00.010", 10L, "INFO", "y"),
                log("tr-a", "agent", "C", "m3", "2026-12-17 10:00:00.020", 10L, "INFO", "z"),
                log("", "job", "D", "m4", "2026-12-17 10:00:00.030", 10L, "INFO", "w")));
        assertEquals(2, traces.size());
        assertEquals("tr-b", traces.get(0).getTraceId()); // 最新链路排前
        assertEquals("tr-a", traces.get(1).getTraceId());
        assertEquals(2, traces.get(1).getSpanCount());
    }

    @Test
    @DisplayName("fillDurations 用相邻时间戳补齐缺失耗时")
    void fillDurationsFillsFromTimestamp() {
        OpsLogEntryVO first = log("tr-1", "gateway", "A", "m1", "2026-12-17 10:00:00.000", null, "INFO", "x");
        OpsLogEntryVO second = log("tr-1", "agent", "B", "m2", "2026-12-17 10:00:00.350", null, "INFO", "y");
        OpsCallTreeBuilder.fillDurations(List.of(first, second));
        assertEquals(350L, first.getDurationMs());
        assertEquals(null, second.getDurationMs());
    }

    @Test
    @DisplayName("耗时格式化：空值/毫秒/秒")
    void formatsDuration() {
        assertEquals("—", OpsCallTreeBuilder.formatDuration(null));
        assertEquals("—", OpsCallTreeBuilder.formatDuration(-1L));
        assertEquals("860 毫秒", OpsCallTreeBuilder.formatDuration(860L));
        assertEquals("1.50 秒", OpsCallTreeBuilder.formatDuration(1500L));
    }

    private static OpsLogEntryVO log(String traceId, String service, String cls, String method,
                                     String ts, Long duration, String level, String message) {
        OpsLogEntryVO row = new OpsLogEntryVO();
        row.setTraceId(traceId);
        row.setService(service);
        row.setClassName(cls);
        row.setMethodName(method);
        row.setTimestamp(ts);
        row.setDurationMs(duration);
        row.setLevel(level);
        row.setMessage(message);
        return row;
    }
}
