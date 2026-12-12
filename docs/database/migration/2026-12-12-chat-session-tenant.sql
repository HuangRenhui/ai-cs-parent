-- ============================================================
-- 迁移：2026-12-12 会话按租户隔离
-- 适用：已用旧版 init.sql 初始化的环境；全新建库直接用 init.sql，无需执行本脚本
-- 内容：
--   一、cs_chat_session：新增 tenant_code，存量行落到 default
--   二、新增排队查询索引 idx_tenant_queue
-- 执行前：请先备份会话表
--   mysqldump -t <db> cs_chat_session > chat_session_tenant.bak.sql
-- 幂等：可重复执行，已存在的列/索引会自动跳过
-- ============================================================

SET @db := DATABASE();

-- 1) 新增租户列（NOT NULL DEFAULT 'default'，存量行自动落到 default）
SET @sql := IF(
    (SELECT COUNT(*) FROM information_schema.COLUMNS
      WHERE TABLE_SCHEMA = @db AND TABLE_NAME = 'cs_chat_session' AND COLUMN_NAME = 'tenant_code') = 0,
    'ALTER TABLE `cs_chat_session` ADD COLUMN `tenant_code` VARCHAR(64) NOT NULL DEFAULT ''default'' COMMENT ''租户编码'' AFTER `session_id`',
    'DO 0');
PREPARE stmt FROM @sql;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

-- 2) 回填曾被显式写成空串/NULL 的行（DEFAULT 已覆盖缺省场景）
UPDATE `cs_chat_session` SET `tenant_code` = 'default'
 WHERE `tenant_code` IS NULL OR `tenant_code` = '';

-- 3) 排队查询索引：按租户 + 状态 + 类型 + 坐席筛选待补派会话
SET @sql := IF(
    (SELECT COUNT(*) FROM information_schema.STATISTICS
      WHERE TABLE_SCHEMA = @db AND TABLE_NAME = 'cs_chat_session' AND INDEX_NAME = 'idx_tenant_queue') = 0,
    'ALTER TABLE `cs_chat_session` ADD KEY `idx_tenant_queue` (`tenant_code`, `session_status`, `session_type`, `agent_id`)',
    'DO 0');
PREPARE stmt FROM @sql;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

-- 4) 存量数据归属：默认全部归入 default。
--    若旧库里会话实际分属多个租户，需按台账人工修正，例如：
--    UPDATE `cs_chat_session` SET `tenant_code` = 'tenantA' WHERE `session_id` LIKE 'ta-%';

-- 5) 校验示例
-- SELECT `tenant_code`, `session_status`, COUNT(*) AS cnt
--   FROM `cs_chat_session` GROUP BY `tenant_code`, `session_status`;
