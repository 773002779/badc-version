-- Dev-only demo state for the two-level release-window UI (scripts/verify-window-ui.mjs).
--
-- One probe subsystem (id 93001) with its own SUBSYSTEM window: Tuesday 22:00-23:00.
-- One probe unit (id 93002) that belongs to it and has NO UNIT override, so its effective
-- window is the inherited system window (inherited=true). The probe writes a Wednesday
-- 10:00-11:00 override through the UI and asserts the override then shadows the system rule.
--
-- A read-only user (window-viewer, role DEV, no window:manage) is seeded so the probe can
-- assert the detail page hides the save affordance for a non-manager.
--
-- Idempotent: every row is addressed by the fixed demo ids below, and the probe's finally
-- block deletes exactly these rows again.
--
-- Usage (PowerShell):
--   $env:MYSQL_PWD='root'
--   mysql --host=127.0.0.1 --user=root --database=release_pipeline --default-character-set=utf8mb4 `
--         --execute="source D:/develop/workspace/version-pipeline/scripts/demo-window.sql"

SET @subsys := 93001;
SET @unit := 93002;
SET @now := UTC_TIMESTAMP(3);

-- 1. Remove previous demo rows (window children -> window -> unit -> subsystem -> user).
DELETE FROM window_rule
 WHERE window_id IN (SELECT id FROM release_window WHERE scope = 'SUBSYSTEM' AND scope_id = @subsys);
DELETE FROM window_exception
 WHERE window_id IN (SELECT id FROM release_window WHERE scope = 'SUBSYSTEM' AND scope_id = @subsys);
DELETE FROM window_rule
 WHERE window_id IN (SELECT id FROM release_window WHERE scope = 'UNIT' AND scope_id = @unit);
DELETE FROM window_exception
 WHERE window_id IN (SELECT id FROM release_window WHERE scope = 'UNIT' AND scope_id = @unit);
DELETE FROM release_window
 WHERE (scope = 'SUBSYSTEM' AND scope_id = @subsys) OR (scope = 'UNIT' AND scope_id = @unit);
DELETE FROM subsystem_role WHERE subsystem_id = @subsys;
DELETE FROM deploy_unit WHERE id = @unit;
DELETE FROM subsystem WHERE id = @subsys;
DELETE FROM user_role WHERE user_id = 'window-viewer';
DELETE FROM user_scope WHERE user_id = 'window-viewer';
DELETE FROM app_user WHERE id = 'window-viewer';
DELETE FROM app_user WHERE id = 'probe-ops-master';

-- 2. The probe subsystem and its unit (the unit has no override on purpose).
INSERT INTO subsystem
  (id, name, owner_id, agent_id, status, description, git_url, coding_project,
   deploy_envs, business_line, level, created_at, updated_at)
VALUES
  (@subsys, 'DEMO-WINDOW-SYS', 'dev', NULL, 'ONLINE',
   '发版窗口探针数据：系统窗口周二 22:00-23:00，单元未设置覆盖', NULL, NULL,
   NULL, NULL, 'L3', @now, @now);

INSERT INTO deploy_unit
  (id, subsystem_id, name, type, du, owner_id, framework_template, branch_mode, status,
   description, module_path, deploy_type, image_type, image_name, module, tag,
   level, created_at, updated_at)
VALUES
  (@unit, @subsys, 'demo-window-api', 'UNIT', NULL, 'dev', NULL, 'STANDARD', 'ACTIVE',
   '未设置单元窗口，沿用所属系统窗口的探针单元', NULL, NULL, NULL, NULL,
   NULL, NULL, NULL, @now, @now);

-- 3. The system window and its one Tuesday rule.
INSERT INTO release_window (scope, scope_id, enabled, timezone, created_at, updated_at)
VALUES ('SUBSYSTEM', @subsys, 1, 'Asia/Shanghai', @now, @now);

SET @window := (SELECT id FROM release_window
                 WHERE scope = 'SUBSYSTEM' AND scope_id = @subsys);

INSERT INTO window_rule (window_id, day_of_week, start_time, end_time)
VALUES (@window, 2, '22:00:00', '23:00:00');

-- 4. A logged-in user without window:manage (role DEV), for the read-only assertion. The ALL
--    scope row only widens data visibility; permissions still come from the DEV role.
INSERT INTO app_user (id, name, status, created_at)
VALUES ('window-viewer', '窗口只读用户', 'ACTIVE', @now);
INSERT INTO user_role (user_id, role) VALUES ('window-viewer', 'DEV');
INSERT INTO user_scope (user_id, scope_type, scope_id) VALUES ('window-viewer', 'ALL', 0);

-- 5. The probe's write identity (V39): window:manage is a duty-matrix point of OPS_MASTER, not a
--    platform ADMIN point. The matrix row binds it to this probe subsystem (and therefore unit).
INSERT INTO app_user (id, name, status, created_at)
VALUES ('probe-ops-master', 'Probe Ops Master', 'ACTIVE', @now);
INSERT INTO subsystem_role (subsystem_id, user_id, role, created_at)
VALUES (@subsys, 'probe-ops-master', 'OPS_MASTER', @now);

SELECT @subsys AS subsystem, @unit AS unit, @window AS window_id;
