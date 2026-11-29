-- V38 (slice 3-2): operation permissions now come from the duty matrix (subsystem_role).
-- The global role -> permission seed of V2/V18/V35 was the transitional authority until the
-- matrix landed; with the authentication provider merging matrix permissions, the remaining
-- global operation grants must be trimmed, otherwise a global role would still open gates the
-- matrix does not (fail-open drift).
--
-- ADMIN is the superuser and keeps every point. control:approve is exempted on purpose: the
-- approval chain (ApprovalService.ensureChain) resolves its approver roster from the
-- platform-level user_role rows (OPS_LEAD / DEPT_MANAGER), which is platform governance and
-- deliberately NOT one of the nine matrix roles (requirement ③; recorded as PART-11 in the
-- not-implemented list). Keep the roles themselves in user_role so the roster still works.
--
-- 上线前置：矩阵录入后才能恢复非 ADMIN 操作权限。
DELETE FROM role_permission WHERE role <> 'ADMIN' AND perm <> 'control:approve';

-- subsystem_role.created_at had no database default (V37 is already applied; checksums are
-- frozen), so an insert that omits the column failed. Stamp it in the database as well; the
-- persistence object still writes an explicit value.
ALTER TABLE subsystem_role
  MODIFY created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3);
