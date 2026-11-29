-- Dev-only demo state for the system-workspace probe (scripts/verify-system-workspace-ui.mjs).
--
-- Two systems so the workspace's top-left switcher has a real second option:
--
--   WS-ALPHA (96001, level L2) with unit 96002, eight matrix rows, an active SUBSYSTEM freeze,
--   a seven-day release window and one DONE release order so the 概览 section renders window,
--   freeze and 最近发布 data;
--   WS-BETA  (96101, level L1) with unit 96102 and four matrix rows, so switching systems keeps
--   the section and reloads the workspace without a remount.
--
-- Probe identities (all have user_scope ALL so the list/workspace pages load):
--
--   ws-primary    PRIMARY_OPS on WS-ALPHA (+ WS-BETA), platform role OPS (system:create)
--   ws-dev-lead   DEV_LEAD on WS-ALPHA (+ WS-BETA), no platform role
--   ws-ops-master OPS_LEAD + OPS_MASTER on WS-ALPHA (+ WS-BETA), no platform role
--   ws-dev        DEV on WS-ALPHA (+ WS-BETA), no platform role
--   ws-other      PM on WS-ALPHA only, platform role DEV (no system:create)
--
-- The matrix rows intentionally leave PRODUCT / TEST / BACKUP_OPS empty on WS-ALPHA: the probe
-- asserts the full / self / read modes from capabilities, not from a fully filled matrix.
--
-- Idempotent: every row is addressed by the fixed ids/工号 below, and the probe's finally block
-- deletes exactly these rows again.
--
-- Usage (PowerShell):
--   $env:MYSQL_PWD='root'
--   mysql --host=127.0.0.1 --user=root --database=release_pipeline --default-character-set=utf8mb4 `
--         --execute="source D:/develop/workspace/version-pipeline/scripts/demo-workspace.sql"

SET @alpha := 96001;
SET @beta := 96101;
SET @alphaUnit := 96002;
SET @betaUnit := 96102;
SET @task := 96010;
SET @item := 96011;
SET @order := 96011;
SET @freeze := 96012;
SET @publish := 'PO-DEMO-WS-ALPHA';
SET @now := UTC_TIMESTAMP(3);

-- 1. Remove previous demo rows (window children -> window -> release evidence -> freeze ->
--    matrix -> units -> systems -> users).
DELETE FROM window_rule
 WHERE window_id IN (SELECT id FROM release_window
                      WHERE scope = 'SUBSYSTEM' AND scope_id IN (@alpha, @beta));
DELETE FROM window_exception
 WHERE window_id IN (SELECT id FROM release_window
                      WHERE scope = 'SUBSYSTEM' AND scope_id IN (@alpha, @beta));
DELETE FROM release_window
 WHERE scope = 'SUBSYSTEM' AND scope_id IN (@alpha, @beta);

DELETE FROM release_order WHERE id = @order OR publish_no = @publish;
DELETE FROM release_item WHERE id = @item;
DELETE FROM release_task WHERE id = @task;
DELETE FROM freeze_event WHERE id = @freeze OR reason = 'WS-DEMO-封板';
DELETE FROM audit_log
 WHERE scope_subsystem_id IN (@alpha, @beta) OR object_id IN ('96001', '96101');

DELETE FROM subsystem_role WHERE subsystem_id IN (@alpha, @beta);
DELETE FROM deploy_unit WHERE id IN (@alphaUnit, @betaUnit);
DELETE FROM subsystem WHERE id IN (@alpha, @beta);

DELETE FROM user_role WHERE user_id IN
  ('ws-primary', 'ws-dev-lead', 'ws-ops-master', 'ws-dev', 'ws-other');
DELETE FROM user_scope WHERE user_id IN
  ('ws-primary', 'ws-dev-lead', 'ws-ops-master', 'ws-dev', 'ws-other');
DELETE FROM app_user WHERE id IN
  ('ws-primary', 'ws-dev-lead', 'ws-ops-master', 'ws-dev', 'ws-other');

-- 2. The probe identities. ALL scope only widens data visibility; authority still comes from
--    the platform roles and the duty matrix. Only ws-primary holds system:create (OPS, V40).
INSERT INTO app_user (id, name, status, created_at)
VALUES
  ('ws-primary', '工作台主运维', 'ACTIVE', @now),
  ('ws-dev-lead', '工作台研发负责人', 'ACTIVE', @now),
  ('ws-ops-master', '工作台运维组长', 'ACTIVE', @now),
  ('ws-dev', '工作台研发', 'ACTIVE', @now),
  ('ws-other', '工作台其他成员', 'ACTIVE', @now);

INSERT INTO user_role (user_id, role) VALUES
  ('ws-primary', 'OPS'),
  ('ws-other', 'DEV');

INSERT INTO user_scope (user_id, scope_type, scope_id) VALUES
  ('ws-primary', 'ALL', 0),
  ('ws-dev-lead', 'ALL', 0),
  ('ws-ops-master', 'ALL', 0),
  ('ws-dev', 'ALL', 0),
  ('ws-other', 'ALL', 0);

-- 3. The two systems and their units.
INSERT INTO subsystem
  (id, name, owner_id, agent_id, status, description, git_url, coding_project,
   deploy_envs, business_line, level, created_at, updated_at)
VALUES
  (@alpha, 'WS-ALPHA', 'ws-primary', 'ws-dev-lead', 'ACTIVE',
   '系统工作台探针：概览含窗口/封板/最近发布，矩阵含主运维/研发负责人/运维组长', NULL, 'WS-ALPHA-CODING',
   'ALI,TENCENT', NULL, 'L2', @now, @now),
  (@beta, 'WS-BETA', 'ws-dev-lead', NULL, 'ACTIVE',
   '系统工作台探针：用于左上系统切换', NULL, 'WS-BETA-CODING',
   NULL, NULL, 'L1', @now, @now);

INSERT INTO deploy_unit
  (id, subsystem_id, name, type, du, owner_id, framework_template, branch_mode, status,
   description, module_path, deploy_type, image_type, image_name, module, tag,
   level, created_at, updated_at)
VALUES
  (@alphaUnit, @alpha, 'ws-alpha-api', 'UNIT', NULL, 'ws-primary', NULL, 'STANDARD', 'ACTIVE',
   '系统工作台探针单元', NULL, NULL, NULL, NULL, NULL, NULL, NULL, @now, @now),
  (@betaUnit, @beta, 'ws-beta-api', 'UNIT', NULL, 'ws-dev-lead', NULL, 'STANDARD', 'ACTIVE',
   '系统工作台探针单元（切换目标）', NULL, NULL, NULL, NULL, NULL, NULL, NULL, @now, @now);

-- 4. Matrix rows: the authority modes the probe asserts are derived from these rows plus the
--    backend's manager map, not from a fully filled matrix.
INSERT INTO subsystem_role (subsystem_id, user_id, role, created_at) VALUES
  (@alpha, 'ws-primary', 'PRIMARY_OPS', @now),
  (@alpha, 'ws-dev-lead', 'DEV_LEAD', @now),
  (@alpha, 'ws-dev', 'DEV', @now),
  (@alpha, 'ws-ops-master', 'OPS_LEAD', @now),
  (@alpha, 'ws-ops-master', 'OPS_MASTER', @now),
  (@alpha, 'ws-other', 'PM', @now),
  (@beta, 'ws-primary', 'PRIMARY_OPS', @now),
  (@beta, 'ws-dev-lead', 'DEV_LEAD', @now),
  (@beta, 'ws-dev', 'DEV', @now),
  (@beta, 'ws-ops-master', 'OPS_MASTER', @now);

-- 5. WS-ALPHA's release window (every weekday 00:00-23:59) so the overview's 发版窗口 renders
--    a configured window regardless of when the probe runs.
INSERT INTO release_window (scope, scope_id, enabled, timezone, created_at, updated_at)
VALUES ('SUBSYSTEM', @alpha, 1, 'Asia/Shanghai', @now, @now);

SET @window := (SELECT id FROM release_window
                 WHERE scope = 'SUBSYSTEM' AND scope_id = @alpha);

INSERT INTO window_rule (window_id, day_of_week, start_time, end_time) VALUES
  (@window, 1, '00:00:00', '23:59:00'),
  (@window, 2, '00:00:00', '23:59:00'),
  (@window, 3, '00:00:00', '23:59:00'),
  (@window, 4, '00:00:00', '23:59:00'),
  (@window, 5, '00:00:00', '23:59:00'),
  (@window, 6, '00:00:00', '23:59:00'),
  (@window, 7, '00:00:00', '23:59:00');

-- 6. An active freeze on WS-ALPHA so the overview's 生效封板 renders a 本系统 tag.
INSERT INTO freeze_event
  (id, scope, subsystem_id, reason, impact, initiator_id, start_at, end_at, status,
   released_by, released_at, created_at)
VALUES
  (@freeze, 'SUBSYSTEM', @alpha, 'WS-DEMO-封板', '探针封板：概览需展示生效中的封板', 'ws-ops-master',
   @now - INTERVAL 1 HOUR, @now + INTERVAL 1 DAY, 'ACTIVE', NULL, NULL, @now);

-- 7. One DONE release order on WS-ALPHA so 最近发布 lists a real row (publish number + CRID).
INSERT INTO release_task
  (id, subsystem_id, name, creator, purpose, plan_finish_date, status, created_at, updated_at)
VALUES
  (@task, @alpha, 'WS-DEMO-TASK', 'ws-primary', '系统工作台概览探针任务',
   CURDATE() + INTERVAL 7 DAY, 'ACTIVE', @now - INTERVAL 3 HOUR, @now - INTERVAL 3 HOUR);

INSERT INTO release_item
  (id, task_id, crid, type, unit_id, build_plan_id, source_branch, module_path, version,
   plan_release_date, status, gate_status, test_status, base_commit, last_test_pass_by,
   last_test_pass_at, test_fail_reason, row_version, created_at, updated_at)
VALUES
  (@item, @task, 'CR-DEMO-WS-ALPHA', 'UNIT', @alphaUnit, 'ws-demo-build', 'release/ws-demo',
   NULL, 'V1.0.0-ws-demo', CURDATE(), 'DONE', 'CHECK_PASS', 'TEST_PASS', NULL, 'ws-dev',
   @now - INTERVAL 4 HOUR, NULL, 0, @now - INTERVAL 3 HOUR, @now - INTERVAL 2 HOUR);

INSERT INTO release_order
  (id, publish_no, item_id, oa_ticket_no, planned_release_time, window_result, deadline_at,
   status, row_version, created_at, executed_by)
VALUES
  (@order, @publish, @item, NULL, @now - INTERVAL 2 HOUR, 'IN', NULL, 'DONE', 0,
   @now - INTERVAL 2 HOUR, 'ws-primary');

SELECT @alpha AS alpha, @beta AS beta, @window AS window_id, @publish AS publish_no;
