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
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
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
    private static final String MATRIX = "t8-hist-matrix";
    private static final String STRANGER = "t8-hist-stranger";
    private static final String OTHER_OPS = "t8-hist-other-ops";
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
        fixture.givenUser(MATRIX);
        fixture.givenUser(STRANGER);

        subsystemId = fixture.givenSubsystem("HIST-SYS");
        // DRAFT keeps the detail's advisory flag observable after the unit row is gone.
        jdbc.update("UPDATE subsystem SET status = 'DRAFT' WHERE id = ?", subsystemId);
        unitId = fixture.givenUnit(subsystemId, "hist-unit-del");
        taskId = fixture.givenTask(subsystemId, "HIST-TASK");
        jdbc.update("INSERT INTO subsystem_role (subsystem_id, user_id, role, created_at)"
            + " VALUES (?, ?, 'PRIMARY_OPS', NOW(3))", subsystemId, OPS);
        // A plain matrix member: no platform role, no user_scope row, only the duty matrix.
        jdbc.update("INSERT INTO subsystem_role (subsystem_id, user_id, role, created_at)"
            + " VALUES (?, ?, 'DEV', NOW(3))", subsystemId, MATRIX);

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

    /**
     * The regression the admin-only history test misses: the tombstone is inside the <em>matrix</em>
     * scope too, so a non-admin member of the owning system keeps reading the history, while the
     * missing {@code deploy_unit} row stops every write.
     */
    @Test
    void a_matrix_member_reads_the_deleted_units_history_but_cannot_write_it() throws Exception {
        deleteByOps(OPS, unitId);

        // 发布记录: the row and the tombstoned name/system are still readable.
        mvc.perform(get(RELEASES).header(USER_HEADER, MATRIX))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(0))
            .andExpect(jsonPath("$.data.total").value(1))
            .andExpect(jsonPath("$.data.records[0].unitId").value(unitId))
            .andExpect(jsonPath("$.data.records[0].unitName").value("hist-unit-del"))
            .andExpect(jsonPath("$.data.records[0].subsystemId").value(subsystemId));

        // 发布详情 and the instance history of the same publish number.
        mvc.perform(get(RELEASES + "/PO-HIST-1").header(USER_HEADER, MATRIX))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(0))
            .andExpect(jsonPath("$.data.unitId").value(unitId))
            .andExpect(jsonPath("$.data.advisory").value(true));
        mvc.perform(get(RELEASES + "/PO-HIST-1/records").header(USER_HEADER, MATRIX))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(0))
            .andExpect(jsonPath("$.data.length()").value(1))
            .andExpect(jsonPath("$.data[0].pipelineNo").value("PL-HIST-1"));

        // The RESOURCE_DELETE row is scoped to the deleted unit id, so it needs the tombstone in
        // the matrix scope as well.
        mvc.perform(get("/api/v1/audit").header(USER_HEADER, MATRIX)
                .param("objectType", "UNIT").param("objectId", String.valueOf(unitId)))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(0))
            .andExpect(jsonPath("$.data.total").value(1))
            .andExpect(jsonPath("$.data.records[0].action").value("RESOURCE_DELETE"))
            .andExpect(jsonPath("$.data.records[0].objectId").value(String.valueOf(unitId)));

        // The tombstone is not a live unit: it never reappears in the unit list or a selector.
        mvc.perform(get("/units").header(USER_HEADER, MATRIX))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(0))
            .andExpect(jsonPath("$.data.total").value(0))
            .andExpect(jsonPath("$.data.records.length()").value(0));

        // Every write loads the live row after the scope check; 40000 (not 40009 and not a write)
        // proves the tombstone is in scope yet cannot authorise anything.
        mvc.perform(put("/units/{id}", unitId).header(USER_HEADER, MATRIX)
                .contentType(APPLICATION_JSON)
                .content("{\"name\":\"renamed\",\"ownerId\":\"" + OPS + "\"}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(40000))
            .andExpect(jsonPath("$.message").value("部署单元不存在"));
        mvc.perform(post("/units/{id}/env-des", unitId).header(USER_HEADER, MATRIX)
                .contentType(APPLICATION_JSON)
                .content("{\"envKind\":\"TEST\",\"deName\":\"de-after-delete\"}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(40000))
            .andExpect(jsonPath("$.message").value("部署单元不存在"));
        mvc.perform(delete("/units/{id}", unitId).header(USER_HEADER, MATRIX))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(40000))
            .andExpect(jsonPath("$.message").value("部署单元不存在"));

        assertThat(count("SELECT COUNT(*) FROM deploy_unit WHERE id = ?", unitId)).isZero();
        assertThat(count("SELECT COUNT(*) FROM audit_log WHERE action = 'RESOURCE_DELETE'"
            + " AND object_id = ?", String.valueOf(unitId))).isEqualTo(1);
    }

    /** A user with no unit scope and no matrix row gets nothing from the tombstone. */
    @Test
    void a_stranger_gains_nothing_from_the_tombstone() throws Exception {
        deleteByOps(OPS, unitId);

        mvc.perform(get(RELEASES).header(USER_HEADER, STRANGER))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(0))
            .andExpect(jsonPath("$.data.total").value(0));
        mvc.perform(get(RELEASES + "/PO-HIST-1").header(USER_HEADER, STRANGER))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(40009));
        mvc.perform(get(RELEASES + "/PO-HIST-1/records").header(USER_HEADER, STRANGER))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(40009));
        mvc.perform(get("/api/v1/audit").header(USER_HEADER, STRANGER)
                .param("objectType", "UNIT").param("objectId", String.valueOf(unitId)))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(0))
            .andExpect(jsonPath("$.data.total").value(0));
        mvc.perform(get("/units/{id}", unitId).header(USER_HEADER, STRANGER))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(40009));
        mvc.perform(put("/units/{id}", unitId).header(USER_HEADER, STRANGER)
                .contentType(APPLICATION_JSON)
                .content("{\"name\":\"renamed\",\"ownerId\":\"" + OPS + "\"}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(40009));
    }

    /** Scope is derived per subsystem: a tombstone in another system is out of reach. */
    @Test
    void a_matrix_member_of_another_system_gains_nothing_from_its_tombstone() throws Exception {
        long otherSubsystem = fixture.givenSubsystem("HIST-OTHER");
        long otherUnit = fixture.givenUnit(otherSubsystem, "hist-unit-other");
        long otherTask = fixture.givenTask(otherSubsystem, "HIST-TASK-OTHER");
        fixture.givenUser(OTHER_OPS);
        jdbc.update("INSERT INTO subsystem_role (subsystem_id, user_id, role, created_at)"
            + " VALUES (?, ?, 'PRIMARY_OPS', NOW(3))", otherSubsystem, OTHER_OPS);
        long otherItem = fixture.givenItem(otherTask, otherUnit, "CR-HIST-2", "v1", "DONE");
        long otherOrder = fixture.givenOrder(otherItem, "PO-HIST-2", "DONE", NOW,
            NOW.plusSeconds(3600), "ops-2");
        fixture.givenInstance(otherOrder, "PL-HIST-2", "DONE");
        deleteByOps(OTHER_OPS, otherUnit);

        // MATRIX holds DEV on HIST-SYS only. It sees that system's history and nothing of the
        // other system's tombstone.
        mvc.perform(get(RELEASES).header(USER_HEADER, MATRIX))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(0))
            .andExpect(jsonPath("$.data.total").value(1))
            .andExpect(jsonPath("$.data.records[0].publishNo").value("PO-HIST-1"));
        mvc.perform(get(RELEASES + "/PO-HIST-2").header(USER_HEADER, MATRIX))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(40009));
        mvc.perform(get(RELEASES + "/PO-HIST-2/records").header(USER_HEADER, MATRIX))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(40009));
        mvc.perform(get("/api/v1/audit").header(USER_HEADER, MATRIX)
                .param("objectType", "UNIT").param("objectId", String.valueOf(otherUnit)))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(0))
            .andExpect(jsonPath("$.data.total").value(0));
    }

    private void deleteByOps(String userId, long id) throws Exception {
        mvc.perform(delete("/units/{id}", id).header(USER_HEADER, userId))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(0));
    }

    private int count(String sql, Object... args) {
        Integer rows = jdbc.queryForObject(sql, Integer.class, args);
        return rows == null ? 0 : rows;
    }
}
