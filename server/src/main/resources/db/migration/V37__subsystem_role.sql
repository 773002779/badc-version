-- V37 (slice 3): the duty matrix. One row = one user holds one role on one subsystem.
-- The nine role names are the API contract (SubsystemRole); PRIMARY_OPS is limited to one
-- person per subsystem by the service layer, not by the table.
CREATE TABLE subsystem_role (
  id           BIGINT PRIMARY KEY AUTO_INCREMENT,
  subsystem_id BIGINT      NOT NULL,
  user_id      VARCHAR(32) NOT NULL,
  role         VARCHAR(16) NOT NULL COMMENT 'PM/PRODUCT/DEV_LEAD/DEV/TEST/OPS_LEAD/OPS_MASTER/PRIMARY_OPS/BACKUP_OPS',
  created_at   DATETIME(3) NOT NULL,
  UNIQUE KEY uk_matrix (subsystem_id, user_id, role),
  KEY idx_matrix_user (user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
