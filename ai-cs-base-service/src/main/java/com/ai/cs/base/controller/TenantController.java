package com.ai.cs.base.controller;

import com.ai.cs.base.entity.Tenant;
import com.ai.cs.base.service.TenantService;
import com.ai.cs.common.result.PageResult;
import com.ai.cs.common.result.Result;
import com.ai.cs.common.security.RequirePermission;
import com.ai.cs.common.util.ValidateUtil;
import jakarta.annotation.Resource;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 多租户管理控制器：租户级账号只读本租户，平台级账号可维护名录。
 *
 * @author huangrenhui
 */
@RestController
@RequestMapping("/system/tenant")
@RequirePermission("system:tenant:list")
public class TenantController {

    @Resource
    private TenantService tenantService;

    private static Map<String, Object> row(Tenant tenant) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("id", tenant.getId());
        item.put("tenantCode", tenant.getTenantCode());
        item.put("tenantName", tenant.getTenantName());
        item.put("planCode", tenant.getPlanCode());
        item.put("status", tenant.getStatus());
        item.put("createTime", tenant.getCreateTime() == null ? "" : tenant.getCreateTime().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")));
        item.put("expireTime", tenant.getExpireTime() == null ? "" : tenant.getExpireTime().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")));
        return item;
    }

    private static Tenant entity(Map<String, Object> body) {
        Tenant tenant = new Tenant();
        if (body.get("id") instanceof Number number) {
            tenant.setId(number.longValue());
        }
        tenant.setTenantCode(text(body.get("tenantCode")));
        tenant.setTenantName(text(body.get("tenantName")));
        tenant.setPlanCode(text(body.get("planCode")));
        if (body.get("status") instanceof Number status) {
            tenant.setStatus(status.intValue());
        }
        String expire = text(body.get("expireTime"));
        if (expire != null && !expire.isBlank()) {
            try {
                tenant.setExpireTime(LocalDateTime.parse(expire.replace(' ', 'T')));
            } catch (RuntimeException ignored) {
                tenant.setExpireTime(null);
            }
        }
        return tenant;
    }

    private static String text(Object value) {
        return value == null ? null : String.valueOf(value).trim();
    }

    /** 租户分页列表 */
    @GetMapping("/page")
    public Result<PageResult<Map<String, Object>>> page(@RequestParam(defaultValue = "1") int pageNum,
                                                        @RequestParam(defaultValue = "10") int pageSize,
                                                        @RequestParam(required = false) String keyword) {
        PageResult<Tenant> result = tenantService.page(
                ValidateUtil.pageNum(pageNum), ValidateUtil.pageSize(pageSize), keyword);
        List<Map<String, Object>> records = result.getRecords().stream().map(TenantController::row).toList();
        return Result.success(PageResult.of(records, result.getTotal(), result.getPage(), result.getSize()));
    }

    /** 全部租户（下拉用） */
    @GetMapping("/list")
    public Result<List<Map<String, Object>>> list() {
        return Result.success(tenantService.listVisible().stream().map(TenantController::row).toList());
    }

    /** 新增租户 */
    @PostMapping("/save")
    public Result<String> save(@RequestBody Map<String, Object> body) {
        tenantService.saveTenant(entity(body));
        return Result.success("新增成功");
    }

    /** 更新租户 */
    @PutMapping("/update")
    public Result<String> update(@RequestBody Map<String, Object> body) {
        tenantService.saveTenant(entity(body));
        return Result.success("更新成功");
    }

    /** 启用 / 停用租户 */
    @PutMapping("/{id}/status")
    public Result<String> status(@PathVariable Long id, @RequestParam int status) {
        tenantService.updateStatus(id, status);
        return Result.success("状态已更新");
    }

    /** 删除租户 */
    @DeleteMapping("/delete/{id}")
    public Result<String> delete(@PathVariable Long id) {
        tenantService.deleteTenant(id);
        return Result.success("删除成功");
    }
}
