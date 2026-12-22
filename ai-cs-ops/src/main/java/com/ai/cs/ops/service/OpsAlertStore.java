package com.ai.cs.ops.service;

import com.ai.cs.ops.dto.OpsAlertBundleVO;
import com.ai.cs.ops.dto.OpsAlertEventVO;
import com.ai.cs.ops.dto.OpsAlertRuleVO;
import com.ai.cs.ops.dto.OpsHealthItemVO;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * 告警规则与事件存储（内存实现，重启后规则改动丢失）。
 * 内置 4 条规则：服务不可达、模型连续失败默认启用；工具失败率、WebSocket 断开待接指标后端后生效。
 *
 * <p>事件按规则启停实时计算：{@code service.down} 对每个探测为 DOWN 的服务生成一条 FIRING 事件，
 * {@code llm.consecutive.fail} 在近 5 分钟模型失败次数达阈值时生成一条 FIRING 事件。
 * 后两条规则需要指标后端，仍不会产生事件。</p>
 */
@Slf4j
@Component
public class OpsAlertStore {

    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    /** 模型近 5 分钟失败次数达到该值即触发「模型连续失败」告警 */
    private static final long MODEL_FAIL_THRESHOLD = 5L;

    /** 规则表：code → 规则，LinkedHashMap 保证展示顺序固定 */
    private final Map<String, OpsAlertRuleVO> rules = new LinkedHashMap<>();

    /** 模型近5分钟失败次数提供者，由 OpsFacadeService 注入 */
    private volatile Supplier<Long> modelFailCountSupplier;

    public OpsAlertStore() {
        add("service.down", "服务不可达", "健康探测失败", 1, "none");
        add("llm.consecutive.fail", "模型连续失败", "近5分钟模型调用失败次数超阈值", 1, "none");
        add("tool.fail.rate", "工具失败率", "需接指标后端后再生效", 0, "none");
        add("ws.disconnect", "WebSocket 断开", "需接指标后端后再生效", 0, "none");
    }

    /**
     * 注入模型失败次数数据源（由门面服务在启动后回调设置）。
     */
    public void setModelFailCountSupplier(Supplier<Long> supplier) {
        this.modelFailCountSupplier = supplier;
    }

    /**
     * 生成告警快照：全量规则 + 触发中的事件。
     * synchronized 保证规则被并发修改期间读到一致视图。
     */
    public synchronized OpsAlertBundleVO snapshot(List<OpsHealthItemVO> health) {
        OpsAlertBundleVO bundle = new OpsAlertBundleVO();
        bundle.setRules(new ArrayList<>(rules.values()));
        bundle.setEvents(liveEvents(health));
        bundle.setHint("告警通道（邮件/企微）属 C 阶段。当前根据健康探测与模型失败指标生成临时事件，规则保存在内存。");
        return bundle;
    }

    /**
     * 批量更新规则的启停与通知通道；只允许修改已存在规则，忽略未知编码，防止调用方伪造规则。
     */
    public synchronized OpsAlertBundleVO replaceRules(List<OpsAlertRuleVO> incoming) {
        if (incoming != null) {
            for (OpsAlertRuleVO rule : incoming) {
                if (rule == null || rule.getCode() == null || !rules.containsKey(rule.getCode())) {
                    continue;
                }
                OpsAlertRuleVO current = rules.get(rule.getCode());
                if (rule.getEnabled() != null) {
                    current.setEnabled(rule.getEnabled());
                }
                if (rule.getChannel() != null) {
                    current.setChannel(rule.getChannel());
                }
            }
        }
        return snapshot(List.of());
    }

    /**
     * 实时计算触发中的告警事件。仅对已启用的规则生成 FIRING 事件：
     * <ul>
     *   <li>{@code service.down}：健康探测中状态为 DOWN 的服务各生成一条；</li>
     *   <li>{@code llm.consecutive.fail}：{@link #modelFailCountSupplier} 取近 5 分钟失败次数，
     *       达到 {@link #MODEL_FAIL_THRESHOLD} 时生成一条。</li>
     * </ul>
     * 数据源不可用时静默降级（不生成事件），不影响告警页其余内容。
     */
    private List<OpsAlertEventVO> liveEvents(List<OpsHealthItemVO> health) {
        List<OpsAlertEventVO> events = new ArrayList<>();
        String now = LocalDateTime.now().format(TIME);
        if (isEnabled("service.down") && health != null) {
            for (OpsHealthItemVO item : health) {
                if (item != null && "DOWN".equalsIgnoreCase(item.getStatus())) {
                    events.add(event("service.down", "服务不可达",
                            "服务 " + item.getName() + " 健康探测失败（" + nullToEmpty(item.getMessage()) + "）", now));
                }
            }
        }
        if (isEnabled("llm.consecutive.fail") && modelFailCountSupplier != null) {
            long failures;
            try {
                failures = modelFailCountSupplier.get();
            } catch (Exception e) {
                log.warn("读取模型失败次数失败，跳过该告警: {}", e.getMessage());
                failures = 0;
            }
            if (failures >= MODEL_FAIL_THRESHOLD) {
                events.add(event("llm.consecutive.fail", "模型连续失败",
                        "近 5 分钟模型调用失败 " + failures + " 次（阈值 " + MODEL_FAIL_THRESHOLD + "）", now));
            }
        }
        return events;
    }

    private boolean isEnabled(String code) {
        OpsAlertRuleVO rule = rules.get(code);
        return rule != null && !Integer.valueOf(0).equals(rule.getEnabled());
    }

    private OpsAlertEventVO event(String ruleCode, String title, String message, String now) {
        OpsAlertEventVO event = new OpsAlertEventVO();
        event.setRuleCode(ruleCode);
        event.setTitle(title);
        event.setStatus("FIRING");
        event.setMessage(message);
        event.setTime(now);
        return event;
    }

    private String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    /**
     * 注册一条内置规则。
     */
    private void add(String code, String name, String description, int enabled, String channel) {
        OpsAlertRuleVO rule = new OpsAlertRuleVO();
        rule.setCode(code);
        rule.setName(name);
        rule.setDescription(description);
        rule.setEnabled(enabled);
        rule.setChannel(channel);
        rules.put(code, rule);
    }
}
