package com.sf.release.application;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.sf.release.common.BizError;
import com.sf.release.common.BizException;
import com.sf.release.common.security.Permissions;
import com.sf.release.common.security.Roles;
import com.sf.release.domain.matrix.SubsystemRole;
import com.sf.release.domain.resource.SubsystemStatus;
import com.sf.release.infra.repo.DeployUnitMapper;
import com.sf.release.infra.repo.SubsystemMapper;
import com.sf.release.infra.repo.SubsystemRoleMapper;
import com.sf.release.infra.repo.po.DeployUnitPO;
import com.sf.release.infra.repo.po.SubsystemPO;
import com.sf.release.infra.repo.po.SubsystemRolePO;
import com.sf.release.infra.security.CurrentUser;
import com.sf.release.infra.security.UserContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Who may read or change a subsystem's duty matrix, expressed against the <strong>matrix itself</strong>
 * rather than the deployment units alone.
 *
 * <p><strong>Why the matrix, not the unit scope.</strong> A newly created system has no deployment
 * unit yet, and the creator is its {@code PRIMARY_OPS}. A unit-scope-only guard (as
 * {@code ScopeGuard.assertSubsystemInScope}) would deny that person their own system, so the
 * authority answers from the {@code subsystem_role} rows first and falls back to unit scope for
 * callers who reach the system through {@code user_scope}.
 *
 * <p><strong>Layered management.</strong> {@link #MANAGERS} is the one authoritative map of
 * "which matrix role may fully replace which role": 主运维 → 项管/研发负责人/运维部门经理, 运维部门经理 →
 * 运维组长, 运维组长 → 主运维/备运维, 研发负责人 → 产品/研发/测试. A caller who manages a role gets
 * {@link RoleMode#FULL} on it; a caller who merely holds it gets {@link RoleMode#SELF} (handover
 * only); everyone else {@link RoleMode#READ}. {@code ADMIN} is the documented fallback: it gets
 * {@code FULL} on all nine roles.
 *
 * <p><strong>Read rule.</strong> {@link #assertCanRead} admits {@code allUnits} callers, any member
 * of the subsystem's matrix, and callers with at least one of the subsystem's deployment units in
 * scope. A unit-less system is therefore readable by its matrix members (the new-system case);
 * everyone else is denied with {@code 40009}.
 *
 * <p><strong>Capabilities.</strong> {@link #capabilities} aggregates the nine {@link #mode}s into
 * the UI's {@link CapabilitiesView}. When a role matches both a management relation and the
 * caller's own role, {@code FULL} wins, so it appears only in {@code editableRoles} (the page then
 * offers whole replacement, not handover). The other flags are the documented single-purpose
 * answers: base info is 运维组长 only, level is 运维组长, and the release window keeps the
 * {@code window:manage} permission point. {@code ADMIN} does not appear in the base-info or level
 * answers: its fallback is limited to duty-matrix personnel changes, not system attributes.
 *
 * <p><strong>Lifecycle capabilities.</strong> {@code canOnline} is 主运维 on a {@code DRAFT} system,
 * {@code canOffline} is 运维组长 on an {@code ONLINE} system, and {@code canManageUnits} is any of the
 * four operations roles while the system is not {@code OFFLINE}. These are computed from the state
 * here instead of calling the guards of {@link SubsystemLifecycleService}, so the page never has to
 * probe by causing an error.
 */
@Service
public class SubsystemAuthority {

    private static final Logger log = LoggerFactory.getLogger(SubsystemAuthority.class);

    /** How much authority the caller has over one matrix role. */
    public enum RoleMode { FULL, SELF, READ }

    /**
     * The caller's capabilities on one subsystem, as the workspace page consumes them.
     *
     * @param editableRoles roles the caller may replace entirely, in the nine-role spec order
     * @param selfRoles     roles the caller may only hand over, in the nine-role spec order
     * @param canEditBaseInfo the caller may edit the subsystem's basic information
     * @param canEditLevel    the caller may change the subsystem's level
     * @param canEditWindow   the caller holds {@code window:manage}
     * @param admin           the caller is a platform {@code ADMIN}
     * @param canOnline       the caller is 主运维 and the system is {@code DRAFT}
     * @param canOffline      the caller is 运维组长 and the system is {@code ONLINE}
     * @param canManageUnits  the caller holds one of the four operations roles and the system is
     *                        not {@code OFFLINE}
     */
    public record CapabilitiesView(List<String> editableRoles, List<String> selfRoles,
                                   boolean canEditBaseInfo, boolean canEditLevel,
                                   boolean canEditWindow, boolean admin,
                                   boolean canOnline, boolean canOffline,
                                   boolean canManageUnits) {
    }

    /**
     * The target role → the matrix roles that may fully replace it. This is a code constant, not
     * data: it is the authority contract and changes only with a release, like the role →
     * permission mapping of {@link SubsystemRole}.
     */
    private static final Map<SubsystemRole, Set<SubsystemRole>> MANAGERS = Map.of(
        SubsystemRole.PM, Set.of(SubsystemRole.PRIMARY_OPS),
        SubsystemRole.DEV_LEAD, Set.of(SubsystemRole.PRIMARY_OPS),
        SubsystemRole.OPS_LEAD, Set.of(SubsystemRole.PRIMARY_OPS),
        SubsystemRole.OPS_MASTER, Set.of(SubsystemRole.OPS_LEAD),
        SubsystemRole.PRIMARY_OPS, Set.of(SubsystemRole.OPS_MASTER),
        SubsystemRole.BACKUP_OPS, Set.of(SubsystemRole.OPS_MASTER),
        SubsystemRole.PRODUCT, Set.of(SubsystemRole.DEV_LEAD),
        SubsystemRole.DEV, Set.of(SubsystemRole.DEV_LEAD),
        SubsystemRole.TEST, Set.of(SubsystemRole.DEV_LEAD));

    private final SubsystemRoleMapper roleMapper;
    private final DeployUnitMapper unitMapper;
    private final SubsystemMapper subsystemMapper;

    public SubsystemAuthority(SubsystemRoleMapper roleMapper, DeployUnitMapper unitMapper,
                              SubsystemMapper subsystemMapper) {
        this.roleMapper = roleMapper;
        this.unitMapper = unitMapper;
        this.subsystemMapper = subsystemMapper;
    }

    /**
     * The caller's authority over one role of one subsystem.
     *
     * @throws BizException 40009 when there is no authenticated caller
     */
    public RoleMode mode(long subsystemId, SubsystemRole role) {
        CurrentUser me = UserContext.current();
        return modeOf(role, heldRoles(subsystemId, me.userId()), isAdmin(me));
    }

    /**
     * Asserts that the caller may read the subsystem's duty matrix.
     *
     * @throws BizException 40009 when the caller is neither a matrix member, nor unrestricted, nor
     *                      inside the scope of one of the subsystem's deployment units
     */
    public void assertCanRead(long subsystemId) {
        CurrentUser me = UserContext.current();
        if (me.allUnits() || !heldRoles(subsystemId, me.userId()).isEmpty()) {
            return;
        }
        boolean unitInScope = unitMapper.selectList(Wrappers.<DeployUnitPO>lambdaQuery()
                .select(DeployUnitPO::getId)
                .eq(DeployUnitPO::getSubsystemId, subsystemId))
            .stream()
            .map(DeployUnitPO::getId)
            .anyMatch(id -> id != null && me.scopeUnitIds().contains(id));
        if (unitInScope) {
            return;
        }
        throw forbidden("无权访问该系统的职责矩阵", subsystemId);
    }

    /**
     * Asserts that the caller may edit the subsystem's basic information: its
     * {@code OPS_MASTER} only.
     *
     * <p>{@code PRIMARY_OPS} manages the duty matrix but not the system's own attributes, and
     * {@code ADMIN} is deliberately not admitted: the platform fallback covers duty-matrix
     * personnel only, never the system's attributes.
     *
     * @throws BizException 40009 otherwise
     */
    public void assertCanEditBaseInfo(long subsystemId) {
        CurrentUser me = UserContext.current();
        if (heldRoles(subsystemId, me.userId()).contains(SubsystemRole.OPS_MASTER)) {
            return;
        }
        throw forbidden("无权编辑该系统的基本信息", subsystemId);
    }

    /**
     * Asserts that the caller may change the subsystem's level: its {@code OPS_MASTER}.
     *
     * <p>{@code ADMIN} and {@code PRIMARY_OPS} are deliberately not admitted: level belongs to
     * 运维组长 alone.
     *
     * @throws BizException 40009 otherwise
     */
    public void assertCanEditLevel(long subsystemId) {
        CurrentUser me = UserContext.current();
        if (heldRoles(subsystemId, me.userId()).contains(SubsystemRole.OPS_MASTER)) {
            return;
        }
        throw forbidden("无权修改该系统级别", subsystemId);
    }

    /**
     * Role-only lifecycle guard: the caller is the subsystem's {@code PRIMARY_OPS}.
     *
     * <p>The state gate ({@code DRAFT}) belongs to {@link SubsystemLifecycleService#online}, which
     * applies it <em>before</em> this check so a repeat online is 40001, not 40009.
     *
     * @throws BizException 40009 otherwise
     */
    public void assertCanOnline(long subsystemId) {
        if (heldRoles(subsystemId, UserContext.current().userId())
                .contains(SubsystemRole.PRIMARY_OPS)) {
            return;
        }
        throw forbidden("无权上线该系统", subsystemId);
    }

    /**
     * Role-only lifecycle guard: the caller is the subsystem's {@code OPS_MASTER}.
     *
     * <p>State gate ({@code ONLINE}) first, in {@link SubsystemLifecycleService#offline}, for the
     * same reason as {@link #assertCanOnline}.
     *
     * @throws BizException 40009 otherwise
     */
    public void assertCanOffline(long subsystemId) {
        if (heldRoles(subsystemId, UserContext.current().userId())
                .contains(SubsystemRole.OPS_MASTER)) {
            return;
        }
        throw forbidden("无权下线该系统", subsystemId);
    }

    /**
     * Whether the caller holds one of the four operations roles on the subsystem. It answers the
     * role only, not the lifecycle state: {@code canManageUnits} combines it with "not OFFLINE".
     */
    public boolean isOpsMember(long subsystemId) {
        return isOpsMember(heldRoles(subsystemId, UserContext.current().userId()));
    }

    /**
     * Asserts that the caller may maintain the subsystem's deployment units: one of the four
     * operations roles ({@code OPS_LEAD}, {@code OPS_MASTER}, {@code PRIMARY_OPS},
     * {@code BACKUP_OPS}).
     *
     * <p>{@code ADMIN} is deliberately not admitted: its fallback covers duty-matrix personnel
     * only, never the system's units. The lifecycle state is a separate gate
     * ({@link SubsystemLifecycleService#assertUnitsWritable(long)}) applied after this one, so a
     * state can never skip the authority check.
     *
     * @throws BizException 40009 otherwise
     */
    public void assertCanManageUnits(long subsystemId) {
        if (!isOpsMember(subsystemId)) {
            throw forbidden("无权维护该系统的部署单元", subsystemId);
        }
    }

    /** The UI capability summary of one subsystem for the current caller. */
    public CapabilitiesView capabilities(long subsystemId) {
        CurrentUser me = UserContext.current();
        Set<SubsystemRole> held = heldRoles(subsystemId, me.userId());
        boolean admin = isAdmin(me);
        List<String> editableRoles = new ArrayList<>();
        List<String> selfRoles = new ArrayList<>();
        for (SubsystemRole role : SubsystemRole.values()) {
            switch (modeOf(role, held, admin)) {
                case FULL -> editableRoles.add(role.name());
                case SELF -> selfRoles.add(role.name());
                case READ -> {
                    // Neither editable nor handover-able.
                }
            }
        }
        SubsystemStatus status = statusOf(subsystemId);
        return new CapabilitiesView(List.copyOf(editableRoles), List.copyOf(selfRoles),
            held.contains(SubsystemRole.OPS_MASTER),
            held.contains(SubsystemRole.OPS_MASTER),
            me.hasPerm(Permissions.WINDOW_MANAGE),
            admin,
            status == SubsystemStatus.DRAFT && held.contains(SubsystemRole.PRIMARY_OPS),
            status == SubsystemStatus.ONLINE && held.contains(SubsystemRole.OPS_MASTER),
            isOpsMember(held) && status != SubsystemStatus.OFFLINE);
    }

    /**
     * Whether the caller is this subsystem's {@code OPS_MASTER}. Used by the unit-less window
     * rule, which combines it with {@link #isAdmin()}.
     */
    public boolean isOpsMaster(long subsystemId) {
        return heldRoles(subsystemId, UserContext.current().userId())
            .contains(SubsystemRole.OPS_MASTER);
    }

    /** Whether the caller holds the platform {@code ADMIN} role. */
    public boolean isAdmin() {
        return isAdmin(UserContext.current());
    }

    // ------------------------------------------------------------------ internals

    /** The four operations roles of the duty matrix (主运维/备运维/运维组长/运维部门经理). */
    private static boolean isOpsMember(Set<SubsystemRole> held) {
        return held.contains(SubsystemRole.OPS_LEAD)
            || held.contains(SubsystemRole.OPS_MASTER)
            || held.contains(SubsystemRole.PRIMARY_OPS)
            || held.contains(SubsystemRole.BACKUP_OPS);
    }

    /**
     * The lifecycle state of the system, or {@code DRAFT} when the id has no row (the capabilities
     * endpoint stays open to any authenticated caller, and a caller cannot hold a matrix role on a
     * missing system, so no capability becomes true by accident).
     */
    private SubsystemStatus statusOf(long subsystemId) {
        SubsystemPO po = subsystemMapper.selectById(subsystemId);
        return po == null ? SubsystemStatus.DRAFT : po.toDomain().status();
    }

    private static RoleMode modeOf(SubsystemRole role, Set<SubsystemRole> held, boolean admin) {
        if (admin || !Collections.disjoint(held, MANAGERS.get(role))) {
            return RoleMode.FULL;
        }
        return held.contains(role) ? RoleMode.SELF : RoleMode.READ;
    }

    private static boolean isAdmin(CurrentUser me) {
        return me.hasRole(Roles.ADMIN);
    }

    /**
     * The caller's valid roles on one subsystem. A corrupt persisted role name is skipped (logged,
     * fail closed per row) exactly like authentication, so it cannot invent authority; the
     * user-id match is case-insensitive because {@code uk_matrix} collates that way and the
     * authentication lookup does too.
     */
    private Set<SubsystemRole> heldRoles(long subsystemId, String userId) {
        if (userId == null) {
            return Set.of();
        }
        Set<SubsystemRole> held = EnumSet.noneOf(SubsystemRole.class);
        for (SubsystemRolePO po : roleMapper.selectBySubsystem(subsystemId)) {
            if (po.getUserId() == null || !po.getUserId().equalsIgnoreCase(userId)) {
                continue;
            }
            try {
                held.add(SubsystemRole.parse(po.getRole()));
            } catch (BizException ex) {
                log.warn("skipping matrix row with unknown role: subsystemId={}, userId={}, role={}",
                    subsystemId, po.getUserId(), po.getRole());
            }
        }
        return held;
    }

    private static BizException forbidden(String message, long subsystemId) {
        return new BizException(BizError.FORBIDDEN, message, Map.of("subsystemId", subsystemId));
    }
}
