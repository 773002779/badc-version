-- V36 (slice 1): release windows become two-level only: UNIT override -> SUBSYSTEM window.
-- The GLOBAL default and its sentinel subsystem_id = 0 are removed, so "nothing configured"
-- stays what it always meant: outside the window, never "always exempt". The reference column
-- is generalised to scope_id (SUBSYSTEM -> subsystem.id, UNIT -> deploy_unit.id);
-- window_rule/window_exception keep their window_id shape and need no change.
--
-- MySQL CHANGE COLUMN preserves the column data and renames it inside uk_window_scope, so the
-- existing SUBSYSTEM rows are migrated in place; only the GLOBAL rows have to go.

DELETE FROM window_rule WHERE window_id IN (SELECT id FROM release_window WHERE scope = 'GLOBAL');
DELETE FROM window_exception
 WHERE window_id IN (SELECT id FROM release_window WHERE scope = 'GLOBAL');
DELETE FROM release_window WHERE scope = 'GLOBAL';

ALTER TABLE release_window
  CHANGE COLUMN subsystem_id scope_id BIGINT NOT NULL DEFAULT 0
    COMMENT 'SUBSYSTEM -> subsystem.id; UNIT -> deploy_unit.id';

-- Only the two levels exist now. The CHECK is the schema-level guard against a later write
-- reintroducing GLOBAL (which the resolution layer would silently ignore anyway).
-- A historical admission_snapshot.window_id may dangle (it has no FK): the snapshot is evidence
-- of what was decided, not a live reference, so deleting a window must not rewrite history.
-- The CHECK constraint needs MySQL >= 8.0.16 (enforced CHECK; upgrade prerequisite).
ALTER TABLE release_window
  MODIFY COLUMN scope VARCHAR(16) NOT NULL COMMENT 'SUBSYSTEM / UNIT',
  ADD CONSTRAINT chk_release_window_scope CHECK (scope IN ('SUBSYSTEM', 'UNIT'));
