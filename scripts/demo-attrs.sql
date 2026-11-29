-- Dev-only demo state for the slice 4 attributes UI (scripts/verify-attrs-ui.mjs).
--
-- One probe subsystem (id 92001, level L2, deploy_envs 'ALI,TENCENT', business_line NULL)
-- with one probe unit (id 92001, own level L1), plus two BUSINESS_LINE dictionary entries:
-- ('SHOPPING', '电商', enabled) so the picker has an option beyond the migration seed, and
-- ('LEGACY', '遗留业务线', disabled) so the settings page can assert the 「已停用」 marker.
-- The unit starts with its OWN level L1: the probe first asserts that the detail page shows
-- L1, then clears the level in the edit dialog, saves, and asserts the page now falls back to
-- the subsystem's L2 with the 继承 copy (and the row's level column is NULL again).
--
-- Idempotent: every row is addressed by the fixed demo ids below, so the probe's finally
-- block deletes exactly these rows again.
--
-- Usage (PowerShell):
--   $env:MYSQL_PWD='root'
--   mysql --host=127.0.0.1 --user=root --database=release_pipeline --default-character-set=utf8mb4 `
--         --execute="source D:/develop/workspace/version-pipeline/scripts/demo-attrs.sql"

SET @subsys := 92001;
SET @unit := 92001;
SET @now := UTC_TIMESTAMP(3);

-- 1. Remove previous demo rows (the unit first, then the subsystem, then the dict entry).
DELETE FROM deploy_unit WHERE id = @unit;
DELETE FROM subsystem WHERE id = @subsys;
DELETE FROM app_dict WHERE dict_type = 'BUSINESS_LINE' AND code IN ('SHOPPING', 'LEGACY');

-- 2. The probe subsystem and its inheriting unit.
INSERT INTO subsystem
  (id, name, owner_id, agent_id, status, description, git_url, coding_project,
   deploy_envs, business_line, level, created_at, updated_at)
VALUES
  (@subsys, 'DEMO-ATTRS-SYS', 'dev', NULL, 'ACTIVE',
   '系统属性探针数据：环境 ALI+TENCENT / 业务线未设置 / 级别 L2', NULL, NULL,
   'ALI,TENCENT', NULL, 'L2', @now, @now);

INSERT INTO deploy_unit
  (id, subsystem_id, name, type, du, owner_id, framework_template, branch_mode, status,
   description, module_path, deploy_type, image_type, image_name, module, tag,
   level, created_at, updated_at)
VALUES
  (@unit, @subsys, 'demo-attrs-api', 'UNIT', NULL, 'dev', NULL, 'STANDARD', 'ACTIVE',
   '自有级别 L1 的探针单元（探针会清空 level 并断言回落到系统 L2）', NULL, NULL, NULL, NULL,
   NULL, NULL, 'L1', @now, @now);

-- 3. Business-line entries so the pickers offer a choice: one enabled (电商) and one disabled
--    (遗留业务线), which the settings page still lists with the 「已停用」 marker.
INSERT INTO app_dict (dict_type, code, label, sort, enabled, created_at, updated_at)
VALUES ('BUSINESS_LINE', 'SHOPPING', '电商', 1, 1, @now, @now),
       ('BUSINESS_LINE', 'LEGACY', '遗留业务线', 2, 0, @now, @now);

SELECT @subsys AS subsystem, @unit AS unit;
