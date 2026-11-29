package com.sf.release.infra.security;

import com.sf.release.common.security.Permissions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The duty matrix merged into authentication (Task 8): a matrix row on a subsystem grants the
 * role's permission points and activates that subsystem's deployment units, without ever
 * widening the {@code allUnits} marker.
 *
 * <p>The provider is exercised directly against the real schema (Flyway) so the suite covers
 * the exact merge that the HTTP interceptor uses. Every test seeds its own rows, because the
 * schema is cleaned when the Spring context is created, not between methods.
 */
@SpringBootTest
@ActiveProfiles("test")
class MatrixAuthTest {

    @Autowired AuthProvider provider;
    @Autowired JdbcTemplate jdbc;

    @BeforeEach
    void cleanFixtures() {
        jdbc.update("DELETE FROM subsystem_role");
        jdbc.update("DELETE FROM user_scope WHERE user_id LIKE 'mx-%'");
        jdbc.update("DELETE FROM user_role WHERE user_id LIKE 'mx-%'");
        jdbc.update("DELETE FROM app_user WHERE id LIKE 'mx-%'");
        jdbc.update("DELETE FROM deploy_unit");
        jdbc.update("DELETE FROM subsystem");
        // Endpoint tests that predate the matrix re-grant the platform permissions V38 removed
        // (freeze/unfreeze, gate:waive) in their own setup. Restore the migrated baseline so the
        // exact-set assertion below measures the merge, not a leftover row from another class.
        // V40's system:create grant is a shipped platform point with no matrix role, so it is
        // deliberately preserved (the creation test and the every-point-has-a-holder test rely
        // on the migrated seed staying intact).
        jdbc.update("DELETE FROM role_permission WHERE role <> 'ADMIN' AND perm <> 'control:approve'"
            + " AND perm <> 'system:create'");
    }

    @Test
    void a_dev_lead_matrix_row_grants_the_dev_lead_permissions_only() {
        long system = givenSubsystem("MX-DEV-LEAD");
        givenUser("mx-dev-lead");
        givenMatrix(system, "mx-dev-lead", "DEV_LEAD");

        CurrentUser user = provider.authenticate("mx-dev-lead").orElseThrow();

        assertThat(user.perms()).contains(
            Permissions.TASK_CREATE, Permissions.ITEM_CREATE, Permissions.RELEASE_PUBLISH,
            Permissions.RELEASE_DAILY, Permissions.CONTROL_SUBMIT_PROD);
        assertThat(user.perms())
            .as("DEV_LEAD never executes production")
            .doesNotContain(Permissions.CONTROL_EXECUTE_PROD);
    }

    @Test
    void an_ops_master_matrix_row_grants_the_ops_master_permissions() {
        long system = givenSubsystem("MX-OPS-MASTER");
        givenUser("mx-ops-master");
        givenMatrix(system, "mx-ops-master", "OPS_MASTER");

        CurrentUser user = provider.authenticate("mx-ops-master").orElseThrow();

        assertThat(user.perms()).contains(
            Permissions.CONTROL_EXECUTE_PROD, Permissions.ROLLBACK_CREATE,
            Permissions.ROLLBACK_EXECUTE, Permissions.DICT_MANAGE, Permissions.WINDOW_MANAGE);
    }

    @Test
    void an_ops_lead_matrix_row_grants_the_freeze_and_waiver_decisions() {
        long system = givenSubsystem("MX-OPS-LEAD");
        givenUser("mx-ops-lead");
        givenMatrix(system, "mx-ops-lead", "OPS_LEAD");

        CurrentUser user = provider.authenticate("mx-ops-lead").orElseThrow();

        assertThat(user.perms()).contains(
            Permissions.CONTROL_EXECUTE_PROD, Permissions.ROLLBACK_CREATE,
            Permissions.ROLLBACK_EXECUTE, Permissions.CONTROL_FREEZE,
            Permissions.CONTROL_UNFREEZE, Permissions.GATE_WAIVE,
            Permissions.LOCK_FORCE_RELEASE);
    }

    @Test
    void an_ops_master_matrix_row_does_not_grant_freeze_or_waiver() {
        long system = givenSubsystem("MX-OPS-MASTER-NO-DECIDE");
        givenUser("mx-ops-master-no-decide");
        givenMatrix(system, "mx-ops-master-no-decide", "OPS_MASTER");

        CurrentUser user = provider.authenticate("mx-ops-master-no-decide").orElseThrow();

        assertThat(user.perms())
            .as("运维组长 executes but does not declare freezes or approve waivers")
            .doesNotContain(Permissions.CONTROL_FREEZE, Permissions.CONTROL_UNFREEZE,
                Permissions.GATE_WAIVE, Permissions.LOCK_FORCE_RELEASE);
    }

    @Test
    void a_matrix_row_activates_the_subsystem_units_as_scope() {
        long system = givenSubsystem("MX-SCOPE");
        long alpha = givenUnit(system, "mx-scope-alpha");
        long beta = givenUnit(system, "mx-scope-beta");
        givenUser("mx-scope-user");
        // PM carries no permission, yet its subsystem must still be readable: the matrix
        // activates scope independently of permission points.
        givenMatrix(system, "mx-scope-user", "PM");

        CurrentUser user = provider.authenticate("mx-scope-user").orElseThrow();

        assertThat(user.perms()).isEmpty();
        assertThat(user.scopeUnitIds()).containsExactlyInAnyOrder(alpha, beta);
        assertThat(user.allUnits()).as("the matrix never grants global unit access").isFalse();
    }

    @Test
    void a_global_admin_stays_unrestricted() {
        givenUser("mx-admin", "ADMIN");
        givenMatrix(givenSubsystem("MX-ADMIN"), "mx-admin", "DEV");

        CurrentUser user = provider.authenticate("mx-admin").orElseThrow();

        assertThat(user.allUnits()).isTrue();
        assertThat(user.hasRole("ADMIN")).isTrue();
        assertThat(user.perms())
            .as("V39: the platform admin keeps personnel/config only, never a business operation")
            .containsExactly(Permissions.SETTING_MANAGE);
    }

    @Test
    void no_matrix_and_no_global_role_is_fail_closed() {
        givenUser("mx-nobody");

        CurrentUser user = provider.authenticate("mx-nobody").orElseThrow();

        assertThat(user.perms()).isEmpty();
        assertThat(user.scopeUnitIds()).isEmpty();
        assertThat(user.allUnits()).isFalse();
    }

    @Test
    void global_role_and_matrix_role_permissions_are_merged_and_deduplicated() {
        long system = givenSubsystem("MX-UNION");
        givenUser("mx-union", "OPS_LEAD");
        // Two matrix roles with the same operation points prove the set merge deduplicates;
        // the global OPS_LEAD row contributes only control:approve after the V38 trim.
        givenMatrix(system, "mx-union", "PRIMARY_OPS");
        givenMatrix(system, "mx-union", "BACKUP_OPS");

        CurrentUser user = provider.authenticate("mx-union").orElseThrow();

        assertThat(user.perms()).containsExactlyInAnyOrder(
            Permissions.CONTROL_APPROVE, // the only surviving V38-exempt global OPS_LEAD point
            Permissions.SYSTEM_CREATE,   // V40 platform grant held by the global OPS_LEAD role
            Permissions.CONTROL_EXECUTE_PROD, Permissions.ROLLBACK_CREATE,
            Permissions.ROLLBACK_EXECUTE);
    }

    @Test
    void an_unknown_matrix_role_is_skipped_without_stripping_sibling_rows() {
        long system = givenSubsystem("MX-CORRUPT");
        long unit = givenUnit(system, "mx-corrupt-unit");
        givenUser("mx-corrupt");
        givenMatrix(system, "mx-corrupt", "DEV_LEAD");
        long other = givenSubsystem("MX-CORRUPT-OTHER");
        givenMatrix(other, "mx-corrupt", "OPS_MASTER");
        // The corrupt row sits on its own subsystem with its own unit: dropping the row must drop
        // its scope too, otherwise broken data would still widen what this user can see.
        long badSystem = givenSubsystem("MX-CORRUPT-BAD");
        long badUnit = givenUnit(badSystem, "mx-corrupt-bad-unit");
        givenMatrix(badSystem, "mx-corrupt", "NOT_A_ROLE");

        CurrentUser user = provider.authenticate("mx-corrupt").orElseThrow();

        assertThat(user.perms()).contains(
            Permissions.RELEASE_PUBLISH, Permissions.DICT_MANAGE);
        assertThat(user.scopeUnitIds())
            .as("the bad row contributes neither permissions nor its subsystem's units")
            .containsExactly(unit)
            .doesNotContain(badUnit);
    }

    // ------------------------------------------------------------------ fixtures

    private void givenUser(String userId, String... roles) {
        jdbc.update("INSERT INTO app_user (id, name, status, created_at) VALUES (?, ?, 'ACTIVE', NOW(3))",
            userId, "用户" + userId);
        for (String role : roles) {
            jdbc.update("INSERT INTO user_role (user_id, role) VALUES (?, ?)", userId, role);
        }
    }

    private long givenSubsystem(String name) {
        jdbc.update("INSERT INTO subsystem (name, owner_id, status, created_at, updated_at)"
            + " VALUES (?, 'mx-owner', 'ACTIVE', NOW(3), NOW(3))", name);
        Long id = jdbc.queryForObject("SELECT id FROM subsystem WHERE name = ?", Long.class, name);
        return id == null ? 0L : id;
    }

    private long givenUnit(long subsystemId, String name) {
        jdbc.update("INSERT INTO deploy_unit (subsystem_id, name, owner_id, created_at, updated_at)"
            + " VALUES (?, ?, 'mx-owner', NOW(3), NOW(3))", subsystemId, name);
        Long id = jdbc.queryForObject(
            "SELECT id FROM deploy_unit WHERE subsystem_id = ? AND name = ?", Long.class,
            subsystemId, name);
        return id == null ? 0L : id;
    }

    private void givenMatrix(long subsystemId, String userId, String role) {
        // created_at is deliberately omitted: V38 gives it a database default.
        jdbc.update("INSERT INTO subsystem_role (subsystem_id, user_id, role) VALUES (?, ?, ?)",
            subsystemId, userId, role);
    }
}
