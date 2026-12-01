package com.sf.release.matrix;

import com.sf.release.application.SubsystemAuthority;
import com.sf.release.application.SubsystemAuthority.CapabilitiesView;
import com.sf.release.application.SubsystemAuthority.RoleMode;
import com.sf.release.application.SubsystemMatrixService;
import com.sf.release.application.SubsystemMatrixService.MatrixRow;
import com.sf.release.common.BizError;
import com.sf.release.common.BizException;
import com.sf.release.common.security.Permissions;
import com.sf.release.common.security.Roles;
import com.sf.release.domain.matrix.SubsystemRole;
import com.sf.release.infra.security.TestUserContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Per-subsystem matrix authority (system workspace, task 2): the layered management map, the
 * read rule (matrix membership, all-unit scope and unit scope, including unit-less systems), the
 * capability flags, and the wiring of the matrix view and the capabilities endpoint.
 *
 * <p>Every test seeds its own rows in the real test schema; the caller is installed through
 * {@link TestUserContext} because the authority is a service-level seam (the HTTP interceptor
 * installs the same {@code CurrentUser}). The one HTTP test goes through the real interceptor and
 * the root-mapped {@code /subsystems} controller.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class SubsystemAuthorityTest {

    private static final String USER_HEADER = "X-User-Id";

    @Autowired SubsystemAuthority authority;
    @Autowired SubsystemMatrixService matrix;
    @Autowired JdbcTemplate jdbc;
    @Autowired MockMvc mvc;

    private long alpha;

    @BeforeEach
    void cleanFixtures() {
        jdbc.update("DELETE FROM audit_log");
        jdbc.update("DELETE FROM subsystem_role");
        jdbc.update("DELETE FROM deploy_unit");
        jdbc.update("DELETE FROM subsystem");
        jdbc.update("DELETE FROM user_role WHERE user_id LIKE 'sa-%'");
        jdbc.update("DELETE FROM app_user WHERE id LIKE 'sa-%'");
        alpha = givenSubsystem("SA-ALPHA");
    }

    @AfterEach
    void clearUser() {
        TestUserContext.clear();
    }

    // ------------------------------------------------------------------ management map

    @Test
    void primary_ops_fully_manages_pm_dev_lead_and_ops_lead_only() {
        givenMatrixMember("sa-primary", SubsystemRole.PRIMARY_OPS);

        assertThat(authority.mode(alpha, SubsystemRole.PM)).isEqualTo(RoleMode.FULL);
        assertThat(authority.mode(alpha, SubsystemRole.DEV_LEAD)).isEqualTo(RoleMode.FULL);
        assertThat(authority.mode(alpha, SubsystemRole.OPS_LEAD)).isEqualTo(RoleMode.FULL);
        assertThat(authority.mode(alpha, SubsystemRole.DEV)).as("not a direct report").isEqualTo(RoleMode.READ);
        assertThat(authority.mode(alpha, SubsystemRole.TEST)).isEqualTo(RoleMode.READ);
        assertThat(authority.mode(alpha, SubsystemRole.OPS_MASTER)).isEqualTo(RoleMode.READ);
        assertThat(authority.mode(alpha, SubsystemRole.BACKUP_OPS)).isEqualTo(RoleMode.READ);
        assertThat(authority.mode(alpha, SubsystemRole.PRIMARY_OPS))
            .as("the holder may always hand over their own role")
            .isEqualTo(RoleMode.SELF);
    }

    @Test
    void ops_lead_fully_manages_the_ops_master() {
        givenMatrixMember("sa-ops-lead", SubsystemRole.OPS_LEAD);

        assertThat(authority.mode(alpha, SubsystemRole.OPS_MASTER)).isEqualTo(RoleMode.FULL);
        assertThat(authority.mode(alpha, SubsystemRole.PM)).isEqualTo(RoleMode.READ);
        assertThat(authority.mode(alpha, SubsystemRole.DEV_LEAD)).isEqualTo(RoleMode.READ);
        assertThat(authority.mode(alpha, SubsystemRole.PRIMARY_OPS)).isEqualTo(RoleMode.READ);
        assertThat(authority.mode(alpha, SubsystemRole.BACKUP_OPS)).isEqualTo(RoleMode.READ);
        assertThat(authority.mode(alpha, SubsystemRole.OPS_LEAD)).isEqualTo(RoleMode.SELF);
    }

    @Test
    void ops_master_fully_manages_the_primary_and_backup_ops() {
        givenMatrixMember("sa-ops-master", SubsystemRole.OPS_MASTER);

        assertThat(authority.mode(alpha, SubsystemRole.PRIMARY_OPS)).isEqualTo(RoleMode.FULL);
        assertThat(authority.mode(alpha, SubsystemRole.BACKUP_OPS)).isEqualTo(RoleMode.FULL);
        assertThat(authority.mode(alpha, SubsystemRole.OPS_LEAD)).as("above their level").isEqualTo(RoleMode.READ);
        assertThat(authority.mode(alpha, SubsystemRole.DEV)).isEqualTo(RoleMode.READ);
        assertThat(authority.mode(alpha, SubsystemRole.OPS_MASTER)).isEqualTo(RoleMode.SELF);
    }

    @Test
    void dev_lead_fully_manages_product_dev_and_test() {
        givenMatrixMember("sa-dev-lead", SubsystemRole.DEV_LEAD);

        assertThat(authority.mode(alpha, SubsystemRole.PRODUCT)).isEqualTo(RoleMode.FULL);
        assertThat(authority.mode(alpha, SubsystemRole.DEV)).isEqualTo(RoleMode.FULL);
        assertThat(authority.mode(alpha, SubsystemRole.TEST)).isEqualTo(RoleMode.FULL);
        assertThat(authority.mode(alpha, SubsystemRole.PM)).isEqualTo(RoleMode.READ);
        assertThat(authority.mode(alpha, SubsystemRole.OPS_LEAD)).isEqualTo(RoleMode.READ);
        assertThat(authority.mode(alpha, SubsystemRole.OPS_MASTER)).isEqualTo(RoleMode.READ);
        assertThat(authority.mode(alpha, SubsystemRole.PRIMARY_OPS)).isEqualTo(RoleMode.READ);
        assertThat(authority.mode(alpha, SubsystemRole.DEV_LEAD)).isEqualTo(RoleMode.SELF);
    }

    @Test
    void a_member_holding_dev_only_gets_self_while_an_unrelated_caller_reads() {
        givenMatrixMember("sa-dev", SubsystemRole.DEV);
        assertThat(authority.mode(alpha, SubsystemRole.DEV)).isEqualTo(RoleMode.SELF);
        assertThat(authority.mode(alpha, SubsystemRole.TEST)).isEqualTo(RoleMode.READ);

        TestUserContext.as("sa-outsider", Set.of(), Set.of());
        for (SubsystemRole role : SubsystemRole.values()) {
            assertThat(authority.mode(alpha, role)).isEqualTo(RoleMode.READ);
        }
    }

    @Test
    void admin_fully_manages_every_role_and_reports_the_admin_flag() {
        TestUserContext.as("sa-admin", Set.of(Roles.ADMIN), Set.of());

        for (SubsystemRole role : SubsystemRole.values()) {
            assertThat(authority.mode(alpha, role)).isEqualTo(RoleMode.FULL);
        }
        CapabilitiesView caps = authority.capabilities(alpha);
        assertThat(caps.admin()).isTrue();
        assertThat(caps.editableRoles()).containsExactly(
            "PM", "PRODUCT", "DEV_LEAD", "DEV", "TEST", "OPS_LEAD", "OPS_MASTER",
            "PRIMARY_OPS", "BACKUP_OPS");
        assertThat(caps.selfRoles()).isEmpty();
        assertThat(caps.canEditBaseInfo())
            .as("ADMIN edits personnel, not system base info").isFalse();
        assertThat(caps.canEditLevel())
            .as("ADMIN edits personnel, not the system level").isFalse();
    }

    @Test
    void admin_does_not_edit_system_base_info() {
        TestUserContext.as("sa-admin", Set.of(Roles.ADMIN), Set.of());

        assertThatThrownBy(() -> authority.assertCanEditBaseInfo(alpha))
            .isInstanceOfSatisfying(BizException.class, ex -> {
                assertThat(ex.getError()).isEqualTo(BizError.FORBIDDEN);
                assertThat(ex.getMessage()).contains("基本信息");
                assertThat(payload(ex)).containsEntry("subsystemId", alpha);
            });
    }

    @Test
    void admin_does_not_change_the_system_level() {
        TestUserContext.as("sa-admin", Set.of(Roles.ADMIN), Set.of());

        assertThatThrownBy(() -> authority.assertCanEditLevel(alpha))
            .isInstanceOfSatisfying(BizException.class, ex -> {
                assertThat(ex.getError()).isEqualTo(BizError.FORBIDDEN);
                assertThat(ex.getMessage()).contains("级别");
                assertThat(payload(ex)).containsEntry("subsystemId", alpha);
            });
    }

    @Test
    void admin_holding_the_matrix_role_may_edit_what_that_role_may() {
        givenMatrixMember("sa-admin-ops-master", SubsystemRole.OPS_MASTER);
        TestUserContext.as("sa-admin-ops-master", Set.of(Roles.ADMIN), Set.of());

        assertThatCode(() -> authority.assertCanEditBaseInfo(alpha)).doesNotThrowAnyException();
        assertThatCode(() -> authority.assertCanEditLevel(alpha)).doesNotThrowAnyException();
        CapabilitiesView caps = authority.capabilities(alpha);
        assertThat(caps.admin()).isTrue();
        assertThat(caps.canEditBaseInfo()).isTrue();
        assertThat(caps.canEditLevel()).isTrue();
    }

    @Test
    void editable_roles_win_over_self_roles_when_both_match() {
        // The caller manages OPS_LEAD (as PRIMARY_OPS) and also holds OPS_LEAD themselves: the
        // full-replacement mode wins, so the role must appear only in editableRoles.
        givenMatrixMember("sa-primary-lead", SubsystemRole.PRIMARY_OPS, SubsystemRole.OPS_LEAD);

        CapabilitiesView caps = authority.capabilities(alpha);

        assertThat(caps.editableRoles()).containsExactly("PM", "DEV_LEAD", "OPS_LEAD", "OPS_MASTER");
        assertThat(caps.selfRoles()).containsExactly("PRIMARY_OPS");
    }

    // ------------------------------------------------------------------ read rule

    @Test
    void a_matrix_member_may_read_a_system_without_any_deployment_unit() {
        givenMatrixMember("sa-pm", SubsystemRole.PM);

        assertThatCode(() -> authority.assertCanRead(alpha)).doesNotThrowAnyException();
        assertThat(matrix.view(alpha)).extracting(MatrixRow::userId).containsExactly("sa-pm");
    }

    @Test
    void an_all_units_caller_may_read_a_system_without_any_relation() {
        TestUserContext.as("sa-all-units", Set.of(), Set.of());

        assertThatCode(() -> authority.assertCanRead(alpha)).doesNotThrowAnyException();
    }

    @Test
    void an_unrelated_user_cannot_read_a_system_without_units() {
        TestUserContext.noUnits("sa-stranger");

        assertThatThrownBy(() -> authority.assertCanRead(alpha))
            .isInstanceOfSatisfying(BizException.class, ex -> {
                assertThat(ex.getError()).isEqualTo(BizError.FORBIDDEN);
                assertThat(ex.getMessage()).contains("职责矩阵");
                assertThat(payload(ex)).containsEntry("subsystemId", alpha);
            });
    }

    @Test
    void a_deployment_unit_in_scope_grants_read_while_another_unit_does_not() {
        long unit = givenUnit(alpha, "sa-alpha-unit");
        long beta = givenSubsystem("SA-BETA");
        long betaUnit = givenUnit(beta, "sa-beta-unit");

        TestUserContext.scoped("sa-unit-scoped", unit);
        assertThatCode(() -> authority.assertCanRead(alpha)).doesNotThrowAnyException();
        assertThat(matrix.view(alpha)).isEmpty();

        TestUserContext.scoped("sa-other-scoped", betaUnit);
        assertThatThrownBy(() -> authority.assertCanRead(alpha))
            .isInstanceOfSatisfying(BizException.class,
                ex -> assertThat(ex.getError()).isEqualTo(BizError.FORBIDDEN));
    }

    // ------------------------------------------------------------------ capabilities

    @Test
    void primary_ops_capabilities_allow_neither_base_info_nor_level_nor_offline() {
        givenMatrixMember("sa-primary", SubsystemRole.PRIMARY_OPS);

        CapabilitiesView caps = authority.capabilities(alpha);

        assertThat(caps.editableRoles()).containsExactly("PM", "DEV_LEAD", "OPS_LEAD");
        assertThat(caps.selfRoles()).containsExactly("PRIMARY_OPS");
        assertThat(caps.canEditBaseInfo()).as("base info belongs to OPS_MASTER").isFalse();
        assertThat(caps.canEditLevel()).as("level belongs to OPS_MASTER").isFalse();
        assertThat(caps.canEditWindow()).isFalse();
        assertThat(caps.admin()).isFalse();
        assertThat(caps.canOnline()).as("the system is already ONLINE").isFalse();
        assertThat(caps.canOffline()).as("offline belongs to OPS_MASTER").isFalse();
        assertThat(caps.canManageUnits()).isTrue();
    }

    @Test
    void ops_master_capabilities_allow_base_info_level_and_window_manage() {
        givenMatrixMember("sa-ops-master", SubsystemRole.OPS_MASTER);
        TestUserContext.scopedWithPerms("sa-ops-master", Set.of(Permissions.WINDOW_MANAGE));

        CapabilitiesView caps = authority.capabilities(alpha);

        assertThat(caps.editableRoles()).containsExactly("PRIMARY_OPS", "BACKUP_OPS");
        assertThat(caps.selfRoles()).containsExactly("OPS_MASTER");
        assertThat(caps.canEditBaseInfo()).isTrue();
        assertThat(caps.canEditLevel()).isTrue();
        assertThat(caps.canEditWindow()).isTrue();
        assertThat(caps.admin()).isFalse();
        assertThat(caps.canOnline()).as("the system is already ONLINE").isFalse();
        assertThat(caps.canOffline()).isTrue();
        assertThat(caps.canManageUnits()).isTrue();
    }

    @Test
    void a_plain_member_and_an_outsider_get_no_edit_capability() {
        givenMatrixMember("sa-dev", SubsystemRole.DEV);
        CapabilitiesView member = authority.capabilities(alpha);
        assertThat(member.editableRoles()).as("only managers edit, not ordinary members").isEmpty();
        assertThat(member.selfRoles()).containsExactly("DEV");
        assertThat(member.canEditBaseInfo()).isFalse();
        assertThat(member.canEditLevel()).isFalse();
        assertThat(member.canEditWindow()).isFalse();

        TestUserContext.as("sa-outsider", Set.of(), Set.of());
        CapabilitiesView outsider = authority.capabilities(alpha);
        assertThat(outsider.editableRoles()).isEmpty();
        assertThat(outsider.selfRoles()).isEmpty();
        assertThat(outsider.canEditBaseInfo()).isFalse();
        assertThat(outsider.canEditLevel()).isFalse();
        assertThat(outsider.canEditWindow()).isFalse();
        assertThat(outsider.admin()).isFalse();
    }

    @Test
    void can_edit_window_follows_the_window_manage_permission_point() {
        TestUserContext.as("sa-window", Set.of(), Set.of(Permissions.WINDOW_MANAGE));
        assertThat(authority.capabilities(alpha).canEditWindow()).isTrue();

        TestUserContext.as("sa-no-window", Set.of(), Set.of());
        assertThat(authority.capabilities(alpha).canEditWindow()).isFalse();
    }

    // ------------------------------------------------------------------ edit guards

    @Test
    void base_info_and_level_guards_accept_exactly_the_documented_roles() {
        givenMatrixMember("sa-primary", SubsystemRole.PRIMARY_OPS);
        assertThatThrownBy(() -> authority.assertCanEditBaseInfo(alpha))
            .as("Task 2 narrows base info to OPS_MASTER")
            .isInstanceOfSatisfying(BizException.class, ex -> {
                assertThat(ex.getError()).isEqualTo(BizError.FORBIDDEN);
                assertThat(ex.getMessage()).contains("基本信息");
            });
        assertThatThrownBy(() -> authority.assertCanEditLevel(alpha))
            .isInstanceOfSatisfying(BizException.class, ex -> {
                assertThat(ex.getError()).isEqualTo(BizError.FORBIDDEN);
                assertThat(ex.getMessage()).contains("级别");
            });

        givenMatrixMember("sa-ops-master", SubsystemRole.OPS_MASTER);
        assertThatCode(() -> authority.assertCanEditBaseInfo(alpha)).doesNotThrowAnyException();
        assertThatCode(() -> authority.assertCanEditLevel(alpha)).doesNotThrowAnyException();

        givenMatrixMember("sa-dev-lead", SubsystemRole.DEV_LEAD);
        assertThatThrownBy(() -> authority.assertCanEditBaseInfo(alpha))
            .isInstanceOfSatisfying(BizException.class, ex -> {
                assertThat(ex.getError()).isEqualTo(BizError.FORBIDDEN);
                assertThat(ex.getMessage()).contains("基本信息");
            });

        TestUserContext.as("sa-admin", Set.of(Roles.ADMIN), Set.of());
        assertThatThrownBy(() -> authority.assertCanEditBaseInfo(alpha))
            .isInstanceOfSatisfying(BizException.class,
                ex -> assertThat(ex.getError()).isEqualTo(BizError.FORBIDDEN));
        assertThatThrownBy(() -> authority.assertCanEditLevel(alpha))
            .isInstanceOfSatisfying(BizException.class,
                ex -> assertThat(ex.getError()).isEqualTo(BizError.FORBIDDEN));

        TestUserContext.noUnits("sa-stranger");
        assertThatThrownBy(() -> authority.assertCanEditBaseInfo(alpha))
            .isInstanceOfSatisfying(BizException.class,
                ex -> assertThat(ex.getError()).isEqualTo(BizError.FORBIDDEN));
        assertThatThrownBy(() -> authority.assertCanEditLevel(alpha))
            .isInstanceOfSatisfying(BizException.class,
                ex -> assertThat(ex.getError()).isEqualTo(BizError.FORBIDDEN));
    }

    @Test
    void the_task_4_helpers_answer_ops_master_and_admin_separately() {
        givenMatrixMember("sa-ops-master", SubsystemRole.OPS_MASTER);
        assertThat(authority.isOpsMaster(alpha)).isTrue();
        assertThat(authority.isAdmin()).isFalse();

        TestUserContext.as("sa-admin", Set.of(Roles.ADMIN), Set.of());
        assertThat(authority.isOpsMaster(alpha)).isFalse();
        assertThat(authority.isAdmin()).isTrue();
    }

    // ------------------------------------------------------------------ HTTP seam

    @Test
    void capabilities_endpoint_returns_the_callers_capabilities() throws Exception {
        givenMatrixMember("sa-primary", SubsystemRole.PRIMARY_OPS);

        mvc.perform(get("/subsystems/{id}/capabilities", alpha)
                .header(USER_HEADER, "sa-primary"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(0))
            .andExpect(jsonPath("$.data.canEditBaseInfo").value(false))
            .andExpect(jsonPath("$.data.canEditLevel").value(false))
            .andExpect(jsonPath("$.data.canEditWindow").value(false))
            .andExpect(jsonPath("$.data.admin").value(false))
            .andExpect(jsonPath("$.data.canOnline").value(false))
            .andExpect(jsonPath("$.data.canOffline").value(false))
            .andExpect(jsonPath("$.data.canManageUnits").value(true))
            .andExpect(jsonPath("$.data.editableRoles[0]").value("PM"))
            .andExpect(jsonPath("$.data.selfRoles[0]").value("PRIMARY_OPS"));
    }

    // ------------------------------------------------------------------ fixtures

    private long givenSubsystem(String name) {
        jdbc.update("INSERT INTO subsystem (name, owner_id, status, created_at, updated_at)"
            + " VALUES (?, 'sa-owner', 'ONLINE', NOW(3), NOW(3))", name);
        Long id = jdbc.queryForObject("SELECT id FROM subsystem WHERE name = ?", Long.class, name);
        return id == null ? 0L : id;
    }

    private long givenUnit(long subsystemId, String name) {
        jdbc.update("INSERT INTO deploy_unit (subsystem_id, name, type, owner_id, status,"
            + " created_at, updated_at) VALUES (?, ?, 'UNIT', 'sa-owner', 'ACTIVE',"
            + " NOW(3), NOW(3))", subsystemId, name);
        Long id = jdbc.queryForObject("SELECT id FROM deploy_unit WHERE name = ?", Long.class, name);
        return id == null ? 0L : id;
    }

    private void givenMatrixMember(String userId, SubsystemRole... roles) {
        jdbc.update("INSERT INTO app_user (id, name, status, created_at) VALUES (?, ?, 'ACTIVE', NOW(3))",
            userId, "用户" + userId);
        for (SubsystemRole role : roles) {
            jdbc.update("INSERT INTO subsystem_role (subsystem_id, user_id, role) VALUES (?, ?, ?)",
                alpha, userId, role.name());
        }
        TestUserContext.noUnits(userId);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> payload(BizException ex) {
        assertThat(ex.getPayload()).isInstanceOf(Map.class);
        return (Map<String, Object>) ex.getPayload();
    }
}
