package com.ai.cs.base.controller;

import com.ai.cs.base.entity.SkillGroup;
import com.ai.cs.base.service.SkillGroupService;
import com.ai.cs.common.result.PageResult;
import com.ai.cs.common.result.Result;
import com.ai.cs.common.util.ValidateUtil;
import jakarta.annotation.Resource;
import org.springframework.web.bind.annotation.*;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 技能组与数据权限控制器
 *
 * <p>技能组按令牌租户隔离，平台级账号看全量；数据范围字典为固定枚举。</p>
 *
 * @author huangrenhui
 */
@RestController
@RequestMapping("/system/skill-group")
public class SkillGroupController {

    private static final List<Map<String, Object>> DATA_SCOPES = List.of(
            scope("ALL", "全部数据"),
            scope("TENANT", "本租户数据"),
            scope("GROUP", "本技能组数据"),
            scope("SELF", "仅本人数据"));

    @Resource
    private SkillGroupService skillGroupService;

    private static Map<String, Object> scope(String code, String name) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("code", code);
        item.put("name", name);
        return item;
    }

    private static Map<String, Object> row(SkillGroup group) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("id", group.getId());
        item.put("groupCode", group.getGroupCode());
        item.put("groupName", group.getGroupName());
        item.put("skillDesc", group.getSkillDesc());
        item.put("agentCount", group.getAgentCount() == null ? 0 : group.getAgentCount());
        item.put("status", group.getStatus());
        item.put("dataScope", group.getDataScope());
        item.put("agentIds", group.getAgentIds() == null ? List.of() : group.getAgentIds());
        item.put("tenantCode", group.getTenantCode());
        return item;
    }

    private static SkillGroup entity(Map<String, Object> body) {
        SkillGroup group = new SkillGroup();
        group.setId(asLong(body.get("id")));
        group.setTenantCode(asText(body.get("tenantCode")));
        group.setGroupCode(asText(body.get("groupCode")));
        group.setGroupName(asText(body.get("groupName")));
        group.setSkillDesc(asText(body.get("skillDesc")));
        group.setDataScope(asText(body.get("dataScope")));
        if (body.get("status") instanceof Number status) {
            group.setStatus(status.intValue());
        }
        Object ids = body.get("agentIds");
        if (ids instanceof List<?> list) {
            List<Long> agentIds = new ArrayList<>();
            for (Object id : list) {
                Long value = asLong(id);
                if (value != null) {
                    agentIds.add(value);
                }
            }
            group.setAgentIds(agentIds);
        }
        return group;
    }

    private static Long asLong(Object value) {
        if (value instanceof Number number) {
            return number.longValue();
        }
        if (value instanceof String text && !text.isBlank()) {
            try {
                return Long.valueOf(text.trim());
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    private static String asText(Object value) {
        return value == null ? null : String.valueOf(value).trim();
    }

    /** 技能组分页列表 */
    @GetMapping("/page")
    public Result<PageResult<Map<String, Object>>> page(@RequestParam(defaultValue = "1") int pageNum,
                                                        @RequestParam(defaultValue = "10") int pageSize) {
        PageResult<SkillGroup> result = skillGroupService.page(
                ValidateUtil.pageNum(pageNum), ValidateUtil.pageSize(pageSize));
        List<Map<String, Object>> records = result.getRecords().stream().map(SkillGroupController::row).toList();
        return Result.success(PageResult.of(records, result.getTotal(), result.getPage(), result.getSize()));
    }

    /** 全部技能组（下拉用） */
    @GetMapping("/list")
    public Result<List<Map<String, Object>>> list() {
        return Result.success(skillGroupService.listVisible().stream().map(SkillGroupController::row).toList());
    }

    /** 数据范围字典 */
    @GetMapping("/data-scopes")
    public Result<List<Map<String, Object>>> dataScopes() {
        return Result.success(DATA_SCOPES);
    }

    /** 新增技能组 */
    @PostMapping("/save")
    public Result<String> save(@RequestBody Map<String, Object> body) {
        skillGroupService.saveGroup(entity(body));
        return Result.success("新增成功");
    }

    /** 更新技能组 */
    @PutMapping("/update")
    public Result<String> update(@RequestBody Map<String, Object> body) {
        skillGroupService.saveGroup(entity(body));
        return Result.success("更新成功");
    }

    /** 更新数据范围 */
    @PutMapping("/{id}/data-scope")
    public Result<String> updateDataScope(@PathVariable Long id, @RequestParam String dataScope) {
        SkillGroup group = skillGroupService.requireGroup(id,
                com.ai.cs.common.security.JwtContext.resolveTenantCode(null));
        group.setDataScope(dataScope);
        skillGroupService.saveGroup(group);
        return Result.success("数据范围已更新");
    }

    /** 删除技能组 */
    @DeleteMapping("/delete/{id}")
    public Result<String> delete(@PathVariable Long id) {
        skillGroupService.deleteGroup(id);
        return Result.success("删除成功");
    }
}
