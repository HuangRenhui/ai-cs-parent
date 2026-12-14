package com.ai.cs.base.service;

import com.ai.cs.base.entity.Tenant;
import com.ai.cs.base.mapper.TenantMapper;
import com.ai.cs.common.exception.BusinessException;
import com.ai.cs.common.result.PageResult;
import com.ai.cs.common.security.JwtContext;
import com.ai.cs.common.util.JwtUtil;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.util.List;

/**
 * 租户名录：平台级账号管理，租户级账号只读本租户。
 *
 * @author huangrenhui
 */
@Service
public class TenantService extends ServiceImpl<TenantMapper, Tenant> {

    /** 租户分页，支持编码/名称关键字 */
    public PageResult<Tenant> page(int pageNum, int pageSize, String keyword) {
        LambdaQueryWrapper<Tenant> wrapper = visibleWrapper();
        if (StringUtils.hasText(keyword)) {
            String kw = keyword.trim();
            wrapper.and(w -> w.like(Tenant::getTenantCode, kw).or().like(Tenant::getTenantName, kw));
        }
        wrapper.orderByAsc(Tenant::getId);
        Page<Tenant> page = this.page(new Page<>(pageNum, pageSize), wrapper);
        return PageResult.of(page.getRecords(), page.getTotal(), page.getCurrent(), page.getSize());
    }

    /** 下拉列表 */
    public List<Tenant> listVisible() {
        return this.list(visibleWrapper().orderByAsc(Tenant::getId));
    }

    /** 新增或更新租户 */
    public void saveTenant(Tenant tenant) {
        requirePlatformAdmin();
        if (tenant == null) {
            throw new BusinessException("租户信息不能为空");
        }
        String code = StringUtils.hasText(tenant.getTenantCode()) ? tenant.getTenantCode().trim() : null;
        String name = StringUtils.hasText(tenant.getTenantName()) ? tenant.getTenantName().trim() : null;
        if (code == null || name == null) {
            throw new BusinessException("租户编码和名称不能为空");
        }
        tenant.setTenantCode(code);
        tenant.setTenantName(name);
        if (tenant.getStatus() == null) {
            tenant.setStatus(1);
        }
        LambdaQueryWrapper<Tenant> check = new LambdaQueryWrapper<Tenant>().eq(Tenant::getTenantCode, code);
        if (tenant.getId() != null) {
            requireTenant(tenant.getId());
            check.ne(Tenant::getId, tenant.getId());
        }
        if (this.count(check) > 0) {
            throw new BusinessException("租户编码已存在");
        }
        if (tenant.getId() == null) {
            this.save(tenant);
        } else {
            tenant.setDelFlag(null);
            this.updateById(tenant);
        }
    }

    /** 启用或停用租户 */
    public void updateStatus(Long id, Integer status) {
        requirePlatformAdmin();
        Tenant tenant = requireTenant(id);
        tenant.setStatus(status == null ? 0 : status);
        this.updateById(tenant);
    }

    /** 逻辑删除租户 */
    public void deleteTenant(Long id) {
        requirePlatformAdmin();
        requireTenant(id);
        this.removeById(id);
    }

    private Tenant requireTenant(Long id) {
        Tenant tenant = id == null ? null : this.getById(id);
        if (tenant == null) {
            throw new BusinessException("租户不存在");
        }
        return tenant;
    }

    private LambdaQueryWrapper<Tenant> visibleWrapper() {
        LambdaQueryWrapper<Tenant> wrapper = new LambdaQueryWrapper<>();
        String tenant = JwtContext.getCurrentTenantCode();
        if (StringUtils.hasText(tenant) && !JwtContext.hasPermission(JwtUtil.WILDCARD_PERMISSION)) {
            wrapper.eq(Tenant::getTenantCode, tenant);
        }
        return wrapper;
    }

    /** 租户管理只允许平台级账号或超管，普通租户账号即使拿到接口也拒绝写入 */
    private void requirePlatformAdmin() {
        if (JwtContext.getCurrentTenantCode() == null) {
            return;
        }
        if (!JwtContext.hasPermission(JwtUtil.WILDCARD_PERMISSION)) {
            throw new BusinessException(403, "仅平台管理员可管理租户");
        }
    }
}
