package com.sf.release.infra.security;

import com.sf.release.common.BizError;
import com.sf.release.common.BizException;

import java.util.Collection;
import java.util.Map;

/**
 * Imperative data-scope guard. Services call these methods before reading or mutating
 * subsystem/unit data; there is no MyBatis interceptor — the check is explicit at every write
 * entry point, so a direct (non-HTTP) caller gets the same answer as the web adapter.
 *
 * <p><strong>Fail-closed:</strong> only a caller with {@link CurrentUser#allUnits()} may
 * access an arbitrary unit. Otherwise the unit must be present in the configured
 * whitelist; an empty whitelist denies every unit. Rejections use
 * {@link BizError#FORBIDDEN} (40009).
 */
public final class ScopeGuard {

    private ScopeGuard() {
    }

    public static void assertUnitInScope(long unitId) {
        CurrentUser user = UserContext.current();
        if (user.allUnits()) {
            return;
        }
        if (!user.scopeUnitIds().contains(unitId)) {
            throw new BizException(BizError.FORBIDDEN, "无权访问该部署单元", Map.of("unitId", unitId));
        }
    }

    /**
     * Asserts that the caller may write a subsystem-level object. A caller reaches a subsystem
     * through its deployment units ({@link CurrentUser} carries unit ids, no subsystem ids), so
     * the rule is: {@code allUnits} passes, otherwise at least one of the given units of the
     * subsystem must be inside the caller's scope.
     *
     * <p><strong>Fail-closed:</strong> a subsystem with no units leaves every restricted caller
     * outside, and an empty {@code unitIds} collection denies. Rejections use
     * {@link BizError#FORBIDDEN} (40009) and name the offending {@code subsystemId}.
     *
     * @param subsystemId the target subsystem, echoed in the rejection payload
     * @param unitIds     the deployment units belonging to that subsystem
     */
    public static void assertSubsystemInScope(long subsystemId, Collection<Long> unitIds) {
        assertSubsystemInScope(subsystemId, unitIds, "发布窗口");
    }

    /**
     * Same as {@link #assertSubsystemInScope(long, Collection)} but names the subsystem-level
     * object in the rejection message, so a duty-matrix 40009 reads 「职责矩阵」 rather than
     * 「发布窗口」.
     *
     * @param objectName the object the caller is denied; blank falls back to 「发布窗口」
     */
    public static void assertSubsystemInScope(long subsystemId, Collection<Long> unitIds,
                                              String objectName) {
        CurrentUser user = UserContext.current();
        if (user.allUnits()) {
            return;
        }
        for (Long unitId : unitIds) {
            if (unitId != null && user.scopeUnitIds().contains(unitId)) {
                return;
            }
        }
        String target = objectName == null || objectName.isBlank() ? "发布窗口" : objectName;
        throw new BizException(BizError.FORBIDDEN, "无权访问该系统的" + target,
            Map.of("subsystemId", subsystemId));
    }
}
