package com.sf.release.web.controller;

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

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * HTTP seam of the duty matrix: the {@code /api/v1/matrix} contract, the {@code setting:manage}
 * gate on PUT, the read-side data scope and the by-user lookup, using the real interceptor,
 * auth provider and test schema.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class MatrixControllerTest {

    private static final String USER_HEADER = "X-User-Id";
    private static final String ADMIN = "mx-admin";
    private static final String DEV = "mx-dev";

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;

    private long subsystemId;

    @BeforeEach
    void resetFixtures() {
        jdbc.update("DELETE FROM audit_log");
        jdbc.update("DELETE FROM subsystem_role");
        jdbc.update("DELETE FROM deploy_unit");
        jdbc.update("DELETE FROM subsystem");
        jdbc.update("DELETE FROM user_scope");
        jdbc.update("DELETE FROM user_role");
        jdbc.update("DELETE FROM app_user");
        givenUser(ADMIN, "管理员", "ADMIN");
        givenUser(DEV, "研发乙");
        subsystemId = givenSubsystem("MX-HTTP");
        givenUnit(subsystemId, "mx-http-unit");
    }

    @Test
    void save_replaces_the_matrix_and_read_returns_it_in_role_order() throws Exception {
        jdbc.update("INSERT INTO subsystem_role (subsystem_id, user_id, role) VALUES (?, ?, ?)",
            subsystemId, DEV, "PM");

        mvc.perform(put("/api/v1/matrix")
                .param("subsystemId", String.valueOf(subsystemId))
                .header(USER_HEADER, ADMIN)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"rows\":[{\"role\":\"PRIMARY_OPS\",\"userId\":\"" + ADMIN + "\"},"
                    + "{\"role\":\"DEV\",\"userId\":\"" + DEV + "\"}]}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(0))
            .andExpect(jsonPath("$.data.length()").value(2))
            .andExpect(jsonPath("$.data[0].role").value("DEV"))
            .andExpect(jsonPath("$.data[0].roleLabel").value("研发"))
            .andExpect(jsonPath("$.data[0].userName").value("研发乙"))
            .andExpect(jsonPath("$.data[1].role").value("PRIMARY_OPS"));

        mvc.perform(get("/api/v1/matrix")
                .param("subsystemId", String.valueOf(subsystemId))
                .header(USER_HEADER, ADMIN))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(0))
            .andExpect(jsonPath("$.data.length()").value(2))
            .andExpect(jsonPath("$.data[0].role").value("DEV"))
            .andExpect(jsonPath("$.data[0].userId").value(DEV))
            .andExpect(jsonPath("$.data[1].role").value("PRIMARY_OPS"));
    }

    @Test
    void save_requires_setting_manage() throws Exception {
        mvc.perform(put("/api/v1/matrix")
                .param("subsystemId", String.valueOf(subsystemId))
                .header(USER_HEADER, DEV)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"rows\":[{\"role\":\"DEV\",\"userId\":\"" + DEV + "\"}]}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(40009))
            .andExpect(jsonPath("$.traceId").isNotEmpty());

        Integer count = jdbc.queryForObject(
            "SELECT COUNT(*) FROM subsystem_role WHERE subsystem_id = ?", Integer.class,
            subsystemId);
        assertThat(count).as("a denied save must not write matrix rows").isZero();
    }

    @Test
    void save_without_a_body_is_a_40000_and_keeps_the_matrix() throws Exception {
        seedPmRow();

        mvc.perform(put("/api/v1/matrix")
                .param("subsystemId", String.valueOf(subsystemId))
                .header(USER_HEADER, ADMIN)
                .contentType(MediaType.APPLICATION_JSON))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(40000));

        assertThat(matrixCount()).as("an omitted body must never clear the matrix").isEqualTo(1);
    }

    @Test
    void save_with_null_rows_is_a_40000_and_only_an_empty_array_clears() throws Exception {
        seedPmRow();

        mvc.perform(put("/api/v1/matrix")
                .param("subsystemId", String.valueOf(subsystemId))
                .header(USER_HEADER, ADMIN)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"rows\":null}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(40000));

        assertThat(matrixCount()).as("rows: null must not clear").isEqualTo(1);

        mvc.perform(put("/api/v1/matrix")
                .param("subsystemId", String.valueOf(subsystemId))
                .header(USER_HEADER, ADMIN)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"rows\":[]}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(0))
            .andExpect(jsonPath("$.data.length()").value(0));

        assertThat(matrixCount()).as("an explicit empty array clears").isZero();
    }

    @Test
    void read_of_a_subsystem_outside_the_data_scope_is_40009() throws Exception {
        mvc.perform(get("/api/v1/matrix")
                .param("subsystemId", String.valueOf(subsystemId))
                .header(USER_HEADER, DEV))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(40009))
            .andExpect(jsonPath("$.data.subsystemId").value(subsystemId));
    }

    @Test
    void by_user_lists_the_systems_of_the_person_with_an_optional_role() throws Exception {
        givenUser("01388007", "张三");
        givenUser("01388008", "李四");
        jdbc.update("INSERT INTO subsystem_role (subsystem_id, user_id, role) VALUES (?, ?, ?)",
            subsystemId, "01388007", "DEV");
        jdbc.update("INSERT INTO subsystem_role (subsystem_id, user_id, role) VALUES (?, ?, ?)",
            subsystemId, "01388007", "PM");
        jdbc.update("INSERT INTO subsystem_role (subsystem_id, user_id, role) VALUES (?, ?, ?)",
            subsystemId, "01388008", "TEST");

        mvc.perform(get("/api/v1/matrix/by-user")
                .param("keyword", "0138800")
                .header(USER_HEADER, DEV))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(0))
            .andExpect(jsonPath("$.data.length()").value(3))
            .andExpect(jsonPath("$.data[0].subsystemName").value("MX-HTTP"))
            .andExpect(jsonPath("$.data[0].role").value("PM"))
            .andExpect(jsonPath("$.data[0].roleLabel").value("项管"))
            .andExpect(jsonPath("$.data[0].userName").value("张三"));

        mvc.perform(get("/api/v1/matrix/by-user")
                .param("keyword", "0138800")
                .param("role", "DEV")
                .header(USER_HEADER, DEV))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(0))
            .andExpect(jsonPath("$.data.length()").value(1))
            .andExpect(jsonPath("$.data[0].role").value("DEV"));
    }

    @Test
    void user_search_returns_the_active_directory_matches() throws Exception {
        givenUser("01388007", "张三");

        mvc.perform(get("/api/v1/users")
                .param("keyword", "张")
                .header(USER_HEADER, DEV))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(0))
            .andExpect(jsonPath("$.data[0].id").value("01388007"))
            .andExpect(jsonPath("$.data[0].name").value("张三"))
            .andExpect(jsonPath("$.data[0].status").value("ACTIVE"));
    }

    private void seedPmRow() {
        jdbc.update("INSERT INTO subsystem_role (subsystem_id, user_id, role) VALUES (?, ?, 'PM')",
            subsystemId, DEV);
    }

    private int matrixCount() {
        Integer count = jdbc.queryForObject(
            "SELECT COUNT(*) FROM subsystem_role WHERE subsystem_id = ?", Integer.class,
            subsystemId);
        return count == null ? 0 : count;
    }

    private void givenUser(String id, String name, String... roles) {
        jdbc.update("INSERT INTO app_user (id, name, status, created_at)"
            + " VALUES (?, ?, 'ACTIVE', NOW(3))", id, name);
        for (String role : roles) {
            jdbc.update("INSERT INTO user_role (user_id, role) VALUES (?, ?)", id, role);
        }
    }

    private long givenSubsystem(String name) {
        jdbc.update("INSERT INTO subsystem (name, owner_id, status, created_at, updated_at)"
            + " VALUES (?, ?, 'ACTIVE', NOW(3), NOW(3))", name, ADMIN);
        Long id = jdbc.queryForObject("SELECT id FROM subsystem WHERE name = ?", Long.class, name);
        return id == null ? 0L : id;
    }

    private void givenUnit(long subsystemId, String name) {
        jdbc.update("INSERT INTO deploy_unit (subsystem_id, name, type, owner_id, status,"
            + " created_at, updated_at) VALUES (?, ?, 'UNIT', ?, 'ACTIVE', NOW(3), NOW(3))",
            subsystemId, name, ADMIN);
    }
}
