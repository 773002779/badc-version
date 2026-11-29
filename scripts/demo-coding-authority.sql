-- Dev-only demo state for the "CODING project is the sole authority" probe
-- (scripts/verify-coding-project-ui.mjs).
--
-- One probe subsystem (id 94001) with coding_project = NULL and one probe unit (id 94002)
-- that belongs to it. Opening the unit detail makes the page query the unit's CODING jobs:
-- with an unbound system the API answers 40000/「请先在系统上绑定 CODING 项目」. The probe then
-- binds coding_project = 'proj-x' and asserts the failure is no longer the binding error
-- (this dev database has no real CODING connection, so the engine-unavailable path answers
-- 50001 instead — the established local expectation).
--
-- Idempotent: every row is addressed by the fixed demo ids below, and the probe's finally
-- block deletes exactly these rows again.
--
-- Usage (PowerShell):
--   $env:MYSQL_PWD='root'
--   mysql --host=127.0.0.1 --user=root --database=release_pipeline --default-character-set=utf8mb4 `
--         --execute="source D:/develop/workspace/version-pipeline/scripts/demo-coding-authority.sql"

SET @subsys := 94001;
SET @unit := 94002;
SET @now := UTC_TIMESTAMP(3);

-- 1. Remove previous demo rows (task bindings -> override -> unit -> subsystem).
DELETE FROM coding_task_binding WHERE unit_id = @unit;
DELETE FROM coding_conn WHERE scope = 'SUBSYSTEM' AND subsystem_id = @subsys;
DELETE FROM deploy_unit WHERE id = @unit;
DELETE FROM subsystem WHERE id = @subsys;

-- 2. The probe subsystem (deliberately unbound) and its unit.
INSERT INTO subsystem
  (id, name, owner_id, agent_id, status, description, git_url, coding_project,
   deploy_envs, business_line, level, created_at, updated_at)
VALUES
  (@subsys, 'DEMO-CODING-AUTH-SYS', 'dev', NULL, 'ACTIVE',
   'CODING 项目权威探针：系统初始未绑定 CODING 项目', NULL, NULL,
   NULL, NULL, 'L3', @now, @now);

INSERT INTO deploy_unit
  (id, subsystem_id, name, type, du, owner_id, framework_template, branch_mode, status,
   description, module_path, deploy_type, image_type, image_name, module, tag,
   level, created_at, updated_at)
VALUES
  (@unit, @subsys, 'demo-coding-auth-api', 'UNIT', NULL, 'dev', NULL, 'STANDARD', 'ACTIVE',
   '项目权威探针单元：任务候选查询只认所属系统的 CODING 项目', NULL, NULL, NULL, NULL,
   NULL, NULL, NULL, @now, @now);

SELECT @subsys AS subsystem, @unit AS unit;
