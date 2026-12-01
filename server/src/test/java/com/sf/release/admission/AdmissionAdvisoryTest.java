package com.sf.release.admission;

import com.sf.release.application.AdmissionView;
import com.sf.release.application.FreezeService;
import com.sf.release.application.SubmitProdService;
import com.sf.release.common.BizError;
import com.sf.release.common.BizException;
import com.sf.release.common.security.Permissions;
import com.sf.release.infra.security.TestUserContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Advisory gates while a system is {@code DRAFT} (system lifecycle task 3): windows, freeze, the
 * test gate and the nine-role completeness gate are still computed and recorded, but never block
 * a submission before the system goes online.
 *
 * <p>The item is built by hand against the real test schema. The same fixture is submitted once as
 * {@code DRAFT} (admitted, snapshot {@code advisory=1}, empty chain) and once as {@code ONLINE}
 * (the strict refusal). The admission inputs — OA ticket and planned time — keep failing in
 * {@code DRAFT}: they are paperwork, not gates (brief decision 3).
 */
@SpringBootTest
@ActiveProfiles("test")
class AdmissionAdvisoryTest {

    private static final String USER = "adv-dev";
    private static final String PUBLISH_NO = "PO-ADV-1";
    private static final String OA = "OA-ADV-0001";
    private static final String IMAGE = "sha256:adv-digest";

    @Autowired SubmitProdService submitProdService;
    @Autowired FreezeService freezes;
    @Autowired JdbcTemplate jdbc;

    private long subsystemId;
    private long unitId;
    private long taskId;
    private long itemId;
    private long orderId;

    @BeforeEach
    void givenADraftSystemWithAPendingItem() {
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
        jdbc.update("DELETE FROM subsystem_role");
        jdbc.update("DELETE FROM deploy_unit");
        jdbc.update("DELETE FROM subsystem");
        jdbc.update("DELETE FROM window_exception");
        jdbc.update("DELETE FROM window_rule");
        jdbc.update("DELETE FROM release_window");
        jdbc.update("DELETE FROM user_scope");
        jdbc.update("DELETE FROM user_role");
        jdbc.update("DELETE FROM app_user");

        TestUserContext.as(USER, Set.of("DEV"), Set.of(Permissions.CONTROL_SUBMIT_PROD,
            Permissions.CONTROL_FREEZE, Permissions.CONTROL_UNFREEZE));

        // No duty matrix at all: an incomplete nine-role system is the point of this fixture.
        subsystemId = givenSubsystem("ADV-SYS", "DRAFT");
        unitId = givenUnit(subsystemId, "adv-unit");
        taskId = givenTask(subsystemId, "ADV-TASK");
        itemId = givenItem("GATE_PENDING", "CHECK_PASS", "TEST_PASS", "adv-tester");
        orderId = givenOrder("INIT");
        givenInstance(IMAGE);
        givenCheck("SONAR", "IMAGE", "PASS", "S3", 0);
    }

    @AfterEach
    void clearUser() {
        TestUserContext.clear();
    }

    @Test
    void a_draft_system_submits_although_window_freeze_check_and_test_all_fail() {
        // Outside the window (no release_window row), a governing freeze, a high-risk check and a
        // failed test: every gate the ONLINE system enforces is red at once.
        freezes.create("GLOBAL", null, "大促封板", null, null,
            Instant.now().plusSeconds(3600), "adv-manager");
        givenCheck("SONAR", "IMAGE", "FAIL", "S1", 2);
        jdbc.update("UPDATE release_item SET test_status = 'TEST_FAIL' WHERE id = ?", itemId);

        AdmissionView view = submitProdService.submit(PUBLISH_NO, planned(), OA);

        assertThat(view.admitted()).as("advisory steps pass instead of blocking").isTrue();
        assertThat(view.itemStatus()).isEqualTo("READY");
        assertThat(view.orderStatus()).isEqualTo("READY");
        assertThat(view.chain()).as("no approval chain before the system is online").isEmpty();
        assertThat(view.snapshot().advisory()).isTrue();
        assertThat(jdbc.queryForObject(
            "SELECT advisory + 0 FROM admission_snapshot WHERE id = ?", Integer.class,
            view.snapshot().id())).isEqualTo(1);
        assertThat(view.snapshot().inWindow()).as("the real window verdict is still recorded")
            .isFalse();
        assertThat(view.snapshot().frozen()).as("the real freeze is still recorded").isTrue();
        assertThat(view.snapshot().checkConclusion()).isEqualTo("BLOCK");
        assertThat(view.snapshot().testConclusion()).isEqualTo("TEST_FAIL");
        assertThat(snapshotCount()).isEqualTo(1);

        AdmissionView stored = submitProdService.admission(PUBLISH_NO);
        assertThat(stored.snapshot().advisory())
            .as("the stored snapshot keeps the advisory flag it was written with")
            .isTrue();
        assertThat(stored.chain()).isEmpty();
    }

    @Test
    void the_snapshot_advisory_flag_is_a_write_time_fact() {
        AdmissionView submitted = submitProdService.submit(PUBLISH_NO, planned(), OA);
        assertThat(submitted.snapshot().advisory()).isTrue();

        jdbc.update("UPDATE subsystem SET status = 'ONLINE' WHERE id = ?", subsystemId);

        AdmissionView stored = submitProdService.admission(PUBLISH_NO);
        assertThat(stored.snapshot().advisory())
            .as("going online must not reinterpret the snapshot written while DRAFT")
            .isTrue();
        assertThat(stored.snapshot().checkConclusion()).isEqualTo("PASS");
        assertThat(stored.snapshot().testConclusion()).isEqualTo("TEST_PASS");
    }

    @Test
    void the_same_failing_release_on_an_online_system_is_40002() {
        jdbc.update("UPDATE subsystem SET status = 'ONLINE' WHERE id = ?", subsystemId);
        freezes.create("GLOBAL", null, "大促封板", null, null,
            Instant.now().plusSeconds(3600), "adv-manager");
        givenCheck("SONAR", "IMAGE", "FAIL", "S1", 2);
        jdbc.update("UPDATE release_item SET test_status = 'TEST_FAIL' WHERE id = ?", itemId);

        assertBizError(() -> submitProdService.submit(PUBLISH_NO, planned(), OA),
            BizError.GATE_BLOCKED, ex -> {
                assertThat(failedSteps(ex)).contains("GATE", "TEST");
                assertThat(failedSteps(ex)).doesNotContain("WINDOW", "FREEZE");
            });
        assertThat(snapshotCount()).as("a refused submission writes no snapshot").isZero();
        assertThat(itemStatus()).isEqualTo("GATE_PENDING");
    }

    @Test
    void a_draft_system_may_submit_without_the_nine_role_matrix() {
        AdmissionView view = submitProdService.submit(PUBLISH_NO, planned(), OA);

        assertThat(view.snapshot().advisory()).isTrue();
        assertThat(view.itemStatus()).isEqualTo("READY");
        assertThat(missingRoleCount()).as("the fixture really has no duty matrix").isZero();
    }

    @Test
    void an_online_system_still_needs_the_nine_role_matrix() {
        jdbc.update("UPDATE subsystem SET status = 'ONLINE' WHERE id = ?", subsystemId);

        assertBizError(() -> submitProdService.submit(PUBLISH_NO, planned(), OA),
            BizError.PARAM_INVALID, ex ->
                assertThat(payload(ex)).containsKey("missing"));
        assertThat(itemStatus()).as("the matrix refusal happens before any write")
            .isEqualTo("GATE_PENDING");
        assertThat(snapshotCount()).isZero();
    }

    @Test
    void a_draft_system_still_requires_a_valid_oa_ticket() {
        assertBizError(() -> submitProdService.submit(PUBLISH_NO, planned(), "bad"),
            BizError.PARAM_INVALID, ex ->
                assertThat(failedSteps(ex)).contains("OA_TICKET"));
        assertBizError(() -> submitProdService.submit(PUBLISH_NO, planned(), "  "),
            BizError.PARAM_INVALID, ex ->
                assertThat(failedSteps(ex)).contains("OA_TICKET"));
        assertThat(snapshotCount()).isZero();
    }

    @Test
    void a_draft_system_still_requires_a_planned_time() {
        Instant now = Instant.now();

        assertBizError(() -> submitProdService.submit(PUBLISH_NO, null, OA),
            BizError.PARAM_INVALID, ex -> {
                assertThat(failedSteps(ex)).contains("PLANNED_TIME");
                assertThat(failedSteps(ex))
                    .as("the window step is advisory, the planned time is an input")
                    .doesNotContain("WINDOW");
            });
        assertBizError(() -> submitProdService.submit(PUBLISH_NO, now.minusSeconds(60), OA),
            BizError.PARAM_INVALID, ex ->
                assertThat(failedSteps(ex)).contains("PLANNED_TIME"));
        assertBizError(
            () -> submitProdService.submit(PUBLISH_NO, now.plusSeconds(31 * 86_400), OA),
            BizError.PARAM_INVALID, ex ->
                assertThat(failedSteps(ex)).contains("PLANNED_TIME"));
        assertThat(snapshotCount()).isZero();
    }

    // ------------------------------------------------------------------ fixtures

    private Instant planned() {
        return Instant.now().plusSeconds(3600);
    }

    private long givenSubsystem(String name, String status) {
        jdbc.update("INSERT INTO subsystem (name, owner_id, status, created_at, updated_at)"
            + " VALUES (?, ?, ?, NOW(3), NOW(3))", name, USER, status);
        Long id = jdbc.queryForObject("SELECT id FROM subsystem WHERE name = ?", Long.class, name);
        return id == null ? 0L : id;
    }

    private long givenUnit(long subsystemId, String name) {
        jdbc.update("INSERT INTO deploy_unit (subsystem_id, name, type, owner_id, status,"
                + " created_at, updated_at) VALUES (?, ?, 'UNIT', ?, 'ACTIVE', NOW(3), NOW(3))",
            subsystemId, name, USER);
        Long id = jdbc.queryForObject("SELECT id FROM deploy_unit WHERE name = ?", Long.class, name);
        long unitId = id == null ? 0L : id;
        // The stage split still applies to a DRAFT system: only gates are advisory, not config.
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

    private long givenItem(String status, String gateStatus, String testStatus, String testPassBy) {
        jdbc.update("INSERT INTO release_item (task_id, crid, type, unit_id, build_plan_id,"
                + " source_branch, version, plan_release_date, status, gate_status, test_status,"
                + " last_test_pass_by, last_test_pass_at, row_version, created_at, updated_at)"
                + " VALUES (?, 'CR-ADV-1', 'UNIT', ?, 'P-BUILD', 'release/adv', 'v1', '2026-11-25',"
                + " ?, ?, ?, ?, NOW(3), 0, NOW(3), NOW(3))",
            taskId, unitId, status, gateStatus, testStatus, testPassBy);
        Long id = jdbc.queryForObject("SELECT id FROM release_item WHERE crid = 'CR-ADV-1'",
            Long.class);
        return id == null ? 0L : id;
    }

    private long givenOrder(String status) {
        jdbc.update("INSERT INTO release_order (publish_no, item_id, status, row_version,"
            + " created_at) VALUES (?, ?, ?, 0, NOW(3))", PUBLISH_NO, itemId, status);
        Long id = jdbc.queryForObject("SELECT id FROM release_order WHERE publish_no = ?",
            Long.class, PUBLISH_NO);
        return id == null ? 0L : id;
    }

    private void givenInstance(String digest) {
        jdbc.update("INSERT INTO pipeline_instance (order_id, pipeline_no, exec_type, trigger_type,"
                + " current_node, status, image_digest, commit_sha, start_at, created_at)"
                + " VALUES (?, 'PL-ADV-1', 'ONLINE', 'INITIAL', 'VERIFY', 'RUNNING', ?,"
                + " '0123456789abcdef0123456789abcdef01234567', NOW(3), NOW(3))",
            orderId, digest);
    }

    private void givenCheck(String kind, String stage, String status, String severity, int issues) {
        jdbc.update("DELETE FROM gate_check WHERE item_id = ?", itemId);
        jdbc.update("INSERT INTO gate_check (item_id, order_id, check_kind, stage, status, severity,"
                + " issues, attempt, created_at, updated_at)"
                + " VALUES (?, ?, ?, ?, ?, ?, ?, 1, NOW(3), NOW(3))",
            itemId, orderId, kind, stage, status, severity, issues);
    }

    private long snapshotCount() {
        Long count = jdbc.queryForObject(
            "SELECT COUNT(*) FROM admission_snapshot WHERE order_id = ?", Long.class, orderId);
        return count == null ? 0L : count;
    }

    private long missingRoleCount() {
        Long count = jdbc.queryForObject(
            "SELECT COUNT(*) FROM subsystem_role WHERE subsystem_id = ?", Long.class, subsystemId);
        return count == null ? 0L : count;
    }

    private String itemStatus() {
        return jdbc.queryForObject("SELECT status FROM release_item WHERE id = ?", String.class,
            itemId);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> payload(BizException ex) {
        assertThat(ex.getPayload()).isInstanceOf(Map.class);
        return (Map<String, Object>) ex.getPayload();
    }

    private static List<String> failedSteps(BizException ex) {
        Object value = payload(ex).get("failedSteps");
        return value == null ? List.of() : (List<String>) value;
    }

    private static void assertBizError(org.assertj.core.api.ThrowableAssert.ThrowingCallable call,
                                       BizError error,
                                       java.util.function.Consumer<BizException> extra) {
        assertThatThrownBy(call).isInstanceOfSatisfying(BizException.class, ex -> {
            assertThat(ex.getError()).isEqualTo(error);
            extra.accept(ex);
        });
    }
}
