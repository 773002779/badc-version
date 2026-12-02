package com.sf.release.window;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sf.release.application.WindowService;
import com.sf.release.application.WindowView;
import com.sf.release.common.BizError;
import com.sf.release.common.BizException;
import com.sf.release.infra.security.TestUserContext;
import org.junit.jupiter.api.AfterEach;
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
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Task 7: a deployment unit may be created together with its own release window. The window write
 * shares the creation transaction, so an invalid window must roll the unit row back with it.
 *
 * <p>The HTTP seam is exercised with the real duty-matrix authentication: only the four operations
 * roles of the owning system may create a unit at all (task 6), so the window is only reachable
 * through them.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class UnitWindowCreationTest {

    private static final String USER_HEADER = "X-User-Id";
    private static final String OWNER = "t7-owner";
    private static final String OPS = "t7-primary";
    private static final List<String> OPS_ROLES =
        List.of("OPS_LEAD", "OPS_MASTER", "PRIMARY_OPS", "BACKUP_OPS");

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper objectMapper;
    @Autowired WindowService windows;

    private long subsystemId;

    @BeforeEach
    void resetFixtures() {
        jdbc.update("DELETE FROM window_exception");
        jdbc.update("DELETE FROM window_rule");
        jdbc.update("DELETE FROM release_window");
        jdbc.update("DELETE FROM audit_log");
        jdbc.update("DELETE FROM env_de");
        jdbc.update("DELETE FROM coding_task_binding");
        jdbc.update("DELETE FROM deploy_unit");
        jdbc.update("DELETE FROM subsystem_role");
        jdbc.update("DELETE FROM subsystem");
        jdbc.update("DELETE FROM user_scope");
        jdbc.update("DELETE FROM user_role WHERE user_id LIKE 't7-%'");
        jdbc.update("DELETE FROM app_user WHERE id LIKE 't7-%'");
        givenUser(OWNER);
        givenUser(OPS);
        subsystemId = givenSubsystem("T7-CREATE", "ONLINE");
        givenMatrix(OPS, subsystemId, "PRIMARY_OPS");
    }

    @AfterEach
    void clearUserContext() {
        TestUserContext.clear();
    }

    @Test
    void creating_a_unit_with_a_window_stores_a_unit_override() throws Exception {
        long unitId = createUnit(OPS, "api-with-window", validWindow());

        assertThat(count("SELECT COUNT(*) FROM release_window"
            + " WHERE scope = 'UNIT' AND scope_id = ?", unitId)).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM window_rule WHERE window_id ="
            + " (SELECT id FROM release_window WHERE scope = 'UNIT' AND scope_id = ?)", unitId))
            .isEqualTo(1);

        WindowView view = windows.effectiveWindowForUnit(unitId);
        assertThat(view).isNotNull();
        assertThat(view.scope()).isEqualTo("UNIT");
        assertThat(view.scopeId()).isEqualTo(unitId);
        assertThat(view.inherited()).isFalse();
        assertThat(view.rules()).extracting(WindowView.RuleView::dayOfWeek).containsExactly(2);
    }

    @Test
    void creating_a_unit_without_a_window_creates_no_override_and_inherits_the_subsystem_one()
            throws Exception {
        givenSubsystemWindow();
        long unitId = createUnit(OPS, "api-without-window", null);

        assertThat(count("SELECT COUNT(*) FROM release_window"
            + " WHERE scope = 'UNIT' AND scope_id = ?", unitId)).isZero();

        WindowView view = windows.effectiveWindowForUnit(unitId);
        assertThat(view).isNotNull();
        assertThat(view.scope()).isEqualTo("SUBSYSTEM");
        assertThat(view.inherited()).isTrue();
        assertThat(view.rules()).hasSize(1);
    }

    @Test
    void an_invalid_window_rolls_the_unit_creation_back() throws Exception {
        // Two overlapping Monday rules: WindowService rejects them with 40000.
        mvc.perform(post("/units")
                .header(USER_HEADER, OPS)
                .contentType(MediaType.APPLICATION_JSON)
                .content(createBody("api-bad-window", "{\"enabled\":true,\"rules\":["
                    + "{\"dayOfWeek\":1,\"start\":\"09:00\",\"end\":\"12:00\"},"
                    + "{\"dayOfWeek\":1,\"start\":\"11:00\",\"end\":\"13:00\"}]}")))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(40000));

        assertThat(count("SELECT COUNT(*) FROM deploy_unit"
            + " WHERE subsystem_id = ? AND name = ?", subsystemId, "api-bad-window"))
            .as("the unit row is rolled back with the failed window")
            .isZero();
        assertThat(count("SELECT COUNT(*) FROM release_window WHERE scope = 'UNIT'")).isZero();
    }

    @Test
    void create_for_unit_still_rejects_an_unknown_unit() {
        assertThatThrownBy(() -> windows.createForUnit(999_999L,
            new WindowService.SaveCommand("UNIT", 999_999L, true, null, List.of(), List.of())))
            .isInstanceOf(BizException.class)
            .extracting("error").isEqualTo(BizError.PARAM_INVALID);
    }

    @Test
    void every_ops_role_creates_a_unit_with_a_window_while_a_non_ops_role_is_refused()
            throws Exception {
        for (String role : OPS_ROLES) {
            String userId = "t7-" + role.toLowerCase();
            givenUser(userId);
            givenMatrix(userId, subsystemId, role);

            long unitId = createUnit(userId, "api-" + role.toLowerCase(), validWindow());
            assertThat(count("SELECT COUNT(*) FROM release_window"
                + " WHERE scope = 'UNIT' AND scope_id = ?", unitId))
                .as("role %s may attach a window", role)
                .isEqualTo(1);
        }

        String nonOps = "t7-dev";
        givenUser(nonOps);
        givenMatrix(nonOps, subsystemId, "DEV");

        mvc.perform(post("/units")
                .header(USER_HEADER, nonOps)
                .contentType(MediaType.APPLICATION_JSON)
                .content(createBody("api-dev", validWindow())))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(40009));

        assertThat(count("SELECT COUNT(*) FROM deploy_unit WHERE name = 'api-dev'")).isZero();
    }

    // ------------------------------------------------------------------ fixtures

    private long createUnit(String userId, String name, String windowJson) throws Exception {
        MvcResult result = mvc.perform(post("/units")
                .header(USER_HEADER, userId)
                .contentType(MediaType.APPLICATION_JSON)
                .content(createBody(name, windowJson)))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(0))
            .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString())
            .path("data").asLong();
    }

    private String createBody(String name, String windowJson) {
        return "{\"subsystemId\":" + subsystemId + ",\"name\":\"" + name + "\","
            + "\"ownerId\":\"" + OWNER + "\""
            + (windowJson == null ? "" : ",\"window\":" + windowJson) + "}";
    }

    private static String validWindow() {
        return "{\"enabled\":true,\"rules\":["
            + "{\"dayOfWeek\":2,\"start\":\"09:00\",\"end\":\"10:00\"}]}";
    }

    private void givenSubsystemWindow() {
        jdbc.update("INSERT INTO release_window (scope, scope_id, enabled, timezone,"
            + " created_at, updated_at) VALUES ('SUBSYSTEM', ?, 1, 'Asia/Shanghai', NOW(3), NOW(3))",
            subsystemId);
        Long windowId = jdbc.queryForObject("SELECT id FROM release_window"
            + " WHERE scope = 'SUBSYSTEM' AND scope_id = ?", Long.class, subsystemId);
        jdbc.update("INSERT INTO window_rule (window_id, day_of_week, start_time, end_time)"
            + " VALUES (?, 1, '22:00:00', '23:00:00')", windowId);
    }

    private int count(String sql, Object... args) {
        Integer rows = jdbc.queryForObject(sql, Integer.class, args);
        return rows == null ? 0 : rows;
    }

    private long givenSubsystem(String name, String status) {
        jdbc.update("INSERT INTO subsystem (name, owner_id, status, created_at, updated_at)"
            + " VALUES (?, ?, ?, NOW(3), NOW(3))", name, OWNER, status);
        Long id = jdbc.queryForObject("SELECT id FROM subsystem WHERE name = ?", Long.class, name);
        return id == null ? 0L : id;
    }

    private void givenMatrix(String userId, long subsystem, String role) {
        givenUser(userId);
        jdbc.update("INSERT INTO subsystem_role (subsystem_id, user_id, role, created_at)"
            + " VALUES (?, ?, ?, NOW(3))", subsystem, userId, role);
    }

    private void givenUser(String userId) {
        jdbc.update("INSERT IGNORE INTO app_user (id, name, status, created_at)"
            + " VALUES (?, ?, 'ACTIVE', NOW(3))", userId, "用户" + userId);
    }
}
