package com.sf.release.records;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Task 8: deleting a unit must not erase the history it participated in.
 *
 * <p>A unit with a completed release record is hard-deleted. The global 发布记录 page and the
 * task's 变更项 list then resolve the unit name and its system from the {@code deleted_unit}
 * tombstone: the historical rows are kept, and the dangling id is filled in instead of showing a
 * blank name. The 发布详情 read also keeps resolving the owning system through the tombstone, so
 * its advisory flag (a {@code DRAFT} system) does not silently change after the deletion.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class DeletedUnitHistoryTest {

    private static final String USER_HEADER = "X-User-Id";
    private static final String OPS = "t8-hist-ops";
    private static final String READER = "t8-hist-reader";
    private static final String RELEASES = "/api/v1/releases";
    private static final Instant NOW = Instant.parse("2026-12-01T10:00:00Z");

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;

    private ReleaseRecordsFixtures fixture;
    private long subsystemId;
    private long unitId;
    private long taskId;
    private long itemId;

    @BeforeEach
    void setUp() {
        fixture = new ReleaseRecordsFixtures(jdbc);
        fixture.cleanDatabase();
        jdbc.update("DELETE FROM window_exception");
        jdbc.update("DELETE FROM window_rule");
        jdbc.update("DELETE FROM release_window");
        jdbc.update("DELETE FROM deleted_unit");
        jdbc.update("DELETE FROM audit_log");
        jdbc.update("DELETE FROM subsystem_role");

        fixture.givenUser(OPS);
        fixture.givenUser(READER, "ADMIN");

        subsystemId = fixture.givenSubsystem("HIST-SYS");
        // DRAFT keeps the detail's advisory flag observable after the unit row is gone.
        jdbc.update("UPDATE subsystem SET status = 'DRAFT' WHERE id = ?", subsystemId);
        unitId = fixture.givenUnit(subsystemId, "hist-unit-del");
        taskId = fixture.givenTask(subsystemId, "HIST-TASK");
        jdbc.update("INSERT INTO subsystem_role (subsystem_id, user_id, role, created_at)"
            + " VALUES (?, ?, 'PRIMARY_OPS', NOW(3))", subsystemId, OPS);

        itemId = fixture.givenItem(taskId, unitId, "CR-HIST-1", "v1", "DONE");
        long orderId = fixture.givenOrder(itemId, "PO-HIST-1", "DONE", NOW,
            NOW.plusSeconds(3600), "ops-1");
        fixture.givenInstance(orderId, "PL-HIST-1", "DONE");
    }

    @Test
    void a_deleted_unit_keeps_its_name_and_system_in_the_release_history() throws Exception {
        mvc.perform(delete("/units/{id}", unitId).header(USER_HEADER, OPS))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(0));

        assertThat(count("SELECT COUNT(*) FROM deploy_unit WHERE id = ?", unitId)).isZero();
        assertThat(count("SELECT COUNT(*) FROM deleted_unit WHERE id = ?", unitId)).isEqualTo(1);

        // The global 发布记录 page: one row, and the tombstone fills in the unit and system.
        mvc.perform(get(RELEASES).header(USER_HEADER, READER))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(0))
            .andExpect(jsonPath("$.data.total").value(1))
            .andExpect(jsonPath("$.data.records[0].publishNo").value("PO-HIST-1"))
            .andExpect(jsonPath("$.data.records[0].unitId").value(unitId))
            .andExpect(jsonPath("$.data.records[0].unitName").value("hist-unit-del"))
            .andExpect(jsonPath("$.data.records[0].subsystemId").value(subsystemId))
            .andExpect(jsonPath("$.data.records[0].subsystemName").value("HIST-SYS"));

        // The task's 变更项 list: the row survives and still shows the unit name.
        mvc.perform(get("/tasks/{id}/items", taskId).header(USER_HEADER, READER))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(0))
            .andExpect(jsonPath("$.data.length()").value(1))
            .andExpect(jsonPath("$.data[0].unitId").value(unitId))
            .andExpect(jsonPath("$.data[0].unitName").value("hist-unit-del"));

        // The 发布详情 read: the owning unit id is still there and the subsystem is resolved
        // through the tombstone, so the DRAFT advisory flag is unchanged.
        mvc.perform(get(RELEASES + "/{publishNo}", "PO-HIST-1").header(USER_HEADER, READER))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(0))
            .andExpect(jsonPath("$.data.publishNo").value("PO-HIST-1"))
            .andExpect(jsonPath("$.data.unitId").value(unitId))
            .andExpect(jsonPath("$.data.itemId").value(itemId))
            .andExpect(jsonPath("$.data.advisory").value(true));
    }

    private int count(String sql, Object... args) {
        Integer rows = jdbc.queryForObject(sql, Integer.class, args);
        return rows == null ? 0 : rows;
    }
}
