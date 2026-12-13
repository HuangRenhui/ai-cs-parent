package com.ai.cs.base.service;

import com.ai.cs.base.entity.User;
import com.ai.cs.base.mapper.UserMapper;
import com.ai.cs.common.exception.BusinessException;
import com.ai.cs.common.util.JwtUtil;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.*;

/**
 * UserService 单元测试
 *
 * @author huangrenhui
 * @date 2026/7/20
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("UserService 单元测试")
class UserServiceTest {

    @Mock
    private UserMapper userMapper;

    private UserService userService;

    private User testUser;

    @BeforeAll
    static void initJwt() {
        JwtUtil.configure("unit-test-secret-0123456789abcdef", 86400000L, 7200000L, true);
    }

    @BeforeEach
    void setUp() {
        userService = new UserService();
        ReflectionTestUtils.setField(userService, "baseMapper", userMapper);

        testUser = new User();
        testUser.setId(1L);
        testUser.setUsername("admin");
        testUser.setRealName("管理员");
        testUser.setStatus(1);
        testUser.setDelFlag(0);
        // 现算哈希，避免夹具里的固定串与明文不一致
        testUser.setPassword(new BCryptPasswordEncoder().encode("123456"));
    }

    @Test
    @DisplayName("登录 - 用户不存在抛异常")
    void testLogin_UserNotFound() {
        doReturn(null).when(userMapper).selectOne(any(), anyBoolean());
        assertThrows(RuntimeException.class,
                () -> userService.login("admin", "123456", null));
    }

    @Test
    @DisplayName("登录 - 密码错误抛异常")
    void testLogin_WrongPassword() {
        doReturn(testUser).when(userMapper).selectOne(any(), anyBoolean());
        assertThrows(RuntimeException.class,
                () -> userService.login("admin", "wrong", null));
    }

    @Test
    @DisplayName("登录 - 非超管按租户校验并把租户写入令牌")
    void testLogin_TenantBoundAdmin() {
        doReturn(tenantUser("operator", "tenant-a")).when(userMapper).selectOne(any(), anyBoolean());
        when(userMapper.selectRolesByUserId(1L)).thenReturn(List.of("ADMIN"));
        when(userMapper.selectPermissionsByUserId(1L)).thenReturn(List.of("session:view"));
        when(userMapper.updateById(any(User.class))).thenReturn(1);

        com.ai.cs.common.dto.LoginDTO.Result result = userService.login("operator", "123456", "tenant-a");

        assertEquals("tenant-a", result.getTenantCode());
        assertEquals("tenant-a", JwtUtil.getTenantCode(result.getToken()));
    }

    @Test
    @DisplayName("登录 - 非超管租户不匹配时拒绝")
    void testLogin_TenantMismatchRejected() {
        doReturn(tenantUser("operator", "tenant-a")).when(userMapper).selectOne(any(), anyBoolean());
        when(userMapper.selectRolesByUserId(1L)).thenReturn(List.of("ADMIN"));
        when(userMapper.selectPermissionsByUserId(1L)).thenReturn(List.of("session:view"));

        assertThrows(BusinessException.class,
                () -> userService.login("operator", "123456", "tenant-b"));
    }

    @Test
    @DisplayName("登录 - 超管保留平台全量视角")
    void testLogin_SuperAdminKeepsPlatformView() {
        doReturn(testUser).when(userMapper).selectOne(any(), anyBoolean());
        when(userMapper.selectRolesByUserId(1L)).thenReturn(List.of("SUPER_ADMIN"));
        when(userMapper.selectPermissionsByUserId(1L)).thenReturn(List.of());
        when(userMapper.updateById(any(User.class))).thenReturn(1);

        com.ai.cs.common.dto.LoginDTO.Result result = userService.login("admin", "123456", "tenant-b");

        assertNull(result.getTenantCode());
        assertNull(JwtUtil.getTenantCode(result.getToken()));
    }

    private User tenantUser(String username, String tenantCode) {
        User user = new User();
        user.setId(1L);
        user.setUsername(username);
        user.setTenantCode(tenantCode);
        user.setRealName("运营管理员");
        user.setStatus(1);
        user.setDelFlag(0);
        user.setPassword(testUser.getPassword());
        return user;
    }

    @Test
    @DisplayName("获取当前用户信息 - 正常场景")
    void testGetCurrentUserInfo() {
        doReturn(testUser).when(userMapper).selectOne(any(), anyBoolean());
        User result = userService.getCurrentUserInfo(1L);
        assertNotNull(result);
        assertEquals("admin", result.getUsername());
    }

    @Test
    @DisplayName("创建用户 - 密码应被加密")
    void testCreateUser_PasswordEncrypted() {
        User newUser = new User();
        newUser.setUsername("test");
        newUser.setPassword("123456");
        when(userMapper.insert(any(User.class))).thenReturn(1);

        boolean result = userService.createUser(newUser);
        assertTrue(result);
        assertTrue(newUser.getPassword().startsWith("$2a$"));
    }

    @Test
    @DisplayName("更新用户 - 拒绝密文入参，避免已知哈希直接接管账号")
    void testUpdateUser_AlreadyEncrypted() {
        User updateUser = new User();
        updateUser.setId(1L);
        updateUser.setPassword("$2a$10$encrypted");

        // 密文入参必须拒绝：否则可提交攻击者已知明文对应的哈希直接接管账号
        assertThrows(com.ai.cs.common.exception.BusinessException.class,
                () -> userService.updateUser(updateUser));
        verify(userMapper, never()).updateById(any(User.class));
    }

    @Test
    @DisplayName("更新用户 - 密码留空表示不修改")
    void testUpdateUser_BlankPasswordKeepsUnchanged() {
        User updateUser = new User();
        updateUser.setId(1L);
        updateUser.setPassword("");
        when(userMapper.updateById(any(User.class))).thenReturn(1);

        assertTrue(userService.updateUser(updateUser));
        assertNull(updateUser.getPassword());
    }
}
