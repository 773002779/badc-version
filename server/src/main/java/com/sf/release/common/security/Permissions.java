package com.sf.release.common.security;

import java.util.Set;

/**
 * The button-level permission points of the platform. The strings are part of
 * the API contract and must not be changed or renumbered.
 */
public final class Permissions {

    public static final String TASK_CREATE = "task:create";
    public static final String ITEM_CREATE = "item:create";
    public static final String RELEASE_PUBLISH = "release:publish";
    public static final String RELEASE_DAILY = "release:daily";
    public static final String GATE_TEST_PASS = "gate:test-pass";
    public static final String GATE_TEST_REVOKE = "gate:test-revoke";
    public static final String GATE_WAIVE = "gate:waive";
    public static final String CONTROL_SUBMIT_PROD = "control:submit-prod";
    public static final String CONTROL_EXECUTE_PROD = "control:execute-prod";
    public static final String CONTROL_APPROVE = "control:approve";
    public static final String CONTROL_FREEZE = "control:freeze";
    public static final String CONTROL_UNFREEZE = "control:unfreeze";
    public static final String ROLLBACK_CREATE = "rollback:create";
    public static final String ROLLBACK_EXECUTE = "rollback:execute";
    public static final String LOCK_FORCE_RELEASE = "lock:force-release";
    public static final String SETTING_MANAGE = "setting:manage";
    /**
     * Maintains the dictionary entries ({@code app_dict}, V35). Held by the duty matrix's
     * OPS_MASTER role; since V39 ADMIN holds only {@code setting:manage}.
     */
    public static final String DICT_MANAGE = "dict:manage";
    /**
     * Maintains the release windows (subsystem and unit saves). Held by the duty matrix's
     * OPS_MASTER role, like {@link #DICT_MANAGE}; since V39 ADMIN holds only
     * {@code setting:manage}.
     */
    public static final String WINDOW_MANAGE = "window:manage";
    /**
     * Creates a subsystem. Creation happens before a duty matrix exists, so this is a platform
     * grant (V40: OPS / OPS_LEAD), not a matrix-derived operation permission. ADMIN deliberately
     * does not hold it; the creator becomes the new system's PRIMARY_OPS.
     */
    public static final String SYSTEM_CREATE = "system:create";

    /** All permission points; handy for seed verification and settings screens. */
    public static final Set<String> ALL = Set.of(
        TASK_CREATE, ITEM_CREATE, RELEASE_PUBLISH, RELEASE_DAILY,
        GATE_TEST_PASS, GATE_TEST_REVOKE, GATE_WAIVE,
        CONTROL_SUBMIT_PROD, CONTROL_EXECUTE_PROD, CONTROL_APPROVE,
        CONTROL_FREEZE, CONTROL_UNFREEZE,
        ROLLBACK_CREATE, ROLLBACK_EXECUTE, LOCK_FORCE_RELEASE, SETTING_MANAGE,
        DICT_MANAGE, WINDOW_MANAGE, SYSTEM_CREATE);

    private Permissions() {
    }
}
