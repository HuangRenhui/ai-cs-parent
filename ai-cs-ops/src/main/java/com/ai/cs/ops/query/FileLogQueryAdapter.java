package com.ai.cs.ops.query;

import com.ai.cs.ops.config.OpsProperties;
import com.ai.cs.ops.dto.OpsLogEntryVO;
import com.ai.cs.ops.dto.OpsLogPageVO;
import com.ai.cs.ops.dto.OpsLogQuery;
import com.ai.cs.ops.service.LogRedactor;
import com.ai.cs.ops.support.OpsCallTreeBuilder;
import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * 本地滚动日志文件查询适配器（单机/POC）。
 *
 * <p>扫描 {@code ops.log-dirs} 下的 {@code *.log}（含按天/大小滚动的历史文件），
 * 每个文件只读尾部 {@code maxLinesPerFile} 行；兼容「JSON 行」（{@code JsonLineEncoder} 输出）
 * 与「普通文本行」（logback 控制台 pattern）两种格式，支持多条件过滤与内存分页，
 * 返回前统一经 {@code LogRedactor} 脱敏。接上 Loki/ES 后只换适配器，接口形状不变。</p>
 */
@Slf4j
@Component
public class FileLogQueryAdapter implements LogQueryAdapter {

    /** logback 控制台 pattern：时间 级别 [requestId] [traceId] logger - message */
    private static final Pattern TEXT_LINE = Pattern.compile(
            "^(\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}\\.\\d{3})\\s+(\\S+)\\s+\\[([^\\]]*)\\]\\s+\\[([^\\]]*)\\]\\s+(\\S+?)\\s+-\\s+(.*)$");

    private static final DateTimeFormatter TS_MS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS");
    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    /** 单次检索最多读入内存的日志行数，防止极端情况下 OOM */
    private static final int MAX_ROWS = 20000;

    @Resource
    private OpsProperties opsProperties;
    @Resource
    private LogRedactor logRedactor;

    @Override
    public String source() {
        return "file";
    }

    @Override
    public String hint() {
        return "本地滚动日志适配器（单机/POC）：扫描配置目录的 *.log 尾部若干行，支持多条件检索与脱敏。接上 Loki/ES 后只换适配器，接口形状不变。";
    }

    /**
     * 多条件分页搜索日志：按时间倒序，页码最小 1，页大小限制在 1~200。
     */
    @Override
    public OpsLogPageVO search(OpsLogQuery query) {
        int page = query.getPage() == null || query.getPage() < 1 ? 1 : query.getPage();
        int size = query.getSize() == null ? 50 : Math.min(Math.max(query.getSize(), 1), 200);
        List<OpsLogEntryVO> hits = filter(readAll(), query);
        hits.sort(Comparator.comparing(OpsLogEntryVO::getTimestamp,
                Comparator.nullsLast(Comparator.reverseOrder())));
        long total = hits.size();
        int from = (int) Math.min((long) (page - 1) * size, total);
        int to = (int) Math.min(from + (long) size, total);
        OpsLogPageVO pageVO = new OpsLogPageVO();
        pageVO.setSource(source());
        pageVO.setHint(hint());
        pageVO.setTotal(total);
        pageVO.setPage(page);
        pageVO.setSize(size);
        pageVO.setList(new ArrayList<>(hits.subList(from, to)));
        return pageVO;
    }

    /**
     * 按请求 ID 查询全链路日志（模糊包含，按时间正序）。
     */
    @Override
    public List<OpsLogEntryVO> byRequestId(String requestId) {
        if (!StringUtils.hasText(requestId)) {
            return List.of();
        }
        List<OpsLogEntryVO> hits = new ArrayList<>();
        for (OpsLogEntryVO e : readAll()) {
            if (contains(e.getRequestId(), requestId)) {
                hits.add(e);
            }
        }
        hits.sort(Comparator.comparing(OpsLogEntryVO::getTimestamp,
                Comparator.nullsLast(Comparator.naturalOrder())));
        // 按相邻日志时间补齐缺失的每步耗时
        OpsCallTreeBuilder.fillDurations(hits);
        return hits;
    }

    /**
     * 扫描到的日志文件数。
     */
    @Override
    public int fileCount() {
        return resolveLogFiles().size();
    }

    /**
     * 近 1 小时 WARN/ERROR 级别日志条数（用于总览大盘）。
     */
    @Override
    public int recentErrorCount() {
        LocalDateTime since = LocalDateTime.now().minusHours(1);
        int count = 0;
        for (OpsLogEntryVO e : readAll()) {
            String level = e.getLevel();
            if (level == null || (!"WARN".equalsIgnoreCase(level) && !"ERROR".equalsIgnoreCase(level))) {
                continue;
            }
            LocalDateTime ts = parseTime(e.getTimestamp());
            if (ts != null && !ts.isBefore(since)) {
                count++;
            }
        }
        return count;
    }

    // ------------------------------------------------------------------ 内部实现

    /** 扫描配置目录下的日志文件（*.log，含滚动历史文件） */
    private List<Path> resolveLogFiles() {
        List<Path> result = new ArrayList<>();
        List<String> dirs = opsProperties.getLogDirs();
        if (dirs == null || dirs.isEmpty()) {
            dirs = List.of("logs");
        }
        for (String dirText : dirs) {
            if (!StringUtils.hasText(dirText)) {
                continue;
            }
            Path dir = Paths.get(dirText.trim());
            if (!dir.isAbsolute()) {
                dir = Paths.get("").toAbsolutePath().resolve(dir);
            }
            if (!Files.isDirectory(dir)) {
                continue;
            }
            try (Stream<Path> stream = Files.list(dir)) {
                stream.filter(Files::isRegularFile)
                        .filter(p -> p.getFileName().toString().endsWith(".log"))
                        .sorted(Comparator.comparing(p -> p.getFileName().toString()))
                        .forEach(result::add);
            } catch (IOException e) {
                log.warn("扫描日志目录失败 dir={} err={}", dir, e.getMessage());
            }
        }
        return result;
    }

    /** 读取全部日志行（每文件仅保留尾部 N 行），解析为视图对象 */
    private List<OpsLogEntryVO> readAll() {
        List<OpsLogEntryVO> rows = new ArrayList<>();
        int limit = opsProperties.getMaxLinesPerFile();
        if (limit <= 0) {
            limit = 4000;
        }
        for (Path file : resolveLogFiles()) {
            Deque<String> tail = new ArrayDeque<>();
            try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (tail.size() == limit) {
                        tail.pollFirst();
                    }
                    tail.add(line);
                }
            } catch (IOException e) {
                log.warn("读取日志文件失败 file={} err={}", file, e.getMessage());
                continue;
            }
            String fileName = file.getFileName().toString();
            String fileService = inferService(fileName);
            for (String line : tail) {
                if (rows.size() >= MAX_ROWS) {
                    break;
                }
                OpsLogEntryVO entry = parseLine(line, fileService, fileName);
                if (entry != null) {
                    rows.add(entry);
                }
            }
            if (rows.size() >= MAX_ROWS) {
                break;
            }
        }
        return rows;
    }

    /** 解析单行日志：优先 JSON 行，失败回退文本行；最后统一脱敏 */
    private OpsLogEntryVO parseLine(String line, String fileService, String fileName) {
        if (!StringUtils.hasText(line)) {
            return null;
        }
        String text = line.trim();
        OpsLogEntryVO entry;
        if (text.startsWith("{") && text.endsWith("}")) {
            try {
                JSONObject json = JSON.parseObject(text);
                entry = new OpsLogEntryVO();
                entry.setTimestamp(json.getString("ts"));
                entry.setLevel(json.getString("level"));
                String service = json.getString("service");
                entry.setService(StringUtils.hasText(service) ? service : fileService);
                entry.setLogger(json.getString("logger"));
                entry.setThread(json.getString("thread"));
                entry.setClassName(json.getString("className"));
                entry.setMethodName(json.getString("methodName"));
                entry.setLine(json.getInteger("line"));
                entry.setDurationMs(json.getLong("durationMs"));
                entry.setRequestId(json.getString("requestId"));
                entry.setTraceId(json.getString("traceId"));
                entry.setSessionId(json.getString("sessionId"));
                entry.setTenantId(json.getString("tenantId"));
                entry.setMessage(json.getString("msg"));
            } catch (Exception e) {
                entry = parseTextLine(text, fileService);
            }
        } else {
            entry = parseTextLine(text, fileService);
        }
        if (entry == null) {
            return null;
        }
        entry.setFile(fileName);
        if (!StringUtils.hasText(entry.getService())) {
            entry.setService(fileService);
        }
        if (!StringUtils.hasText(entry.getClassName()) && StringUtils.hasText(entry.getLogger())) {
            entry.setClassName(shortClass(entry.getLogger()));
        }
        entry.setMessage(logRedactor.redact(entry.getMessage()));
        return entry;
    }

    /** 解析 logback 控制台文本行；非匹配行返回 null */
    private OpsLogEntryVO parseTextLine(String line, String fileService) {
        Matcher matcher = TEXT_LINE.matcher(line);
        if (!matcher.matches()) {
            return null;
        }
        OpsLogEntryVO entry = new OpsLogEntryVO();
        entry.setTimestamp(matcher.group(1));
        entry.setLevel(matcher.group(2));
        entry.setRequestId(blankToNull(matcher.group(3)));
        entry.setTraceId(blankToNull(matcher.group(4)));
        entry.setLogger(matcher.group(5));
        entry.setService(fileService);
        entry.setMessage(matcher.group(6));
        return entry;
    }

    /** 按查询条件过滤（模糊字段大小写不敏感，level 精确，keyword 匹配 message/logger/className/methodName） */
    private List<OpsLogEntryVO> filter(List<OpsLogEntryVO> rows, OpsLogQuery query) {
        List<OpsLogEntryVO> out = new ArrayList<>();
        String keyword = StringUtils.hasText(query.getKeyword())
                ? query.getKeyword().trim().toLowerCase(Locale.ROOT) : null;
        for (OpsLogEntryVO e : rows) {
            if (!contains(e.getRequestId(), query.getRequestId())) continue;
            if (!contains(e.getTraceId(), query.getTraceId())) continue;
            if (!contains(e.getSessionId(), query.getSessionId())) continue;
            if (!contains(e.getTenantId(), query.getTenantId())) continue;
            if (!contains(e.getService(), query.getService())) continue;
            if (StringUtils.hasText(query.getLevel())
                    && !query.getLevel().trim().equalsIgnoreCase(e.getLevel())) continue;
            if (keyword != null) {
                String message = lower(e.getMessage());
                String logger = lower(e.getLogger());
                String className = lower(e.getClassName());
                String methodName = lower(e.getMethodName());
                if (!message.contains(keyword) && !logger.contains(keyword)
                        && !className.contains(keyword) && !methodName.contains(keyword)) continue;
            }
            if (!inRange(e.getTimestamp(), query.getFrom(), query.getTo())) continue;
            out.add(e);
        }
        return out;
    }

    private boolean contains(String value, String expected) {
        if (!StringUtils.hasText(expected)) {
            return true;
        }
        if (value == null) {
            return false;
        }
        return value.toLowerCase(Locale.ROOT).contains(expected.trim().toLowerCase(Locale.ROOT));
    }

    private String lower(String value) {
        return value == null ? "" : value.toLowerCase(Locale.ROOT);
    }

    private boolean inRange(String ts, String from, String to) {
        if (!StringUtils.hasText(ts)) {
            return !StringUtils.hasText(from) && !StringUtils.hasText(to);
        }
        if (StringUtils.hasText(from) && ts.compareTo(from.trim()) < 0) return false;
        return !StringUtils.hasText(to) || ts.compareTo(to.trim()) <= 0;
    }

    private LocalDateTime parseTime(String ts) {
        if (!StringUtils.hasText(ts)) {
            return null;
        }
        try {
            return LocalDateTime.parse(ts.trim(), TS_MS);
        } catch (DateTimeParseException ignored) {
            // 退回秒级格式
        }
        try {
            return LocalDateTime.parse(ts.trim(), TS);
        } catch (DateTimeParseException ignored) {
            return null;
        }
    }

    /** 由文件名推断服务名：去掉 .log 与滚动后缀 .yyyy-MM-dd(.N) */
    private String inferService(String fileName) {
        String name = fileName;
        if (name.endsWith(".log")) {
            name = name.substring(0, name.length() - 4);
        }
        return name.replaceAll("\\.\\d{4}-\\d{2}-\\d{2}(\\.\\d+)?$", "");
    }

    private String shortClass(String logger) {
        int i = logger.lastIndexOf('.');
        return i >= 0 ? logger.substring(i + 1) : logger;
    }

    private String blankToNull(String value) {
        return StringUtils.hasText(value) ? value.trim() : null;
    }
}
