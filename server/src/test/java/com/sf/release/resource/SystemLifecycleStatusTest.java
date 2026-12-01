package com.sf.release.resource;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * System lifecycle through the HTTP seam: a newly created system is {@code DRAFT} (not yet
 * online), base-info editing never moves the lifecycle state, and the list can be narrowed
 * by {@code status}. The schema, interceptor and duty matrix are the real ones.
 *
 * <p>Base-info editing belongs to {@code OPS_MASTER} only (Task 2), so the edit caller is a matrix
 * {@code OPS_MASTER} member, never the creator {@code PRIMARY_OPS} or a platform {@code OPS} role.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class SystemLifecycleStatusTest {

    private static final String USER_HEADER = "X-User-Id";
    private static final String OPS = "life-ops";
    private static final String MASTER = "life-master";

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper objectMapper;

    @BeforeEach
    void resetFixtures() {
        jdbc.update("DELETE FROM audit_log");
        jdbc.update("DELETE FROM subsystem_role");
        jdbc.update("DELETE FROM deploy_unit");
        jdbc.update("DELETE FROM subsystem");
        jdbc.update("DELETE FROM user_scope");
        jdbc.update("DELETE FROM user_role");
        jdbc.update("DELETE FROM app_user");
        // The shipped V40 grant, re-seeded so this class does not depend on which (cached)
        // test context/class last touched the shared role_permission table.
        jdbc.update("INSERT IGNORE INTO role_permission (role, perm)"
            + " VALUES ('OPS', 'system:create')");
        jdbc.update("INSERT INTO app_user (id, name, status, created_at)"
            + " VALUES (?, ?, 'ACTIVE', NOW(3))", OPS, "生命周期运维");
        jdbc.update("INSERT INTO user_role (user_id, role) VALUES (?, 'OPS')", OPS);
        jdbc.update("INSERT INTO user_scope (user_id, scope_type, scope_id) VALUES (?, 'ALL', 0)",
            OPS);
        jdbc.update("INSERT INTO app_user (id, name, status, created_at)"
            + " VALUES (?, ?, 'ACTIVE', NOW(3))", MASTER, "生命周期运维组长");
    }

    @Test
    void created_system_starts_as_draft_and_edit_does_not_change_status() throws Exception {
        long id = createSystem("LIFE-DRAFT");
        assertThat(statusOf(id)).isEqualTo("DRAFT");
        assertThat(createdAuditStatus(id)).isEqualTo("DRAFT");
        givenMatrix(id, MASTER, "OPS_MASTER");

        mvc.perform(put("/subsystems/{id}", id)
                .header(USER_HEADER, MASTER)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"LIFE-DRAFT-2\",\"ownerId\":\"" + OPS + "\"}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(0));

        assertThat(statusOf(id)).isEqualTo("DRAFT");
    }

    @Test
    void status_filter_returns_only_the_requested_lifecycle_state() throws Exception {
        long draft = createSystem("LIFE-DRAFT");
        long online = givenSystem("LIFE-ONLINE", "ONLINE");
        long offline = givenSystem("LIFE-OFFLINE", "OFFLINE");

        mvc.perform(get("/subsystems?status=DRAFT&pageSize=100")
                .header(USER_HEADER, OPS))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(0))
            .andExpect(jsonPath("$.data.total").value(1))
            .andExpect(jsonPath("$.data.records[0].id").value(draft))
            .andExpect(jsonPath("$.data.records[0].name").value("LIFE-DRAFT"));

        mvc.perform(get("/subsystems?status=ONLINE&pageSize=100")
                .header(USER_HEADER, OPS))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(0))
            .andExpect(jsonPath("$.data.total").value(1))
            .andExpect(jsonPath("$.data.records[0].id").value(online))
            .andExpect(jsonPath("$.data.records[0].name").value("LIFE-ONLINE"));

        mvc.perform(get("/subsystems?status=OFFLINE&pageSize=100")
                .header(USER_HEADER, OPS))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(0))
            .andExpect(jsonPath("$.data.total").value(1))
            .andExpect(jsonPath("$.data.records[0].id").value(offline))
            .andExpect(jsonPath("$.data.records[0].name").value("LIFE-OFFLINE"));

        mvc.perform(get("/subsystems?status=NOPE")
                .header(USER_HEADER, OPS))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(40000))
            .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers
                .containsString("状态筛选只能是 DRAFT/ONLINE/OFFLINE")));
    }

    @Test
    void a_lowercase_status_filter_is_normalized_and_a_blank_one_is_ignored() throws Exception {
        long draft = createSystem("LIFE-DRAFT");
        givenSystem("LIFE-ONLINE", "ONLINE");
        givenSystem("LIFE-OFFLINE", "OFFLINE");

        mvc.perform(get("/subsystems?status=draft&pageSize=100").header(USER_HEADER, OPS))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(0))
            .andExpect(jsonPath("$.data.total").value(1))
            .andExpect(jsonPath("$.data.records[0].id").value(draft));

        mvc.perform(get("/subsystems?status=&pageSize=100").header(USER_HEADER, OPS))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(0))
            .andExpect(jsonPath("$.data.total").value(3));
    }

    @Test
    void editing_an_online_system_keeps_it_online() throws Exception {
        long id = givenSystem("LIFE-ONLINE", "ONLINE");
        givenMatrix(id, MASTER, "OPS_MASTER");

        mvc.perform(put("/subsystems/{id}", id)
                .header(USER_HEADER, MASTER)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"LIFE-ONLINE-2\",\"ownerId\":\"" + OPS + "\"}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(0));

        assertThat(statusOf(id)).isEqualTo("ONLINE");
        assertThat(jdbc.queryForObject("SELECT name FROM subsystem WHERE id = ?", String.class, id))
            .isEqualTo("LIFE-ONLINE-2");
    }

    @Test
    void a_legacy_status_field_in_a_base_info_save_is_ignored() throws Exception {
        long id = createSystem("LIFE-LEGACY");
        givenMatrix(id, MASTER, "OPS_MASTER");

        mvc.perform(put("/subsystems/{id}", id)
                .header(USER_HEADER, MASTER)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"LIFE-LEGACY-2\",\"ownerId\":\"" + OPS + "\","
                    + "\"status\":\"ONLINE\"}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(0));

        assertThat(statusOf(id))
            .as("base-info saves never move the lifecycle state")
            .isEqualTo("DRAFT");
    }

    // ------------------------------------------------------------------ fixtures

    private long createSystem(String name) throws Exception {
        MvcResult result = mvc.perform(post("/subsystems")
                .header(USER_HEADER, OPS)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"" + name + "\",\"ownerId\":\"" + OPS + "\"}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(0))
            .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString())
            .path("data").asLong();
    }

    /** The creation audit row writes {@code status: DRAFT} in its after-snapshot. */
    private String createdAuditStatus(long id) throws Exception {
        String after = jdbc.queryForObject(
            "SELECT after_json FROM audit_log WHERE action = 'RESOURCE_UPDATE'"
                + " AND object_id = ? ORDER BY id DESC LIMIT 1", String.class,
            String.valueOf(id));
        return objectMapper.readTree(after).path("status").asText();
    }

    private long givenSystem(String name, String status) {
        jdbc.update("INSERT INTO subsystem (name, owner_id, status, created_at, updated_at)"
            + " VALUES (?, ?, ?, NOW(3), NOW(3))", name, OPS, status);
        Long id = jdbc.queryForObject("SELECT id FROM subsystem WHERE name = ?", Long.class, name);
        return id == null ? 0L : id;
    }

    private void givenMatrix(long subsystemId, String userId, String role) {
        jdbc.update("INSERT INTO subsystem_role (subsystem_id, user_id, role) VALUES (?, ?, ?)",
            subsystemId, userId, role);
    }

    private String statusOf(long id) {
        return jdbc.queryForObject("SELECT status FROM subsystem WHERE id = ?", String.class, id);
    }
}
