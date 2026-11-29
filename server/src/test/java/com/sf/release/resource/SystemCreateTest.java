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

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Creation is an operations responsibility (system:create): OPS / OPS_LEAD may create a system,
 * ADMIN may not, and the creator becomes the new system's PRIMARY_OPS in the same transaction.
 * The optional initial roles are restricted to the four roles a creator is allowed to staff up
 * front; the shared matrix rules reject unknown/inactive members, duplicates, a second
 * PRIMARY_OPS and the C20 development/operations overlap.
 *
 * <p>The HTTP seam is exercised with the real interceptor and the real test schema: the caller
 * identity comes from the {@code X-User-Id} header, the permission point from
 * {@code role_permission} and the matrix rows are read back through {@link JdbcTemplate}.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class SystemCreateTest {

    private static final String USER_HEADER = "X-User-Id";
    private static final String OPS = "sc-ops";
    private static final String OPS_LEAD = "sc-ops-lead";
    private static final String DEV = "sc-dev";
    private static final String ADMIN = "sc-admin";
    private static final String OWNER = "sc-owner";
    private static final String PM = "sc-pm";
    private static final String DEV_LEAD = "sc-dev-lead";
    private static final String OPS_MANAGER = "sc-ops-manager";
    private static final String OPS_MASTER = "sc-ops-master";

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
        jdbc.update("INSERT IGNORE INTO role_permission (role, perm)"
            + " VALUES ('OPS_LEAD', 'system:create')");

        givenUser(OPS, "OPS");
        givenUser(OPS_LEAD, "OPS_LEAD");
        givenUser(DEV, "DEV");
        givenUser(ADMIN, "ADMIN");
        givenUser(OWNER);
        givenUser(PM);
        givenUser(DEV_LEAD);
        givenUser(OPS_MANAGER);
        givenUser(OPS_MASTER);
        givenAllScope(OPS);
        givenAllScope(OPS_LEAD);
    }

    @Test
    void ops_and_ops_lead_may_create_and_the_creator_becomes_primary_ops() throws Exception {
        long byOps = createAs(OPS, "SC-BY-OPS", null);
        long byOpsLead = createAs(OPS_LEAD, "SC-BY-OPS-LEAD", null);

        assertThat(matrix(byOps)).containsExactly(Map.entry("PRIMARY_OPS", OPS));
        assertThat(matrix(byOpsLead)).containsExactly(Map.entry("PRIMARY_OPS", OPS_LEAD));
    }

    @Test
    void a_caller_without_system_create_is_forbidden() throws Exception {
        // ADMIN is personnel/platform configuration only (V39); it no longer creates systems.
        for (String caller : List.of(DEV, ADMIN)) {
            mvc.perform(post("/subsystems")
                    .header(USER_HEADER, caller)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(body("SC-DENIED", null)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(40009))
                .andExpect(jsonPath("$.traceId").isNotEmpty());
        }
        assertThat(subsystemCount("SC-DENIED")).isZero();
    }

    @Test
    void the_allowed_initial_roles_are_written_to_the_matrix() throws Exception {
        long id = createAs(OPS_LEAD, "SC-INITIAL", List.of(
            role("PM", PM),
            role("DEV_LEAD", DEV_LEAD),
            role("OPS_LEAD", OPS_MANAGER),
            role("OPS_MASTER", OPS_MASTER)));

        assertThat(matrix(id)).containsExactlyInAnyOrder(
            Map.entry("PRIMARY_OPS", OPS_LEAD),
            Map.entry("PM", PM),
            Map.entry("DEV_LEAD", DEV_LEAD),
            Map.entry("OPS_LEAD", OPS_MANAGER),
            Map.entry("OPS_MASTER", OPS_MASTER));
    }

    @Test
    void an_initial_role_the_creator_may_not_staff_is_a_40000() throws Exception {
        for (String role : List.of("PRODUCT", "DEV", "TEST", "PRIMARY_OPS", "BACKUP_OPS")) {
            String name = "SC-BAD-" + role;
            mvc.perform(post("/subsystems")
                    .header(USER_HEADER, OPS)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(body(name, List.of(role(role, PM)))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(40000))
                .andExpect(jsonPath("$.traceId").isNotEmpty());
            assertThat(subsystemCount(name)).as("rejected creation leaves no system").isZero();
        }
    }

    @Test
    void an_initial_member_must_exist_and_be_active() throws Exception {
        jdbc.update("INSERT INTO app_user (id, name, status, created_at)"
            + " VALUES ('sc-off', '离职者', 'INACTIVE', NOW(3))");

        for (String userId : List.of("sc-off", "sc-ghost")) {
            mvc.perform(post("/subsystems")
                    .header(USER_HEADER, OPS)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(body("SC-MEMBER-" + userId, List.of(role("PM", userId)))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(40000))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers
                    .containsString("不存在或已停用")));
        }
    }

    @Test
    void the_creator_cannot_take_a_development_role_on_the_same_system() throws Exception {
        mvc.perform(post("/subsystems")
                .header(USER_HEADER, OPS_LEAD)
                .contentType(MediaType.APPLICATION_JSON)
                .content(body("SC-C20", List.of(role("DEV_LEAD", OPS_LEAD)))))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(40000))
            .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers
                .containsString("按 C20")));

        assertThat(subsystemCount("SC-C20")).as("the failed create rolls back").isZero();
    }

    @Test
    void the_creator_cannot_appoint_themselves_as_ops_lead_or_ops_master() throws Exception {
        for (String role : List.of("OPS_LEAD", "OPS_MASTER")) {
            String name = "SC-SELF-" + role;
            mvc.perform(post("/subsystems")
                    .header(USER_HEADER, OPS_LEAD)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(body(name, List.of(role(role, OPS_LEAD)))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(40000))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers
                    .containsString("创建人不能把自己")));
            assertThat(subsystemCount(name)).as("a rejected self-appointment leaves no system")
                .isZero();
        }
    }

    @Test
    void the_creator_may_staff_themselves_as_pm() throws Exception {
        long id = createAs(OPS_LEAD, "SC-SELF-PM", List.of(role("PM", OPS_LEAD)));

        assertThat(matrix(id)).containsExactlyInAnyOrder(
            Map.entry("PRIMARY_OPS", OPS_LEAD),
            Map.entry("PM", OPS_LEAD));
    }

    @Test
    void a_null_initial_role_entry_is_a_40000_instead_of_a_50000() throws Exception {
        mvc.perform(post("/subsystems")
                .header(USER_HEADER, OPS)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"SC-NULL-ROLE\",\"ownerId\":\"" + OWNER
                    + "\",\"initialRoles\":[null]}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(40000))
            .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers
                .containsString("职责行不能为空")));

        assertThat(subsystemCount("SC-NULL-ROLE")).as("the failed create rolls back").isZero();
    }

    @Test
    void without_initial_roles_the_matrix_is_only_the_creator_as_primary_ops() throws Exception {
        long id = createAs(OPS, "SC-SOLO", null);

        assertThat(matrix(id)).containsExactly(Map.entry("PRIMARY_OPS", OPS));
    }

    // ------------------------------------------------------------------ fixtures

    private long createAs(String caller, String name,
                          List<Map<String, String>> initialRoles) throws Exception {
        MvcResult result = mvc.perform(post("/subsystems")
                .header(USER_HEADER, caller)
                .contentType(MediaType.APPLICATION_JSON)
                .content(body(name, initialRoles)))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(0))
            .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString())
            .path("data").asLong();
    }

    private String body(String name, List<Map<String, String>> initialRoles) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("name", name);
        body.put("ownerId", OWNER);
        if (initialRoles != null) {
            body.put("initialRoles", initialRoles);
        }
        return objectMapper.writeValueAsString(body);
    }

    private static Map<String, String> role(String role, String userId) {
        Map<String, String> assignment = new LinkedHashMap<>();
        assignment.put("role", role);
        assignment.put("userId", userId);
        return assignment;
    }

    private List<Map.Entry<String, String>> matrix(long subsystemId) {
        return jdbc.query("SELECT role, user_id FROM subsystem_role WHERE subsystem_id = ?"
                + " ORDER BY role, user_id",
            (rs, rowNum) -> Map.entry(rs.getString("role"), rs.getString("user_id")),
            subsystemId);
    }

    private int subsystemCount(String name) {
        Integer count = jdbc.queryForObject(
            "SELECT COUNT(*) FROM subsystem WHERE name = ?", Integer.class, name);
        return count == null ? 0 : count;
    }

    private void givenUser(String userId, String... roles) {
        jdbc.update("INSERT INTO app_user (id, name, status, created_at)"
            + " VALUES (?, ?, 'ACTIVE', NOW(3))", userId, "用户" + userId);
        for (String role : roles) {
            jdbc.update("INSERT INTO user_role (user_id, role) VALUES (?, ?)", userId, role);
        }
    }

    private void givenAllScope(String userId) {
        jdbc.update("INSERT INTO user_scope (user_id, scope_type, scope_id) VALUES (?, 'ALL', 0)",
            userId);
    }
}
