package com.sf.release.matrix;

import com.sf.release.application.AdmissionView;
import com.sf.release.application.SubmitProdService;
import com.sf.release.common.BizError;
import com.sf.release.common.BizException;
import com.sf.release.common.security.Permissions;
import com.sf.release.domain.matrix.SubsystemRole;
import com.sf.release.infra.security.TestUserContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The nine-role completeness gate of the production submission (slice ③): a 发布单 may only be
 * submitted when every one of the nine duty-matrix roles has at least one holder on the item's
 * subsystem.
 *
 * <p>The fixture is the minimal admittable release of {@code AdmissionServiceTest} (one in-window
 * unit, a passing gate, a valid OA ticket); only the matrix rows vary. That keeps each test about
 * the completeness question and not about gate/window paperwork. "At least one" is deliberately
 * the only rule here: the single-PRIMARY_OPS constraint belongs to the matrix save use case, so two
 * 主运维 rows must not block a submission.
 */
@SpringBootTest
@ActiveProfiles("test")
class MatrixCompletenessTest {

    private static final String USER = "mc-dev";
    private static final String PUBLISH_NO = "PO-MX-1";
    private static final String OA = "OA-MX-0001";
    private static final String IMAGE = "sha256:mx-digest";

    @Autowired SubmitProdService submitProdService;
    @Autowired JdbcTemplate jdbc;

    private long subsystemId;
    private long unitId;
    private long itemId;
    private long orderId;

    @BeforeEach
    void givenAnAdmittableRelease() {
        jdbc.update("DELETE FROM subsystem_role");
        jdbc.update("DELETE FROM approval");
        jdbc.update("DELETE FROM admission_snapshot");
        jdbc.update("DELETE FROM freeze_event");
        jdbc.update("DELETE FROM gate_waiver");
        jdbc.update("DELETE FROM gate_check");
        jdbc.update("DELETE FROM pipeline_instance");
        jdbc.update("DELETE FROM release_item");
        jdbc.update("DELETE FROM release_task_member");
        jdbc.update("DELETE FROM release_task");
        jdbc.update("DELETE FROM release_order");
        jdbc.update("DELETE FROM env_de");
        jdbc.update("DELETE FROM coding_task_binding");
        jdbc.update("DELETE FROM deploy_unit");
        jdbc.update("DELETE FROM subsystem");
        jdbc.update("DELETE FROM window_exception");
        jdbc.update("DELETE FROM window_rule");
        jdbc.update("DELETE FROM release_window");
        jdbc.update("DELETE FROM user_scope");
        jdbc.update("DELETE FROM user_role");
        jdbc.update("DELETE FROM app_user");

        TestUserContext.as(USER, Set.of("DEV_LEAD"), Set.of(Permissions.CONTROL_SUBMIT_PROD));

        subsystemId = givenSubsystem("MX-SYS");
        unitId = givenUnit(subsystemId, "mx-unit");
        long taskId = givenTask(subsystemId, "MX-TASK");
        itemId = givenItem(taskId, unitId);
        orderId = givenOrder(itemId);
        givenInstance(orderId);
        givenCheck(itemId, orderId);
        givenWindowConstraintOff();
    }

    @AfterEach
    void clearUser() {
        TestUserContext.clear();
    }

    // ------------------------------------------------------------------ the gate

    @Test
    void a_complete_matrix_lets_the_release_be_submitted() {
        givenCompleteMatrix(subsystemId);

        AdmissionView view = submitProdService.submit(PUBLISH_NO, planned(), OA);

        assertThat(view.itemStatus()).isEqualTo("READY");
        assertThat(view.orderStatus()).isEqualTo("READY");
        assertThat(view.chain()).isEmpty();
        assertThat(view.snapshot()).isNotNull();
        assertThat(itemStatus()).isEqualTo("READY");
    }

    @Test
    void a_missing_ops_master_refuses_the_submission_with_its_label() {
        givenCompleteMatrixExcept(SubsystemRole.OPS_MASTER);

        assertThatThrownBy(() -> submitProdService.submit(PUBLISH_NO, planned(), OA))
            .isInstanceOfSatisfying(BizException.class, ex -> {
                assertThat(ex.getError()).isEqualTo(BizError.PARAM_INVALID);
                assertThat(ex.getMessage())
                    .contains("发布前请补全该系统的常用角色（职责矩阵）")
                    .contains("运维组长");
                assertThat(payload(ex)).containsEntry("subsystemId", subsystemId);
                assertThat(missingOf(ex)).containsExactly("运维组长");
            });
        assertThat(snapshotCount()).as("a refused submission writes nothing").isZero();
        assertThat(itemStatus()).isEqualTo("GATE_PENDING");
        assertThat(orderStatus()).isEqualTo("INIT");
    }

    @Test
    void an_empty_matrix_lists_all_nine_missing_roles() {
        assertThatThrownBy(() -> submitProdService.submit(PUBLISH_NO, planned(), OA))
            .isInstanceOfSatisfying(BizException.class, ex -> {
                assertThat(ex.getError()).isEqualTo(BizError.PARAM_INVALID);
                List<String> missing = missingOf(ex);
                assertThat(missing)
                    .as("every role in the spec order, by Chinese label")
                    .containsExactly(Arrays.stream(SubsystemRole.values())
                        .map(SubsystemRole::label)
                        .toArray(String[]::new));
                assertThat(ex.getMessage()).contains("项管", "产品", "研发负责人", "研发", "测试",
                    "运维部门经理", "运维组长", "主运维", "备运维");
            });
        assertThat(snapshotCount()).isZero();
    }

    @Test
    void two_primary_ops_holders_are_still_a_complete_matrix() {
        givenCompleteMatrix(subsystemId);
        // The one-PRIMARY_OPS rule belongs to the matrix save use case; completeness only asks
        // whether the role is staffed at all.
        givenMatrix(subsystemId, "mc-primary-2", SubsystemRole.PRIMARY_OPS);

        AdmissionView view = submitProdService.submit(PUBLISH_NO, planned(), OA);

        assertThat(view.itemStatus()).isEqualTo("READY");
        assertThat(matrixCount(SubsystemRole.PRIMARY_OPS)).isEqualTo(2);
    }

    @Test
    void a_role_staffed_only_by_a_deactivated_person_is_still_missing() {
        givenCompleteMatrix(subsystemId);
        jdbc.update("UPDATE app_user SET status = 'INACTIVE' WHERE id = ?", "mc-ops_master");

        assertThatThrownBy(() -> submitProdService.submit(PUBLISH_NO, planned(), OA))
            .isInstanceOfSatisfying(BizException.class, ex -> {
                assertThat(ex.getError()).isEqualTo(BizError.PARAM_INVALID);
                assertThat(missingOf(ex))
                    .as("an inactive holder does not staff the role")
                    .containsExactly("运维组长");
            });
        assertThat(snapshotCount()).isZero();
    }

    // ------------------------------------------------------------------ fixtures

    private Instant planned() {
        return Instant.now().plusSeconds(3600);
    }

    /** One holder per nine roles: the complete matrix the gate asks for. */
    private void givenCompleteMatrix(long subsystemId) {
        for (SubsystemRole role : SubsystemRole.values()) {
            givenMatrix(subsystemId, "mc-" + role.name().toLowerCase(Locale.ROOT), role);
        }
    }

    /** A complete matrix minus one role, to prove the gate names exactly what is missing. */
    private void givenCompleteMatrixExcept(SubsystemRole excluded) {
        for (SubsystemRole role : SubsystemRole.values()) {
            if (role != excluded) {
                givenMatrix(subsystemId, "mc-" + role.name().toLowerCase(Locale.ROOT), role);
            }
        }
    }

    private void givenMatrix(long subsystemId, String userId, SubsystemRole role) {
        jdbc.update("INSERT IGNORE INTO app_user (id, name, status, created_at)"
            + " VALUES (?, ?, 'ACTIVE', NOW(3))", userId, userId);
        jdbc.update("INSERT INTO subsystem_role (subsystem_id, user_id, role) VALUES (?, ?, ?)",
            subsystemId, userId, role.name());
    }

    private void givenWindowConstraintOff() {
        jdbc.update("INSERT INTO release_window (scope, scope_id, enabled, timezone, created_at,"
            + " updated_at) VALUES ('SUBSYSTEM', ?, 0, 'Asia/Shanghai', NOW(3), NOW(3))",
            subsystemId);
    }

    private long givenSubsystem(String name) {
        jdbc.update("INSERT INTO subsystem (name, owner_id, status, created_at, updated_at)"
            + " VALUES (?, ?, 'ONLINE', NOW(3), NOW(3))", name, USER);
        Long id = jdbc.queryForObject("SELECT id FROM subsystem WHERE name = ?", Long.class, name);
        return id == null ? 0L : id;
    }

    private long givenUnit(long subsystemId, String name) {
        jdbc.update("INSERT INTO deploy_unit (subsystem_id, name, type, owner_id, status,"
                + " created_at, updated_at) VALUES (?, ?, 'UNIT', ?, 'ACTIVE', NOW(3), NOW(3))",
            subsystemId, name, USER);
        Long id = jdbc.queryForObject("SELECT id FROM deploy_unit WHERE name = ?", Long.class, name);
        long unitId = id == null ? 0L : id;
        // 提交生产 validates the production stage: PROD_DEPLOY + a production-family DE.
        jdbc.update("INSERT INTO coding_task_binding (unit_id, task_kind, task_id, enabled,"
            + " created_at, updated_at) VALUES (?, 'PROD_DEPLOY', 'P-PROD', 1, NOW(3), NOW(3))",
            unitId);
        jdbc.update("INSERT INTO env_de (unit_id, env_kind, de_name, deploy_batch_no,"
            + " created_at, updated_at) VALUES (?, 'PROD', ?, 1, NOW(3), NOW(3))",
            unitId, name + "-prod");
        return unitId;
    }

    private long givenTask(long subsystemId, String name) {
        jdbc.update("INSERT INTO release_task (subsystem_id, name, creator, status, created_at,"
                + " updated_at) VALUES (?, ?, ?, 'ACTIVE', NOW(3), NOW(3))", subsystemId, name,
            USER);
        Long id = jdbc.queryForObject("SELECT id FROM release_task WHERE name = ?", Long.class,
            name);
        return id == null ? 0L : id;
    }

    private long givenItem(long taskId, long unitId) {
        jdbc.update("INSERT INTO release_item (task_id, crid, type, unit_id, build_plan_id,"
                + " source_branch, version, plan_release_date, status, gate_status, test_status,"
                + " last_test_pass_by, last_test_pass_at, row_version, created_at, updated_at)"
                + " VALUES (?, 'CR-MX-1', 'UNIT', ?, 'P-BUILD', 'release/mx', 'v1', '2026-11-25',"
                + " 'GATE_PENDING', 'CHECK_PASS', 'TEST_PASS', 'mc-tester', NOW(3), 0, NOW(3),"
                + " NOW(3))", taskId, unitId);
        Long id = jdbc.queryForObject("SELECT id FROM release_item WHERE crid = 'CR-MX-1'",
            Long.class);
        return id == null ? 0L : id;
    }

    private long givenOrder(long itemId) {
        jdbc.update("INSERT INTO release_order (publish_no, item_id, status, row_version,"
            + " created_at) VALUES (?, ?, 'INIT', 0, NOW(3))", PUBLISH_NO, itemId);
        Long id = jdbc.queryForObject("SELECT id FROM release_order WHERE publish_no = ?",
            Long.class, PUBLISH_NO);
        return id == null ? 0L : id;
    }

    private void givenInstance(long orderId) {
        jdbc.update("INSERT INTO pipeline_instance (order_id, pipeline_no, exec_type, trigger_type,"
                + " current_node, status, image_digest, commit_sha, start_at, created_at)"
                + " VALUES (?, 'PL-MX-1', 'ONLINE', 'INITIAL', 'VERIFY', 'RUNNING', ?,"
                + " '0123456789abcdef0123456789abcdef01234567', NOW(3), NOW(3))", orderId, IMAGE);
    }

    private void givenCheck(long itemId, long orderId) {
        jdbc.update("INSERT INTO gate_check (item_id, order_id, check_kind, stage, status, severity,"
                + " issues, attempt, created_at, updated_at)"
                + " VALUES (?, ?, 'SONAR', 'IMAGE', 'PASS', 'S3', 0, 1, NOW(3), NOW(3))",
            itemId, orderId);
    }

    // ------------------------------------------------------------------ reads

    private long snapshotCount() {
        Long count = jdbc.queryForObject("SELECT COUNT(*) FROM admission_snapshot WHERE order_id = ?",
            Long.class, orderId);
        return count == null ? 0L : count;
    }

    private long matrixCount(SubsystemRole role) {
        Long count = jdbc.queryForObject("SELECT COUNT(*) FROM subsystem_role"
            + " WHERE subsystem_id = ? AND role = ?", Long.class, subsystemId, role.name());
        return count == null ? 0L : count;
    }

    private String itemStatus() {
        return jdbc.queryForObject("SELECT status FROM release_item WHERE id = ?", String.class,
            itemId);
    }

    private String orderStatus() {
        return jdbc.queryForObject("SELECT status FROM release_order WHERE id = ?", String.class,
            orderId);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> payload(BizException ex) {
        assertThat(ex.getPayload()).isInstanceOf(Map.class);
        return (Map<String, Object>) ex.getPayload();
    }

    @SuppressWarnings("unchecked")
    private static List<String> missingOf(BizException ex) {
        return (List<String>) payload(ex).get("missing");
    }
}
