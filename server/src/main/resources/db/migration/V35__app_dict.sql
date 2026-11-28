-- V35 (slice 4): the dictionary domain. deploy_env (multi-select on a subsystem) and
-- business_line (single-select) are governed as dictionaries so the ops master can extend
-- the vendor list without a release. English-only DDL keeps Flyway parsing host-charset-free.
CREATE TABLE app_dict (
  id        BIGINT PRIMARY KEY AUTO_INCREMENT,
  dict_type VARCHAR(32)  NOT NULL COMMENT 'DEPLOY_ENV / BUSINESS_LINE',
  code      VARCHAR(64)  NOT NULL COMMENT 'stored value (CSV element on subsystem.deploy_envs)',
  label     VARCHAR(128) NOT NULL,
  sort      INT          NOT NULL DEFAULT 0,
  enabled   TINYINT(1)  NOT NULL DEFAULT 1 COMMENT '0 = hidden from pickers',
  created_at DATETIME(3) NOT NULL,
  updated_at DATETIME(3) NOT NULL,
  UNIQUE KEY uk_dict (dict_type, code)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

INSERT INTO app_dict (dict_type, code, label, sort, created_at, updated_at) VALUES
  ('DEPLOY_ENV', 'HUAWEI', '华为云', 1, NOW(3), NOW(3)),
  ('DEPLOY_ENV', 'ALI', '阿里云', 2, NOW(3), NOW(3)),
  ('DEPLOY_ENV', 'GOOGLE', '谷歌云', 3, NOW(3), NOW(3)),
  ('DEPLOY_ENV', 'AWS', '亚马逊云', 4, NOW(3), NOW(3)),
  ('DEPLOY_ENV', 'TENCENT', '腾讯云', 5, NOW(3), NOW(3)),
  ('DEPLOY_ENV', 'PRIVATE', '私有云', 6, NOW(3), NOW(3));

-- dict:manage / window:manage transitional grant (ADMIN until the duty matrix lands, when
-- the auth provider maps OPS_MASTER onto them).
INSERT INTO role_permission (role, perm) VALUES
  ('ADMIN', 'dict:manage'),
  ('ADMIN', 'window:manage');

-- Slice 4-2: the subsystem attributes governed by the dictionaries above, and the unit
-- level that inherits the subsystem value when NULL. Appended to the same (not yet
-- production-applied) migration per the slice rules.
ALTER TABLE subsystem
  ADD COLUMN deploy_envs    VARCHAR(256) NULL COMMENT 'CSV of app_dict DEPLOY_ENV codes',
  ADD COLUMN business_line  VARCHAR(64)  NULL COMMENT 'app_dict BUSINESS_LINE code',
  ADD COLUMN level          VARCHAR(8)   NOT NULL DEFAULT 'L3' COMMENT 'L1/L2/L3';

ALTER TABLE deploy_unit
  ADD COLUMN level VARCHAR(8) NULL COMMENT 'NULL = inherit subsystem.level';
