-- Dev-only demo state for the 职责矩阵 probe (scripts/verify-matrix-ui.mjs).
--
-- One probe subsystem (id 95001) with one unit (id 95002) and eight of the nine roles filled
-- (BACKUP_OPS deliberately empty). The matrix is the permission source, so the probe uses the
-- platform admin `dev` (setting:manage) for the maintenance save and a seeded read-only
-- user for the read-only path:
--
--   PM          -> mx-pm
--   PRODUCT     -> mx-product
--   DEV_LEAD    -> mx-dev-lead
--   DEV         -> mx-dev          (+ mx-dev-2 added through the UI by the probe)
--   TEST        -> mx-test
--   OPS_LEAD    -> mx-ops-lead
--   OPS_MASTER  -> mx-ops-master
--   PRIMARY_OPS -> mx-primary      (+ mx-primary-2 selected by the probe to trigger 40002)
--   BACKUP_OPS  -> (empty)
--
-- It also seeds one minimal release order (PO-DEMO-MATRIX) whose item passes both gates
-- (GATE_PENDING + seven PASS gate_check rows + TEST_PASS), so POST /submit-prod reaches the
-- nine-role completeness gate and answers 40000 naming 备运维. Seed ids are fixed and the
-- probe's finally block deletes exactly these rows again.
--
-- Idempotent: every row is addressed by the fixed ids/工号 below.
--
-- Usage (PowerShell):
--   $env:MYSQL_PWD='root'
--   mysql --host=127.0.0.1 --user=root --database=release_pipeline --default-character-set=utf8mb4 `
--         --execute="source D:/develop/workspace/version-pipeline/scripts/demo-matrix.sql"

SET @subsys := 95001;
SET @unit := 95002;
SET @task := 95010;
SET @item := 95011;
SET @order := 95011;
SET @publish := 'PO-DEMO-MATRIX';
SET @now := UTC_TIMESTAMP(3);

-- 1. Remove previous demo rows (children first; the audit rows of the probe's own matrix saves
--    stay behind because the table is append-only in normal operation, so delete them here too).
DELETE FROM audit_log WHERE scope_subsystem_id = @subsys OR object_id = '95001';
DELETE FROM notification WHERE object_type = 'SUBSYSTEM' AND object_id = '95001';
DELETE FROM approval WHERE order_id = @order;
DELETE FROM admission_snapshot WHERE item_id = @item;
DELETE FROM pipeline_instance WHERE order_id = @order;
DELETE FROM gate_check WHERE item_id = @item;
DELETE FROM release_order WHERE id = @order;
DELETE FROM release_item WHERE id = @item;
DELETE FROM release_task WHERE id = @task;
DELETE FROM subsystem_role WHERE subsystem_id = @subsys;
DELETE FROM deploy_unit WHERE id = @unit;
DELETE FROM subsystem WHERE id = @subsys;
DELETE FROM user_role WHERE user_id IN
  ('mx-pm', 'mx-product', 'mx-dev-lead', 'mx-dev', 'mx-dev-2', 'mx-test',
   'mx-ops-lead', 'mx-ops-master', 'mx-primary', 'mx-primary-2', 'mx-viewer');
DELETE FROM user_scope WHERE user_id IN
  ('mx-pm', 'mx-product', 'mx-dev-lead', 'mx-dev', 'mx-dev-2', 'mx-test',
   'mx-ops-lead', 'mx-ops-master', 'mx-primary', 'mx-primary-2', 'mx-viewer');
DELETE FROM app_user WHERE id IN
  ('mx-pm', 'mx-product', 'mx-dev-lead', 'mx-dev', 'mx-dev-2', 'mx-test',
   'mx-ops-lead', 'mx-ops-master', 'mx-primary', 'mx-primary-2', 'mx-viewer');

-- 2. The demo people (inactive members are not assignable; all are ACTIVE here).
INSERT INTO app_user (id, name, status, created_at)
VALUES
  ('mx-pm', '矩阵项管', 'ACTIVE', @now),
  ('mx-product', '矩阵产品', 'ACTIVE', @now),
  ('mx-dev-lead', '矩阵研发负责人', 'ACTIVE', @now),
  ('mx-dev', '矩阵研发', 'ACTIVE', @now),
  ('mx-dev-2', '矩阵研发二', 'ACTIVE', @now),
  ('mx-test', '矩阵测试', 'ACTIVE', @now),
  ('mx-ops-lead', '矩阵运维部门经理', 'ACTIVE', @now),
  ('mx-ops-master', '矩阵运维组长', 'ACTIVE', @now),
  ('mx-primary', '矩阵主运维', 'ACTIVE', @now),
  ('mx-primary-2', '矩阵主运维二', 'ACTIVE', @now),
  ('mx-viewer', '矩阵只读', 'ACTIVE', @now);

-- The read-only viewer: a UNIT scope reaches the subsystem (and its matrix) but carries no
-- setting:manage, so the detail block renders without the 维护矩阵 link.
INSERT INTO user_role (user_id, role) VALUES ('mx-viewer', 'DEV');
INSERT INTO user_scope (user_id, scope_type, scope_id) VALUES ('mx-viewer', 'UNIT', @unit);

-- 3. The probe subsystem and its unit.
INSERT INTO subsystem
  (id, name, owner_id, agent_id, status, description, git_url, coding_project,
   deploy_envs, business_line, level, created_at, updated_at)
VALUES
  (@subsys, 'DEMO-MATRIX-SYS', 'dev', NULL, 'ONLINE',
   '职责矩阵探针：八角色已配，主运维 1 人，备运维故意留空', NULL, NULL,
   NULL, NULL, 'L3', @now, @now);

INSERT INTO deploy_unit
  (id, subsystem_id, name, type, du, owner_id, framework_template, branch_mode, status,
   description, module_path, deploy_type, image_type, image_name, module, tag,
   level, created_at, updated_at)
VALUES
  (@unit, @subsys, 'demo-matrix-api', 'UNIT', NULL, 'dev', NULL, 'STANDARD', 'ACTIVE',
   '职责矩阵探针单元', NULL, NULL, NULL, NULL,
   NULL, NULL, NULL, @now, @now);

-- 4. Eight of the nine roles (BACKUP_OPS stays empty for the completeness assertion).
INSERT INTO subsystem_role (subsystem_id, user_id, role, created_at)
VALUES
  (@subsys, 'mx-pm', 'PM', @now),
  (@subsys, 'mx-product', 'PRODUCT', @now),
  (@subsys, 'mx-dev-lead', 'DEV_LEAD', @now),
  (@subsys, 'mx-dev', 'DEV', @now),
  (@subsys, 'mx-test', 'TEST', @now),
  (@subsys, 'mx-ops-lead', 'OPS_LEAD', @now),
  (@subsys, 'mx-ops-master', 'OPS_MASTER', @now),
  (@subsys, 'mx-primary', 'PRIMARY_OPS', @now);

-- 5. A minimal release that passes admission (both gates + OA + planned time) but fails the
--    nine-role completeness gate. The seven PASS check rows are what AdmissionService's
--    GateService.view reads; the item itself carries TEST_PASS.
INSERT INTO release_task
  (id, subsystem_id, name, creator, purpose, plan_finish_date, status, created_at, updated_at)
VALUES
  (@task, @subsys, 'DEMO-MATRIX-TASK', 'dev', '职责矩阵完备性探针任务',
   CURDATE() + INTERVAL 7 DAY, 'ACTIVE', @now, @now);

INSERT INTO release_item
  (id, task_id, crid, type, unit_id, build_plan_id, source_branch, module_path, version,
   plan_release_date, status, gate_status, test_status, base_commit, last_test_pass_by,
   last_test_pass_at, test_fail_reason, row_version, created_at, updated_at)
VALUES
  (@item, @task, 'CR-DEMO-MATRIX', 'UNIT', @unit, 'demo-build', 'release/demo-matrix', NULL,
   'V0.0.1-demo-matrix', CURDATE(), 'GATE_PENDING', 'CHECK_PASS', 'TEST_PASS', NULL, 'mx-test',
   @now - INTERVAL 30 MINUTE, NULL, 0, @now - INTERVAL 1 HOUR, @now - INTERVAL 30 MINUTE);

INSERT INTO release_order
  (id, publish_no, item_id, oa_ticket_no, planned_release_time, window_result, deadline_at,
   status, row_version, created_at)
VALUES
  (@order, @publish, @item, NULL, NULL, NULL, NULL, 'INIT', 0, @now - INTERVAL 1 HOUR);

INSERT INTO gate_check
  (item_id, order_id, instance_id, check_kind, stage, status, severity, issues,
   scanned_object, external_id, report_url, summary, attempt, started_at, finished_at,
   duration_ms, deadline_at, created_at, updated_at)
VALUES
  (@item, @order, NULL, 'SONAR', 'IMAGE', 'PASS', 'NONE', 0, NULL, 'demo-matrix-sonar', NULL,
   'demo pass', 1, @now - INTERVAL 50 MINUTE, @now - INTERVAL 46 MINUTE, 240000, NULL,
   @now - INTERVAL 50 MINUTE, @now - INTERVAL 46 MINUTE),
  (@item, @order, NULL, 'COMPONENT_VULN', 'IMAGE', 'PASS', 'NONE', 0, NULL,
   'demo-matrix-sca', NULL, 'demo pass', 1, @now - INTERVAL 49 MINUTE,
   @now - INTERVAL 47 MINUTE, 120000, NULL, @now - INTERVAL 49 MINUTE,
   @now - INTERVAL 47 MINUTE),
  (@item, @order, NULL, 'ARCHITECTURE', 'IMAGE', 'PASS', 'NONE', 0, NULL,
   'demo-matrix-arch', NULL, 'demo pass', 1, @now - INTERVAL 48 MINUTE,
   @now - INTERVAL 47 MINUTE, 60000, NULL, @now - INTERVAL 48 MINUTE,
   @now - INTERVAL 47 MINUTE),
  (@item, @order, NULL, 'VERSION_DEFECT', 'IMAGE', 'PASS', 'NONE', 0, NULL,
   'demo-matrix-defect', NULL, 'demo pass', 1, @now - INTERVAL 48 MINUTE,
   @now - INTERVAL 46 MINUTE, 45000, NULL, @now - INTERVAL 48 MINUTE,
   @now - INTERVAL 46 MINUTE),
  (@item, @order, NULL, 'SECURITY_DYNAMIC', 'ENV', 'PASS', 'NONE', 0, 'demo-matrix-sit',
   'demo-matrix-dast', NULL, 'demo pass', 1, @now - INTERVAL 40 MINUTE,
   @now - INTERVAL 33 MINUTE, 420000, NULL, @now - INTERVAL 40 MINUTE,
   @now - INTERVAL 33 MINUTE),
  (@item, @order, NULL, 'AUTO_TEST', 'ENV', 'PASS', 'NONE', 0, 'demo-matrix-sit',
   'demo-matrix-autotest', NULL, 'demo pass', 1, @now - INTERVAL 40 MINUTE,
   @now - INTERVAL 31 MINUTE, 540000, NULL, @now - INTERVAL 40 MINUTE,
   @now - INTERVAL 31 MINUTE),
  (@item, @order, NULL, 'DB_NORM', 'ENV', 'PASS', 'NONE', 0, 'demo-matrix-sit',
   'demo-matrix-dbnorm', NULL, 'demo pass', 1, @now - INTERVAL 39 MINUTE,
   @now - INTERVAL 35 MINUTE, 180000, NULL, @now - INTERVAL 39 MINUTE,
   @now - INTERVAL 35 MINUTE);

SELECT @subsys AS subsystem, @unit AS unit, @item AS item, @publish AS publish_no;
