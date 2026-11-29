package com.sf.release.window;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Saving a subsystem window on a system that has no deployment unit yet (system workspace task 4).
 *
 * <p>{@code ScopeGuard.assertSubsystemInScope} reaches a subsystem only through its units, so a
 * unit-less system used to be unwritable. The matrix now decides: the subsystem's
 * {@code OPS_MASTER} (who holds {@code window:manage} through the matrix) may save even when there
 * is no unit, while a caller with no relation to the system stays 40009. The platform
 * {@code ADMIN} needs no special case: after V39 it does not hold {@code window:manage}.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class WindowUnitlessSystemTest {

    private static final String USER_HEADER = "X-User-Id";
    private static final String OPS_MASTER = "wu4-ops-master";
    private static final String PRIMARY_OPS = "wu4-primary-ops";
    private static final String FOREIGN_MASTER = "wu4-foreign-master";
    private static final String OUTSIDER = "wu4-outsider";
    private static final String OWNER = "wu4-owner";
    private static final String FOREIGN_OWNER = "wu4-foreign-owner";
    private static final int FORBIDDEN_CODE = 40009;

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;

    private long unitless;
    private long foreign;

    @BeforeEach
    void resetFixtures() {
        jdbc.update("DELETE FROM window_exception");
        jdbc.update("DELETE FROM window_rule");
        jdbc.update("DELETE FROM release_window");
        jdbc.update("DELETE FROM subsystem_role");
        jdbc.update("DELETE FROM deploy_unit");
        jdbc.update("DELETE FROM subsystem");
        jdbc.update("DELETE FROM user_role WHERE user_id LIKE 'wu4-%'");
        jdbc.update("DELETE FROM app_user WHERE id LIKE 'wu4-%'");

        givenUser(OPS_MASTER);
        givenUser(PRIMARY_OPS);
        givenUser(FOREIGN_MASTER);
        givenUser(OUTSIDER);
        givenUser(OWNER);
        givenUser(FOREIGN_OWNER);
        unitless = givenSubsystem("WU4-UNITLESS", OWNER);
        foreign = givenSubsystem("WU4-FOREIGN", FOREIGN_OWNER);
        givenUnit(foreign, "wu4-foreign-unit");
        givenMatrix(unitless, OPS_MASTER, "OPS_MASTER");
        givenMatrix(unitless, PRIMARY_OPS, "PRIMARY_OPS");
        givenMatrix(foreign, FOREIGN_MASTER, "OPS_MASTER");
    }

    @Test
    void ops_master_saves_a_window_on_a_system_without_units() throws Exception {
        save(unitless, OPS_MASTER)
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(0))
            .andExpect(jsonPath("$.data.scope").value("SUBSYSTEM"))
            .andExpect(jsonPath("$.data.scopeId").value(unitless));

        assertThat(count("SELECT COUNT(*) FROM release_window"
            + " WHERE scope = 'SUBSYSTEM' AND scope_id = " + unitless)).isOne();
    }

    @Test
    void a_foreign_ops_master_cannot_save_the_unitless_system_window() throws Exception {
        save(unitless, FOREIGN_MASTER)
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(FORBIDDEN_CODE))
            .andExpect(jsonPath("$.data.subsystemId").value(unitless));

        assertThat(count("SELECT COUNT(*) FROM release_window")).isZero();
    }

    @Test
    void an_unrelated_user_cannot_save_the_unitless_system_window() throws Exception {
        save(unitless, OUTSIDER)
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(FORBIDDEN_CODE));

        assertThat(count("SELECT COUNT(*) FROM release_window")).isZero();
    }

    @Test
    void primary_ops_cannot_save_a_window() throws Exception {
        // window:manage is the OPS_MASTER's matrix point; base-info authority does not grant it.
        save(unitless, PRIMARY_OPS)
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(FORBIDDEN_CODE))
            .andExpect(jsonPath("$.data.perm").value("window:manage"));

        assertThat(count("SELECT COUNT(*) FROM release_window")).isZero();
    }

    // ------------------------------------------------------------------ fixtures

    private org.springframework.test.web.servlet.ResultActions save(long subsystemId, String caller)
            throws Exception {
        return mvc.perform(put("/api/v1/windows")
            .header(USER_HEADER, caller)
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"scope\":\"SUBSYSTEM\",\"scopeId\":" + subsystemId + ",\"enabled\":true,"
                + "\"rules\":[{\"dayOfWeek\":1,\"start\":\"09:00\",\"end\":\"10:00\"}]}"));
    }

    private long count(String sql) {
        Long value = jdbc.queryForObject(sql, Long.class);
        return value == null ? 0L : value;
    }

    private void givenUser(String userId, String... roles) {
        jdbc.update("INSERT INTO app_user (id, name, status, created_at)"
            + " VALUES (?, ?, 'ACTIVE', NOW(3))", userId, "用户" + userId);
        for (String role : roles) {
            jdbc.update("INSERT INTO user_role (user_id, role) VALUES (?, ?)", userId, role);
        }
    }

    private long givenSubsystem(String name, String ownerId) {
        jdbc.update("INSERT INTO subsystem (name, owner_id, status, created_at, updated_at)"
            + " VALUES (?, ?, 'ACTIVE', NOW(3), NOW(3))", name, ownerId);
        Long id = jdbc.queryForObject("SELECT id FROM subsystem WHERE name = ?", Long.class, name);
        return id == null ? 0L : id;
    }

    private long givenUnit(long subsystemId, String name) {
        jdbc.update("INSERT INTO deploy_unit (subsystem_id, name, type, owner_id, status,"
                + " created_at, updated_at) VALUES (?, ?, 'UNIT', 'wu4-owner', 'ACTIVE', NOW(3),"
                + " NOW(3))", subsystemId, name);
        Long id = jdbc.queryForObject("SELECT id FROM deploy_unit WHERE name = ?", Long.class,
            name);
        return id == null ? 0L : id;
    }

    private void givenMatrix(long subsystemId, String userId, String role) {
        jdbc.update("INSERT INTO subsystem_role (subsystem_id, user_id, role) VALUES (?, ?, ?)",
            subsystemId, userId, role);
    }
}
