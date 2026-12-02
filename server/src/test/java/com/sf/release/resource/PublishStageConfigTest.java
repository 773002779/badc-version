package com.sf.release.resource;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.sf.release.application.DailyReleaseService;
import com.sf.release.application.ExecuteProdService;
import com.sf.release.application.GateCheckService;
import com.sf.release.application.GateService;
import com.sf.release.application.GateWaiverService;
import com.sf.release.application.ItemAppService;
import com.sf.release.application.ItemAppService.CreateItemCmd;
import com.sf.release.application.PublishAppService;
import com.sf.release.application.PublishAppService.PublishResult;
import com.sf.release.application.SubmitProdService;
import com.sf.release.application.UnitAppService;
import com.sf.release.application.UnitAppService.BindingCmd;
import com.sf.release.application.UnitAppService.CreateCmd;
import com.sf.release.application.UnitAppService.EnvDeCmd;
import com.sf.release.common.BizError;
import com.sf.release.common.BizException;
import com.sf.release.common.security.Permissions;
import com.sf.release.domain.engine.BuildCmd;
import com.sf.release.domain.engine.CicdEngine;
import com.sf.release.domain.engine.DeployCmd;
import com.sf.release.domain.engine.EngineResult;
import com.sf.release.domain.engine.GateCheckCmd;
import com.sf.release.domain.engine.GateCheckOutcome;
import com.sf.release.domain.engine.GateCheckReport;
import com.sf.release.domain.engine.JobKind;
import com.sf.release.domain.engine.TriggerResult;
import com.sf.release.domain.gate.Severity;
import com.sf.release.domain.matrix.SubsystemRole;
import com.sf.release.domain.pipeline.BatchOrder;
import com.sf.release.domain.pipeline.CheckType;
import com.sf.release.domain.pipeline.ExecType;
import com.sf.release.domain.pipeline.NodeTaskStatus;
import com.sf.release.domain.pipeline.NodeType;
import com.sf.release.domain.pipeline.PipelineFactory;
import com.sf.release.domain.pipeline.PipelineOrchestrator;
import com.sf.release.domain.pipeline.TaskType;
import com.sf.release.domain.pipeline.port.DistributedLock;
import com.sf.release.domain.pipeline.port.GitCommitProbe;
import com.sf.release.domain.resource.EnvDe;
import com.sf.release.infra.job.GateReconcileJob;
import com.sf.release.infra.repo.EnvDeMapper;
import com.sf.release.infra.repo.po.EnvDePO;
import com.sf.release.infra.security.TestUserContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 分阶段发布配置校验 (system lifecycle / unit layout task 5) against the real test schema.
 *
 * <p>The same unit can now be exercised up to the test stage before production is configured: a
 * 变更项 only needs {@code BUILD} + its read-only branch, 发起上线 needs {@code BUILD} +
 * {@code TEST_DEPLOY} + a {@code TEST} DE, and only 提交生产 needs {@code PROD_DEPLOY} + a
 * production-family ({@code PROD}/{@code DR}/{@code BLUE}) DE. 日常发布 keeps its own
 * {@code BUILD} + {@code DAILY_DEPLOY}/{@code TEST_DEPLOY} + DE rule.
 *
 * <p>The submit fixtures reach {@code GATE_PENDING} by hand (order + instance + a passing check),
 * exactly like {@code AdmissionServiceTest}; what is under test here is the configuration split,
 * not the pipeline that produced the item.
 */
@SpringBootTest
@ActiveProfiles("test")
class PublishStageConfigTest {

    private static final String OWNER = "01388007";
    private static final String USER = "stage-dev";
    private static final String BRANCH = "release/202612";
    private static final LocalDate PLAN_DATE = LocalDate.of(2026, 12, 10);
    private static final String OA = "OA-STAGE-0001";
    private static final int UNIT_NOT_CONFIGURED_CODE = 40011;
    private static final String E2E_DIGEST = "sha256:stage-e2e";
    private static final String E2E_COMMIT = "9f".repeat(32);

    @Autowired ItemAppService itemService;
    @Autowired PublishAppService publishService;
    @Autowired SubmitProdService submitProdService;
    @Autowired ExecuteProdService executeProdService;
    @Autowired DailyReleaseService dailyService;
    @Autowired UnitAppService unitService;
    @Autowired PipelineOrchestrator orchestrator;
    @Autowired GateCheckService checkService;
    @Autowired GateService gateService;
    @Autowired GateWaiverService waiverService;
    @Autowired DistributedLock lock;
    @Autowired EnvDeMapper envDeMapper;
    @Autowired JdbcTemplate jdbc;
    @Autowired StubEngine engine;
    @MockBean GitCommitProbe commitProbe;

    @BeforeEach
    void setUp() {
        cleanSchema();
        engine.clear();
        TestUserContext.as(USER, Set.of("ADMIN"), Set.of(
            Permissions.CONTROL_SUBMIT_PROD,
            Permissions.CONTROL_EXECUTE_PROD,
            Permissions.GATE_TEST_PASS,
            Permissions.RELEASE_DAILY));
        givenUser(OWNER);
    }

    @AfterEach
    void tearDown() {
        TestUserContext.clear();
    }

    // ------------------------------------------------------------------ 发起上线: test stage only

    @Test
    void publish_succeeds_with_test_stage_configuration_only() {
        long subsystemId = givenSubsystem("STAGE-PUBLISH", "ONLINE");
        long taskId = givenTask(subsystemId, "STAGE-PUBLISH-TASK");
        long unitId = givenUnit(subsystemId, "stage-publish-api");
        bind(unitId, "BUILD", "P-BUILD");
        bind(unitId, "TEST_DEPLOY", "P-TEST");
        addDe(unitId, "TEST", "stage-publish-sit");
        long itemId = createItem(taskId, unitId);

        PublishResult published = publishService.publish(itemId);

        assertThat(published.pipelineNo()).isNotBlank();
        assertThat(count("release_order")).isEqualTo(1);
        assertThat(count("pipeline_instance")).isEqualTo(1);
        assertThat(itemStatus(itemId)).isEqualTo("BUILDING");
    }

    @Test
    void publish_requires_the_test_deploy_binding() {
        long subsystemId = givenSubsystem("STAGE-NO-TEST-BINDING", "ONLINE");
        long taskId = givenTask(subsystemId, "STAGE-NO-TEST-BINDING-TASK");
        long unitId = givenUnit(subsystemId, "stage-no-test-binding-api");
        bind(unitId, "BUILD", "P-BUILD");
        addDe(unitId, "TEST", "stage-no-test-binding-sit");
        long itemId = createItem(taskId, unitId);

        assertThatThrownBy(() -> publishService.publish(itemId))
            .as("发起上线 needs BUILD + TEST_DEPLOY, and names the missing binding")
            .isInstanceOfSatisfying(BizException.class, ex -> {
                assertThat(ex.getError()).isEqualTo(BizError.UNIT_NOT_CONFIGURED);
                assertThat(ex.getError().getCode()).isEqualTo(UNIT_NOT_CONFIGURED_CODE);
                assertThat(ex.getMessage()).contains("缺少 CODING 任务").contains("TEST_DEPLOY");
                assertThat(payload(ex)).containsEntry("missing", List.of("TEST_DEPLOY"));
            });
        assertNothingPublished(itemId);
    }

    @Test
    void publish_requires_a_test_de_even_when_production_is_configured() {
        long subsystemId = givenSubsystem("STAGE-NO-TEST-DE", "ONLINE");
        long taskId = givenTask(subsystemId, "STAGE-NO-TEST-DE-TASK");
        long unitId = givenUnit(subsystemId, "stage-no-test-de-api");
        bind(unitId, "BUILD", "P-BUILD");
        bind(unitId, "TEST_DEPLOY", "P-TEST");
        bind(unitId, "PROD_DEPLOY", "P-PROD");
        addDe(unitId, "PROD", "stage-no-test-de-prod");
        long itemId = createItem(taskId, unitId);

        assertThatThrownBy(() -> publishService.publish(itemId))
            .as("a TEST_DEPLOY node without a TEST DE can never run")
            .isInstanceOfSatisfying(BizException.class, ex -> {
                assertThat(ex.getError()).isEqualTo(BizError.UNIT_NOT_CONFIGURED);
                assertThat(ex.getError().getCode()).isEqualTo(UNIT_NOT_CONFIGURED_CODE);
                assertThat(ex.getMessage()).contains("测试环境 DE");
                assertThat(payload(ex)).containsEntry("missing", List.of("TEST_DE"));
            });
        assertNothingPublished(itemId);
    }

    // ------------------------------------------------------------------ 提交生产: production stage

    @Test
    void submit_prod_requires_production_configuration_and_passes_once_it_is_added() {
        long subsystemId = givenSubsystem("STAGE-SUBMIT", "ONLINE");
        long taskId = givenTask(subsystemId, "STAGE-SUBMIT-TASK");
        long unitId = givenUnit(subsystemId, "stage-submit-api");
        bind(unitId, "BUILD", "P-BUILD");
        bind(unitId, "TEST_DEPLOY", "P-TEST");
        addDe(unitId, "TEST", "stage-submit-sit");
        long itemId = createItem(taskId, unitId);
        givenGatePendingRelease(itemId, subsystemId, "PASS", "S3", 0);

        assertThatThrownBy(() -> submitProdService.submit(publishNoOf(itemId), planned(), OA))
            .as("no PROD_DEPLOY binding")
            .isInstanceOfSatisfying(BizException.class, ex -> {
                assertThat(ex.getError()).isEqualTo(BizError.UNIT_NOT_CONFIGURED);
                assertThat(ex.getError().getCode()).isEqualTo(UNIT_NOT_CONFIGURED_CODE);
                assertThat(ex.getMessage()).contains("生产部署任务").contains("PROD_DEPLOY");
                assertThat(payload(ex)).containsEntry("missing", List.of("PROD_DEPLOY"));
            });
        assertThat(itemStatus(itemId)).isEqualTo("GATE_PENDING");
        assertThat(count("admission_snapshot")).isZero();

        bind(unitId, "PROD_DEPLOY", "P-PROD");

        assertThatThrownBy(() -> submitProdService.submit(publishNoOf(itemId), planned(), OA))
            .as("PROD_DEPLOY without a production-family DE")
            .isInstanceOfSatisfying(BizException.class, ex -> {
                assertThat(ex.getError()).isEqualTo(BizError.UNIT_NOT_CONFIGURED);
                assertThat(ex.getError().getCode()).isEqualTo(UNIT_NOT_CONFIGURED_CODE);
                assertThat(ex.getMessage()).contains("生产族 DE");
                assertThat(payload(ex)).containsEntry("missing", List.of("PROD_DE"));
            });
        assertThat(itemStatus(itemId)).isEqualTo("GATE_PENDING");
        assertThat(count("admission_snapshot")).isZero();

        addDe(unitId, "DR", "stage-submit-dr");

        var view = submitProdService.submit(publishNoOf(itemId), planned(), OA);

        assertThat(view.snapshot()).isNotNull();
        assertThat(view.itemStatus()).isEqualTo("PENDING_APPROVAL");
        assertThat(itemStatus(itemId)).isEqualTo("PENDING_APPROVAL");
        assertThat(count("admission_snapshot")).isEqualTo(1);
    }

    @Test
    void missing_production_configuration_wins_over_an_admission_conflict() {
        long subsystemId = givenSubsystem("STAGE-PRECEDENCE", "ONLINE");
        long taskId = givenTask(subsystemId, "STAGE-PRECEDENCE-TASK");
        long unitId = givenUnit(subsystemId, "stage-precedence-api");
        bind(unitId, "BUILD", "P-BUILD");
        bind(unitId, "TEST_DEPLOY", "P-TEST");
        addDe(unitId, "TEST", "stage-precedence-sit");
        long itemId = createItem(taskId, unitId);
        // Both conditions hold: the production config is missing AND the gate would block (40002).
        givenGatePendingRelease(itemId, subsystemId, "FAIL", "S1", 2);

        assertThatThrownBy(() -> submitProdService.submit(publishNoOf(itemId), planned(), OA))
            .as("the actionable 40011 must not be masked by the admission conflict")
            .isInstanceOfSatisfying(BizException.class, ex -> {
                assertThat(ex.getError()).isEqualTo(BizError.UNIT_NOT_CONFIGURED);
                assertThat(ex.getError().getCode()).isEqualTo(UNIT_NOT_CONFIGURED_CODE);
                assertThat(payload(ex)).containsEntry("missing", List.of("PROD_DEPLOY"));
            });
        assertThat(count("admission_snapshot")).isZero();
        assertThat(itemStatus(itemId)).isEqualTo("GATE_PENDING");
    }

    /** The positive control of the precedence test: with production configured, 40002 answers. */
    @Test
    void a_fully_configured_unit_with_a_blocking_gate_is_refused_with_40002() {
        long subsystemId = givenSubsystem("STAGE-PRECEDENCE-OK", "ONLINE");
        long taskId = givenTask(subsystemId, "STAGE-PRECEDENCE-OK-TASK");
        long unitId = givenUnit(subsystemId, "stage-precedence-ok-api");
        bind(unitId, "BUILD", "P-BUILD");
        bind(unitId, "TEST_DEPLOY", "P-TEST");
        bind(unitId, "PROD_DEPLOY", "P-PROD");
        addDe(unitId, "TEST", "stage-precedence-ok-sit");
        addDe(unitId, "PROD", "stage-precedence-ok-prod");
        long itemId = createItem(taskId, unitId);
        givenGatePendingRelease(itemId, subsystemId, "FAIL", "S1", 2);

        assertThatThrownBy(() -> submitProdService.submit(publishNoOf(itemId), planned(), OA))
            .as("production is configured now, so the admission conflict is the answer")
            .isInstanceOfSatisfying(BizException.class, ex -> {
                assertThat(ex.getError()).isEqualTo(BizError.GATE_BLOCKED);
                assertThat(ex.getError().getCode()).isEqualTo(40002);
            });
        assertThat(count("admission_snapshot")).isZero();
        assertThat(itemStatus(itemId)).isEqualTo("GATE_PENDING");
    }

    @Test
    void resubmit_requires_the_production_configuration_too() {
        long subsystemId = givenSubsystem("STAGE-RESUBMIT-CONFIG", "ONLINE");
        long taskId = givenTask(subsystemId, "STAGE-RESUBMIT-CONFIG-TASK");
        long unitId = givenUnit(subsystemId, "stage-resubmit-config-api");
        bind(unitId, "BUILD", "P-BUILD");
        bind(unitId, "TEST_DEPLOY", "P-TEST");
        addDe(unitId, "TEST", "stage-resubmit-config-sit");
        long itemId = createItem(taskId, unitId);
        PublishResult published = publishService.publish(itemId);
        long instanceId = instanceIdOf(published.pipelineNo());
        jdbc.update("UPDATE release_item SET status = 'REJECTED' WHERE id = ?", itemId);

        assertThatThrownBy(() -> submitProdService.resubmit(publishNoOf(itemId), planned(), OA))
            .as("the resubmit path performs the same production-configuration check")
            .isInstanceOfSatisfying(BizException.class, ex -> {
                assertThat(ex.getError()).isEqualTo(BizError.UNIT_NOT_CONFIGURED);
                assertThat(ex.getError().getCode()).isEqualTo(UNIT_NOT_CONFIGURED_CODE);
                assertThat(payload(ex)).containsEntry("missing", List.of("PROD_DEPLOY"));
            });
        assertThat(count("admission_snapshot")).isZero();
        assertThat(itemStatus(itemId)).isEqualTo("REJECTED");
        assertThat(productionTasks(instanceId)).isEmpty();
    }

    @Test
    void a_library_submission_is_not_checked_for_production_configuration() {
        long subsystemId = givenSubsystem("STAGE-LIB", "ONLINE");
        long taskId = givenTask(subsystemId, "STAGE-LIB-TASK");
        long libUnitId = givenLibUnit(subsystemId, "stage-lib-sdk");
        bind(libUnitId, "BUILD", "P-LIB-BUILD");
        long itemId = createItem(taskId, libUnitId);
        givenGatePendingRelease(itemId, subsystemId, "PASS", "S3", 0);

        // No PROD_DEPLOY binding and no production-family DE: a UNIT item would receive 40011.
        var view = submitProdService.submit(publishNoOf(itemId), planned(), OA);

        assertThat(view.snapshot()).isNotNull();
        assertThat(count("admission_snapshot")).isEqualTo(1);
    }

    // ------------------------------------------------------------------ materialize at submit

    /**
     * The regression this task exists for, driven in the <em>real</em> order: publish a unit with
     * {@code BUILD} + {@code TEST_DEPLOY} + a TEST DE and no production configuration, run the real
     * pipeline through BUILD/TEST_DEPLOY/VERIFY until the gate advances it into the empty
     * {@code PROD_DEPLOY} node, then configure production and submit.
     *
     * <p>Before the fix the early-returning {@code ProdDeployNodeHandler.start} left the instance
     * {@code RUNNING} at an empty {@code PROD_DEPLOY} node forever. The submit repair must insert the
     * tasks <strong>and</strong> move the instance to the normal pre-execution state
     * ({@code PAUSED}/{@code PROD_DEPLOY}, node still {@code RUNNING}); executing then behaves
     * exactly like a release that was configured at publish time.
     */
    @Test
    void submitting_after_the_gate_entered_an_empty_production_node_repairs_the_paused_state() {
        long subsystemId = givenSubsystem("STAGE-MATERIALIZE", "ONLINE");
        long taskId = givenTask(subsystemId, "STAGE-MATERIALIZE-TASK");
        long unitId = givenUnit(subsystemId, "stage-materialize-api");
        bind(unitId, "BUILD", "P-BUILD");
        bind(unitId, "TEST_DEPLOY", "P-TEST");
        long testDe = addDe(unitId, "TEST", "stage-materialize-sit");
        long itemId = createItem(taskId, unitId);

        PublishResult published = publishService.publish(itemId);
        long instanceId = instanceIdOf(published.pipelineNo());
        driveToProductionBoundary(instanceId, itemId, testDe);

        // The bug this repair exists for: the gate entered PROD_DEPLOY, the handler found zero
        // tasks and returned, so the instance is still RUNNING and nothing can execute it.
        assertThat(productionTasks(instanceId))
            .as("publish creates the PROD_DEPLOY node with no task while production is unset")
            .isEmpty();
        assertThat(instanceStatus(instanceId))
            .as("the zero-task handler returned early, leaving the instance RUNNING")
            .isEqualTo("RUNNING");
        assertThat(currentNode(instanceId)).isEqualTo("PROD_DEPLOY");
        assertThat(nodeStatus(instanceId, "PROD_DEPLOY")).isEqualTo("RUNNING");

        // Production is configured only at submit time, as the staged validation allows.
        bind(unitId, "PROD_DEPLOY", "P-PROD");
        long prodDe = addDe(unitId, "PROD", "stage-materialize-prod", 1);
        long drDe = addDe(unitId, "DR", "stage-materialize-dr", 2);
        givenCompleteMatrix(subsystemId);

        var view = submitProdService.submit(publishNoOf(itemId), planned(), OA);

        assertThat(view.snapshot()).isNotNull();
        assertThat(productionTasks(instanceId))
            .as("submit fills the same rows a publish with production configured would generate")
            .containsExactly(prodDe + ":1", drDe + ":2");
        assertThat(instanceStatus(instanceId))
            .as("the repair must reach the same state as the batch-boundary pause")
            .isEqualTo("PAUSED");
        assertThat(currentNode(instanceId)).isEqualTo("PROD_DEPLOY");
        assertThat(nodeStatus(instanceId, "PROD_DEPLOY"))
            .as("the node stays RUNNING so the resume re-drives the handler directly")
            .isEqualTo("RUNNING");
        assertThat(statusReason(instanceId)).contains("等待「执行生产」");

        // The pre-execution precondition now accepts the instance and the real handler triggers the
        // first production batch against the stub engine. The approval chain is bypassed here (the
        // admission/approval path is covered elsewhere): the item is moved to READY, the only state
        // execute() accepts after the pause it was just repaired into.
        jdbc.update("UPDATE release_item SET status = 'READY' WHERE id = ?", itemId);
        var result = executeProdService.execute(publishNoOf(itemId));

        assertThat(result.status()).isEqualTo("PROD_DEPLOYING");
        assertThat(engine.triggeredProdDeNames())
            .as("execution works exactly like a release configured at publish time")
            .contains("stage-materialize-prod");
        assertThat(nodeStatus(instanceId, "PROD_DEPLOY")).isEqualTo("RUNNING");
        assertThat(instanceStatus(instanceId)).isEqualTo("RUNNING");
    }

    /**
     * The other half of the re-entrant repair: a pipeline that has <em>not</em> reached production
     * yet keeps its node {@code PENDING}. Inserting the tasks is enough; the later advance enters
     * the node and runs the ordinary boundary probe. Submit must not pause anything.
     */
    @Test
    void submitting_before_the_pipeline_reaches_production_only_inserts_tasks() {
        long subsystemId = givenSubsystem("STAGE-MATERIALIZE-PENDING", "ONLINE");
        long taskId = givenTask(subsystemId, "STAGE-MATERIALIZE-PENDING-TASK");
        long unitId = givenUnit(subsystemId, "stage-materialize-pending-api");
        bind(unitId, "BUILD", "P-BUILD");
        bind(unitId, "TEST_DEPLOY", "P-TEST");
        addDe(unitId, "TEST", "stage-materialize-pending-sit");
        long itemId = createItem(taskId, unitId);

        PublishResult published = publishService.publish(itemId);
        long instanceId = instanceIdOf(published.pipelineNo());
        assertThat(instanceStatus(instanceId))
            .as("the test profile keeps a published instance PENDING until a test drives it")
            .isEqualTo("PENDING");
        assertThat(nodeStatus(instanceId, "PROD_DEPLOY")).isEqualTo("PENDING");

        bind(unitId, "PROD_DEPLOY", "P-PROD");
        long prodDe = addDe(unitId, "PROD", "stage-materialize-pending-prod", 1);
        givenGatePendingOnLatestOrder(itemId, subsystemId, "PASS", "S3", 0);

        submitProdService.submit(publishNoOf(itemId), planned(), OA);

        assertThat(productionTasks(instanceId)).containsExactly(prodDe + ":1");
        assertThat(instanceStatus(instanceId))
            .as("submit must not move a pipeline that is still before production")
            .isEqualTo("PENDING");
        assertThat(currentNode(instanceId)).isEqualTo("BUILD");
        assertThat(nodeStatus(instanceId, "PROD_DEPLOY")).isEqualTo("PENDING");
    }

    @Test
    void resubmitting_does_not_duplicate_the_materialized_production_tasks() {
        long subsystemId = givenSubsystem("STAGE-MATERIALIZE-TWICE", "ONLINE");
        long taskId = givenTask(subsystemId, "STAGE-MATERIALIZE-TWICE-TASK");
        long unitId = givenUnit(subsystemId, "stage-materialize-twice-api");
        bind(unitId, "BUILD", "P-BUILD");
        bind(unitId, "TEST_DEPLOY", "P-TEST");
        addDe(unitId, "TEST", "stage-materialize-twice-sit");
        long itemId = createItem(taskId, unitId);
        PublishResult published = publishService.publish(itemId);
        long instanceId = instanceIdOf(published.pipelineNo());
        bind(unitId, "PROD_DEPLOY", "P-PROD");
        addDe(unitId, "PROD", "stage-materialize-twice-prod", 1);
        givenGatePendingOnLatestOrder(itemId, subsystemId, "PASS", "S3", 0);

        submitProdService.submit(publishNoOf(itemId), planned(), OA);
        List<String> afterSubmit = productionTasks(instanceId);
        long taskRowsAfterSubmit = count("node_task");

        // The second write path: a rejected release is resubmitted and runs the materialization
        // again. The node already has its tasks, so it must be a no-op.
        jdbc.update("UPDATE release_item SET status = 'REJECTED' WHERE id = ?", itemId);
        submitProdService.resubmit(publishNoOf(itemId), planned(), OA);

        assertThat(productionTasks(instanceId)).containsExactlyElementsOf(afterSubmit);
        assertThat(count("node_task"))
            .as("a resubmit must not duplicate the production deploy tasks")
            .isEqualTo(taskRowsAfterSubmit);
    }

    @Test
    void an_admission_rejected_submit_does_not_materialize_production_tasks() {
        long subsystemId = givenSubsystem("STAGE-MATERIALIZE-BLOCKED", "ONLINE");
        long taskId = givenTask(subsystemId, "STAGE-MATERIALIZE-BLOCKED-TASK");
        long unitId = givenUnit(subsystemId, "stage-materialize-blocked-api");
        bind(unitId, "BUILD", "P-BUILD");
        bind(unitId, "TEST_DEPLOY", "P-TEST");
        addDe(unitId, "TEST", "stage-materialize-blocked-sit");
        long itemId = createItem(taskId, unitId);
        PublishResult published = publishService.publish(itemId);
        long instanceId = instanceIdOf(published.pipelineNo());

        // The configuration exists, so the 40011 check passes; the admission gate still blocks.
        bind(unitId, "PROD_DEPLOY", "P-PROD");
        addDe(unitId, "PROD", "stage-materialize-blocked-prod", 1);
        givenGatePendingOnLatestOrder(itemId, subsystemId, "FAIL", "S1", 2);

        assertThatThrownBy(() -> submitProdService.submit(publishNoOf(itemId), planned(), OA))
            .isInstanceOfSatisfying(BizException.class, ex ->
                assertThat(ex.getError()).isEqualTo(BizError.GATE_BLOCKED));

        assertThat(productionTasks(instanceId))
            .as("a rejected submission must leave the instance untouched")
            .isEmpty();
        assertThat(count("admission_snapshot")).isZero();
        assertThat(itemStatus(itemId)).isEqualTo("GATE_PENDING");
    }

    @Test
    void production_tasks_are_unchanged_when_production_was_configured_at_publish() {
        long subsystemId = givenSubsystem("STAGE-MATERIALIZE-NATIVE", "ONLINE");
        long taskId = givenTask(subsystemId, "STAGE-MATERIALIZE-NATIVE-TASK");
        long unitId = givenUnit(subsystemId, "stage-materialize-native-api");
        bind(unitId, "BUILD", "P-BUILD");
        bind(unitId, "TEST_DEPLOY", "P-TEST");
        bind(unitId, "PROD_DEPLOY", "P-PROD");
        addDe(unitId, "TEST", "stage-materialize-native-sit");
        long prodDe = addDe(unitId, "PROD", "stage-materialize-native-prod", 1);
        long blueDe = addDe(unitId, "BLUE", "stage-materialize-native-blue", 1);
        long drDe = addDe(unitId, "DR", "stage-materialize-native-dr", 2);
        long itemId = createItem(taskId, unitId);

        PublishResult published = publishService.publish(itemId);
        long instanceId = instanceIdOf(published.pipelineNo());
        List<String> publishedTasks = productionTasks(instanceId);
        assertThat(publishedTasks)
            .as("the publish path still pre-generates the production node (C14 order)")
            .containsExactly(prodDe + ":1", blueDe + ":1", drDe + ":2");

        // The same rows the shared factory produces for this unit, in the same order.
        List<EnvDe> envDes = envDeMapper.selectList(Wrappers.<EnvDePO>lambdaQuery()
                .eq(EnvDePO::getUnitId, unitId))
            .stream()
            .map(EnvDePO::toDomain)
            .toList();
        assertThat(publishedTasks).containsExactlyElementsOf(
            PipelineFactory.productionTasks(envDes, BatchOrder.FORWARD).stream()
                .map(task -> task.targetId() + ":" + task.batchNo())
                .toList());

        // Submitting an instance that already carries its tasks changes nothing.
        long taskRows = count("node_task");
        givenGatePendingOnLatestOrder(itemId, subsystemId, "PASS", "S3", 0);
        submitProdService.submit(publishNoOf(itemId), planned(), OA);

        assertThat(productionTasks(instanceId)).containsExactlyElementsOf(publishedTasks);
        assertThat(count("node_task")).isEqualTo(taskRows);
    }

    // ------------------------------------------------------------------ 日常发布: its own binding/DE

    @Test
    void daily_release_requires_a_daily_or_test_de() {
        long subsystemId = givenSubsystem("STAGE-DAILY-NO-DE", "ONLINE");
        long taskId = givenTask(subsystemId, "STAGE-DAILY-NO-DE-TASK");
        long unitId = givenUnit(subsystemId, "stage-daily-no-de-api");
        bind(unitId, "BUILD", "P-BUILD");
        bind(unitId, "DAILY_DEPLOY", "P-DAILY");
        long itemId = createItem(taskId, unitId);

        assertThatThrownBy(() -> dailyService.start(itemId))
            .as("the resolved daily kind has no DE")
            .isInstanceOfSatisfying(BizException.class, ex -> {
                assertThat(ex.getError()).isEqualTo(BizError.UNIT_NOT_CONFIGURED);
                assertThat(ex.getError().getCode()).isEqualTo(UNIT_NOT_CONFIGURED_CODE);
                assertThat(ex.getMessage()).contains("日常/测试环境 DE");
            });
        assertThat(count("pipeline_instance")).isZero();
    }

    @Test
    void daily_release_requires_a_daily_or_test_deploy_binding() {
        long subsystemId = givenSubsystem("STAGE-DAILY-NO-BINDING", "ONLINE");
        long taskId = givenTask(subsystemId, "STAGE-DAILY-NO-BINDING-TASK");
        long unitId = givenUnit(subsystemId, "stage-daily-no-binding-api");
        bind(unitId, "BUILD", "P-BUILD");
        addDe(unitId, "TEST", "stage-daily-no-binding-sit");
        long itemId = createItem(taskId, unitId);

        assertThatThrownBy(() -> dailyService.start(itemId))
            .isInstanceOfSatisfying(BizException.class, ex -> {
                assertThat(ex.getError()).isEqualTo(BizError.UNIT_NOT_CONFIGURED);
                assertThat(ex.getError().getCode()).isEqualTo(UNIT_NOT_CONFIGURED_CODE);
                assertThat(ex.getMessage()).contains("日常部署");
            });
        assertThat(count("pipeline_instance")).isZero();
    }

    @Test
    void daily_release_falls_back_to_the_test_binding_and_test_de() {
        long subsystemId = givenSubsystem("STAGE-DAILY-FALLBACK", "ONLINE");
        long taskId = givenTask(subsystemId, "STAGE-DAILY-FALLBACK-TASK");
        long unitId = givenUnit(subsystemId, "stage-daily-fallback-api");
        bind(unitId, "BUILD", "P-BUILD");
        bind(unitId, "TEST_DEPLOY", "P-TEST");
        addDe(unitId, "TEST", "stage-daily-fallback-sit");
        long itemId = createItem(taskId, unitId);

        var started = dailyService.start(itemId);

        assertThat(started.pipelineNo()).isNotBlank();
        assertThat(jdbc.queryForObject(
            "SELECT exec_type FROM pipeline_instance WHERE id = ?", String.class,
            started.instanceId())).isEqualTo(ExecType.DAILY.name());
    }

    // ------------------------------------------------------------------ fixtures

    private void assertNothingPublished(long itemId) {
        assertThat(count("release_order")).isZero();
        assertThat(count("pipeline_instance")).isZero();
        assertThat(count("deploy_unit_lock")).isZero();
        assertThat(itemStatus(itemId)).isEqualTo("PENDING");
    }

    private long givenSubsystem(String name, String status) {
        jdbc.update("INSERT INTO subsystem (name, owner_id, status, created_at, updated_at)"
            + " VALUES (?, ?, ?, NOW(3), NOW(3))", name, OWNER, status);
        Long id = jdbc.queryForObject("SELECT id FROM subsystem WHERE name = ?", Long.class, name);
        // Unit writes follow the duty matrix; the test caller is one of this system's ops roles.
        jdbc.update("INSERT INTO subsystem_role (subsystem_id, user_id, role, created_at)"
            + " VALUES (?, ?, 'PRIMARY_OPS', NOW(3))", id, USER);
        return id == null ? 0L : id;
    }

    private long givenTask(long subsystemId, String name) {
        jdbc.update("INSERT INTO release_task (subsystem_id, name, creator, status, created_at,"
                + " updated_at) VALUES (?, ?, ?, 'ACTIVE', NOW(3), NOW(3))", subsystemId, name,
            OWNER);
        Long id = jdbc.queryForObject("SELECT id FROM release_task WHERE name = ?", Long.class,
            name);
        return id == null ? 0L : id;
    }

    private long givenUnit(long subsystemId, String name) {
        return unitService.create(new CreateCmd(subsystemId, name, OWNER));
    }

    /** A second-party library unit: it carries artifact coordinates and has no DEs. */
    private long givenLibUnit(long subsystemId, String name) {
        return unitService.create(new CreateCmd(subsystemId, name, "LIB", null, OWNER, null, null,
            null, null, null, null, null, null, null, "com.example", name));
    }

    private void bind(long unitId, String kind, String taskId) {
        unitService.bindCodingTasks(unitId, List.of(new BindingCmd(kind, taskId)));
    }

    private long addDe(long unitId, String kind, String deName) {
        return unitService.addEnvDe(unitId, new EnvDeCmd(kind, deName));
    }

    private long addDe(long unitId, String kind, String deName, int batchNo) {
        return unitService.addEnvDe(unitId, new EnvDeCmd(kind, deName, batchNo));
    }

    private long createItem(long taskId, long unitId) {
        return itemService.create(taskId, new CreateItemCmd(unitId, BRANCH, "阶段配置", PLAN_DATE));
    }

    /**
     * Hand-builds the release the gate would hand over: an order + instance + one gate check, the
     * item in {@code GATE_PENDING} and a complete duty matrix so the submission's own gates are
     * not the variable under test.
     */
    private void givenGatePendingRelease(long itemId, long subsystemId, String checkStatus,
                                         String severity, int issues) {
        String publishNo = "PO-STAGE-" + itemId;
        jdbc.update("INSERT INTO release_order (publish_no, item_id, status, row_version,"
            + " created_at) VALUES (?, ?, 'INIT', 0, NOW(3))", publishNo, itemId);
        Long orderId = jdbc.queryForObject("SELECT id FROM release_order WHERE publish_no = ?",
            Long.class, publishNo);
        jdbc.update("INSERT INTO pipeline_instance (order_id, pipeline_no, exec_type, trigger_type,"
                + " current_node, status, image_digest, commit_sha, start_at, created_at)"
                + " VALUES (?, ?, 'ONLINE', 'INITIAL', 'VERIFY', 'RUNNING', 'sha256:stage',"
                + " '0123456789abcdef0123456789abcdef01234567', NOW(3), NOW(3))",
            orderId, "PL-STAGE-" + itemId);
        givenGatePendingOnLatestOrder(itemId, subsystemId, checkStatus, severity, issues);
    }

    /**
     * Puts an already-published release into the state the gate hands over: {@code GATE_PENDING}
     * with a passing/blocking check row on its latest order and a complete duty matrix. Used by the
     * materialization tests, whose instance is the real one published above.
     */
    private void givenGatePendingOnLatestOrder(long itemId, long subsystemId, String checkStatus,
                                               String severity, int issues) {
        jdbc.update("UPDATE release_item SET status = 'GATE_PENDING', gate_status = 'CHECK_PASS',"
            + " test_status = 'TEST_PASS', last_test_pass_by = 'stage-tester',"
            + " last_test_pass_at = NOW(3) WHERE id = ?", itemId);
        Long orderId = jdbc.queryForObject("SELECT id FROM release_order WHERE item_id = ?"
            + " ORDER BY id DESC LIMIT 1", Long.class, itemId);
        jdbc.update("INSERT INTO gate_check (item_id, order_id, check_kind, stage, status, severity,"
                + " issues, attempt, created_at, updated_at)"
                + " VALUES (?, ?, 'SONAR', 'IMAGE', ?, ?, ?, 1, NOW(3), NOW(3))",
            itemId, orderId, checkStatus, severity, issues);
        givenCompleteMatrix(subsystemId);
    }

    /**
     * Drives the <em>real</em> pipeline (orchestrator + handlers + stub engine) from a freshly
     * published instance through BUILD, TEST_DEPLOY, the seven gate checks and the test gate, until
     * the gate advances it into {@code PROD_DEPLOY}. Because production is not configured at
     * publish time, that node has zero tasks and the production handler returns immediately: this
     * is the exact {@code RUNNING} / empty {@code PROD_DEPLOY} state the submit repair must handle.
     */
    private void driveToProductionBoundary(long instanceId, long itemId, long testDe) {
        orchestrator.advance(instanceId);
        assertThat(nodeStatus(instanceId, "BUILD")).isEqualTo("RUNNING");
        assertThat(engine.buildCalls).hasSize(1);
        orchestrator.onTaskCompleted(buildTaskId(instanceId, TaskType.CODE_CHECK),
            NodeTaskStatus.SUCCESS, null, null);
        orchestrator.onTaskCompleted(buildTaskId(instanceId, TaskType.PKG_BUILD),
            NodeTaskStatus.SUCCESS, null, null);
        orchestrator.onTaskCompleted(buildTaskId(instanceId, TaskType.IMG_BUILD),
            NodeTaskStatus.SUCCESS, E2E_DIGEST, null);

        assertThat(nodeStatus(instanceId, "TEST_DEPLOY")).isEqualTo("RUNNING");
        assertThat(engine.triggeredTestDeNames()).containsExactly("stage-materialize-sit");
        orchestrator.onTaskCompleted(deployTaskId(instanceId, testDe), NodeTaskStatus.SUCCESS,
            null, null);

        assertThat(nodeStatus(instanceId, "VERIFY")).isEqualTo("RUNNING");
        engine.reportAll(GateCheckOutcome.SUCCESS, Severity.NONE);
        jdbc.update("UPDATE gate_check SET updated_at = DATE_SUB(UTC_TIMESTAMP(3),"
            + " INTERVAL 5 MINUTE)");
        new GateReconcileJob(lock, checkService, gateService, waiverService).pollChecks();
        assertThat(gateStatus(itemId)).isEqualTo("CHECK_PASS");
        assertThat(itemStatus(itemId)).isEqualTo("TESTING");

        // Both gates satisfied -> GATE_PASS -> GATE_PENDING, and the gate advances the pipeline:
        // VERIFY completes, PROD_DEPLOY is entered, its empty task list makes the handler return.
        gateService.passTest(itemId);
        assertThat(itemStatus(itemId)).isEqualTo("GATE_PENDING");
        assertThat(nodeStatus(instanceId, "VERIFY")).isEqualTo("SUCCESS");
        assertThat(nodeStatus(instanceId, "PROD_DEPLOY")).isEqualTo("RUNNING");
    }

    private long buildTaskId(long instanceId, TaskType type) {
        Long id = jdbc.queryForObject("SELECT id FROM node_task WHERE instance_id = ?"
            + " AND node_type = 'BUILD' AND task_type = ?", Long.class, instanceId, type.name());
        return id == null ? 0L : id;
    }

    private long deployTaskId(long instanceId, long deId) {
        Long id = jdbc.queryForObject("SELECT id FROM node_task WHERE instance_id = ?"
            + " AND node_type = 'TEST_DEPLOY' AND target_id = ?", Long.class, instanceId, deId);
        return id == null ? 0L : id;
    }

    /** One holder per nine roles: the completeness gate is not the variable of these tests. */
    private void givenCompleteMatrix(long subsystemId) {
        for (SubsystemRole role : SubsystemRole.values()) {
            String holder = "stage-mx-" + role.name().toLowerCase(Locale.ROOT);
            jdbc.update("INSERT IGNORE INTO app_user (id, name, status, created_at)"
                + " VALUES (?, ?, 'ACTIVE', NOW(3))", holder, "用户" + holder);
            jdbc.update("INSERT INTO subsystem_role (subsystem_id, user_id, role) VALUES (?, ?, ?)",
                subsystemId, holder, role.name());
        }
    }

    private void givenUser(String userId) {
        jdbc.update("INSERT INTO app_user (id, name, status, created_at) VALUES (?, ?, 'ACTIVE',"
            + " NOW(3))", userId, "用户" + userId);
    }

    private String publishNoOf(long itemId) {
        return jdbc.queryForObject("SELECT publish_no FROM release_order WHERE item_id = ?",
            String.class, itemId);
    }

    private long instanceIdOf(String pipelineNo) {
        Long id = jdbc.queryForObject("SELECT id FROM pipeline_instance WHERE pipeline_no = ?",
            Long.class, pipelineNo);
        return id == null ? 0L : id;
    }

    /** The production deploy tasks as {@code targetId:batchNo}, in the handler's batch order. */
    private List<String> productionTasks(long instanceId) {
        return jdbc.queryForList(
            "SELECT CONCAT(target_id, ':', batch_no) FROM node_task WHERE instance_id = ?"
                + " AND node_type = 'PROD_DEPLOY' ORDER BY batch_no, target_id",
            String.class, instanceId);
    }

    private String instanceStatus(long instanceId) {
        return jdbc.queryForObject("SELECT status FROM pipeline_instance WHERE id = ?",
            String.class, instanceId);
    }

    private String currentNode(long instanceId) {
        return jdbc.queryForObject("SELECT current_node FROM pipeline_instance WHERE id = ?",
            String.class, instanceId);
    }

    private String statusReason(long instanceId) {
        return jdbc.queryForObject("SELECT status_reason FROM pipeline_instance WHERE id = ?",
            String.class, instanceId);
    }

    private String nodeStatus(long instanceId, String nodeType) {
        return jdbc.queryForObject("SELECT status FROM pipeline_node WHERE instance_id = ?"
            + " AND node_type = ?", String.class, instanceId, nodeType);
    }

    private String itemStatus(long itemId) {
        return jdbc.queryForObject("SELECT status FROM release_item WHERE id = ?", String.class,
            itemId);
    }

    private String gateStatus(long itemId) {
        return jdbc.queryForObject("SELECT gate_status FROM release_item WHERE id = ?",
            String.class, itemId);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> payload(BizException ex) {
        return (Map<String, Object>) ex.getPayload();
    }

    private long count(String table) {
        Long count = jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Long.class);
        return count == null ? 0L : count;
    }

    private static Instant planned() {
        return Instant.now().plusSeconds(3600);
    }

    private void cleanSchema() {
        jdbc.update("DELETE FROM subsystem_role");
        jdbc.update("DELETE FROM approval");
        jdbc.update("DELETE FROM admission_snapshot");
        jdbc.update("DELETE FROM freeze_event");
        jdbc.update("DELETE FROM gate_waiver");
        jdbc.update("DELETE FROM gate_check");
        jdbc.update("DELETE FROM node_task");
        jdbc.update("DELETE FROM pipeline_node");
        jdbc.update("DELETE FROM pipeline_instance");
        jdbc.update("DELETE FROM deploy_unit_lock");
        jdbc.update("DELETE FROM release_order");
        jdbc.update("DELETE FROM release_item");
        jdbc.update("DELETE FROM release_task_member");
        jdbc.update("DELETE FROM release_task");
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
    }

    // ------------------------------------------------------------------ stub engine

    /**
     * Replaces the CODING adapter so the real pipeline can be driven: builds/deploys are recorded
     * and answered immediately, and the checks report whatever the test configured. The registry,
     * orchestrator, repository, migrations and gate services stay exactly as they ship.
     */
    static final class StubEngine implements CicdEngine {

        private final List<BuildCmd> buildCalls = new ArrayList<>();
        private final List<DeployCmd> deployCalls = new ArrayList<>();
        private final Map<CheckType, GateCheckReport> reports = new EnumMap<>(CheckType.class);

        @Override
        public String name() {
            return "STUB";
        }

        @Override
        public TriggerResult triggerBuild(BuildCmd cmd) {
            buildCalls.add(cmd);
            int seq = buildCalls.size();
            return new TriggerResult("ext-build-" + seq, "https://coding.example/build/" + seq,
                E2E_COMMIT);
        }

        @Override
        public TriggerResult triggerDeploy(DeployCmd cmd) {
            deployCalls.add(cmd);
            int seq = deployCalls.size();
            return new TriggerResult("ext-deploy-" + seq, "https://coding.example/deploy/" + seq);
        }

        @Override
        public EngineResult query(String externalId, JobKind kind) {
            throw new UnsupportedOperationException("the test drives callbacks");
        }

        @Override
        public String logs(String externalId, JobKind kind, int offset, int limit) {
            throw new UnsupportedOperationException("not used");
        }

        @Override
        public void cancel(String externalId) {
            throw new UnsupportedOperationException("not used");
        }

        @Override
        public TriggerResult startCheck(GateCheckCmd cmd) {
            return new TriggerResult("chk-" + cmd.checkType().name(),
                "https://coding.example/check/" + cmd.checkType().name());
        }

        @Override
        public GateCheckReport queryCheck(String externalId, CheckType checkType) {
            return reports.getOrDefault(checkType, GateCheckReport.running());
        }

        void reportAll(GateCheckOutcome outcome, Severity severity) {
            reports.clear();
            for (CheckType type : CheckType.values()) {
                reports.put(type, new GateCheckReport(outcome, severity, 0, null, null));
            }
        }

        List<String> triggeredTestDeNames() {
            return deployCalls.stream()
                .filter(call -> "TEST".equals(call.envKind()))
                .map(DeployCmd::deName)
                .toList();
        }

        List<String> triggeredProdDeNames() {
            return deployCalls.stream()
                .filter(call -> !"TEST".equals(call.envKind()))
                .map(DeployCmd::deName)
                .toList();
        }

        void clear() {
            buildCalls.clear();
            deployCalls.clear();
            reports.clear();
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class StubEngineConfig {

        @Bean
        @Primary
        StubEngine stageStubEngine() {
            return new StubEngine();
        }
    }
}
