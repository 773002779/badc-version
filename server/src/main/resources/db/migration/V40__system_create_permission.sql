-- V40: system creation is an ops responsibility. Creation happens before a duty matrix
-- exists, so this is a platform grant, not a matrix-derived operation permission. V38 trimmed
-- only the operation grants; this one is intentionally new.
INSERT IGNORE INTO role_permission (role, perm) VALUES
  ('OPS', 'system:create'),
  ('OPS_LEAD', 'system:create');
