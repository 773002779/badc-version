-- V41: system lifecycle. DRAFT is the new default (not yet online); existing ACTIVE systems
-- were usable before, so they migrate to ONLINE; INACTIVE becomes the terminal OFFLINE.
UPDATE subsystem SET status = 'ONLINE'  WHERE status = 'ACTIVE';
UPDATE subsystem SET status = 'OFFLINE' WHERE status = 'INACTIVE';
ALTER TABLE subsystem MODIFY status VARCHAR(16) NOT NULL DEFAULT 'DRAFT';

ALTER TABLE admission_snapshot
  ADD COLUMN advisory TINYINT(1) NOT NULL DEFAULT 0
  COMMENT '1 = the system was not online; gates were advisory';

CREATE TABLE deleted_unit (
  id           BIGINT PRIMARY KEY,
  subsystem_id BIGINT NOT NULL,
  name         VARCHAR(128) NOT NULL,
  type         VARCHAR(16) NOT NULL,
  deleted_by   VARCHAR(32) NOT NULL,
  deleted_at   DATETIME(3) NOT NULL,
  KEY idx_deleted_unit_subsystem (subsystem_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
