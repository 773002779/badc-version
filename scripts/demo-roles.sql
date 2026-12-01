-- Dev-only role verification accounts, modeled on the seeded `dev` account.
--
-- For every role there is one ACTIVE account with the same shape as `dev`
-- (local app_user + user_scope ALL), so the UI's identity switcher can log in as
-- that role and see exactly the authority the role grants:
--
--   Account            Platform role   Matrix role on DEMO-ROLE-VERIFY   What to verify
--   -----------------  --------------  ---------------------------------  ------------------------------
--   dev-admin          ADMIN           (none)                             personnel/platform backstop
--   dev-ops            OPS             (none)                             create systems (system:create)
--   dev-ops-lead       OPS_LEAD        OPS_LEAD                           approve, freeze, waive, manage OPS_MASTER
--   dev-dept-manager   DEPT_MANAGER    (none)                             second approver in the chain
--   dev-pm             (none)          PM                                 read-only member
--   dev-product        (none)          PRODUCT                            read-only member
--   dev-dev-lead       (none)          DEV_LEAD                           task/item/publish, manage PRODUCT/DEV/TEST
--   dev-dev            (none)          DEV                                read-only member
--   dev-test           (none)          TEST                               test gate pass/revoke
--   dev-ops-master     (none)          OPS_MASTER                         level, window, manage PRIMARY/BACKUP
--   dev-primary        (none)          PRIMARY_OPS                        manage PM/DEV_LEAD/OPS_LEAD
--   dev-backup         (none)          BACKUP_OPS                         ops execution as backup
--
-- Authority comes from user_role + subsystem_role, never from the ALL scope row:
-- ALL only widens data visibility (same as `dev`). Every matrix account is a member
-- of the dedicated system DEMO-ROLE-VERIFY (97001, unit 97002, all nine roles filled),
-- so each role has a real system to exercise the workspace, matrix and release gates on.
--
-- Idempotent: rerunning re-activates the accounts and re-creates the verification
-- system and its rows if they were removed. It does not delete release data created
-- while testing.
--
-- Usage (PowerShell):
--   $env:MYSQL_PWD='root'
--   mysql --host=127.0.0.1 --user=root --database=release_pipeline --default-character-set=utf8mb4 `
--         --execute="source D:/develop/workspace/version-pipeline/scripts/demo-roles.sql"

SET NAMES utf8mb4;

SET @subsys := 97001;
SET @unit := 97002;
SET @now := UTC_TIMESTAMP(3);

-- 1. Accounts, mirroring `dev`: ACTIVE local identity with the unrestricted marker.
INSERT INTO app_user (id, name, status, created_at)
VALUES
  ('dev-admin',        '验证管理员',       'ACTIVE', @now),
  ('dev-ops',          '验证运维',         'ACTIVE', @now),
  ('dev-ops-lead',     '验证运维部门经理', 'ACTIVE', @now),
  ('dev-dept-manager', '验证部门经理',     'ACTIVE', @now),
  ('dev-pm',           '验证项管',         'ACTIVE', @now),
  ('dev-product',      '验证产品',         'ACTIVE', @now),
  ('dev-dev-lead',     '验证研发负责人',   'ACTIVE', @now),
  ('dev-dev',          '验证研发',         'ACTIVE', @now),
  ('dev-test',         '验证测试',         'ACTIVE', @now),
  ('dev-ops-master',   '验证运维组长',     'ACTIVE', @now),
  ('dev-primary',      '验证主运维',       'ACTIVE', @now),
  ('dev-backup',       '验证备运维',       'ACTIVE', @now)
ON DUPLICATE KEY UPDATE name = VALUES(name), status = VALUES(status);

-- Platform roles: only the four that still carry platform authority after V38/V39.
-- The matrix roles grant the operation permissions; OPS_LEAD additionally carries
-- control:approve, which the approval chain resolves from user_role on purpose.
INSERT IGNORE INTO user_role (user_id, role) VALUES
  ('dev-admin',        'ADMIN'),
  ('dev-ops',          'OPS'),
  ('dev-ops-lead',     'OPS_LEAD'),
  ('dev-dept-manager', 'DEPT_MANAGER');

-- The unrestricted marker copied from `dev` (visibility only, not authority).
INSERT IGNORE INTO user_scope (user_id, scope_type, scope_id) VALUES
  ('dev-admin',        'ALL', 0),
  ('dev-ops',          'ALL', 0),
  ('dev-ops-lead',     'ALL', 0),
  ('dev-dept-manager', 'ALL', 0),
  ('dev-pm',           'ALL', 0),
  ('dev-product',      'ALL', 0),
  ('dev-dev-lead',     'ALL', 0),
  ('dev-dev',          'ALL', 0),
  ('dev-test',         'ALL', 0),
  ('dev-ops-master',   'ALL', 0),
  ('dev-primary',      'ALL', 0),
  ('dev-backup',       'ALL', 0);

-- 2. One system that holds all nine roles, so every account has a system to work on.
INSERT INTO subsystem
  (id, name, owner_id, agent_id, status, description, git_url, coding_project,
   deploy_envs, business_line, level, created_at, updated_at)
VALUES
  (@subsys, 'DEMO-ROLE-VERIFY', 'dev-primary', 'dev-dev-lead', 'ONLINE',
   '角色验证系统：九角色各一个账号，切换身份即可验证工作台/矩阵/发版权限',
   NULL, NULL, NULL, NULL, 'L2', @now, @now)
ON DUPLICATE KEY UPDATE
  owner_id = VALUES(owner_id), agent_id = VALUES(agent_id), status = VALUES(status),
  description = VALUES(description), level = VALUES(level), updated_at = VALUES(updated_at);

INSERT INTO deploy_unit
  (id, subsystem_id, name, type, du, owner_id, framework_template, branch_mode, status,
   description, module_path, deploy_type, image_type, image_name, module, tag,
   level, created_at, updated_at)
VALUES
  (@unit, @subsys, 'role-verify-api', 'UNIT', NULL, 'dev-primary', NULL, 'STANDARD', 'ACTIVE',
   '角色验证单元', NULL, NULL, NULL, NULL, NULL, NULL, NULL, @now, @now)
ON DUPLICATE KEY UPDATE
  subsystem_id = VALUES(subsystem_id), owner_id = VALUES(owner_id), status = VALUES(status),
  description = VALUES(description), updated_at = VALUES(updated_at);

-- 3. Nine roles, one account each (C20 holds: nobody mixes DEV roles and OPS roles).
INSERT IGNORE INTO subsystem_role (subsystem_id, user_id, role, created_at) VALUES
  (@subsys, 'dev-pm',         'PM',          @now),
  (@subsys, 'dev-product',    'PRODUCT',     @now),
  (@subsys, 'dev-dev-lead',   'DEV_LEAD',    @now),
  (@subsys, 'dev-dev',        'DEV',         @now),
  (@subsys, 'dev-test',       'TEST',        @now),
  (@subsys, 'dev-ops-lead',   'OPS_LEAD',    @now),
  (@subsys, 'dev-ops-master', 'OPS_MASTER',  @now),
  (@subsys, 'dev-primary',    'PRIMARY_OPS', @now),
  (@subsys, 'dev-backup',     'BACKUP_OPS',  @now);

-- 4. A weekday release window, so the workspace overview and the OPS_MASTER window
--    editor have real data to show.
INSERT IGNORE INTO release_window (scope, scope_id, enabled, timezone, created_at, updated_at)
VALUES ('SUBSYSTEM', @subsys, 1, 'Asia/Shanghai', @now, @now);

SET @window := (SELECT id FROM release_window WHERE scope = 'SUBSYSTEM' AND scope_id = @subsys);

INSERT INTO window_rule (window_id, day_of_week, start_time, end_time)
SELECT @window, d, '00:00:00', '23:59:00'
  FROM (SELECT 1 AS d UNION ALL SELECT 2 UNION ALL SELECT 3
        UNION ALL SELECT 4 UNION ALL SELECT 5) days
 WHERE NOT EXISTS (SELECT 1 FROM window_rule WHERE window_id = @window);

SELECT 'role verification accounts ready' AS status,
       (SELECT COUNT(*) FROM app_user WHERE id LIKE 'dev-%') AS accounts,
       (SELECT COUNT(*) FROM subsystem_role WHERE subsystem_id = @subsys) AS matrix_rows;
