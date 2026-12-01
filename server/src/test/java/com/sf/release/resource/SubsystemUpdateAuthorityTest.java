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

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Base-info edit authority ({@code PUT /subsystems/{id}}) through the real interceptor: only the
 * system's {@code OPS_MASTER} may edit; {@code PRIMARY_OPS}, an unrelated caller and {@code ADMIN}
 * may not (40009, spec: ADMIN only backstops matrix personnel).
 *
 * <p>The request body has no {@code level} any more: base-info editing must leave the level
 * untouched (the level endpoint owns that field).
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class SubsystemUpdateAuthorityTest {

    private static final String USER_HEADER = "X-User-Id";
    private static final String PRIMARY_OPS = "ua-primary-ops";
    private static final String OPS_MASTER = "ua-ops-master";
    private static final String OUTSIDER = "ua-outsider";
    private static final String ADMIN = "ua-admin";
    private static final String OWNER = "ua-owner";
    private static final int FORBIDDEN_CODE = 40009;

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;

    private long target;

    @BeforeEach
    void resetFixtures() {
        jdbc.update("DELETE FROM audit_log");
        jdbc.update("DELETE FROM subsystem_role");
        jdbc.update("DELETE FROM deploy_unit");
        jdbc.update("DELETE FROM subsystem");
        jdbc.update("DELETE FROM user_role WHERE user_id LIKE 'ua-%'");
        jdbc.update("DELETE FROM app_user WHERE id LIKE 'ua-%'");

        givenUser(PRIMARY_OPS);
        givenUser(OPS_MASTER);
        givenUser(OUTSIDER);
        givenUser(ADMIN, "ADMIN");
        givenUser(OWNER);
        target = givenSubsystem("UA-TARGET", "L2");
        givenMatrix(target, PRIMARY_OPS, "PRIMARY_OPS");
        givenMatrix(target, OPS_MASTER, "OPS_MASTER");
    }

    @Test
    void primary_ops_may_not_edit_base_info() throws Exception {
        // Task 2 narrows base-info editing to OPS_MASTER; PRIMARY_OPS manages the matrix only.
        update("UA-HIJACKED", PRIMARY_OPS)
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(FORBIDDEN_CODE))
            .andExpect(jsonPath("$.data.subsystemId").value(target));

        assertThat(nameOf(target)).isEqualTo("UA-TARGET");
        assertThat(levelOf(target)).as("a rejected edit never changes the level").isEqualTo("L2");
    }

    @Test
    void ops_master_edits_base_info() throws Exception {
        update("UA-TARGET-OPS", OPS_MASTER)
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(0));

        assertThat(nameOf(target)).isEqualTo("UA-TARGET-OPS");
    }

    @Test
    void an_unrelated_user_is_denied() throws Exception {
        update("UA-HIJACKED", OUTSIDER)
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(FORBIDDEN_CODE))
            .andExpect(jsonPath("$.data.subsystemId").value(target));

        assertThat(nameOf(target)).isEqualTo("UA-TARGET");
    }

    @Test
    void admin_is_denied_base_info_editing() throws Exception {
        // V39: the platform fallback covers duty-matrix personnel only, never system attributes.
        update("UA-HIJACKED", ADMIN)
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(FORBIDDEN_CODE))
            .andExpect(jsonPath("$.data.subsystemId").value(target));

        assertThat(nameOf(target)).isEqualTo("UA-TARGET");
    }

    // ------------------------------------------------------------------ fixtures

    private org.springframework.test.web.servlet.ResultActions update(String name, String caller)
            throws Exception {
        return mvc.perform(put("/subsystems/{id}", target)
            .header(USER_HEADER, caller)
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"name\":\"" + name + "\",\"ownerId\":\"" + OWNER + "\","
                + "\"description\":\"新版\"}"));
    }

    private String nameOf(long subsystemId) {
        return jdbc.queryForObject("SELECT name FROM subsystem WHERE id = ?", String.class,
            subsystemId);
    }

    private String levelOf(long subsystemId) {
        return jdbc.queryForObject("SELECT level FROM subsystem WHERE id = ?", String.class,
            subsystemId);
    }

    private void givenUser(String userId, String... roles) {
        jdbc.update("INSERT INTO app_user (id, name, status, created_at)"
            + " VALUES (?, ?, 'ACTIVE', NOW(3))", userId, "用户" + userId);
        for (String role : roles) {
            jdbc.update("INSERT INTO user_role (user_id, role) VALUES (?, ?)", userId, role);
        }
    }

    private long givenSubsystem(String name, String level) {
        jdbc.update("INSERT INTO subsystem (name, owner_id, status, level, created_at, updated_at)"
            + " VALUES (?, ?, 'ONLINE', ?, NOW(3), NOW(3))", name, OWNER, level);
        Long id = jdbc.queryForObject("SELECT id FROM subsystem WHERE name = ?", Long.class, name);
        return id == null ? 0L : id;
    }

    private void givenMatrix(long subsystemId, String userId, String role) {
        jdbc.update("INSERT INTO subsystem_role (subsystem_id, user_id, role) VALUES (?, ?, ?)",
            subsystemId, userId, role);
    }
}
