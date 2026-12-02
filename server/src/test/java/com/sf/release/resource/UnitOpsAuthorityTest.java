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

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Unit maintenance follows the duty matrix (system lifecycle / unit layout task 6): the four
 * operations roles of a system create, edit, bind CODING tasks and add DEs; a non-operations matrix
 * role is refused with 40009, and so is ADMIN, which has no operations role. The system state is
 * the second gate: an {@code OFFLINE} system is read-only even for its operations roles.
 *
 * <p>Every request goes through the real interceptor, so the duty matrix is what authenticates and
 * scopes the caller. The {@code setting:manage} permission is deliberately not seeded: the
 * operations roles do not hold it, and the endpoints no longer require it.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class UnitOpsAuthorityTest {

    private static final String USER_HEADER = "X-User-Id";
    private static final String OWNER = "t6-owner";
    private static final String ADMIN = "t6-admin";

    private static final List<String> OPS_ROLES =
        List.of("OPS_LEAD", "OPS_MASTER", "PRIMARY_OPS", "BACKUP_OPS");
    private static final List<String> NON_OPS_ROLES =
        List.of("DEV", "TEST", "PM", "PRODUCT", "DEV_LEAD");

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper objectMapper;

    @BeforeEach
    void resetFixtures() {
        jdbc.update("DELETE FROM audit_log");
        jdbc.update("DELETE FROM env_de");
        jdbc.update("DELETE FROM coding_task_binding");
        jdbc.update("DELETE FROM deploy_unit");
        jdbc.update("DELETE FROM subsystem_role");
        jdbc.update("DELETE FROM subsystem");
        jdbc.update("DELETE FROM user_scope");
        jdbc.update("DELETE FROM user_role WHERE user_id LIKE 't6-%'");
        jdbc.update("DELETE FROM app_user WHERE id LIKE 't6-%'");
        givenUser(OWNER);
        givenUser(ADMIN, "ADMIN");
    }

    @Test
    void every_ops_role_manages_units_of_a_draft_or_online_system() throws Exception {
        for (String status : List.of("DRAFT", "ONLINE")) {
            long subsystemId = givenSubsystem("T6-" + status, status);
            for (String role : OPS_ROLES) {
                String userId = "t6-" + role.toLowerCase();
                givenMatrix(userId, subsystemId, role);

                long unitId = createUnit(userId, subsystemId, "u-" + role.toLowerCase());
                updateUnit(userId, unitId);
                bindCodingTasks(userId, unitId);
                addEnvDe(userId, unitId);
            }
        }
    }

    @Test
    void a_non_ops_matrix_role_cannot_manage_units() throws Exception {
        long subsystemId = givenSubsystem("T6-NON-OPS", "ONLINE");
        for (String role : NON_OPS_ROLES) {
            String userId = "t6-" + role.toLowerCase();
            givenMatrix(userId, subsystemId, role);
            assertUnitWritesDenied(userId, subsystemId, "u-" + role.toLowerCase());
        }
    }

    @Test
    void admin_cannot_manage_units() throws Exception {
        long subsystemId = givenSubsystem("T6-ADMIN", "ONLINE");
        assertUnitWritesDenied(ADMIN, subsystemId, "u-admin");
    }

    @Test
    void an_offline_system_is_read_only_even_for_its_ops_roles() throws Exception {
        long subsystemId = givenSubsystem("T6-OFFLINE", "OFFLINE");
        for (String role : OPS_ROLES) {
            String userId = "t6-" + role.toLowerCase();
            givenMatrix(userId, subsystemId, role);
            assertUnitWritesDenied(userId, subsystemId, "u-" + role.toLowerCase());
        }
    }

    /**
     * The subsystem authority is derived from the loaded unit, so the boundary must be pinned:
     * an operations role on system A is not an operations role on system B, even when the caller
     * has unit scope on B's unit (so the refusal comes from the authority check, not the scope
     * guard).
     */
    @Test
    void an_ops_member_of_one_system_cannot_write_units_of_another() throws Exception {
        long ownSystem = givenSubsystem("T6-CROSS-OWN", "ONLINE");
        long foreignSystem = givenSubsystem("T6-CROSS-FOREIGN", "ONLINE");
        String userId = "t6-cross-a";
        givenMatrix(userId, ownSystem, "PRIMARY_OPS");
        long foreignUnit = givenUnit(foreignSystem, "t6-cross-unit-b");
        jdbc.update("INSERT INTO user_scope (user_id, scope_type, scope_id)"
            + " VALUES (?, 'UNIT', ?)", userId, foreignUnit);

        mvc.perform(put("/units/{id}", foreignUnit)
                .header(USER_HEADER, userId)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"t6-cross-renamed\",\"ownerId\":\"" + OWNER + "\"}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(40009));

        mvc.perform(put("/units/{id}/coding-tasks", foreignUnit)
                .header(USER_HEADER, userId)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"bindings\":[{\"taskKind\":\"BUILD\",\"taskId\":\"P-BUILD\"}]}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(40009));

        mvc.perform(post("/units/{id}/env-des", foreignUnit)
                .header(USER_HEADER, userId)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"envKind\":\"TEST\",\"deName\":\"de-cross\"}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(40009));

        mvc.perform(post("/units")
                .header(USER_HEADER, userId)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"subsystemId\":" + foreignSystem + ",\"name\":\"t6-cross-new\","
                    + "\"ownerId\":\"" + OWNER + "\"}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(40009));

        assertThat(jdbc.queryForObject("SELECT name FROM deploy_unit WHERE id = ?", String.class,
            foreignUnit)).isEqualTo("t6-cross-unit-b");
        assertThat(count("SELECT COUNT(*) FROM coding_task_binding WHERE unit_id = ?", foreignUnit))
            .isZero();
        assertThat(count("SELECT COUNT(*) FROM env_de WHERE unit_id = ?", foreignUnit)).isZero();
        assertThat(count("SELECT COUNT(*) FROM deploy_unit WHERE name = 't6-cross-new'")).isZero();
    }

    // ------------------------------------------------------------------ actions

    private long createUnit(String userId, long subsystemId, String name) throws Exception {
        MvcResult result = mvc.perform(post("/units")
                .header(USER_HEADER, userId)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"subsystemId\":" + subsystemId + ",\"name\":\"" + name + "\","
                    + "\"ownerId\":\"" + OWNER + "\"}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(0))
            .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString())
            .path("data").asLong();
    }

    private void updateUnit(String userId, long unitId) throws Exception {
        mvc.perform(put("/units/{id}", unitId)
                .header(USER_HEADER, userId)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"renamed-" + unitId + "\",\"ownerId\":\"" + OWNER + "\"}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(0));
    }

    private void bindCodingTasks(String userId, long unitId) throws Exception {
        mvc.perform(put("/units/{id}/coding-tasks", unitId)
                .header(USER_HEADER, userId)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"bindings\":[{\"taskKind\":\"BUILD\",\"taskId\":\"P-BUILD\"}]}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(0));
    }

    private void addEnvDe(String userId, long unitId) throws Exception {
        mvc.perform(post("/units/{id}/env-des", unitId)
                .header(USER_HEADER, userId)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"envKind\":\"TEST\",\"deName\":\"de-" + unitId + "\"}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(0));
    }

    /** Every write entry point answers 40009 for a caller without unit-maintenance authority. */
    private void assertUnitWritesDenied(String userId, long subsystemId, String name)
            throws Exception {
        mvc.perform(post("/units")
                .header(USER_HEADER, userId)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"subsystemId\":" + subsystemId + ",\"name\":\"" + name + "\","
                    + "\"ownerId\":\"" + OWNER + "\"}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(40009));
        assertThat(count("SELECT COUNT(*) FROM deploy_unit WHERE subsystem_id = ? AND name = ?",
            subsystemId, name))
            .as("a refused create writes no unit row")
            .isZero();

        long unitId = givenUnit(subsystemId, name + "-existing");

        mvc.perform(put("/units/{id}", unitId)
                .header(USER_HEADER, userId)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"" + name + "-v2\",\"ownerId\":\"" + OWNER + "\"}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(40009));
        assertThat(jdbc.queryForObject("SELECT name FROM deploy_unit WHERE id = ?", String.class,
            unitId))
            .as("a refused update leaves the unit unchanged")
            .isEqualTo(name + "-existing");

        mvc.perform(put("/units/{id}/coding-tasks", unitId)
                .header(USER_HEADER, userId)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"bindings\":[{\"taskKind\":\"BUILD\",\"taskId\":\"P-BUILD\"}]}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(40009));
        assertThat(count("SELECT COUNT(*) FROM coding_task_binding WHERE unit_id = ?", unitId))
            .as("a refused bind writes no binding row")
            .isZero();

        mvc.perform(post("/units/{id}/env-des", unitId)
                .header(USER_HEADER, userId)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"envKind\":\"TEST\",\"deName\":\"de-" + unitId + "\"}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(40009));
        assertThat(count("SELECT COUNT(*) FROM env_de WHERE unit_id = ?", unitId))
            .as("a refused DE create writes no env_de row")
            .isZero();
    }

    private int count(String sql, Object... args) {
        Integer rows = jdbc.queryForObject(sql, Integer.class, args);
        return rows == null ? 0 : rows;
    }

    // ------------------------------------------------------------------ fixtures

    private long givenSubsystem(String name, String status) {
        jdbc.update("INSERT INTO subsystem (name, owner_id, status, created_at, updated_at)"
            + " VALUES (?, ?, ?, NOW(3), NOW(3))", name, OWNER, status);
        Long id = jdbc.queryForObject("SELECT id FROM subsystem WHERE name = ?", Long.class, name);
        return id == null ? 0L : id;
    }

    private long givenUnit(long subsystemId, String name) {
        jdbc.update("INSERT INTO deploy_unit (subsystem_id, name, type, owner_id, status,"
                + " created_at, updated_at) VALUES (?, ?, 'UNIT', ?, 'ACTIVE', NOW(3), NOW(3))",
            subsystemId, name, OWNER);
        Long id = jdbc.queryForObject("SELECT id FROM deploy_unit WHERE name = ?", Long.class,
            name);
        return id == null ? 0L : id;
    }

    private void givenMatrix(String userId, long subsystemId, String role) {
        givenUser(userId);
        jdbc.update("INSERT INTO subsystem_role (subsystem_id, user_id, role, created_at)"
            + " VALUES (?, ?, ?, NOW(3))", subsystemId, userId, role);
    }

    private void givenUser(String userId, String... roles) {
        jdbc.update("INSERT IGNORE INTO app_user (id, name, status, created_at)"
            + " VALUES (?, ?, 'ACTIVE', NOW(3))", userId, "用户" + userId);
        for (String role : roles) {
            jdbc.update("INSERT INTO user_role (user_id, role) VALUES (?, ?)", userId, role);
        }
    }
}
