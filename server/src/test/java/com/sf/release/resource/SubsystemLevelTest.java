package com.sf.release.resource;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The level endpoint ({@code PUT /subsystems/{id}/level}) through the real interceptor and test
 * schema: only the system's {@code OPS_MASTER} may change the level, {@code PRIMARY_OPS} and
 * {@code ADMIN} may not, an out-of-scope caller is 40009, an unknown level is 40000, and a change
 * persists with a before/after {@code RESOURCE_UPDATE} audit row (an unchanged level is a no-op
 * with no audit row).
 *
 * <p>Level is no longer part of the base-info update; this endpoint is its only write path.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class SubsystemLevelTest {

    private static final String USER_HEADER = "X-User-Id";
    private static final String OPS_MASTER = "lv-ops-master";
    private static final String PRIMARY_OPS = "lv-primary-ops";
    private static final String FOREIGN_MASTER = "lv-foreign-master";
    private static final String OUTSIDER = "lv-outsider";
    private static final String ADMIN = "lv-admin";
    private static final String OWNER = "lv-owner";
    private static final String FOREIGN_OWNER = "lv-foreign-owner";
    private static final int PARAM_INVALID_CODE = 40000;
    private static final int FORBIDDEN_CODE = 40009;

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;

    private long target;
    private long foreign;

    @BeforeEach
    void resetFixtures() {
        jdbc.update("DELETE FROM audit_log");
        jdbc.update("DELETE FROM subsystem_role");
        jdbc.update("DELETE FROM deploy_unit");
        jdbc.update("DELETE FROM subsystem");
        jdbc.update("DELETE FROM user_role WHERE user_id LIKE 'lv-%'");
        jdbc.update("DELETE FROM app_user WHERE id LIKE 'lv-%'");

        givenUser(OPS_MASTER);
        givenUser(PRIMARY_OPS);
        givenUser(FOREIGN_MASTER);
        givenUser(OUTSIDER);
        givenUser(ADMIN, "ADMIN");
        givenUser(OWNER);
        givenUser(FOREIGN_OWNER);
        target = givenSubsystem("LV-TARGET", OWNER, "L3");
        foreign = givenSubsystem("LV-FOREIGN", FOREIGN_OWNER, "L3");
        givenMatrix(target, OPS_MASTER, "OPS_MASTER");
        givenMatrix(target, PRIMARY_OPS, "PRIMARY_OPS");
        // A foreign OPS_MASTER holds window/level authority on its own system only.
        givenMatrix(foreign, FOREIGN_MASTER, "OPS_MASTER");
    }

    @Test
    void ops_master_changes_the_level_normalizes_it_and_writes_audit() throws Exception {
        mvc.perform(put("/subsystems/{id}/level", target)
                .header(USER_HEADER, OPS_MASTER)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"level\":\" l2 \"}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(0));

        assertThat(levelOf(target)).isEqualTo("L2");
        Map<String, Object> row = jdbc.queryForMap(
            "SELECT action, object_id, scope_subsystem_id, before_json, after_json"
                + " FROM audit_log WHERE action = 'RESOURCE_UPDATE'");
        assertThat(row.get("object_id")).isEqualTo(String.valueOf(target));
        assertThat(((Number) row.get("scope_subsystem_id")).longValue()).isEqualTo(target);
        assertThat((String) row.get("before_json")).contains("\"level\": \"L3\"");
        assertThat((String) row.get("after_json")).contains("\"level\": \"L2\"");
    }

    @Test
    void an_unchanged_level_is_a_noop_with_no_audit_row() throws Exception {
        mvc.perform(put("/subsystems/{id}/level", target)
                .header(USER_HEADER, OPS_MASTER)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"level\":\"L3\"}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(0));

        assertThat(levelOf(target)).isEqualTo("L3");
        assertThat(count("SELECT COUNT(*) FROM audit_log")).isZero();
    }

    @Test
    void primary_ops_cannot_change_the_level() throws Exception {
        mvc.perform(put("/subsystems/{id}/level", target)
                .header(USER_HEADER, PRIMARY_OPS)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"level\":\"L1\"}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(FORBIDDEN_CODE))
            .andExpect(jsonPath("$.data.subsystemId").value(target));

        assertThat(levelOf(target)).isEqualTo("L3");
        assertThat(count("SELECT COUNT(*) FROM audit_log")).isZero();
    }

    @Test
    void a_foreign_ops_master_cannot_change_the_level() throws Exception {
        mvc.perform(put("/subsystems/{id}/level", target)
                .header(USER_HEADER, FOREIGN_MASTER)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"level\":\"L1\"}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(FORBIDDEN_CODE))
            .andExpect(jsonPath("$.data.subsystemId").value(target));

        assertThat(levelOf(target)).isEqualTo("L3");
    }

    @Test
    void an_unrelated_user_cannot_change_the_level() throws Exception {
        mvc.perform(put("/subsystems/{id}/level", target)
                .header(USER_HEADER, OUTSIDER)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"level\":\"L1\"}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(FORBIDDEN_CODE))
            .andExpect(jsonPath("$.data.subsystemId").value(target));
    }

    @Test
    void admin_cannot_change_the_level() throws Exception {
        // V39: ADMIN is the duty-matrix personnel fallback, never the system's own attributes.
        mvc.perform(put("/subsystems/{id}/level", target)
                .header(USER_HEADER, ADMIN)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"level\":\"L1\"}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(FORBIDDEN_CODE))
            .andExpect(jsonPath("$.data.subsystemId").value(target));

        assertThat(levelOf(target)).isEqualTo("L3");
    }

    @Test
    void an_unknown_level_is_a_parameter_error() throws Exception {
        mvc.perform(put("/subsystems/{id}/level", target)
                .header(USER_HEADER, OPS_MASTER)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"level\":\"L4\"}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(PARAM_INVALID_CODE))
            .andExpect(jsonPath("$.data.level").value("L4"));

        assertThat(levelOf(target)).isEqualTo("L3");
        assertThat(count("SELECT COUNT(*) FROM audit_log")).isZero();
    }

    @Test
    void a_blank_level_is_a_parameter_error() throws Exception {
        mvc.perform(put("/subsystems/{id}/level", target)
                .header(USER_HEADER, OPS_MASTER)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"level\":\"   \"}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(PARAM_INVALID_CODE));

        assertThat(levelOf(target)).isEqualTo("L3");
    }

    // ------------------------------------------------------------------ fixtures

    private String levelOf(long subsystemId) {
        return jdbc.queryForObject("SELECT level FROM subsystem WHERE id = ?", String.class,
            subsystemId);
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

    private long givenSubsystem(String name, String ownerId, String level) {
        jdbc.update("INSERT INTO subsystem (name, owner_id, status, level, created_at, updated_at)"
            + " VALUES (?, ?, 'ACTIVE', ?, NOW(3), NOW(3))", name, ownerId, level);
        Long id = jdbc.queryForObject("SELECT id FROM subsystem WHERE name = ?", Long.class, name);
        return id == null ? 0L : id;
    }

    private void givenMatrix(long subsystemId, String userId, String role) {
        jdbc.update("INSERT INTO subsystem_role (subsystem_id, user_id, role) VALUES (?, ?, ?)",
            subsystemId, userId, role);
    }
}
