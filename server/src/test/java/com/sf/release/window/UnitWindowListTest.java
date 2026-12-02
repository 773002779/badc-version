package com.sf.release.window;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Task 7: the duty matrix needs one read that lists every unit of a subsystem with its effective
 * release window. {@code configured} is a top-level flag on each entry (true only when the unit has
 * its own {@code UNIT} row); {@code window} stays the effective, possibly inherited view.
 *
 * <p>The read is deliberately open to every logged-in user: a matrix member of the system must be
 * able to list its units even when those units are outside their data scope.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class UnitWindowListTest {

    private static final String USER_HEADER = "X-User-Id";
    private static final String READER = "t7-reader";
    private static final String OWNER = "t7-owner";

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;

    private long subsystemId;

    @BeforeEach
    void resetFixtures() {
        jdbc.update("DELETE FROM window_exception");
        jdbc.update("DELETE FROM window_rule");
        jdbc.update("DELETE FROM release_window");
        jdbc.update("DELETE FROM deploy_unit");
        jdbc.update("DELETE FROM subsystem_role");
        jdbc.update("DELETE FROM subsystem");
        jdbc.update("DELETE FROM user_scope");
        jdbc.update("DELETE FROM user_role WHERE user_id LIKE 't7-%'");
        jdbc.update("DELETE FROM app_user WHERE id LIKE 't7-%'");
        // READER has no matrix role and no unit scope: the list endpoint must still serve them.
        givenUser(READER);
        subsystemId = givenSubsystem("T7-LIST");
    }

    @Test
    void lists_each_unit_with_its_effective_window_and_the_inherited_marker() throws Exception {
        givenSubsystemWindow();
        long withOverride = givenUnit("a-override");
        givenUnitWindow(withOverride, 2, "09:00:00", "10:00:00");
        long inherited = givenUnit("b-inherited");

        mvc.perform(get("/api/v1/windows/subsystem/{subsystemId}/units", subsystemId)
                .header(USER_HEADER, READER))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(0))
            .andExpect(jsonPath("$.data.length()").value(2))
            .andExpect(jsonPath("$.data[0].unitId").value(withOverride))
            .andExpect(jsonPath("$.data[0].unitName").value("a-override"))
            .andExpect(jsonPath("$.data[0].type").value("UNIT"))
            .andExpect(jsonPath("$.data[0].configured").value(true))
            .andExpect(jsonPath("$.data[0].window.scope").value("UNIT"))
            .andExpect(jsonPath("$.data[0].window.scopeId").value(withOverride))
            .andExpect(jsonPath("$.data[0].window.inherited").value(false))
            .andExpect(jsonPath("$.data[1].unitId").value(inherited))
            .andExpect(jsonPath("$.data[1].configured").value(false))
            .andExpect(jsonPath("$.data[1].window.scope").value("SUBSYSTEM"))
            .andExpect(jsonPath("$.data[1].window.inherited").value(true));
    }

    @Test
    void a_unit_without_any_window_answers_configured_false_and_no_window() throws Exception {
        long unitId = givenUnit("bare");

        mvc.perform(get("/api/v1/windows/subsystem/{subsystemId}/units", subsystemId)
                .header(USER_HEADER, READER))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(0))
            .andExpect(jsonPath("$.data[0].unitId").value(unitId))
            .andExpect(jsonPath("$.data[0].configured").value(false))
            .andExpect(jsonPath("$.data[0].window").doesNotExist());
    }

    @Test
    void any_logged_in_user_can_read_the_unit_windows() throws Exception {
        givenUnit("readable");

        mvc.perform(get("/api/v1/windows/subsystem/{subsystemId}/units", subsystemId)
                .header(USER_HEADER, READER))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(0))
            .andExpect(jsonPath("$.data.length()").value(1))
            .andExpect(jsonPath("$.data[0].unitName").value("readable"));
    }

    // ------------------------------------------------------------------ fixtures

    private long givenSubsystem(String name) {
        jdbc.update("INSERT INTO subsystem (name, owner_id, status, created_at, updated_at)"
            + " VALUES (?, ?, 'ONLINE', NOW(3), NOW(3))", name, OWNER);
        Long id = jdbc.queryForObject("SELECT id FROM subsystem WHERE name = ?", Long.class, name);
        return id == null ? 0L : id;
    }

    private long givenUnit(String name) {
        jdbc.update("INSERT INTO deploy_unit (subsystem_id, name, type, owner_id, status,"
                + " created_at, updated_at) VALUES (?, ?, 'UNIT', ?, 'ACTIVE', NOW(3), NOW(3))",
            subsystemId, name, OWNER);
        Long id = jdbc.queryForObject("SELECT id FROM deploy_unit WHERE name = ?", Long.class,
            name);
        return id == null ? 0L : id;
    }

    private void givenSubsystemWindow() {
        jdbc.update("INSERT INTO release_window (scope, scope_id, enabled, timezone, created_at,"
            + " updated_at) VALUES ('SUBSYSTEM', ?, 1, 'Asia/Shanghai', NOW(3), NOW(3))",
            subsystemId);
        Long windowId = jdbc.queryForObject("SELECT id FROM release_window"
            + " WHERE scope = 'SUBSYSTEM' AND scope_id = ?", Long.class, subsystemId);
        jdbc.update("INSERT INTO window_rule (window_id, day_of_week, start_time, end_time)"
            + " VALUES (?, 1, '22:00:00', '23:00:00')", windowId);
    }

    private void givenUnitWindow(long unitId, int dayOfWeek, String start, String end) {
        jdbc.update("INSERT INTO release_window (scope, scope_id, enabled, timezone, created_at,"
            + " updated_at) VALUES ('UNIT', ?, 1, 'Asia/Shanghai', NOW(3), NOW(3))", unitId);
        Long windowId = jdbc.queryForObject("SELECT id FROM release_window"
            + " WHERE scope = 'UNIT' AND scope_id = ?", Long.class, unitId);
        jdbc.update("INSERT INTO window_rule (window_id, day_of_week, start_time, end_time)"
            + " VALUES (?, ?, ?, ?)", windowId, dayOfWeek, start, end);
    }

    private void givenUser(String userId) {
        jdbc.update("INSERT INTO app_user (id, name, status, created_at)"
            + " VALUES (?, ?, 'ACTIVE', NOW(3))", userId, "用户" + userId);
    }
}
