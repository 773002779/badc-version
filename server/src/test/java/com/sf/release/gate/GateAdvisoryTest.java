package com.sf.release.gate;

import com.sf.release.application.GateService;
import com.sf.release.application.ProductionBoundaryProbeService;
import com.sf.release.application.WindowCheckView;
import com.sf.release.application.WindowService;
import com.sf.release.domain.pipeline.port.PipelineRepository;
import com.sf.release.infra.security.TestUserContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Advisory gate verdicts while a system is {@code DRAFT} (system lifecycle task 3).
 *
 * <p>The same hand-built item — a high-risk failing check and a failed test — is asked twice: as
 * {@code DRAFT} the {@code VERIFY} node is satisfied and has no blocking reason; as {@code ONLINE}
 * the strict block returns. The second-party library path ({@code LIB_SECURITY}) follows the same
 * resolver, so a library item can never disagree with its own {@code GateView}.
 */
@SpringBootTest
@ActiveProfiles("test")
class GateAdvisoryTest {

    private static final String USER = "gate-adv";
    private static final String IMAGE = "sha256:gate-adv-digest";

    @Autowired GateService gateService;
    @Autowired ProductionBoundaryProbeService boundaryProbe;
    @Autowired WindowService windows;
    @Autowired PipelineRepository repository;
    @Autowired JdbcTemplate jdbc;

    private long subsystemId;
    private long unitId;
    private long taskId;
    private long itemId;
    private long orderId;
    private long instanceId;

    @BeforeEach
    void givenADraftSystemWithFailingChecks() {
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
        jdbc.update("DELETE FROM subsystem_role");
        jdbc.update("DELETE FROM deploy_unit");
        jdbc.update("DELETE FROM subsystem");
        jdbc.update("DELETE FROM window_exception");
        jdbc.update("DELETE FROM window_rule");
        jdbc.update("DELETE FROM release_window");
        jdbc.update("DELETE FROM user_scope");
        jdbc.update("DELETE FROM user_role");
        jdbc.update("DELETE FROM app_user");

        TestUserContext.allUnits(USER);

        subsystemId = givenSubsystem("GATE-ADV-SYS", "DRAFT");
        unitId = givenUnit(subsystemId, "gate-adv-unit");
        taskId = givenTask(subsystemId, "GATE-ADV-TASK");
        itemId = givenItem("TESTING", "TEST_FAIL");
        orderId = givenOrder();
        instanceId = givenInstance();
        insertCheck("SONAR", "IMAGE", "FAIL", "S1", 2);
    }

    @AfterEach
    void clearUser() {
        TestUserContext.clear();
    }

    @Test
    void a_draft_system_satisfies_verify_even_when_checks_and_test_fail() {
        GateService.GateView view = gateService.view(itemId);

        assertThat(view.advisory()).isTrue();
        assertThat(gateService.verifySatisfied(repository.loadInstance(instanceId)))
            .as("the VERIFY node is satisfied before the system goes online")
            .isTrue();
        assertThat(gateService.verifyBlockedReason(repository.loadInstance(instanceId)))
            .as("nothing may fail the VERIFY node while advisory")
            .isNull();
    }

    @Test
    void an_online_system_blocks_verify_again() {
        jdbc.update("UPDATE subsystem SET status = 'ONLINE' WHERE id = ?", subsystemId);

        GateService.GateView view = gateService.view(itemId);

        assertThat(view.advisory()).isFalse();
        assertThat(gateService.verifySatisfied(repository.loadInstance(instanceId))).isFalse();
        assertThat(gateService.verifyBlockedReason(repository.loadInstance(instanceId)))
            .isNotNull();
    }

    @Test
    void a_draft_system_does_not_pause_the_batch_boundary_on_a_blocked_gate() {
        jdbc.update("UPDATE release_item SET status = 'PROD_DEPLOYING' WHERE id = ?", itemId);
        jdbc.update("UPDATE pipeline_instance SET current_node = 'PROD_DEPLOY',"
            + " status = 'PAUSED' WHERE id = ?", instanceId);

        assertThat(boundaryProbe.blockedReason(instanceId))
            .as("the high-risk finding is advisory, not a production stop")
            .isNull();

        jdbc.update("UPDATE subsystem SET status = 'ONLINE' WHERE id = ?", subsystemId);

        assertThat(boundaryProbe.blockedReason(instanceId))
            .as("the same blocked gate stops the boundary once online")
            .contains("门禁");
    }

    @Test
    void the_standalone_admission_is_advisory_and_keeps_the_real_reasons() {
        GateService.Admission admission = gateService.admission(itemId);

        assertThat(admission.advisory()).isTrue();
        assertThat(admission.eligible()).as("the real verdict is still computed").isFalse();
        assertThat(admission.missing()).as("the real failures stay renderable as warnings")
            .isNotEmpty();

        jdbc.update("UPDATE subsystem SET status = 'ONLINE' WHERE id = ?", subsystemId);

        GateService.Admission strict = gateService.admission(itemId);
        assertThat(strict.advisory()).isFalse();
        assertThat(strict.eligible()).isFalse();
    }

    @Test
    void a_draft_system_satisfies_library_security_even_when_artifact_checks_fail() {
        givenAllLibraryChecks("FAIL", "S1");

        assertThat(gateService.libSecuritySatisfied(repository.loadInstance(instanceId))).isTrue();
        assertThat(gateService.libSecurityBlockedReason(repository.loadInstance(instanceId)))
            .isNull();
    }

    @Test
    void a_draft_library_item_satisfies_library_security_even_when_artifact_checks_fail() {
        givenLibraryItem();
        givenAllLibraryChecks("FAIL", "S1");

        assertThat(jdbc.queryForObject("SELECT type FROM release_item WHERE id = ?", String.class,
            itemId)).isEqualTo("LIB");
        assertThat(gateService.libSecuritySatisfied(repository.loadInstance(instanceId))).isTrue();
        assertThat(gateService.libSecurityBlockedReason(repository.loadInstance(instanceId)))
            .isNull();
    }

    @Test
    void an_online_system_blocks_library_security_again() {
        jdbc.update("UPDATE subsystem SET status = 'ONLINE' WHERE id = ?", subsystemId);
        givenAllLibraryChecks("FAIL", "S1");

        assertThat(gateService.libSecuritySatisfied(repository.loadInstance(instanceId))).isFalse();
        assertThat(gateService.libSecurityBlockedReason(repository.loadInstance(instanceId)))
            .contains("二方库安全检查未通过");
    }

    @Test
    void the_window_check_marks_a_draft_system_advisory_for_both_scopes() {
        Instant at = Instant.now().plusSeconds(3600);

        assertThat(windows.check(subsystemId, at).advisory()).isTrue();
        assertThat(windows.checkForUnit(unitId, at).advisory())
            .as("a unit-scoped check resolves the owning system")
            .isTrue();

        jdbc.update("UPDATE subsystem SET status = 'ONLINE' WHERE id = ?", subsystemId);

        assertThat(windows.check(subsystemId, at).advisory()).isFalse();
        assertThat(windows.checkForUnit(unitId, at).advisory()).isFalse();
    }

    @Test
    void a_unit_override_does_not_hide_the_owning_systems_draft_state() {
        windows.save(new WindowService.SaveCommand("UNIT", unitId, false, null,
            java.util.List.of(), java.util.List.of()));

        WindowCheckView check = windows.checkForUnit(unitId, Instant.now().plusSeconds(3600));

        assertThat(check.scope()).isEqualTo("UNIT");
        assertThat(check.advisory())
            .as("the advisory flag follows the owning system, not the window row")
            .isTrue();
    }

    // ------------------------------------------------------------------ fixtures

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
        return id == null ? 0L : id;
    }

    private long givenTask(long subsystemId, String name) {
        jdbc.update("INSERT INTO release_task (subsystem_id, name, creator, status, created_at,"
                + " updated_at) VALUES (?, ?, ?, 'ACTIVE', NOW(3), NOW(3))", subsystemId, name,
            USER);
        Long id = jdbc.queryForObject("SELECT id FROM release_task WHERE name = ?", Long.class,
            name);
        return id == null ? 0L : id;
    }

    private long givenItem(String status, String testStatus) {
        jdbc.update("INSERT INTO release_item (task_id, crid, type, unit_id, build_plan_id,"
                + " source_branch, version, plan_release_date, status, gate_status, test_status,"
                + " last_test_pass_by, last_test_pass_at, test_fail_reason, row_version,"
                + " created_at, updated_at)"
                + " VALUES (?, 'CR-GATE-ADV-1', 'UNIT', ?, 'P-BUILD', 'release/gate-adv', 'v1',"
                + " '2026-11-25', ?, 'CHECK_FAIL', ?, NULL, NULL, '用例未通过', 0, NOW(3), NOW(3))",
            taskId, unitId, status, testStatus);
        Long id = jdbc.queryForObject(
            "SELECT id FROM release_item WHERE crid = 'CR-GATE-ADV-1'", Long.class);
        return id == null ? 0L : id;
    }

    private long givenOrder() {
        jdbc.update("INSERT INTO release_order (publish_no, item_id, status, row_version,"
            + " created_at) VALUES ('PO-GATE-ADV-1', ?, 'INIT', 0, NOW(3))", itemId);
        Long id = jdbc.queryForObject(
            "SELECT id FROM release_order WHERE publish_no = 'PO-GATE-ADV-1'", Long.class);
        return id == null ? 0L : id;
    }

    private long givenInstance() {
        jdbc.update("INSERT INTO pipeline_instance (order_id, pipeline_no, exec_type, trigger_type,"
                + " current_node, status, image_digest, commit_sha, start_at, created_at)"
                + " VALUES (?, 'PL-GATE-ADV-1', 'ONLINE', 'INITIAL', 'VERIFY', 'RUNNING', ?,"
                + " '0123456789abcdef0123456789abcdef01234567', NOW(3), NOW(3))",
            orderId, IMAGE);
        Long id = jdbc.queryForObject(
            "SELECT id FROM pipeline_instance WHERE pipeline_no = 'PL-GATE-ADV-1'", Long.class);
        return id == null ? 0L : id;
    }

    private void givenAllLibraryChecks(String status, String severity) {
        jdbc.update("DELETE FROM gate_check WHERE item_id = ?", itemId);
        insertCheck("SONAR", "IMAGE", status, severity, 2);
        insertCheck("COMPONENT_VULN", "IMAGE", status, severity, 2);
        insertCheck("VERSION_DEFECT", "IMAGE", status, severity, 2);
    }

    /** The brief's 二方库 case: the same advisory LIB_SECURITY path on an actual {@code LIB} row. */
    private void givenLibraryItem() {
        jdbc.update("UPDATE release_item SET type = 'LIB' WHERE id = ?", itemId);
    }

    private void insertCheck(String kind, String stage, String status, String severity, int issues) {
        jdbc.update("INSERT INTO gate_check (item_id, order_id, check_kind, stage, status, severity,"
                + " issues, attempt, created_at, updated_at)"
                + " VALUES (?, ?, ?, ?, ?, ?, ?, 1, NOW(3), NOW(3))",
            itemId, orderId, kind, stage, status, severity, issues);
    }
}
