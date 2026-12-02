-- Dev-only demo state for the system-lifecycle and unit-tab probes
-- (scripts/verify-lifecycle-ui.mjs, scripts/verify-unit-tabs-ui.mjs).
--
-- Three systems, one per lifecycle state, each with one unit:
--
--   98001 LC-DRAFT   (DRAFT)   unit 98011  release PO-LC-DRAFT with an out-of-window
--                                          order, an active freeze, failing checks and a
--                                          PENDING pipeline (also the unit-delete conflict)
--   98002 LC-ONLINE  (ONLINE)  unit 98012  no in-flight work, so 运维组长 can take it offline
--   98003 LC-OFFLINE (OFFLINE) unit 98013  one blocking change item, proving the freeze
--
-- Probe identities (all have user_scope ALL so the list/workspace/unit pages load):
--
--   lc-primary  PRIMARY_OPS on 98001 and 98003         (主运维: can online, manages units)
--   lc-master   OPS_MASTER on 98002 and 98003          (运维组长: can offline, edits base info)
--   lc-dev      DEV on 98001                           (a plain matrix member/read-only)
--   lc-admin    platform ADMIN, no matrix row          (must not see unit edit/delete)
--
-- The ids deliberately sit in the 98001-98003 range and cannot collide with
-- demo-roles.sql (97001/97002) or the earlier demo scripts (92xxx-96xxx).
--
-- Idempotent: every row is addressed by a fixed id / employee id below, and both probes'
-- finally blocks delete exactly these rows again.
--
-- Usage (PowerShell):
--   $env:MYSQL_PWD='root'
--   mysql --host=127.0.0.1 --user=root --database=release_pipeline --default-character-set=utf8mb4 `
--         --execute="source D:/develop/workspace/version-pipeline/scripts/demo-lifecycle.sql"

SET @draft := 98001;
SET @online := 98002;
SET @offline := 98003;
SET @draftUnit := 98011;
SET @onlineUnit := 98012;
SET @offlineUnit := 98013;
SET @task := 98021;
SET @item := 98022;
SET @order := 98023;
SET @instance := 98024;
SET @freeze := 98025;
SET @offlineTask := 98032;
SET @offlineItem := 98033;
SET @publish := 'PO-LC-DRAFT';
SET @now := UTC_TIMESTAMP(3);

-- 1. Remove previous demo rows (children -> parents -> people).
DELETE FROM window_rule
 WHERE window_id IN (SELECT id FROM release_window
                      WHERE scope = 'SUBSYSTEM' AND scope_id IN (@draft, @online, @offline));
DELETE FROM window_exception
 WHERE window_id IN (SELECT id FROM release_window
                      WHERE scope = 'SUBSYSTEM' AND scope_id IN (@draft, @online, @offline));
DELETE FROM release_window
 WHERE scope = 'SUBSYSTEM' AND scope_id IN (@draft, @online, @offline);

DELETE FROM approval WHERE order_id = @order;
DELETE FROM admission_snapshot WHERE order_id = @order OR item_id IN (@item, @offlineItem);
DELETE FROM pipeline_node WHERE instance_id = @instance;
DELETE FROM pipeline_instance WHERE id = @instance OR order_id = @order;
DELETE FROM gate_check WHERE item_id IN (@item, @offlineItem);
DELETE FROM release_order WHERE id = @order OR publish_no = @publish;
DELETE FROM release_item WHERE id IN (@item, @offlineItem);
DELETE FROM release_task WHERE id IN (@task, @offlineTask);
DELETE FROM freeze_event WHERE id = @freeze OR reason = 'LC-DEMO-封板';
DELETE FROM notification WHERE object_type = 'SUBSYSTEM' AND object_id IN ('98001', '98002', '98003');
DELETE FROM audit_log
 WHERE scope_subsystem_id IN (@draft, @online, @offline)
    OR scope_unit_id IN (@draftUnit, @onlineUnit, @offlineUnit)
    OR object_id IN ('98001', '98002', '98003', '98011', '98012', '98013');

DELETE FROM subsystem_role WHERE subsystem_id IN (@draft, @online, @offline);
DELETE FROM deploy_unit WHERE id IN (@draftUnit, @onlineUnit, @offlineUnit);
DELETE FROM subsystem WHERE id IN (@draft, @online, @offline);
DELETE FROM user_role WHERE user_id IN ('lc-primary', 'lc-master', 'lc-dev', 'lc-admin');
DELETE FROM user_scope WHERE user_id IN ('lc-primary', 'lc-master', 'lc-dev', 'lc-admin');
DELETE FROM app_user WHERE id IN ('lc-primary', 'lc-master', 'lc-dev', 'lc-admin');

-- 2. Probe people. Only lc-admin carries a platform role (ADMIN, which no longer manages units).
INSERT INTO app_user (id, name, status, created_at)
VALUES
  ('lc-primary', '生命周期主运维', 'ACTIVE', @now),
  ('lc-master', '生命周期运维组长', 'ACTIVE', @now),
  ('lc-dev', '生命周期研发', 'ACTIVE', @now),
  ('lc-admin', '生命周期管理员', 'ACTIVE', @now);

INSERT INTO user_role (user_id, role) VALUES ('lc-admin', 'ADMIN');

INSERT INTO user_scope (user_id, scope_type, scope_id) VALUES
  ('lc-primary', 'ALL', 0),
  ('lc-master', 'ALL', 0),
  ('lc-dev', 'ALL', 0),
  ('lc-admin', 'ALL', 0);

-- 3. The three systems and their units.
INSERT INTO subsystem
  (id, name, owner_id, agent_id, status, description, git_url, coding_project,
   deploy_envs, business_line, level, created_at, updated_at)
VALUES
  (@draft, 'LC-DRAFT', 'lc-primary', 'lc-dev', 'DRAFT',
   '生命周期探针：未上线，窗口外/封板/失败检查只提示', NULL, 'LC-DRAFT-CODING',
   'ALI', NULL, 'L2', @now, @now),
  (@online, 'LC-ONLINE', 'lc-master', NULL, 'ONLINE',
   '生命周期探针：已上线，无在途流水线，可由运维组长下线', NULL, 'LC-ONLINE-CODING',
   'ALI', NULL, 'L2', @now, @now),
  (@offline, 'LC-OFFLINE', 'lc-primary', NULL, 'OFFLINE',
   '生命周期探针：已下线终态，含阻塞变更项', NULL, 'LC-OFFLINE-CODING',
   'ALI', NULL, 'L2', @now, @now);

INSERT INTO deploy_unit
  (id, subsystem_id, name, type, du, owner_id, framework_template, branch_mode, status,
   description, module_path, deploy_type, image_type, image_name, module, tag,
   level, created_at, updated_at)
VALUES
  (@draftUnit, @draft, 'lc-draft-api', 'UNIT', NULL, 'lc-primary', NULL, 'STANDARD', 'ACTIVE',
   '未上线系统的探针单元：有在途流水线，删除应冲突', NULL, NULL, NULL, NULL,
   NULL, NULL, NULL, @now, @now),
  (@onlineUnit, @online, 'lc-online-api', 'UNIT', NULL, 'lc-master', NULL, 'STANDARD', 'ACTIVE',
   '已上线系统的探针单元（无在途，可下线）', NULL, NULL, NULL, NULL,
   NULL, NULL, NULL, @now, @now),
  (@offlineUnit, @offline, 'lc-offline-api', 'UNIT', NULL, 'lc-primary', NULL, 'STANDARD', 'ACTIVE',
   '已下线系统的探针单元：单元页只读', NULL, NULL, NULL, NULL,
   NULL, NULL, NULL, @now, @now);

-- 4. Matrix rows drive the lifecycle capabilities. lc-admin has none on purpose.
INSERT INTO subsystem_role (subsystem_id, user_id, role, created_at) VALUES
  (@draft, 'lc-primary', 'PRIMARY_OPS', @now),
  (@draft, 'lc-dev', 'DEV', @now),
  (@online, 'lc-master', 'OPS_MASTER', @now),
  (@offline, 'lc-primary', 'PRIMARY_OPS', @now),
  (@offline, 'lc-master', 'OPS_MASTER', @now);

-- 5. The DRAFT release: out-of-window (narrow Monday rule), an active freeze, a failing
--    check pair and a PENDING pipeline, so the release page shows real blocking facts next
--    to the advisory banner, and the unit delete guard has an in-flight pipeline to report.
INSERT INTO release_window (scope, scope_id, enabled, timezone, created_at, updated_at)
VALUES ('SUBSYSTEM', @draft, 1, 'Asia/Shanghai', @now, @now);

SET @window := (SELECT id FROM release_window
                 WHERE scope = 'SUBSYSTEM' AND scope_id = @draft);

INSERT INTO window_rule (window_id, day_of_week, start_time, end_time)
VALUES (@window, 1, '00:00:00', '00:01:00');

INSERT INTO freeze_event
  (id, scope, subsystem_id, reason, impact, initiator_id, start_at, end_at, status,
   released_by, released_at, created_at)
VALUES
  (@freeze, 'SUBSYSTEM', @draft, 'LC-DEMO-封板', '生命周期探针：未上线封板只提示', 'lc-master',
   @now - INTERVAL 1 HOUR, @now + INTERVAL 1 DAY, 'ACTIVE', NULL, NULL, @now);

INSERT INTO release_task
  (id, subsystem_id, name, creator, purpose, plan_finish_date, status, created_at, updated_at)
VALUES
  (@task, @draft, 'LC-DRAFT-TASK', 'lc-primary', '生命周期探针：未上线提示', CURDATE() + INTERVAL 7 DAY,
   'ACTIVE', @now - INTERVAL 2 HOUR, @now - INTERVAL 2 HOUR);

INSERT INTO release_item
  (id, task_id, crid, type, unit_id, build_plan_id, source_branch, module_path, version,
   plan_release_date, status, gate_status, test_status, base_commit, last_test_pass_by,
   last_test_pass_at, test_fail_reason, row_version, created_at, updated_at)
VALUES
  (@item, @task, 'CR-LC-DRAFT', 'UNIT', @draftUnit, 'lc-draft-build', 'release/lc-draft', NULL,
   'V0.0.1-lc-draft', CURDATE(), 'GATE_PENDING', 'CHECK_FAIL', 'TEST_FAIL', NULL, NULL, NULL,
   '探针构造的测试失败，未上线时只提示', 0, @now - INTERVAL 2 HOUR, @now - INTERVAL 90 MINUTE);

INSERT INTO release_order
  (id, publish_no, item_id, oa_ticket_no, planned_release_time, window_result, deadline_at,
   status, row_version, created_at, executed_by)
VALUES
  (@order, @publish, @item, 'OA-LC-DRAFT', @now - INTERVAL 30 MINUTE, 'OUT', NULL, 'INIT', 0,
   @now - INTERVAL 1 HOUR, NULL);

INSERT INTO pipeline_instance
  (id, order_id, pipeline_no, exec_type, trigger_type, current_node, status, status_reason,
   image_digest, commit_sha, start_at, end_at, created_at, test_ready_at, paused_at,
   item_id, unit_id, requested_by)
VALUES
  (@instance, @order, 'PL-LC-DRAFT', 'ONLINE', 'INITIAL', 'BUILD', 'PENDING',
   '生命周期探针：在途流水线用于单元删除冲突', NULL, NULL, NULL, NULL, @now - INTERVAL 1 HOUR,
   NULL, NULL, @item, @draftUnit, 'lc-primary');

INSERT INTO pipeline_node (instance_id, node_type, seq_no, status, started_at, finished_at)
VALUES (@instance, 'BUILD', 1, 'PENDING', NULL, NULL);

INSERT INTO gate_check
  (item_id, order_id, instance_id, check_kind, stage, status, severity, issues,
   scanned_object, external_id, report_url, summary, attempt, started_at, finished_at,
   duration_ms, deadline_at, created_at, updated_at)
VALUES
  (@item, @order, @instance, 'SONAR', 'IMAGE', 'FAIL', 'BLOCKER', 3, NULL, 'lc-draft-sonar',
   NULL, '探针构造的 Sonar 失败', 1, @now - INTERVAL 50 MINUTE, @now - INTERVAL 49 MINUTE,
   60000, NULL, @now - INTERVAL 50 MINUTE, @now - INTERVAL 49 MINUTE),
  (@item, @order, @instance, 'SECURITY_DYNAMIC', 'ENV', 'FAIL', 'BLOCKER', 2, 'lc-draft-sit',
   'lc-draft-dast', NULL, '探针构造的安全检查失败', 1, @now - INTERVAL 48 MINUTE,
   @now - INTERVAL 47 MINUTE, 60000, NULL, @now - INTERVAL 48 MINUTE,
   @now - INTERVAL 47 MINUTE);

INSERT INTO admission_snapshot
  (order_id, item_id, submitted_by, planned_release_time, in_window, window_id, frozen,
   freeze_ids, max_severity, check_conclusion, waiver_ids, test_conclusion, test_pass_by,
   oa_ticket_no, image_digest, chain_json, created_at, advisory)
VALUES
  (@order, @item, 'lc-primary', @now - INTERVAL 30 MINUTE, 0, @window, 1,
   JSON_ARRAY(@freeze), 'BLOCKER', 'CHECK_FAIL', '[]', 'TEST_FAIL', NULL,
   'OA-LC-DRAFT', NULL, '[]', @now - INTERVAL 30 MINUTE, 1);

-- 6. The OFFLINE system's blocking change item (never ends, so the system is not "clean").
INSERT INTO release_task
  (id, subsystem_id, name, creator, purpose, plan_finish_date, status, created_at, updated_at)
VALUES
  (@offlineTask, @offline, 'LC-OFFLINE-TASK', 'lc-primary', '生命周期探针：下线冻结',
   CURDATE() + INTERVAL 7 DAY, 'ACTIVE', @now - INTERVAL 3 HOUR, @now - INTERVAL 3 HOUR);

INSERT INTO release_item
  (id, task_id, crid, type, unit_id, build_plan_id, source_branch, module_path, version,
   plan_release_date, status, gate_status, test_status, base_commit, last_test_pass_by,
   last_test_pass_at, test_fail_reason, row_version, created_at, updated_at)
VALUES
  (@offlineItem, @offlineTask, 'CR-LC-OFFLINE', 'UNIT', @offlineUnit, 'lc-offline-build',
   'release/lc-offline', NULL, 'V0.0.1-lc-offline', CURDATE(), 'GATE_PENDING', 'CHECK_PENDING',
   'TEST_PENDING', NULL, NULL, NULL, NULL, 0, @now - INTERVAL 3 HOUR, @now - INTERVAL 3 HOUR);

SELECT @draft AS draft, @online AS online, @offline AS offline, @publish AS publish_no;
