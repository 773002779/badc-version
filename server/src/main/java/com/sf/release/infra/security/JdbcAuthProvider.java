package com.sf.release.infra.security;

import com.sf.release.common.BizException;
import com.sf.release.common.security.Roles;
import com.sf.release.domain.matrix.SubsystemRole;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Local-database {@link AuthProvider}: only {@code ACTIVE} users exist, platform roles come
 * from {@code user_role}, permission points from the configurable {@code role_permission}
 * mapping, unit scope from {@code user_scope}, and operation permissions plus subsystem unit
 * scope from the duty matrix {@code subsystem_role}.
 *
 * <p>The duty matrix is merged into the effective permissions: every row of the user adds the
 * permissions of its {@link SubsystemRole} and activates the deployment units of its subsystem.
 * It never widens the unrestricted marker: {@code allUnits} still comes only from the
 * {@code ADMIN} role or an explicit {@code scope_type = 'ALL'} row, so ordinary users get only
 * their {@code UNIT} rows plus matrix subsystems, and no rows means no unit access.
 *
 * <p>A matrix row whose role cannot be parsed is logged and skipped (fail closed per row): a
 * corrupt row may neither invent authority nor strip the authority of its siblings.
 */
public class JdbcAuthProvider implements AuthProvider {

    private static final Logger log = LoggerFactory.getLogger(JdbcAuthProvider.class);

    private static final String ACTIVE = "ACTIVE";

    /** One persisted matrix assignment, as far as authentication needs to know. */
    private record MatrixRow(long subsystemId, String role) {
    }

    private final JdbcTemplate jdbc;

    public JdbcAuthProvider(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public Optional<CurrentUser> authenticate(String userId) {
        if (userId == null || userId.isBlank()) {
            return Optional.empty();
        }
        List<String> active = jdbc.queryForList(
            "SELECT id FROM app_user WHERE id = ? AND status = ?", String.class, userId, ACTIVE);
        if (active.isEmpty()) {
            return Optional.empty();
        }
        Set<String> roles = new LinkedHashSet<>(jdbc.queryForList(
            "SELECT role FROM user_role WHERE user_id = ?", String.class, userId));
        Set<String> perms = new LinkedHashSet<>(jdbc.queryForList(
            "SELECT DISTINCT rp.perm FROM user_role ur"
                + " JOIN role_permission rp ON rp.role = ur.role"
                + " WHERE ur.user_id = ?", String.class, userId));
        boolean allUnits = roles.contains(Roles.ADMIN) || hasAllScopeRow(userId);
        Set<Long> scopeUnitIds = new LinkedHashSet<>(jdbc.queryForList(
            "SELECT scope_id FROM user_scope WHERE user_id = ? AND scope_type = 'UNIT'",
            Long.class, userId));

        List<MatrixRow> matrix = jdbc.query(
            "SELECT subsystem_id, role FROM subsystem_role WHERE user_id = ?"
                + " ORDER BY subsystem_id, id",
            (rs, rowNum) -> new MatrixRow(rs.getLong("subsystem_id"), rs.getString("role")),
            userId);
        for (MatrixRow row : matrix) {
            SubsystemRole duty;
            try {
                duty = SubsystemRole.parse(row.role());
            } catch (BizException ex) {
                log.warn("Ignoring unknown duty matrix role '{}' of user {} on subsystem {}",
                    row.role(), userId, row.subsystemId());
                continue;
            }
            perms.addAll(duty.perms());
            scopeUnitIds.addAll(jdbc.queryForList(
                "SELECT id FROM deploy_unit WHERE subsystem_id = ?", Long.class,
                row.subsystemId()));
        }

        return Optional.of(new CurrentUser(userId, roles, perms, scopeUnitIds, allUnits));
    }

    private boolean hasAllScopeRow(String userId) {
        return !jdbc.queryForList(
            "SELECT scope_id FROM user_scope WHERE user_id = ? AND scope_type = 'ALL'",
            Long.class, userId).isEmpty();
    }
}
