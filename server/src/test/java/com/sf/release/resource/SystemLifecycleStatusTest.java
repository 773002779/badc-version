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
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class SystemLifecycleStatusTest {

    private static final String USER_HEADER = "X-User-Id";
    private static final String OPS = "life-ops";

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
    }

    @Test
    void created_system_starts_as_draft_and_edit_does_not_change_status() throws Exception {
        long id = createSystem("LIFE-DRAFT");
        assertThat(statusOf(id)).isEqualTo("DRAFT");

        mvc.perform(put("/subsystems/{id}", id)
                .header(USER_HEADER, OPS)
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

        mvc.perform(get("/subsystems?status=NOPE")
                .header(USER_HEADER, OPS))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(40000))
            .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers
                .containsString("状态筛选只能是 DRAFT/ONLINE/OFFLINE")));
    }

    @Test
    void editing_an_online_system_keeps_it_online() throws Exception {
        long id = givenSystem("LIFE-ONLINE", "ONLINE");
        jdbc.update("INSERT INTO subsystem_role (subsystem_id, user_id, role) VALUES (?, ?, ?)",
            id, OPS, "PRIMARY_OPS");

        mvc.perform(put("/subsystems/{id}", id)
                .header(USER_HEADER, OPS)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"LIFE-ONLINE-2\",\"ownerId\":\"" + OPS + "\"}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(0));

        assertThat(statusOf(id)).isEqualTo("ONLINE");
        assertThat(jdbc.queryForObject("SELECT name FROM subsystem WHERE id = ?", String.class, id))
            .isEqualTo("LIFE-ONLINE-2");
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

    private long givenSystem(String name, String status) {
        jdbc.update("INSERT INTO subsystem (name, owner_id, status, created_at, updated_at)"
            + " VALUES (?, ?, ?, NOW(3), NOW(3))", name, OPS, status);
        Long id = jdbc.queryForObject("SELECT id FROM subsystem WHERE name = ?", Long.class, name);
        return id == null ? 0L : id;
    }

    private String statusOf(long id) {
        return jdbc.queryForObject("SELECT status FROM subsystem WHERE id = ?", String.class, id);
    }
}
