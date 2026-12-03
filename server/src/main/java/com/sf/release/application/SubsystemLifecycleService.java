package com.sf.release.application;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.sf.release.application.audit.AuditCommand;
import com.sf.release.application.audit.AuditService;
import com.sf.release.application.notification.NotificationAudiences;
import com.sf.release.application.notification.NotificationCommand;
import com.sf.release.application.notification.NotificationService;
import com.sf.release.common.BizError;
import com.sf.release.common.BizException;
import com.sf.release.domain.audit.AuditAction;
import com.sf.release.domain.notification.NotificationEventKey;
import com.sf.release.domain.resource.SubsystemStatus;
import com.sf.release.infra.repo.DeployUnitLockMapper;
import com.sf.release.infra.repo.DeployUnitMapper;
import com.sf.release.infra.repo.PipelineInstanceMapper;
import com.sf.release.infra.repo.ReleaseItemMapper;
import com.sf.release.infra.repo.SubsystemMapper;
import com.sf.release.infra.repo.SubsystemRoleMapper;
import com.sf.release.infra.repo.po.DeployUnitPO;
import com.sf.release.infra.repo.po.PipelineInstancePO;
import com.sf.release.infra.repo.po.ReleaseItemPO;
import com.sf.release.infra.repo.po.SubsystemPO;
import com.sf.release.infra.repo.po.SubsystemRolePO;
import com.sf.release.infra.security.UserContext;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * The lifecycle of a system: {@code DRAFT} → {@code ONLINE} → {@code OFFLINE}, plus the two
 * guards later tasks consult before touching a system's pipelines or units.
 *
 * <p><strong>Guard order is state first, authority second.</strong> A repeat online/offline (or an
 * online of an {@code OFFLINE} system) is answered with {@link BizError#STATE_NOT_ALLOWED} (40001)
 * even for a caller who may not act at all; only a state-legal action reaches the role check, which
 * answers {@link BizError#FORBIDDEN} (40009). This keeps the error table honest: 重复上线/终态再上线 is
 * always 40001, never 40009.
 *
 * <p><strong>Who may act.</strong> {@code PRIMARY_OPS} takes a {@code DRAFT} system online,
 * {@code OPS_MASTER} takes an {@code ONLINE} system offline. Both checks are role-only here; the
 * state gate is above them. {@link #assertCanOnline}/{@link #assertCanOffline} are the same checks
 * without the state gate, for callers that already know the state.
 *
 * <p><strong>Offline is guarded by in-flight work.</strong> A live pipeline instance, a blocking
 * 变更项 or a held unit lock of the system refuses the transition with {@link BizError#CONFLICT}
 * (40002). The item rule is {@link com.sf.release.domain.task.ItemStatus#isBlocking()}, and the
 * mapper SQL mirrors it.
 *
 * <p><strong>Every transition is audited and announced.</strong> One {@code SYSTEM_ONLINE} /
 * {@code SYSTEM_OFFLINE} row carries {@code {status}} before and after, scoped to the system; the
 * notification goes to the whole duty matrix minus the actor, and writes nothing when that leaves
 * nobody.
 */
@Service
public class SubsystemLifecycleService {

    private final SubsystemMapper subsystemMapper;
    private final DeployUnitMapper unitMapper;
    private final SubsystemRoleMapper roleMapper;
    private final PipelineInstanceMapper pipelineInstanceMapper;
    private final ReleaseItemMapper releaseItemMapper;
    private final DeployUnitLockMapper unitLockMapper;
    private final SubsystemAuthority authority;
    private final AuditService audit;
    private final NotificationService notifications;

    public SubsystemLifecycleService(SubsystemMapper subsystemMapper,
                                     DeployUnitMapper unitMapper,
                                     SubsystemRoleMapper roleMapper,
                                     PipelineInstanceMapper pipelineInstanceMapper,
                                     ReleaseItemMapper releaseItemMapper,
                                     DeployUnitLockMapper unitLockMapper,
                                     SubsystemAuthority authority,
                                     AuditService audit,
                                     NotificationService notifications) {
        this.subsystemMapper = subsystemMapper;
        this.unitMapper = unitMapper;
        this.roleMapper = roleMapper;
        this.pipelineInstanceMapper = pipelineInstanceMapper;
        this.releaseItemMapper = releaseItemMapper;
        this.unitLockMapper = unitLockMapper;
        this.authority = authority;
        this.audit = audit;
        this.notifications = notifications;
    }

    /** The lifecycle state of one system; a missing system is a 40000. */
    public SubsystemStatus statusOf(long subsystemId) {
        return require(subsystemId).toDomain().status();
    }

    /**
     * Whether a system's gates are advisory: only a {@code DRAFT} system is still being prepared,
     * so its gates warn instead of blocking. Later tasks consume this; nothing chained it yet.
     */
    public boolean isAdvisory(long subsystemId) {
        return statusOf(subsystemId) == SubsystemStatus.DRAFT;
    }

    /** Refuses starting or advancing a pipeline of an {@code OFFLINE} system (40001). */
    public void assertPipelinesAllowed(long subsystemId) {
        if (statusOf(subsystemId) == SubsystemStatus.OFFLINE) {
            throw new BizException(BizError.STATE_NOT_ALLOWED,
                "系统已下线，不能再新建或推进流水线",
                Map.of("subsystemId", subsystemId, "status", SubsystemStatus.OFFLINE.name()));
        }
    }

    /**
     * {@link #assertPipelinesAllowed(long)} for a deployment unit: the live unit row is required
     * first, so a hard-deleted unit's tombstone — which stays inside a matrix member's read scope —
     * can never authorise a new pipeline (40000), and an {@code OFFLINE} system still answers 40001.
     *
     * @throws BizException 40000 the live unit row is gone; 40001 its system is {@code OFFLINE}
     */
    public void assertPipelinesAllowedForUnit(long unitId) {
        assertPipelinesAllowed(requireUnit(unitId).getSubsystemId());
    }

    /** Refuses writing a deployment unit of an {@code OFFLINE} system (40009, read-only). */
    public void assertUnitsWritable(long subsystemId) {
        if (statusOf(subsystemId) == SubsystemStatus.OFFLINE) {
            throw new BizException(BizError.FORBIDDEN,
                "系统已下线，部署单元只读",
                Map.of("subsystemId", subsystemId, "status", SubsystemStatus.OFFLINE.name()));
        }
    }

    /**
     * Refuses a system-level edit of an {@code OFFLINE} system (40001): base info, level, the
     * subsystem release window and the duty matrix all freeze once the system is offline.
     *
     * <p>This is a <strong>state restriction, not a permission gap</strong>: the caller's matrix
     * role is expected to have passed its own check already (the controller applies it before this
     * guard on the HTTP paths). An {@code OFFLINE} system is terminal and read-only, so the answer
     * is {@link BizError#STATE_NOT_ALLOWED} rather than {@code FORBIDDEN}; {@code DRAFT} and
     * {@code ONLINE} pass unchanged.
     *
     * @throws BizException 40000 the system does not exist, 40001 it is {@code OFFLINE}
     */
    public void assertSystemEditable(long subsystemId) {
        if (statusOf(subsystemId) == SubsystemStatus.OFFLINE) {
            throw new BizException(BizError.STATE_NOT_ALLOWED,
                "系统已下线，系统信息只读",
                Map.of("subsystemId", subsystemId, "status", SubsystemStatus.OFFLINE.name()));
        }
    }

    /** Role-only: the caller holds {@code PRIMARY_OPS} on the system (40009 otherwise). */
    public void assertCanOnline(long subsystemId) {
        authority.assertCanOnline(subsystemId);
    }

    /** Role-only: the caller holds {@code OPS_MASTER} on the system (40009 otherwise). */
    public void assertCanOffline(long subsystemId) {
        authority.assertCanOffline(subsystemId);
    }

    /**
     * Moves a {@code DRAFT} system to {@code ONLINE}.
     *
     * @throws BizException 40000 when the system does not exist, 40001 when it is not
     *     {@code DRAFT}, 40009 when the caller is not its {@code PRIMARY_OPS}
     */
    @Transactional
    public void online(long id) {
        SubsystemPO po = require(id);
        if (po.toDomain().status() != SubsystemStatus.DRAFT) {
            throw new BizException(BizError.STATE_NOT_ALLOWED, "只有未上线系统可以上线",
                Map.of("id", id, "status", po.toDomain().status().name()));
        }
        authority.assertCanOnline(id);
        updateStatus(po, SubsystemStatus.ONLINE, AuditAction.SYSTEM_ONLINE, "系统上线");
        notifyStatus(po, SubsystemStatus.ONLINE);
    }

    /**
     * Moves an {@code ONLINE} system to {@code OFFLINE} (terminal).
     *
     * @throws BizException 40000 when the system does not exist, 40001 when it is not
     *     {@code ONLINE}, 40009 when the caller is not its {@code OPS_MASTER}, 40002 when
     *     anything of the system is still in flight
     */
    @Transactional
    public void offline(long id) {
        SubsystemPO po = require(id);
        if (po.toDomain().status() != SubsystemStatus.ONLINE) {
            throw new BizException(BizError.STATE_NOT_ALLOWED, "只有已上线系统可以下线",
                Map.of("id", id, "status", po.toDomain().status().name()));
        }
        authority.assertCanOffline(id);
        assertNoInFlight(id);
        updateStatus(po, SubsystemStatus.OFFLINE, AuditAction.SYSTEM_OFFLINE, "系统下线");
        notifyStatus(po, SubsystemStatus.OFFLINE);
    }

    // ------------------------------------------------------------------ internals

    private SubsystemPO require(long id) {
        SubsystemPO po = subsystemMapper.selectById(id);
        if (po == null) {
            throw new BizException(BizError.PARAM_INVALID, "系统不存在", Map.of("id", id));
        }
        return po;
    }

    /** The live unit row; a tombstone id is never a deployment unit (40000). */
    private DeployUnitPO requireUnit(long unitId) {
        if (unitId <= 0) {
            throw new BizException(BizError.PARAM_INVALID, "部署单元 ID 不合法",
                Map.of("unitId", unitId));
        }
        DeployUnitPO unit = unitMapper.selectById(unitId);
        if (unit == null) {
            throw new BizException(BizError.PARAM_INVALID, "部署单元不存在",
                Map.of("unitId", unitId));
        }
        return unit;
    }

    /**
     * Refuses the transition while any work of the system is live: an in-flight pipeline, a
     * blocking 变更项 (see {@link com.sf.release.domain.task.ItemStatus#isBlocking()}), or a held
     * unit lock.
     */
    private void assertNoInFlight(long subsystemId) {
        List<PipelineInstancePO> instances =
            pipelineInstanceMapper.selectActiveBySubsystem(subsystemId);
        if (!instances.isEmpty()) {
            throw new BizException(BizError.CONFLICT, "系统存在在途流水线，不能下线",
                Map.of("subsystemId", subsystemId, "count", instances.size()));
        }
        List<ReleaseItemPO> blocking = releaseItemMapper.selectBlockingBySubsystem(subsystemId);
        if (!blocking.isEmpty()) {
            throw new BizException(BizError.CONFLICT, "系统存在未完成的变更项，不能下线",
                Map.of("subsystemId", subsystemId, "count", blocking.size()));
        }
        long locks = unitLockMapper.countBySubsystem(subsystemId);
        if (locks > 0) {
            throw new BizException(BizError.CONFLICT, "系统存在部署单元锁，不能下线",
                Map.of("subsystemId", subsystemId, "count", locks));
        }
    }

    /**
     * Writes the status only when the row still holds the value this transition read, so two
     * concurrent online/offline calls cannot both audit and notify: the loser sees 0 affected
     * rows and is answered with 40001 instead of silently transitioning a second time.
     */
    private void updateStatus(SubsystemPO po, SubsystemStatus next, AuditAction action,
                              String summary) {
        SubsystemStatus before = po.toDomain().status();
        int rows = subsystemMapper.update(null, Wrappers.<SubsystemPO>lambdaUpdate()
            .eq(SubsystemPO::getId, po.getId())
            .eq(SubsystemPO::getStatus, before.name())
            .set(SubsystemPO::getStatus, next.name())
            .set(SubsystemPO::getUpdatedAt, Instant.now()));
        if (rows == 0) {
            throw new BizException(BizError.STATE_NOT_ALLOWED,
                "系统状态已变化，操作未生效，请刷新后重试",
                Map.of("id", po.getId(), "status", before.name()));
        }
        audit.record(AuditCommand.of(action, String.valueOf(po.getId()), po.getName(), summary)
            .before(Map.of("status", before.name()))
            .after(Map.of("status", next.name()))
            .scopeSubsystemId(po.getId())
            .build());
    }

    /**
     * Notifies the whole duty matrix minus the actor, in one row per member; an empty set writes
     * nothing (the same contract as {@code MATRIX_CHANGED}).
     */
    private void notifyStatus(SubsystemPO po, SubsystemStatus status) {
        String actor = UserContext.current().userId();
        Set<String> recipients = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        for (SubsystemRolePO row : roleMapper.selectBySubsystem(po.getId())) {
            String userId = row.getUserId();
            if (userId == null || userId.isBlank()) {
                continue;
            }
            if (actor != null && userId.equalsIgnoreCase(actor)) {
                continue;
            }
            recipients.add(userId);
        }
        if (recipients.isEmpty()) {
            return;
        }
        String title = "系统「" + po.getName() + "」"
            + (status == SubsystemStatus.ONLINE ? "已上线" : "已下线");
        String actorLabel = actor == null || actor.isBlank() ? "未知" : actor;
        String body = title + "；操作人：" + actorLabel;
        NotificationEventKey event = status == SubsystemStatus.ONLINE
            ? NotificationEventKey.SUBSYSTEM_ONLINE
            : NotificationEventKey.SUBSYSTEM_OFFLINE;
        notifications.notify(new NotificationCommand(event, String.valueOf(po.getId()),
            po.getName(), title, body, status.name() + ":" + System.currentTimeMillis(),
            NotificationAudiences.users(recipients)));
    }
}
