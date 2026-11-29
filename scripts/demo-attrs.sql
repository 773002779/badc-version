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
DELETE FROM subsystem_role WHERE subsystem_id = @subsys;
-- Every row these probe-only identities hold is probe data (including PRIMARY_OPS rows the create
-- path wrote on now-deleted PROBE-ATTRS-* systems); no FK cascades them.
DELETE FROM subsystem_role WHERE user_id IN ('attrs-primary', 'attrs-ops-master', 'attrs-creator');
-- Systems a failed probe run created: the create path inserts PRIMARY_OPS for the creator, so the
-- matrix rows must go before the subsystems (there is no FK to cascade them).
DELETE FROM subsystem_role WHERE subsystem_id IN
  (SELECT id FROM subsystem WHERE name LIKE 'PROBE-ATTRS-%');
DELETE FROM audit_log
 WHERE scope_unit_id = @unit OR scope_subsystem_id = @subsys OR object_id = '92001'
    OR scope_subsystem_id IN (SELECT id FROM subsystem WHERE name LIKE 'PROBE-ATTRS-%');
DELETE FROM subsystem WHERE id = @subsys;
DELETE FROM subsystem WHERE name LIKE 'PROBE-ATTRS-%';
DELETE FROM app_dict WHERE dict_type = 'BUSINESS_LINE' AND code IN ('SHOPPING', 'LEGACY');
DELETE FROM user_role WHERE user_id IN ('attrs-primary', 'attrs-ops-master', 'attrs-creator');
DELETE FROM user_scope WHERE user_id IN ('attrs-primary', 'attrs-ops-master', 'attrs-creator');
DELETE FROM app_user WHERE id IN ('attrs-primary', 'attrs-ops-master', 'attrs-creator');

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

-- 3. Probe identities:
--    * attrs-primary is the system's 主运维: the edit dialog must be reachable, while 级别 stays
--      read-only (level belongs to the 运维组长);
--    * attrs-ops-master is its 运维组长: the settings dictionary block needs dict:manage, which
--      since V39 is a duty-matrix OPS_MASTER point (ADMIN no longer holds it);
--    * attrs-creator is a platform OPS because since V40 creating a system needs system:create.
INSERT INTO app_user (id, name, status, created_at) VALUES
  ('attrs-primary', '属性探针主运维', 'ACTIVE', @now),
  ('attrs-ops-master', '属性探针运维组长', 'ACTIVE', @now),
  ('attrs-creator', '属性探针创建人', 'ACTIVE', @now);

INSERT INTO user_role (user_id, role) VALUES ('attrs-creator', 'OPS');

INSERT INTO user_scope (user_id, scope_type, scope_id) VALUES
  ('attrs-primary', 'ALL', 0),
  ('attrs-ops-master', 'ALL', 0),
  ('attrs-creator', 'ALL', 0);

INSERT INTO subsystem_role (subsystem_id, user_id, role, created_at) VALUES
  (@subsys, 'attrs-primary', 'PRIMARY_OPS', @now),
  (@subsys, 'attrs-ops-master', 'OPS_MASTER', @now);

-- 4. Business-line entries so the pickers offer a choice: one enabled (电商) and one disabled
--    (遗留业务线), which the settings page still lists with the 「已停用」 marker.
INSERT INTO app_dict (dict_type, code, label, sort, enabled, created_at, updated_at)
VALUES ('BUSINESS_LINE', 'SHOPPING', '电商', 1, 1, @now, @now),
       ('BUSINESS_LINE', 'LEGACY', '遗留业务线', 2, 0, @now, @now);

SELECT @subsys AS subsystem, @unit AS unit;
