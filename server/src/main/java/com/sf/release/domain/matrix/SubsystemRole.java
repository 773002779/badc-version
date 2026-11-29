package com.sf.release.domain.matrix;

import com.sf.release.common.BizError;
import com.sf.release.common.BizException;

import java.util.Locale;
import java.util.Set;

import static com.sf.release.common.security.Permissions.CONTROL_EXECUTE_PROD;
import static com.sf.release.common.security.Permissions.CONTROL_SUBMIT_PROD;
import static com.sf.release.common.security.Permissions.DICT_MANAGE;
import static com.sf.release.common.security.Permissions.GATE_TEST_PASS;
import static com.sf.release.common.security.Permissions.GATE_TEST_REVOKE;
import static com.sf.release.common.security.Permissions.ITEM_CREATE;
import static com.sf.release.common.security.Permissions.RELEASE_DAILY;
import static com.sf.release.common.security.Permissions.RELEASE_PUBLISH;
import static com.sf.release.common.security.Permissions.ROLLBACK_CREATE;
import static com.sf.release.common.security.Permissions.ROLLBACK_EXECUTE;
import static com.sf.release.common.security.Permissions.TASK_CREATE;
import static com.sf.release.common.security.Permissions.WINDOW_MANAGE;

/**
 * The nine roles of the duty matrix (slice ③, design §「职责矩阵」). One role is held by one user
 * on one subsystem; the {@code subsystem_role} table stores the assignment, this enum the
 * role → permission mapping.
 *
 * <p>The mapping is a code constant, not data: it is the authorisation contract and changes only
 * with a release. {@link #PM}, {@link #PRODUCT} and {@link #DEV} carry no operation permission —
 * reading is granted by the subsystem scope the matrix activates, not by a permission point.
 *
 * <p>{@link #permsOf(String)} is what the authentication provider merges into the caller's
 * effective permissions (Task 8); an unknown persisted role fails closed with 40000 instead of
 * degrading to an empty set, so a corrupt row cannot silently strip or invent authority.
 */
public enum SubsystemRole {
    PM("项管", Set.of()),
    PRODUCT("产品", Set.of()),
    DEV_LEAD("研发负责人", Set.of(
        TASK_CREATE, ITEM_CREATE, RELEASE_PUBLISH, RELEASE_DAILY, CONTROL_SUBMIT_PROD)),
    DEV("研发", Set.of()),
    TEST("测试", Set.of(GATE_TEST_PASS, GATE_TEST_REVOKE)),
    OPS_LEAD("运维负责人", Set.of(CONTROL_EXECUTE_PROD, ROLLBACK_CREATE, ROLLBACK_EXECUTE)),
    OPS_MASTER("运维组长", Set.of(
        CONTROL_EXECUTE_PROD, ROLLBACK_CREATE, ROLLBACK_EXECUTE, DICT_MANAGE, WINDOW_MANAGE)),
    PRIMARY_OPS("主运维", Set.of(CONTROL_EXECUTE_PROD, ROLLBACK_CREATE, ROLLBACK_EXECUTE)),
    BACKUP_OPS("备运维", Set.of(CONTROL_EXECUTE_PROD, ROLLBACK_CREATE, ROLLBACK_EXECUTE));

    private final String label;
    private final Set<String> perms;

    SubsystemRole(String label, Set<String> perms) {
        this.label = label;
        this.perms = perms;
    }

    /** Chinese label for the page; the enum name is the API/persisted value. */
    public String label() {
        return label;
    }

    /** The permission points this role grants; empty for the three read-only roles. */
    public Set<String> perms() {
        return perms;
    }

    /** Chinese label of a persisted role name; unknown names are a 40000. */
    public static String labelOf(String role) {
        return parse(role).label;
    }

    /** The permission points of a persisted role name; unknown names are a 40000. */
    public static Set<String> permsOf(String role) {
        return parse(role).perms;
    }

    /**
     * Parses a persisted/API role name, trimming and upper-casing it.
     *
     * @throws BizException 40000 when the name is blank or not one of the nine roles
     */
    public static SubsystemRole parse(String role) {
        if (role == null || role.isBlank()) {
            throw new BizException(BizError.PARAM_INVALID, "未知的职责角色：" + role);
        }
        try {
            return valueOf(role.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            throw new BizException(BizError.PARAM_INVALID, "未知的职责角色：" + role);
        }
    }
}
