package com.ai.cs.ops.support;

import com.ai.cs.ops.dto.OpsLogEntryVO;
import com.ai.cs.ops.dto.OpsTraceSpanVO;
import com.ai.cs.ops.dto.OpsTraceVO;
import lombok.extern.slf4j.Slf4j;
import org.springframework.util.StringUtils;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 调用树构建工具：把同一 traceId 的日志按「服务 → 类 → 方法」聚合成树，
 * 用相邻日志时间戳补齐耗时，标注慢方法与异常级别的排障方向，并生成可复制的分享文本。
 *
 * <p>这是基于日志的排障线索，不是 OTel 精确埋点链路。</p>
 */
@Slf4j
public class OpsCallTreeBuilder {

    private static final DateTimeFormatter FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS");
    private static final DateTimeFormatter FMT_SEC = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    /** 日志正文中出现的业务类全限定名 */
    private static final Pattern FQCN = Pattern.compile("(com\\.ai\\.cs[A-Za-z0-9_.$]+)");
    /** 日志正文里的方法调用，如 doSomething(...) */
    private static final Pattern METHOD = Pattern.compile("([A-Za-z_$][A-Za-z0-9_$]*)\\s*\\(");
    /** 超过该耗时视为慢调用（毫秒） */
    private static final long SLOW_MS = 1000L;

    private OpsCallTreeBuilder() {
    }

    /**
     * 按 traceId 把日志聚合为多条链路（无 traceId 的不成链，跳过），按开始时间降序，最新链路排前。
     */
    public static List<OpsTraceVO> groupByTrace(List<OpsLogEntryVO> logs) {
        if (logs == null || logs.isEmpty()) {
            return List.of();
        }
        Map<String, List<OpsLogEntryVO>> groups = new LinkedHashMap<>();
        for (OpsLogEntryVO entry : logs) {
            if (entry == null || !StringUtils.hasText(entry.getTraceId())) {
                continue;
            }
            groups.computeIfAbsent(entry.getTraceId().trim(), k -> new ArrayList<>()).add(entry);
        }
        List<OpsTraceVO> traces = new ArrayList<>();
        for (Map.Entry<String, List<OpsLogEntryVO>> group : groups.entrySet()) {
            traces.add(fromLogs(group.getKey(), group.getValue()));
        }
        traces.sort(Comparator.comparing(OpsTraceVO::getStartTime,
                Comparator.nullsLast(Comparator.reverseOrder())));
        return traces;
    }

    /**
     * 单条 traceId 的日志聚合为一条链路：服务 → 类 → 方法三层树。
     */
    public static OpsTraceVO fromLogs(String traceId, List<OpsLogEntryVO> raw) {
        OpsTraceVO trace = new OpsTraceVO();
        trace.setTraceId(traceId);
        if (raw == null || raw.isEmpty()) {
            trace.setSpans(List.of());
            trace.setShareText("暂无调用步骤");
            return trace;
        }
        List<OpsLogEntryVO> sorted = new ArrayList<>(raw);
        sorted.sort(Comparator.comparing(OpsLogEntryVO::getTimestamp,
                Comparator.nullsLast(Comparator.naturalOrder())));
        fillDurations(sorted);

        String requestId = null;
        for (OpsLogEntryVO entry : sorted) {
            if (entry == null) {
                continue;
            }
            if (!StringUtils.hasText(trace.getSessionId()) && StringUtils.hasText(entry.getSessionId())) {
                trace.setSessionId(entry.getSessionId());
            }
            if (!StringUtils.hasText(requestId) && StringUtils.hasText(entry.getRequestId())) {
                requestId = entry.getRequestId();
            }
        }
        trace.setStartTime(firstTimestamp(sorted));
        trace.setEndTime(lastTimestamp(sorted));
        long start = toMillis(trace.getStartTime());
        long end = toMillis(trace.getEndTime());
        if (start >= 0 && end >= start) {
            trace.setDurationMs(end - start);
        }

        List<OpsTraceSpanVO> roots = new ArrayList<>();
        Map<String, OpsTraceSpanVO> serviceNodes = new LinkedHashMap<>();
        int[] counter = {0};
        for (OpsLogEntryVO entry : sorted) {
            if (entry == null) {
                continue;
            }
            String service = StringUtils.hasText(entry.getService()) ? entry.getService().trim() : "未知服务";
            OpsTraceSpanVO serviceNode = serviceNodes.get(service);
            if (serviceNode == null) {
                serviceNode = newNode(nextId(counter), null, "service", service, service);
                serviceNode.setService(service);
                roots.add(serviceNode);
                serviceNodes.put(service, serviceNode);
            }
            String className = classOf(entry);
            OpsTraceSpanVO classNode = findChild(serviceNode, "class", className);
            if (classNode == null) {
                classNode = newNode(nextId(counter), serviceNode.getSpanId(), "class", className, simpleName(className));
                classNode.setClassName(className);
                serviceNode.getChildren().add(classNode);
            }
            String methodName = methodOf(entry);
            OpsTraceSpanVO methodNode = findChild(classNode, "method", methodName);
            if (methodNode == null) {
                methodNode = newNode(nextId(counter), classNode.getSpanId(), "method", methodName, methodName);
                methodNode.setMethodName(methodName);
                classNode.getChildren().add(methodNode);
            }
            merge(methodNode, entry);
            mergeTime(serviceNode, entry);
            mergeTime(classNode, entry);
        }
        for (OpsTraceSpanVO root : roots) {
            applyAnalysis(root);
        }
        trace.setSpans(roots);
        trace.setSpanCount(countMethods(roots));
        trace.setShareText(shareText(trace, requestId));
        return trace;
    }

    /**
     * 用相邻日志时间戳补齐缺失的 durationMs：按时间正序，前一条的耗时 = 下一条时间 - 本条时间。
     * 已有耗时或无法解析时间的行保持不变。
     */
    public static void fillDurations(List<OpsLogEntryVO> logs) {
        if (logs == null || logs.size() < 2) {
            return;
        }
        List<OpsLogEntryVO> sorted = new ArrayList<>(logs);
        sorted.sort(Comparator.comparing(OpsLogEntryVO::getTimestamp,
                Comparator.nullsLast(Comparator.naturalOrder())));
        for (int i = 0; i < sorted.size() - 1; i++) {
            OpsLogEntryVO current = sorted.get(i);
            OpsLogEntryVO next = sorted.get(i + 1);
            if (current == null || current.getDurationMs() != null || next == null) {
                continue;
            }
            long from = toMillis(current.getTimestamp());
            long to = toMillis(next.getTimestamp());
            if (from >= 0 && to >= from) {
                current.setDurationMs(to - from);
            }
        }
    }

    /**
     * 生成链路分享文本：首行汇总，随后按缩进展开服务/类/方法树。
     */
    public static String shareText(OpsTraceVO trace, String requestId) {
        if (trace == null || trace.getSpans() == null || trace.getSpans().isEmpty()) {
            return "暂无调用步骤";
        }
        StringBuilder sb = new StringBuilder();
        sb.append("链路 ").append(nullToEmpty(trace.getTraceId()))
                .append(" · 耗时 ").append(formatDuration(trace.getDurationMs()))
                .append(" · 步骤 ").append(trace.getSpanCount());
        if (StringUtils.hasText(requestId)) {
            sb.append(" · 请求ID ").append(requestId.trim());
        }
        sb.append('\n');
        for (OpsTraceSpanVO root : trace.getSpans()) {
            appendNode(sb, root, 0);
        }
        return sb.toString();
    }

    /**
     * 生成单节点的排障方向提示：异常/警告级别、慢调用与常见错误关键字。
     */
    public static String analysis(String level, Long durationMs, String name, String message) {
        StringBuilder tips = new StringBuilder();
        if ("ERROR".equalsIgnoreCase(level)) {
            tips.append("异常日志：查堆栈与上游依赖；");
        } else if ("WARN".equalsIgnoreCase(level)) {
            tips.append("警告日志：核对入参与限流配置；");
        }
        if (durationMs != null && durationMs >= SLOW_MS) {
            tips.append("慢调用(").append(formatDuration(durationMs)).append(")：查下游耗时与连接池；");
        }
        String text = message == null ? "" : message.toLowerCase(Locale.ROOT);
        if (text.contains("timeout")) {
            tips.append("含 timeout 关键字，重点查超时配置；");
        }
        if (text.contains("refused")) {
            tips.append("连接被拒，检查目标服务是否在线；");
        }
        if (tips.length() == 0) {
            return "";
        }
        String result = tips.toString();
        return result.endsWith("；") ? result.substring(0, result.length() - 1) : result;
    }

    /**
     * 耗时格式化：小于 1 秒显示毫秒，否则显示两位小数的秒；空值与负数显示「—」。
     */
    public static String formatDuration(Long ms) {
        if (ms == null || ms < 0) {
            return "—";
        }
        if (ms < 1000) {
            return ms + " 毫秒";
        }
        return String.format(Locale.ROOT, "%.2f 秒", ms / 1000.0);
    }

    // ------------------------------------------------------------------ 内部实现

    /** 取日志的类名：优先 className，其次 logger，最后从正文推断 */
    static String classOf(OpsLogEntryVO log) {
        if (log == null) {
            return "未知类";
        }
        if (StringUtils.hasText(log.getClassName())) {
            return log.getClassName().trim();
        }
        if (StringUtils.hasText(log.getLogger())) {
            return log.getLogger().trim();
        }
        return inferClass(log.getService(), log.getMessage());
    }

    /** 取日志的方法名：优先 methodName，最后从正文推断 */
    static String methodOf(OpsLogEntryVO log) {
        if (log == null) {
            return "未知方法";
        }
        if (StringUtils.hasText(log.getMethodName())) {
            return log.getMethodName().trim();
        }
        return inferMethod(log.getMessage());
    }

    /** 由服务名与日志正文推断类名：正文里的业务类全限定名优先 */
    static String inferClass(String service, String message) {
        if (StringUtils.hasText(message)) {
            Matcher matcher = FQCN.matcher(message);
            if (matcher.find()) {
                return matcher.group(1);
            }
        }
        return StringUtils.hasText(service) ? service + "（未知类）" : "未知类";
    }

    /** 由日志正文推断方法名：正文里的 xxx(...) 调用 */
    static String inferMethod(String message) {
        if (!StringUtils.hasText(message)) {
            return "未知方法";
        }
        Matcher matcher = METHOD.matcher(message);
        return matcher.find() ? matcher.group(1) : "未知方法";
    }

    /** 取类的简单名（最后一段） */
    static String simpleName(String className) {
        if (!StringUtils.hasText(className)) {
            return "未知类";
        }
        String name = className.trim();
        int i = name.lastIndexOf('.');
        return i >= 0 && i < name.length() - 1 ? name.substring(i + 1) : name;
    }

    private static OpsTraceSpanVO newNode(String spanId, String parentId, String type, String rawName, String display) {
        OpsTraceSpanVO node = new OpsTraceSpanVO();
        node.setSpanId(spanId);
        node.setParentSpanId(parentId);
        node.setNodeType(type);
        node.setName(display);
        return node;
    }

    private static OpsTraceSpanVO findChild(OpsTraceSpanVO parent, String type, String name) {
        for (OpsTraceSpanVO child : parent.getChildren()) {
            if (!type.equals(child.getNodeType())) {
                continue;
            }
            if ("class".equals(type) && name.equals(child.getClassName())) return child;
            if ("method".equals(type) && name.equals(child.getMethodName())) return child;
        }
        return null;
    }

    /** 把一条日志的信息并入方法节点：级别取最高、耗时取最大、保留最新摘要 */
    private static void merge(OpsTraceSpanVO node, OpsLogEntryVO entry) {
        if (higherLevel(entry.getLevel(), node.getLevel())) {
            node.setLevel(entry.getLevel());
        }
        if (entry.getDurationMs() != null
                && (node.getDurationMs() == null || entry.getDurationMs() > node.getDurationMs())) {
            node.setDurationMs(entry.getDurationMs());
        }
        if (StringUtils.hasText(entry.getMessage())) {
            node.setMessage(entry.getMessage());
        }
        if (StringUtils.hasText(entry.getRequestId()) && !StringUtils.hasText(node.getRequestId())) {
            node.setRequestId(entry.getRequestId());
        }
        if (entry.getLine() != null && node.getLine() == null) {
            node.setLine(entry.getLine());
        }
        mergeTime(node, entry);
    }

    private static void mergeTime(OpsTraceSpanVO node, OpsLogEntryVO entry) {
        String ts = entry.getTimestamp();
        if (!StringUtils.hasText(ts)) {
            return;
        }
        if (!StringUtils.hasText(node.getStartTime()) || ts.compareTo(node.getStartTime()) < 0) {
            node.setStartTime(ts);
        }
        if (!StringUtils.hasText(node.getEndTime()) || ts.compareTo(node.getEndTime()) > 0) {
            node.setEndTime(ts);
        }
    }

    private static void applyAnalysis(OpsTraceSpanVO node) {
        node.setAnalysis(analysis(node.getLevel(), node.getDurationMs(), node.getName(), node.getMessage()));
        for (OpsTraceSpanVO child : node.getChildren()) {
            applyAnalysis(child);
        }
    }

    private static int countMethods(List<OpsTraceSpanVO> roots) {
        int count = 0;
        for (OpsTraceSpanVO root : roots) {
            for (OpsTraceSpanVO cls : root.getChildren()) {
                count += cls.getChildren().size();
            }
        }
        return count;
    }

    private static void appendNode(StringBuilder sb, OpsTraceSpanVO node, int depth) {
        for (int i = 0; i < depth; i++) {
            sb.append("  ");
        }
        sb.append(nullToEmpty(node.getName()));
        if (node.getDurationMs() != null) {
            sb.append(" [").append(formatDuration(node.getDurationMs())).append(']');
        }
        if (StringUtils.hasText(node.getLevel())) {
            sb.append(' ').append(node.getLevel());
        }
        if (StringUtils.hasText(node.getAnalysis())) {
            sb.append(" -> ").append(node.getAnalysis());
        }
        sb.append('\n');
        for (OpsTraceSpanVO child : node.getChildren()) {
            appendNode(sb, child, depth + 1);
        }
    }

    private static String firstTimestamp(List<OpsLogEntryVO> logs) {
        String first = null;
        for (OpsLogEntryVO entry : logs) {
            if (entry != null && StringUtils.hasText(entry.getTimestamp())) {
                if (first == null || entry.getTimestamp().compareTo(first) < 0) {
                    first = entry.getTimestamp();
                }
            }
        }
        return first;
    }

    private static String lastTimestamp(List<OpsLogEntryVO> logs) {
        String last = null;
        for (OpsLogEntryVO entry : logs) {
            if (entry != null && StringUtils.hasText(entry.getTimestamp())) {
                if (last == null || entry.getTimestamp().compareTo(last) > 0) {
                    last = entry.getTimestamp();
                }
            }
        }
        return last;
    }

    private static boolean higherLevel(String candidate, String current) {
        if (!StringUtils.hasText(candidate)) {
            return false;
        }
        if (!StringUtils.hasText(current)) {
            return true;
        }
        return levelRank(candidate) > levelRank(current);
    }

    private static int levelRank(String level) {
        if ("ERROR".equalsIgnoreCase(level) || "FATAL".equalsIgnoreCase(level)) return 3;
        if ("WARN".equalsIgnoreCase(level)) return 2;
        if ("INFO".equalsIgnoreCase(level)) return 1;
        return 0;
    }

    private static long toMillis(String ts) {
        if (!StringUtils.hasText(ts)) {
            return -1;
        }
        try {
            return LocalDateTime.parse(ts.trim(), FMT).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
        } catch (DateTimeParseException ignored) {
            // 退回秒级格式
        }
        try {
            return LocalDateTime.parse(ts.trim(), FMT_SEC).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
        } catch (DateTimeParseException ignored) {
            return -1;
        }
    }

    private static String nextId(int[] counter) {
        return "s" + (++counter[0]);
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }
}
