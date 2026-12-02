package com.sf.release.application;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.sf.release.application.audit.AuditCommand;
import com.sf.release.application.audit.AuditService;
import com.sf.release.application.settings.PipelineConfigService;
import com.sf.release.common.BizError;
import com.sf.release.common.BizException;
import com.sf.release.common.security.Permissions;
import com.sf.release.domain.admission.AdmissionDecision;
import com.sf.release.domain.approval.ApprovalRole;
import com.sf.release.domain.audit.AuditAction;
import com.sf.release.domain.matrix.SubsystemRole;
import com.sf.release.domain.pipeline.BatchOrder;
import com.sf.release.domain.pipeline.InstanceStatus;
import com.sf.release.domain.pipeline.NodeStatus;
import com.sf.release.domain.pipeline.NodeTask;
import com.sf.release.domain.pipeline.NodeType;
import com.sf.release.domain.pipeline.PipelineFactory;
import com.sf.release.domain.pipeline.PipelineInstance;
import com.sf.release.domain.pipeline.PipelineNode;
import com.sf.release.domain.pipeline.UnitPipelineConfig;
import com.sf.release.domain.pipeline.port.PipelineRepository;
import com.sf.release.domain.resource.EnvDe;
import com.sf.release.domain.resource.UnitType;
import com.sf.release.domain.task.ItemEvent;
import com.sf.release.domain.task.ItemStatus;
import com.sf.release.infra.repo.AdmissionSnapshotMapper;
import com.sf.release.infra.repo.EnvDeMapper;
import com.sf.release.infra.repo.NodeTaskMapper;
import com.sf.release.infra.repo.ReleaseItemMapper;
import com.sf.release.infra.repo.ReleaseOrderMapper;
import com.sf.release.infra.repo.SubsystemRoleMapper;
import com.sf.release.infra.repo.po.AdmissionSnapshotPO;
import com.sf.release.infra.repo.po.EnvDePO;
import com.sf.release.infra.repo.po.NodeTaskPO;
import com.sf.release.infra.repo.po.ReleaseItemPO;
import com.sf.release.infra.repo.po.ReleaseOrderPO;
import com.sf.release.infra.security.CurrentUser;
import com.sf.release.infra.security.ScopeGuard;
import com.sf.release.infra.security.UserContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 提交生产 / 驳回后重提 / 准入视图 of one 发布单 (tech design 4.5, 4.8).
 *
 * <p><strong>One transaction: order + snapshot + item + chain.</strong> A submission writes the
 * order's admission fields, inserts an immutable admission snapshot, moves the 变更项
 * ({@code SUBMIT} then {@code NO_APPROVAL}/{@code NEED_APPROVAL}) and builds the approval chain of
 * that snapshot. Any failure rolls all four back, so no half-submitted release can exist.
 *
 * <p><strong>Admission never blocks on a freeze.</strong> A freeze only adds the second signature
 * (design 4.5 step 5); the submission is refused only by the two gates, the OA ticket or the planned
 * time. The gate and the first gate-related reason map to 40002, everything else to 40000, and the
 * payload always carries the failed steps with their reasons and the next action.
 *
 * <p><strong>Resubmission starts a new generation.</strong> A rejected release is submitted again by
 * {@link #resubmit}: the item takes {@code RESUBMIT}, a <em>new</em> snapshot is inserted and a
 * <em>new</em> chain is built for it (V22 keys the chain by snapshot). The earlier snapshot and its
 * decided steps stay untouched as history — that is what "旧审批单保留为历史" means. When the body
 * omits the OA ticket or the planned time, the values of the previous submission are reused (design
 * 4.3: "重跑复用，不重填").
 *
 * <p><strong>Reading.</strong> {@link #admission(String)} returns the latest snapshot, the chain of
 * that snapshot, the current item/order status and the pre-execution review preview of the stored
 * snapshot (P3: {@link ReviewService}). The review is a preview only; {@link ExecuteProdService}
 * re-runs it right before executing.
 */
@Service
public class SubmitProdService {

    private static final Logger log = LoggerFactory.getLogger(SubmitProdService.class);

    /** How long after the planned time the release counts as overdue ({@code deadline_at}). */
    static final Duration DEADLINE_AFTER_PLANNED = Duration.ofHours(2);

    private static final String ORDER_SUBMITTED = ItemStatus.SUBMITTED.name();

    /**
     * The reason a repaired production node carries when this submission is the first thing that
     * stops it. It mirrors the batch-boundary probe's "not executing yet" sentence (see
     * {@code ProductionBoundaryProbeService}), because an operator must see the same "wait for
     * 执行生产" explanation whether the pause came from the handler or from this repair.
     */
    private static final String WAITING_FOR_PRODUCTION_EXECUTION =
        "变更项尚未进入生产执行，流水线停在 PROD_DEPLOY 等待「执行生产」";

    private final ReleaseOrderMapper orderMapper;
    private final ReleaseItemMapper itemMapper;
    private final AdmissionSnapshotMapper snapshotMapper;
    private final SubsystemRoleMapper subsystemRoles;
    private final AdmissionService admissionService;
    private final ApprovalService approvalService;
    private final ItemTransitions transitions;
    private final ReviewService reviewService;
    private final AuditService audit;
    private final UnitAppService unitAppService;
    private final PipelineRepository pipelineRepository;
    private final NodeTaskMapper nodeTaskMapper;
    private final EnvDeMapper envDeMapper;
    private final PipelineConfigService pipelineConfigs;

    public SubmitProdService(ReleaseOrderMapper orderMapper,
                             ReleaseItemMapper itemMapper,
                             AdmissionSnapshotMapper snapshotMapper,
                             SubsystemRoleMapper subsystemRoles,
                             AdmissionService admissionService,
                             ApprovalService approvalService,
                             ItemTransitions transitions,
                             ReviewService reviewService,
                             AuditService audit,
                             UnitAppService unitAppService,
                             PipelineRepository pipelineRepository,
                             NodeTaskMapper nodeTaskMapper,
                             EnvDeMapper envDeMapper,
                             PipelineConfigService pipelineConfigs) {
        this.orderMapper = orderMapper;
        this.itemMapper = itemMapper;
        this.snapshotMapper = snapshotMapper;
        this.subsystemRoles = subsystemRoles;
        this.admissionService = admissionService;
        this.approvalService = approvalService;
        this.transitions = transitions;
        this.reviewService = reviewService;
        this.audit = audit;
        this.unitAppService = unitAppService;
        this.pipelineRepository = pipelineRepository;
        this.nodeTaskMapper = nodeTaskMapper;
        this.envDeMapper = envDeMapper;
        this.pipelineConfigs = pipelineConfigs;
    }

    /**
     * Submits one 发布单 for production.
     *
     * @param plannedReleaseTime the intended production time (required, after now, ≤ 30 days)
     * @param oaTicketNo         the OA ticket (required, see {@code AdmissionEvaluator#OA_TICKET})
     * @throws BizException 40000 unknown publish number, a bad OA ticket or planned time; 40001 the
     *                      item is not {@code GATE_PENDING} any more (repeat submit); 40002 a gate
     *                      or test finding; 40009 no permission or no scope on the unit; 40011 the
     *                      unit has no PROD_DEPLOY binding or production-family DE
     */
    @Transactional
    public AdmissionView submit(String publishNo, Instant plannedReleaseTime, String oaTicketNo) {
        CurrentUser user = UserContext.current();
        requirePerm(user, Permissions.CONTROL_SUBMIT_PROD);
        String no = requirePublishNo(publishNo);
        ReleaseOrderPO order = requireOrder(no);
        ReleaseItemPO item = requireItem(order);
        ScopeGuard.assertUnitInScope(unitIdOf(item));
        ItemStatus status = AdmissionService.statusOf(item);
        if (status != ItemStatus.GATE_PENDING) {
            throw repeatOrWrongStatus(no, item, status);
        }
        AdmissionPlan plan = admissionService.plan(order.getId(), plannedReleaseTime, oaTicketNo);
        // The production configuration is validated before the admission judgement is enforced:
        // a missing PROD_DEPLOY/DE is the actionable 40011, not a gate/admission conflict.
        requireProductionConfigured(item);
        requireAdmitted(plan);
        requireCompleteMatrix(plan);
        // Only after every admission/authorisation validation passed: a rejected submission must
        // leave the instance untouched. Still inside this transaction, so a later write failing
        // rolls the materialized tasks back with everything else.
        materializeProductionTasks(item);
        writeOrder(order, plan);
        long snapshotId = writeSnapshot(order.getId(), item.getId(), plan, user.userId());
        applySubmit(item.getId(), plan.decision().requiredRoles());
        approvalService.ensureChain(order.getId(), snapshotId, plan.decision().requiredRoles());
        String finalStatus = finalStatusOf(plan);
        syncOrderStatus(order.getId(), rowVersionOf(order) + 1, finalStatus);
        log.info("release submitted for production: publishNo={}, orderId={}, itemId={},"
                + " snapshotId={}, window={}, frozen={}, roles={}, status={}, oa={}, plannedAt={},"
                + " by={}", no, order.getId(), item.getId(), snapshotId, plan.windowResult(),
            plan.frozen(), plan.decision().requiredRoles(), finalStatus, plan.oaTicketNo(),
            plan.plannedAt(), user.userId());
        audit.record(AuditCommand.of(AuditAction.SUBMIT_PROD, no, no,
                "提交生产：发布单 " + no + "（变更项 " + item.getCrid() + "）")
            .before(Map.of("itemStatus", status.name()))
            .after(Map.of(
                "itemStatus", finalStatus,
                "oaTicketNo", plan.oaTicketNo(),
                "plannedReleaseTime", plan.plannedAt().toString(),
                "snapshotId", snapshotId))
            .scopeUnitId(unitIdOf(item))
            .build());
        return admissionView(order, item, finalStatus, finalStatus, snapshotId, plan.decision());
    }

    /**
     * Resubmits a rejected 发布单: {@code REJECTED → SUBMITTED}, a fresh admission judgement, a new
     * snapshot and a new chain generation.
     *
     * @param plannedReleaseTime optional; {@code null} reuses the previous submission's value
     * @param oaTicketNo         optional; {@code null} reuses the previous submission's ticket
     * @throws BizException 40000/40002 as {@link #submit}; 40001 the item is not {@code REJECTED};
     *                      40011 the unit has no PROD_DEPLOY binding or production-family DE
     */
    @Transactional
    public AdmissionView resubmit(String publishNo, Instant plannedReleaseTime, String oaTicketNo) {
        CurrentUser user = UserContext.current();
        requirePerm(user, Permissions.CONTROL_SUBMIT_PROD);
        String no = requirePublishNo(publishNo);
        ReleaseOrderPO order = requireOrder(no);
        ReleaseItemPO item = requireItem(order);
        ScopeGuard.assertUnitInScope(unitIdOf(item));
        ItemStatus status = AdmissionService.statusOf(item);
        if (status != ItemStatus.REJECTED) {
            throw new BizException(BizError.STATE_NOT_ALLOWED,
                "只有已驳回（REJECTED）的变更项可以重新提交生产，当前是 " + status,
                Map.of("publishNo", no, "itemId", item.getId(), "status", status.name()));
        }
        Instant planned = plannedReleaseTime == null
            ? order.getPlannedReleaseTime() : plannedReleaseTime;
        String oa = trimToNull(oaTicketNo) == null ? order.getOaTicketNo() : oaTicketNo;
        AdmissionPlan plan = admissionService.plan(order.getId(), planned, oa);
        requireProductionConfigured(item);
        requireAdmitted(plan);
        requireCompleteMatrix(plan);
        materializeProductionTasks(item);
        applyTransition(item.getId(), ItemEvent.RESUBMIT);
        writeOrder(order, plan);
        long snapshotId = writeSnapshot(order.getId(), item.getId(), plan, user.userId());
        approvalService.ensureChain(order.getId(), snapshotId, plan.decision().requiredRoles());
        applyAfterSubmit(item.getId(), plan.decision().requiredRoles());
        String finalStatus = finalStatusOf(plan);
        syncOrderStatus(order.getId(), rowVersionOf(order) + 1, finalStatus);
        log.info("release resubmitted for production: publishNo={}, orderId={}, itemId={},"
                + " snapshotId={}, window={}, frozen={}, roles={}, status={}, oa={}, plannedAt={},"
                + " by={}", no, order.getId(), item.getId(), snapshotId, plan.windowResult(),
            plan.frozen(), plan.decision().requiredRoles(), finalStatus, plan.oaTicketNo(),
            plan.plannedAt(), user.userId());
        return admissionView(order, item, finalStatus, finalStatus, snapshotId, plan.decision());
    }

    /**
     * The admission view of one 发布单: the latest snapshot, the chain of that snapshot, the current
     * item/order status and the pre-execution review preview of the stored snapshot.
     *
     * <p>{@code admitted}/{@code steps} are {@code null}/empty here: the snapshot stores the outcome,
     * not the six step sentences, and re-evaluating it would recompute the window the design says
     * must not be recomputed (4.6). Use {@link #check} for a fresh judgement. The {@code review}
     * section is filled (design 4.8: 快照、审批链、复核预览); the submit/resubmit/check answers keep it
     * {@code null} because those are admission answers, not execution ones.
     *
     * @throws BizException 40000 unknown publish number; 40009 no data scope on the owning unit
     */
    public AdmissionView admission(String publishNo) {
        String no = requirePublishNo(publishNo);
        ReleaseOrderPO order = requireOrder(no);
        ReleaseItemPO item = requireItem(order);
        ScopeGuard.assertUnitInScope(unitIdOf(item));
        AdmissionSnapshotPO snapshot = snapshotMapper.selectLatestByOrder(order.getId());
        if (snapshot == null) {
            return new AdmissionView(order.getPublishNo(), order.getId(), item.getId(),
                item.getStatus(), order.getStatus(), null, List.of(), "尚未提交生产", null,
                List.of(), null);
        }
        List<ApprovalStepView> chain = approvalService.stepViews(snapshot.getId());
        return new AdmissionView(order.getPublishNo(), order.getId(), item.getId(),
            item.getStatus(), order.getStatus(), AdmissionView.snapshotOf(snapshot), chain,
            nextActionOf(chain, item.getStatus()),
            null, List.of(),
            reviewService.reviewOf(order, item, snapshot));
    }

    /**
     * The draft admission judgement of one 发布单 — the submit dialog's "may this go to production,
     * and what is still missing" — <strong>without writing anything</strong>.
     *
     * <p>Open to any logged-in caller inside the deployment unit's scope (no
     * {@code control:submit-prod}): asking the question is not a release decision, and the developer
     * who fills the dialog needs the answers before the button exists.
     *
     * @param plannedReleaseTime the proposed production time; {@code null} answers "请填写"
     * @param oaTicketNo         the OA ticket the operator typed
     * @throws BizException 40000 unknown publish number; 40009 no data scope on the owning unit
     */
    public AdmissionView check(String publishNo, Instant plannedReleaseTime, String oaTicketNo) {
        String no = requirePublishNo(publishNo);
        ReleaseOrderPO order = requireOrder(no);
        ReleaseItemPO item = requireItem(order);
        ScopeGuard.assertUnitInScope(unitIdOf(item));
        AdmissionDecision decision = admissionService.evaluate(order.getId(), plannedReleaseTime,
            oaTicketNo);
        return new AdmissionView(order.getPublishNo(), order.getId(), item.getId(), item.getStatus(),
            order.getStatus(), null, List.of(), decision.nextAction(), decision.admitted(),
            AdmissionView.stepsOf(decision), null);
    }

    // ------------------------------------------------------------------ writes

    /**
     * Writes the admission fields of the order with the {@code row_version} CAS and the
     * {@code SUBMITTED} marker; the final {@code READY}/{@code PENDING_APPROVAL} status follows the
     * item a moment later (the item state machine is the authority, the order mirrors it).
     */
    private void writeOrder(ReleaseOrderPO order, AdmissionPlan plan) {
        int version = rowVersionOf(order);
        int rows = orderMapper.update(null, Wrappers.<ReleaseOrderPO>lambdaUpdate()
            .eq(ReleaseOrderPO::getId, order.getId())
            .eq(ReleaseOrderPO::getRowVersion, version)
            .set(ReleaseOrderPO::getOaTicketNo, plan.oaTicketNo())
            .set(ReleaseOrderPO::getPlannedReleaseTime, plan.plannedAt())
            .set(ReleaseOrderPO::getWindowResult, plan.windowResult())
            .set(ReleaseOrderPO::getDeadlineAt, plan.plannedAt().plus(DEADLINE_AFTER_PLANNED))
            .set(ReleaseOrderPO::getStatus, ORDER_SUBMITTED)
            .set(ReleaseOrderPO::getRowVersion, version + 1));
        if (rows != 1) {
            throw new BizException(BizError.STATE_NOT_ALLOWED, "发布单已被并发更新，请刷新后重试",
                Map.of("publishNo", order.getPublishNo(), "orderId", order.getId()));
        }
    }

    private void syncOrderStatus(long orderId, int currentVersion, String status) {
        int rows = orderMapper.update(null, Wrappers.<ReleaseOrderPO>lambdaUpdate()
            .eq(ReleaseOrderPO::getId, orderId)
            .eq(ReleaseOrderPO::getRowVersion, currentVersion)
            .set(ReleaseOrderPO::getStatus, status)
            .set(ReleaseOrderPO::getRowVersion, currentVersion + 1));
        if (rows != 1) {
            // The write above took the row lock in this very transaction, so 0 rows means the
            // assumption is broken: fail the submission instead of leaving the order saying
            // SUBMITTED while the item is already READY/PENDING_APPROVAL.
            log.warn("order status {} not applied to order {}: row_version {} no longer matches",
                status, orderId, currentVersion);
            throw new BizException(BizError.STATE_NOT_ALLOWED,
                "发布单状态已变化，提交未生效，请刷新后重试", Map.of("orderId", orderId));
        }
    }

    /**
     * Inserts the immutable admission snapshot (design 4.5) and returns its id, which is also the
     * chain's key. {@code submittedBy} is the caller of the submit/resubmit use case: it is the
     * evidence the approval flow uses to refuse self-approval (design 4.4, V23).
     */
    private long writeSnapshot(long orderId, long itemId, AdmissionPlan plan, String submittedBy) {
        Instant now = Instant.now();
        AdmissionSnapshotPO po = new AdmissionSnapshotPO();
        po.setOrderId(orderId);
        po.setItemId(itemId);
        po.setSubmittedBy(trimToNull(submittedBy));
        po.setPlannedReleaseTime(plan.plannedAt());
        po.setInWindow(plan.inWindow());
        po.setWindowId(plan.windowId());
        po.setFrozen(plan.frozen());
        po.setFreezeIds(SnapshotJson.ofLongs(plan.freezeIds()));
        po.setMaxSeverity(plan.maxSeverity());
        po.setCheckConclusion(plan.checkConclusion());
        po.setWaiverIds(SnapshotJson.ofLongs(plan.waiverIds()));
        po.setTestConclusion(plan.testConclusion());
        po.setTestPassBy(plan.testPassBy());
        po.setOaTicketNo(plan.oaTicketNo());
        po.setImageDigest(plan.imageDigest());
        po.setAdvisory(plan.advisory());
        po.setChainJson(SnapshotJson.ofStrings(
            plan.decision().requiredRoles().stream().map(role -> role.name()).toList()));
        po.setCreatedAt(now);
        snapshotMapper.insert(po);
        return po.getId() == null ? 0L : po.getId();
    }

    /** {@code GATE_PENDING → SUBMITTED}, then the admission's own {@code SUBMITTED → …} step. */
    private void applySubmit(long itemId, List<ApprovalRole> roles) {
        applyTransition(itemId, ItemEvent.SUBMIT);
        applyAfterSubmit(itemId, roles);
    }

    private void applyAfterSubmit(long itemId, List<ApprovalRole> roles) {
        applyTransition(itemId, roles.isEmpty() ? ItemEvent.NO_APPROVAL : ItemEvent.NEED_APPROVAL);
    }

    /**
     * Applies one main-state event and turns "the state changed under us" into a 40001, so the
     * caller retries instead of half-writing a submission.
     */
    private void applyTransition(long itemId, ItemEvent event) {
        ItemTransitions.Outcome outcome = transitions.apply(itemId, event);
        if (outcome == ItemTransitions.Outcome.APPLIED) {
            return;
        }
        throw new BizException(BizError.STATE_NOT_ALLOWED,
            "变更项状态已变化，提交未生效（" + event + "）",
            Map.of("itemId", itemId, "event", event.name(), "outcome", outcome.name()));
    }

    // ------------------------------------------------------------------ views and errors

    private AdmissionView admissionView(ReleaseOrderPO order, ReleaseItemPO item, String itemStatus,
                                        String orderStatus, long snapshotId,
                                        AdmissionDecision decision) {
        AdmissionSnapshotPO snapshot = snapshotMapper.selectById(snapshotId);
        return new AdmissionView(order.getPublishNo(), order.getId(), item.getId(), itemStatus,
            orderStatus, AdmissionView.snapshotOf(snapshot), approvalService.stepViews(snapshotId),
            decision.nextAction(), decision.admitted(), AdmissionView.stepsOf(decision), null);
    }

    private static String finalStatusOf(AdmissionPlan plan) {
        return plan.decision().requiredRoles().isEmpty()
            ? ItemStatus.READY.name() : ItemStatus.PENDING_APPROVAL.name();
    }

    /** The "next step" sentence of the view when the item is not being submitted right now. */
    private static String nextActionOf(List<ApprovalStepView> chain, String itemStatus) {
        for (ApprovalStepView step : chain) {
            if ("PENDING".equals(step.status())) {
                return "等待 " + AdmissionDecision.roleLabel(step.role()) + " 审批（第 " + step.stepNo()
                    + " 步）";
            }
        }
        if (ItemStatus.READY.name().equals(itemStatus)) {
            return "无需进一步审批，可以执行生产";
        }
        if (ItemStatus.PENDING_APPROVAL.name().equals(itemStatus)) {
            return "审批链已无待签步骤，请刷新状态";
        }
        if (ItemStatus.REJECTED.name().equals(itemStatus)) {
            return "审批已驳回，可修改后重新提交";
        }
        return "当前状态：" + itemStatus;
    }

    /**
     * The production-stage configuration of a deployment unit: {@code PROD_DEPLOY} binding and a
     * production-family DE (40011 otherwise). Deliberately scoped to {@code UNIT} items — a
     * second-party library has its own {@code BUILD} + {@code LIB_PUBLISH} rule and no production
     * environment, so its submission keeps its existing behaviour.
     */
    private void requireProductionConfigured(ReleaseItemPO item) {
        if (UnitType.UNIT.name().equals(item.getType())) {
            unitAppService.assertProductionConfigured(unitIdOf(item));
        }
    }

    /**
     * Repairs — re-entrantly — the production deploy node of the latest pipeline instance when the
     * release was published before production was configured.
     *
     * <p><strong>Why this exists.</strong> 发起上线 no longer requires a production binding/DE, so
     * publishing first creates a {@code PROD_DEPLOY} node with zero tasks. The online pipeline is
     * otherwise pre-generated at publish time, and a node with zero tasks cannot reach the normal
     * pre-execution state:
     * <ul>
     *   <li>if the gate has not reached production yet, the node is {@code PENDING}; the ordinary
     *       advance will enter it later and run the boundary probe, so inserting the tasks is
     *       enough;</li>
     *   <li>if the gate already advanced into the node, {@code PipelineOrchestrator.enterNode}
     *       flipped it to {@code RUNNING} <em>before</em> the handler ran, and
     *       {@code ProdDeployNodeHandler.start} returned early because {@code nextBatch(node)} found
     *       no batch. The instance therefore stays {@code RUNNING} at {@code PROD_DEPLOY} forever:
     *       {@code advance} idles on a running node and never calls {@code start} again, so inserting
     *       the tasks alone changes nothing. The instance must be moved to exactly the state the
     *       batch-boundary pause produces — {@code PAUSED} at {@code PROD_DEPLOY} with the node
     *       still {@code RUNNING} — so {@code ExecuteProdService} accepts it after approval and its
     *       resume re-drives the handler directly ({@code reDriveProductionNode}).</li>
     * </ul>
     *
     * <p><strong>No-op unless it is the exact gap.</strong> Only a zero-task {@code PROD_DEPLOY}
     * node in {@code PENDING} or {@code RUNNING} is repaired. Tasks already present are left alone
     * (a resubmission must not duplicate them, and the table's unique key would reject a duplicate
     * anyway); a {@code SUCCESS}/{@code SKIPPED}/finished node, a missing node (not an online
     * pipeline) and a terminal instance are left untouched. A unit without production-family DEs
     * produces no task; the caller has already refused that with 40011.
     *
     * <p><strong>Only a UNIT item.</strong> A second-party library has no production DE concept and
     * its own submission rule, so its instance is never touched.
     *
     * <p><strong>Same transaction as the submission.</strong> The caller invokes this after every
     * admission/authorisation validation passed, so a rejected submission never reaches it; any
     * later write failing rolls the inserted tasks and the pause back with the submission.
     */
    private void materializeProductionTasks(ReleaseItemPO item) {
        if (!UnitType.UNIT.name().equals(item.getType())) {
            return;
        }
        long itemId = item.getId() == null ? 0L : item.getId();
        PipelineInstance instance = pipelineRepository.latestInstanceOf(itemId);
        if (instance == null || isTerminal(instance.status())) {
            return;
        }
        PipelineNode production = instance.node(NodeType.PROD_DEPLOY);
        if (production == null || !production.tasks().isEmpty()) {
            return;
        }
        boolean waitingToEnter = production.status() == NodeStatus.PENDING;
        // A RUNNING zero-task node is the state the early-returning handler left behind. The
        // instance must still be pointing at it: a RUNNING node that the instance already left
        // (impossible through the orchestrator, but cheap to exclude) is not the repairable gap.
        boolean stuckInside = production.status() == NodeStatus.RUNNING
            && instance.currentNode() == NodeType.PROD_DEPLOY;
        if (!waitingToEnter && !stuckInside) {
            return;
        }
        long unitId = unitIdOf(item);
        List<EnvDe> envDes = envDeMapper.selectList(Wrappers.<EnvDePO>lambdaQuery()
                .eq(EnvDePO::getUnitId, unitId)
                .orderByAsc(EnvDePO::getDeployBatchNo)
                .orderByAsc(EnvDePO::getId))
            .stream()
            .map(EnvDePO::toDomain)
            .toList();
        // Same batch order a publish of this unit would use now (P6-C), so a materialized node is
        // indistinguishable from one pre-generated at publish time.
        UnitPipelineConfig config = pipelineConfigs.configOfUnit(unitId);
        BatchOrder batchOrder = config == null ? BatchOrder.FORWARD : config.batchOrder();
        List<NodeTask> tasks = PipelineFactory.productionTasks(envDes, batchOrder);
        if (tasks.isEmpty()) {
            // assertProductionConfigured guarantees a production DE; this is a defensive guard.
            return;
        }
        for (NodeTask task : tasks) {
            nodeTaskMapper.insert(NodeTaskPO.of(task, instance.id()));
        }
        if (stuckInside) {
            pauseRepairedProductionNode(instance);
        }
        log.info("production deploy node repaired at submit: itemId={}, unitId={},"
            + " instanceId={}, nodeStatus={}, tasks={}, paused={}", itemId, unitId,
            instance.id(), production.status(), tasks.size(), stuckInside);
    }

    /**
     * Moves an instance that is stuck {@code RUNNING} at a repaired {@code PROD_DEPLOY} node to the
     * same state the batch-boundary pause produces: the repository's status CAS writes
     * {@code PAUSED}, {@code current_node = PROD_DEPLOY}, {@code status_reason},
     * {@code end_at}/{@code paused_at} — never raw SQL, and never the node, which stays
     * {@code RUNNING}. The node flag is what makes the later resume call
     * {@code ProdDeployNodeHandler.start} directly instead of waiting for {@code advance} to enter a
     * {@code PENDING} node it will never see.
     *
     * <p>A compare-and-set that loses (the instance is already {@code PAUSED} at production, or was
     * moved/terminated concurrently) means the repair could not be completed. The submission is then
     * refused with 40001 and this transaction rolls the inserted tasks back, so a later retry sees
     * the original state again instead of a half-repaired instance.
     */
    private void pauseRepairedProductionNode(PipelineInstance instance) {
        if (instance.status() == InstanceStatus.PAUSED) {
            // Already in the pre-execution state; the tasks were the only missing piece.
            return;
        }
        if (!pipelineRepository.pauseInstance(instance.id(), NodeType.PROD_DEPLOY,
                WAITING_FOR_PRODUCTION_EXECUTION, Instant.now())) {
            throw new BizException(BizError.STATE_NOT_ALLOWED,
                "实例状态已变化，生产任务修复未生效，请刷新后重试",
                Map.of("instanceId", instance.id(), "instanceStatus", instance.status().name()));
        }
    }

    /** A finished instance is history: its rows are never repaired by a later submission. */
    private static boolean isTerminal(InstanceStatus status) {
        return status == InstanceStatus.DONE || status == InstanceStatus.FAILED
            || status == InstanceStatus.CLOSED || status == InstanceStatus.TERMINATED;
    }

    /**
     * Refuses a submission whose admission judgement failed, with the reasons and the next action.
     * A gate/test reason is 40002 (design 4.5 step 1/2), a bad OA ticket or planned time is 40000
     * (step 3/6) — the code the requirement names, not a message-text guess.
     */
    private static void requireAdmitted(AdmissionPlan plan) {
        AdmissionDecision decision = plan.decision();
        if (decision.admitted()) {
            return;
        }
        BizError error = decision.blockedByGateOrTest()
            ? BizError.GATE_BLOCKED : BizError.PARAM_INVALID;
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("publishNo", plan.publishNo());
        payload.put("itemId", plan.itemId());
        payload.put("reasons", decision.reasons());
        payload.put("failedSteps", decision.failedSteps().stream()
            .map(step -> step.key().name()).toList());
        payload.put("steps", AdmissionView.stepPayloads(decision));
        payload.put("nextAction", decision.nextAction());
        throw new BizException(error, String.join("；", decision.reasons()), payload);
    }

    /**
     * Refuses a submission whose subsystem does not staff all nine duty-matrix roles (design
     * §「职责矩阵」): every role needs at least one <strong>active</strong> holder before a release may
     * enter production, so a release never reaches approvers or operations for a system whose people
     * are not configured, and a holder who has since been deactivated does not count. The matrix is
     * per subsystem and the 发布单 carries exactly one 变更项 (= one unit), so the unit's subsystem is
     * the whole question.
     *
     * <p>The gate is a 40000 with the missing roles by their Chinese labels, written after the
     * admission judgement: a release that fails the gate, the OA ticket or the window answers that
     * first, and the matrix is the last "is the paperwork ready" check before any write.
     *
     * <p>An advisory submission (a {@code DRAFT} system, see
     * {@link com.sf.release.domain.admission.AdmissionFacts#advisory()}) skips the completeness
     * gate: the nine-role chain is what the system needs before it goes online, not what it needs to
     * be prepared for one.
     */
    private void requireCompleteMatrix(AdmissionPlan plan) {
        if (plan.advisory()) {
            return;
        }
        long subsystemId = plan.subsystemId();
        List<String> missing = Arrays.stream(SubsystemRole.values())
            .filter(role -> !subsystemRoles.existsBySubsystemAndRole(subsystemId, role.name()))
            .map(SubsystemRole::label)
            .toList();
        if (!missing.isEmpty()) {
            throw new BizException(BizError.PARAM_INVALID,
                "发布前请补全该系统的常用角色（职责矩阵）：" + String.join("、", missing),
                Map.of("subsystemId", subsystemId, "missing", missing));
        }
    }

    private static BizException repeatOrWrongStatus(String publishNo, ReleaseItemPO item,
                                                    ItemStatus status) {
        Map<String, Object> payload = Map.of("publishNo", publishNo, "itemId", item.getId(),
            "status", status.name());
        if (status == ItemStatus.SUBMITTED || status == ItemStatus.PENDING_APPROVAL
                || status == ItemStatus.READY) {
            return new BizException(BizError.STATE_NOT_ALLOWED,
                "变更项已提交生产（当前：" + status + "），请勿重复提交", payload);
        }
        if (status == ItemStatus.REJECTED) {
            return new BizException(BizError.STATE_NOT_ALLOWED,
                "变更项已被驳回（REJECTED），请使用「重新提交」而不是再次提交生产", payload);
        }
        return new BizException(BizError.STATE_NOT_ALLOWED,
            "只有门禁通过（GATE_PENDING）的变更项可以提交生产，当前是 " + status, payload);
    }

    private static void requirePerm(CurrentUser user, String perm) {
        if (!user.hasPerm(perm)) {
            throw new BizException(BizError.FORBIDDEN, "无权执行该操作：" + perm,
                Map.of("perm", perm));
        }
    }

    private ReleaseOrderPO requireOrder(String publishNo) {
        ReleaseOrderPO order = orderMapper.selectOne(Wrappers.<ReleaseOrderPO>lambdaQuery()
            .eq(ReleaseOrderPO::getPublishNo, publishNo));
        if (order == null) {
            throw new BizException(BizError.PARAM_INVALID, "发布单不存在：" + publishNo,
                Map.of("publishNo", publishNo));
        }
        return order;
    }

    private ReleaseItemPO requireItem(ReleaseOrderPO order) {
        ReleaseItemPO item = itemMapper.selectById(order.getItemId());
        if (item == null) {
            throw new BizException(BizError.PARAM_INVALID, "变更项不存在",
                Map.of("publishNo", order.getPublishNo(), "itemId", order.getItemId()));
        }
        return item;
    }

    private static long unitIdOf(ReleaseItemPO item) {
        return item.getUnitId() == null ? 0L : item.getUnitId();
    }

    private static int rowVersionOf(ReleaseOrderPO order) {
        return order.getRowVersion() == null ? 0 : order.getRowVersion();
    }

    private static String requirePublishNo(String raw) {
        String no = trimToNull(raw);
        if (no == null) {
            throw new BizException(BizError.PARAM_INVALID, "发布单号不能为空",
                Map.of("publishNo", "不能为空"));
        }
        return no;
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}