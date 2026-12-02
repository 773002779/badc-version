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
import com.sf.release.domain.matrix.SubsystemRole;
import com.sf.release.domain.notification.NotificationEventKey;
import com.sf.release.infra.repo.AppUserRepository;
import com.sf.release.infra.repo.DeployUnitMapper;
import com.sf.release.infra.repo.SubsystemMapper;
import com.sf.release.infra.repo.SubsystemRoleMapper;
import com.sf.release.infra.repo.po.DeployUnitPO;
import com.sf.release.infra.repo.po.MatrixUserRow;
import com.sf.release.infra.repo.po.SubsystemPO;
import com.sf.release.infra.repo.po.SubsystemRolePO;
import com.sf.release.infra.security.ScopeGuard;
import com.sf.release.infra.security.UserContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * 职责矩阵 use cases (slice ③): read a subsystem's nine-role matrix, replace it (as a whole or one
 * role at a time), and answer "which systems does this person serve on".
 *
 * <p><strong>Whole replacement and per-role replacement.</strong> {@link #save} validates every row
 * and then deletes all rows of the subsystem and inserts the new set in one transaction; a re-save
 * with another {@code PRIMARY_OPS} is therefore "换人", not an append. {@link #saveRole} replaces
 * only one role's rows, but validates the resulting <em>complete</em> matrix through
 * {@link MatrixRules}, so the {@code PRIMARY_OPS} and C20 rules still see the other roles. A
 * per-role caller is admitted by {@link SubsystemAuthority}: a manager/ADMIN may add/remove any
 * member but may not add themselves to a role they did not already hold (a self-appointment would
 * escalate global matrix permissions), while the holder may only hand it over (remove themselves,
 * keep every other current holder, add newcomers). The primary-ops rule ("至多 1 人") is the one
 * uniqueness business rule of
 * the matrix and answers {@link BizError#CONFLICT} (40002), the same code the dictionary duplicate
 * uses.
 *
 * <p><strong>Validation before any write.</strong> Roles go through {@link SubsystemRole#parse},
 * members through {@link AppUserRepository#existsActive}; an unknown role, an unknown/inactive user
 * or a duplicated {@code (role, user)} pair is a 40000. A rejected save leaves the previous matrix
 * untouched.
 *
 * <p><strong>Role separation (C20).</strong> The matrix is the source of the operation permissions,
 * and the global {@code PermissionInterceptor} C20 rule only sees platform roles — it cannot see a
 * matrix role. A save therefore refuses the same person holding a development role
 * ({@code DEV_LEAD}/{@code DEV}) and an operations role
 * ({@code OPS_LEAD}/{@code OPS_MASTER}/{@code PRIMARY_OPS}/{@code BACKUP_OPS}) on one subsystem
 * (40000). Otherwise one person could 「发起变更 → 发布 → 执行生产」, which C20 forbids.
 *
 * <p><strong>Read authority.</strong> A caller may read a matrix when they are unrestricted
 * ({@code allUnits}), when they hold any role of that subsystem's matrix, or when at least one of
 * the subsystem's deployment units is in their scope. {@link #view} delegates this to
 * {@link SubsystemAuthority#assertCanRead}, which is what lets a unit-less new system be readable
 * by its own members. {@link #save} still writes through the deployment units
 * ({@link ScopeGuard#assertSubsystemInScope}, 40009). {@link #byUser} deliberately checks neither:
 * the requirement is "按人查相关系统", a directory lookup, not an operation on a particular system;
 * it is open to every logged-in caller (the HTTP interceptor authenticates).
 *
 * <p><strong>Audit and notification.</strong> Each changed role writes one {@code RESOURCE_UPDATE}
 * row whose before/after are only that role ({@code {role, userIds}}) and one {@code MATRIX_CHANGED}
 * notification to the union of the role's members before and after, minus the actor. A no-op (the
 * requested set equals the current set) writes neither and returns the current matrix. The audit
 * row uses the bare subsystem id as object id (the same convention as
 * {@code SubsystemAppService}/{@code UnitAppService}, so the audit page's object filter merges them)
 * and is scoped to the subsystem.
 */
@Service
public class SubsystemMatrixService {

    private static final Logger log = LoggerFactory.getLogger(SubsystemMatrixService.class);

    private final SubsystemMapper subsystemMapper;
    private final DeployUnitMapper unitMapper;
    private final SubsystemRoleMapper roleMapper;
    private final AppUserRepository users;
    private final AuditService audit;
    private final SubsystemAuthority authority;
    private final NotificationService notifications;
    private final SubsystemLifecycleService lifecycle;

    public SubsystemMatrixService(SubsystemMapper subsystemMapper, DeployUnitMapper unitMapper,
                                  SubsystemRoleMapper roleMapper, AppUserRepository users,
                                  AuditService audit, SubsystemAuthority authority,
                                  NotificationService notifications,
                                  SubsystemLifecycleService lifecycle) {
        this.subsystemMapper = subsystemMapper;
        this.unitMapper = unitMapper;
        this.roleMapper = roleMapper;
        this.users = users;
        this.audit = audit;
        this.authority = authority;
        this.notifications = notifications;
        this.lifecycle = lifecycle;
    }

    /** One matrix row as the page shows it: persisted role name + Chinese label + member name. */
    public record MatrixRow(String role, String userId, String userName, String roleLabel) {
    }

    /** One row of the "which systems does this person serve on" answer. */
    public record UserMatrixRow(long subsystemId, String subsystemName, String role,
                                String roleLabel, String userId, String userName) {
    }

    /** One saved assignment of the replacement set. */
    public record Row(String role, String userId) {
    }

    /** One active user of the type-ahead directory. */
    public record UserBriefView(String id, String name, String status) {
    }

    /**
     * The matrix of one subsystem in the nine-role spec order.
     *
     * @throws BizException 40000 the subsystem does not exist; 40009 the caller is neither
     *                      unrestricted, nor a matrix member, nor inside the scope of one of the
     *                      subsystem's units
     */
    public List<MatrixRow> view(long subsystemId) {
        requireSubsystem(subsystemId);
        authority.assertCanRead(subsystemId);
        return matrixRows(subsystemId);
    }

    /**
     * Replaces the whole matrix of one subsystem (the {@code setting:manage} entry point).
     *
     * <p>Each role whose members change writes one audit row and one {@code MATRIX_CHANGED}
     * notification; unchanged roles write neither.
     *
     * <p>The subsystem row is locked {@code FOR UPDATE} before the matrix is read, so a bulk save
     * and a concurrent per-role save on the same subsystem serialize instead of validating two
     * stale snapshots ({@link #saveRole} takes the same lock).
     *
     * @param rows the complete new assignment set; an <em>explicit</em> empty list clears the
     *             matrix, {@code null} is a 40000 (an omitted body must never wipe data)
     * @return the saved matrix (same shape as {@link #view})
     * @throws BizException 40000 a null row set, unknown subsystem/role/user, a duplicate pair or a
     *                      blank member; 40002 more than one {@code PRIMARY_OPS}; 40009 no data
     *                      scope; 40001 the system is {@code OFFLINE} (matrix frozen)
     */
    @Transactional
    public List<MatrixRow> save(long subsystemId, List<Row> rows) {
        if (rows == null) {
            throw new BizException(BizError.PARAM_INVALID, "职责行不能为空；如需清空请传空列表",
                Map.of("subsystemId", subsystemId));
        }
        SubsystemPO subsystem = requireSubsystemForUpdate(subsystemId);
        assertInScope(subsystemId);
        // An OFFLINE system freezes its duty matrix too: the caller may hold the role, but the
        // system is terminal and read-only (40001, not 40009).
        lifecycle.assertSystemEditable(subsystemId);
        List<SubsystemRolePO> current = roleMapper.selectBySubsystem(subsystemId);
        List<SubsystemRolePO> replacements = validate(subsystemId, rows);
        Map<SubsystemRole, Set<String>> before = byRole(current);
        Map<SubsystemRole, Set<String>> after = byRole(replacements);

        roleMapper.delete(Wrappers.<SubsystemRolePO>lambdaQuery()
            .eq(SubsystemRolePO::getSubsystemId, subsystemId));
        for (SubsystemRolePO po : replacements) {
            roleMapper.insert(po);
        }

        recordChanges(subsystemId, subsystem, before, after);
        return matrixRows(subsystemId);
    }

    /**
     * Replaces the members of <strong>one</strong> role.
     *
     * <p>The caller's {@link SubsystemAuthority.RoleMode} decides the rule: {@code FULL} (a
     * manager or ADMIN) may add/remove anybody <em>except</em> adding themselves to a role they do
     * not already hold (40000; keeping their own existing seat is allowed); {@code SELF} (the
     * current holder) may only hand the role over — every other current holder must stay and the
     * caller must leave the set; {@code READ} is a 40009. In every mode the resulting complete
     * matrix is validated through {@link MatrixRules}, so {@code PRIMARY_OPS} and C20 see the other
     * roles.
     *
     * <p>The before/after comparison is case-insensitive (the {@code uk_matrix} collation), while
     * the caller's original casing is persisted. An unchanged set is a no-op: no audit, no
     * notification, and the current matrix is returned.
     *
     * <p>The subsystem row is locked {@code FOR UPDATE} before the matrix is read, so two
     * concurrent per-role saves on one subsystem serialize: the second writer validates against the
     * first writer's committed matrix and the C20/PRIMARY_OPS rules cannot both pass on stale
     * snapshots.
     *
     * <p>A blank or null entry in {@code userIds} is a 40000 ({@code 成员工号不能为空}): only an
     * explicit empty list clears the role, so a malformed payload can never silently wipe a
     * populated role.
     *
     * <p>In {@code FULL} mode an actor may add or remove other people, but may not add
     * <em>themselves</em> to a role they did not already hold: matrix permissions merge globally
     * in authentication, so a system {@code PRIMARY_OPS} adding themselves to {@code OPS_LEAD} or
     * {@code OPS_MASTER} would gain platform-wide freeze/waive/dictionary authority. An actor who
     * already held the role may keep their own seat; a non-holder must use a handover (a current
     * holder removes themselves and adds another person).
     *
     * @param userIds the complete member set of the role; explicit empty clears it, {@code null} is
     *                a 40000
     * @return the complete saved matrix (same shape as {@link #view})
     * @throws BizException 40000 a null role, a null set, a blank member, a self-appointment, a
     *                      self-handover violation, an invalid/inactive/duplicate member; 40002
     *                      more than one {@code PRIMARY_OPS}; 40009 no authority for the role;
     *                      40001 the system is {@code OFFLINE} (matrix frozen)
     */
    @Transactional
    public List<MatrixRow> saveRole(long subsystemId, SubsystemRole role, List<String> userIds) {
        return doSaveRole(subsystemId, role, userIds);
    }

    /**
     * The web entry point: parses the path role in the application layer, because the web package
     * may not depend on the domain enum.
     *
     * @see #saveRole(long, SubsystemRole, List)
     */
    @Transactional
    public List<MatrixRow> saveRole(long subsystemId, String role, List<String> userIds) {
        return doSaveRole(subsystemId, SubsystemRole.parse(role), userIds);
    }

    private List<MatrixRow> doSaveRole(long subsystemId, SubsystemRole role,
                                       List<String> userIds) {
        SubsystemPO subsystem = requireSubsystemForUpdate(subsystemId);
        if (role == null) {
            throw new BizException(BizError.PARAM_INVALID, "角色不能为空",
                Map.of("subsystemId", subsystemId));
        }
        if (userIds == null) {
            throw new BizException(BizError.PARAM_INVALID, "userIds 不能为空；如需清空请传空数组",
                Map.of("subsystemId", subsystemId));
        }
        requireMemberIds(subsystemId, role, userIds);
        SubsystemAuthority.RoleMode mode = authority.mode(subsystemId, role);
        if (mode == SubsystemAuthority.RoleMode.READ) {
            throw forbiddenRole(subsystemId, role);
        }
        // An OFFLINE system freezes its duty matrix (40001): state first once the caller's role is
        // known to admit the action, so an unauthorised caller still sees 40009.
        lifecycle.assertSystemEditable(subsystemId);

        List<SubsystemRolePO> current = roleMapper.selectBySubsystem(subsystemId);
        Set<String> before = userIdsOf(current, role);
        Set<String> requested = normalize(userIds);
        String me = UserContext.current().userId();
        if (mode == SubsystemAuthority.RoleMode.SELF) {
            if (!before.contains(me)) {
                throw forbiddenRole(subsystemId, role);
            }
            Set<String> others = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
            others.addAll(before);
            others.remove(me);
            if (!requested.containsAll(others)) {
                throw new BizException(BizError.PARAM_INVALID,
                    "本人移交只能移除自己，不能移除其他现任成员",
                    Map.of("subsystemId", subsystemId, "role", role.name()));
            }
            if (requested.contains(me)) {
                throw new BizException(BizError.PARAM_INVALID,
                    "本人移交需将自己移出该角色",
                    Map.of("subsystemId", subsystemId, "role", role.name()));
            }
        }
        if (mode == SubsystemAuthority.RoleMode.FULL
                && !before.contains(me) && requested.contains(me)) {
            // Matrix permissions merge globally in JdbcAuthProvider: adding oneself to a role one
            // did not hold would grant platform-wide authority (e.g. PRIMARY_OPS -> OPS_LEAD).
            throw new BizException(BizError.PARAM_INVALID,
                "不能把自己新增到该角色；本人只能走移交",
                Map.of("subsystemId", subsystemId, "role", role.name()));
        }

        List<MatrixRules.Assignment> next = new ArrayList<>(current.size() + requested.size());
        for (SubsystemRolePO po : current) {
            if (!role.name().equalsIgnoreCase(po.getRole())) {
                next.add(new MatrixRules.Assignment(SubsystemRole.parse(po.getRole()),
                    po.getUserId()));
            }
        }
        requested.forEach(userId -> next.add(new MatrixRules.Assignment(role, userId)));
        List<SubsystemRolePO> replacements = MatrixRules.validate(subsystemId, next, users);

        if (before.equals(requested)) {
            return matrixRows(subsystemId);
        }

        roleMapper.delete(Wrappers.<SubsystemRolePO>lambdaQuery()
            .eq(SubsystemRolePO::getSubsystemId, subsystemId)
            .eq(SubsystemRolePO::getRole, role.name()));
        replacements.stream()
            .filter(po -> role.name().equalsIgnoreCase(po.getRole()))
            .forEach(roleMapper::insert);

        recordChange(subsystemId, subsystem, role, before, requested);
        return matrixRows(subsystemId);
    }

    /**
     * The systems one person serves on, selected by 工号前缀 or 姓名模糊 and optionally narrowed to
     * one role.
     *
     * <p><strong>The matrix is the candidate set.</strong> The keyword is matched directly on
     * {@code subsystem_role JOIN app_user}, not on the 20-row active-user type-ahead: a name shared
     * by more than 20 colleagues and a deactivated historical member must both still answer their
     * systems. A blank keyword answers an empty list rather than the whole matrix.
     *
     * @param role optional; blank means every role, otherwise it must parse (40000)
     * @throws BizException 40000 an unknown role
     */
    public List<UserMatrixRow> byUser(String keyword, String role) {
        SubsystemRole filter = role == null || role.isBlank() ? null : SubsystemRole.parse(role);
        String term = trimToNull(keyword);
        if (term == null) {
            return List.of();
        }
        String escaped = escapeLike(term);
        List<MatrixUserRow> matched = roleMapper.selectByKeyword(escaped + "%",
            "%" + escaped + "%", filter == null ? null : filter.name());
        if (matched.isEmpty()) {
            return List.of();
        }
        List<UserMatrixRow> answer = new ArrayList<>(matched.size());
        Set<Long> subsystemIds = new HashSet<>();
        for (MatrixUserRow row : matched) {
            SubsystemRole duty;
            try {
                duty = SubsystemRole.parse(row.getRole());
            } catch (BizException ex) {
                // Fail closed per row exactly like authentication: one corrupt row is skipped,
                // it does not hide the legitimate rows of the same person.
                log.warn("skipping matrix row with unknown role: subsystemId={}, userId={}, role={}",
                    row.getSubsystemId(), row.getUserId(), row.getRole());
                continue;
            }
            long subsystemId = row.getSubsystemId();
            subsystemIds.add(subsystemId);
            String userName = row.getUserName() == null ? row.getUserId() : row.getUserName();
            answer.add(new UserMatrixRow(subsystemId, "", duty.name(), duty.label(),
                row.getUserId(), userName));
        }
        Map<Long, String> names = subsystemNames(subsystemIds);
        answer.replaceAll(row -> new UserMatrixRow(row.subsystemId(),
            names.getOrDefault(row.subsystemId(), ""), row.role(), row.roleLabel(),
            row.userId(), row.userName()));
        answer.sort(Comparator.comparingLong(UserMatrixRow::subsystemId)
            .thenComparingInt(row -> SubsystemRole.valueOf(row.role()).ordinal())
            .thenComparing(UserMatrixRow::userId));
        return answer;
    }

    /**
     * The active users matching a type-ahead keyword ({@code /api/v1/users}); the same directory
     * search the matrix member picker uses.
     */
    public List<UserBriefView> users(String keyword) {
        return users.search(keyword).stream()
            .map(user -> new UserBriefView(user.id(), user.name(), user.status()))
            .toList();
    }

    // ------------------------------------------------------------------ validation

    /**
     * Parses the API rows and delegates to the shared {@link MatrixRules}, so creation and matrix
     * saves enforce one identical rule set (and identical Chinese messages).
     */
    private List<SubsystemRolePO> validate(long subsystemId, List<Row> rows) {
        List<MatrixRules.Assignment> assignments = new ArrayList<>(rows.size());
        for (Row row : rows) {
            assignments.add(row == null ? null
                : new MatrixRules.Assignment(SubsystemRole.parse(row.role()), row.userId()));
        }
        return MatrixRules.validate(subsystemId, assignments, users);
    }

    // ------------------------------------------------------------------ reads

    private List<MatrixRow> matrixRows(long subsystemId) {
        List<SubsystemRolePO> rows = roleMapper.selectBySubsystem(subsystemId);
        Map<String, String> names = users.namesByIds(
            rows.stream().map(SubsystemRolePO::getUserId).distinct().toList());
        List<MatrixRow> answer = new ArrayList<>(rows.size());
        for (SubsystemRolePO po : rows) {
            SubsystemRole role;
            try {
                role = SubsystemRole.parse(po.getRole());
            } catch (BizException ex) {
                // One corrupt row is skipped (logged), like authentication: it must not turn the
                // whole page into a 40000, and an all-dirty matrix simply reads as empty.
                log.warn("skipping matrix row with unknown role: subsystemId={}, userId={},"
                    + " role={}", po.getSubsystemId(), po.getUserId(), po.getRole());
                continue;
            }
            answer.add(new MatrixRow(role.name(), po.getUserId(),
                names.getOrDefault(po.getUserId(), po.getUserId()), role.label()));
        }
        return answer;
    }

    private Map<Long, String> subsystemNames(Set<Long> subsystemIds) {
        if (subsystemIds.isEmpty()) {
            return Map.of();
        }
        Map<Long, String> names = new LinkedHashMap<>();
        for (SubsystemPO po : subsystemMapper.selectBatchIds(subsystemIds)) {
            names.put(po.getId(), po.getName());
        }
        return names;
    }

    // ------------------------------------------------------------------ change recording

    /** Writes one audit row and one notification for every role whose member set changed. */
    private void recordChanges(long subsystemId, SubsystemPO subsystem,
                               Map<SubsystemRole, Set<String>> before,
                               Map<SubsystemRole, Set<String>> after) {
        for (SubsystemRole role : SubsystemRole.values()) {
            Set<String> previous = before.getOrDefault(role, Set.of());
            Set<String> next = after.getOrDefault(role, Set.of());
            if (!previous.equals(next)) {
                recordChange(subsystemId, subsystem, role, previous, next);
            }
        }
    }

    /**
     * One role change: the audit row keeps only that role ({@code {role, userIds}}), and the
     * notification goes to {@code (before ∪ after) − actor} — the people who held the role before
     * (they lost it) and the people who hold it after (they gained it), but never the actor.
     */
    private void recordChange(long subsystemId, SubsystemPO subsystem, SubsystemRole role,
                              Set<String> before, Set<String> after) {
        audit.record(AuditCommand.of(AuditAction.RESOURCE_UPDATE, String.valueOf(subsystemId),
                subsystem.getName(), "更新职责矩阵：" + subsystem.getName() + " / " + role.label())
            .before(Map.of("role", role.name(), "userIds", before))
            .after(Map.of("role", role.name(), "userIds", after))
            .scopeSubsystemId(subsystemId)
            .build());
        notifyRoleChange(subsystem, role, before, after);
    }

    private void notifyRoleChange(SubsystemPO subsystem, SubsystemRole role,
                                  Set<String> before, Set<String> after) {
        Set<String> recipients = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        recipients.addAll(before);
        recipients.addAll(after);
        recipients.removeIf(id -> id == null || id.isBlank());
        recipients.remove(UserContext.current().userId());
        if (recipients.isEmpty()) {
            return;
        }
        String added = joinOrNone(difference(after, before));
        String removed = joinOrNone(difference(before, after));
        String actor = UserContext.current().userId();
        String body = "系统「" + subsystem.getName() + "」的「" + role.label() + "」成员已调整；新增："
            + added + "；移除：" + removed + "；操作人：" + actor;
        notifications.notify(new NotificationCommand(
            NotificationEventKey.MATRIX_CHANGED,
            String.valueOf(subsystem.getId()),
            subsystem.getName(),
            "系统「" + subsystem.getName() + "」的「" + role.label() + "」成员已调整",
            body,
            role.name() + ":" + System.currentTimeMillis(),
            NotificationAudiences.users(recipients)));
    }

    // ------------------------------------------------------------------ role sets

    /**
     * The members of one role of a persisted matrix, compared case-insensitively (the
     * {@code uk_matrix} collation) while keeping a stable order.
     */
    private static Set<String> userIdsOf(List<SubsystemRolePO> rows, SubsystemRole role) {
        Set<String> ids = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        for (SubsystemRolePO po : rows) {
            String id = trimToNull(po.getUserId());
            if (id != null && role.name().equalsIgnoreCase(po.getRole())) {
                ids.add(id);
            }
        }
        return ids;
    }

    /**
     * The requested member set, trimmed; blanks were rejected by {@link #requireMemberIds}, so the
     * case-insensitive {@link TreeSet} only dedupes {@code u-dev}/{@code U-DEV} while keeping the
     * first caller-supplied casing.
     */
    private static Set<String> normalize(List<String> userIds) {
        Set<String> ids = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        for (String userId : userIds) {
            ids.add(userId.trim());
        }
        return ids;
    }

    /** Every role's members of a matrix, case-insensitively, in the nine-role enum order. */
    private static Map<SubsystemRole, Set<String>> byRole(List<SubsystemRolePO> rows) {
        Map<SubsystemRole, Set<String>> byRole = new EnumMap<>(SubsystemRole.class);
        for (SubsystemRole role : SubsystemRole.values()) {
            byRole.put(role, new TreeSet<>(String.CASE_INSENSITIVE_ORDER));
        }
        for (SubsystemRolePO po : rows) {
            SubsystemRole role;
            try {
                role = SubsystemRole.parse(po.getRole());
            } catch (BizException ex) {
                // A corrupt row cannot name a role to notify; the save replaces the matrix anyway.
                continue;
            }
            String id = trimToNull(po.getUserId());
            if (id != null) {
                byRole.get(role).add(id);
            }
        }
        return byRole;
    }

    /** The elements of {@code from} that are absent from {@code minus}, in the set's order. */
    private static List<String> difference(Set<String> from, Set<String> minus) {
        List<String> answer = new ArrayList<>();
        for (String id : from) {
            if (!minus.contains(id)) {
                answer.add(id);
            }
        }
        return answer;
    }

    private static String joinOrNone(List<String> ids) {
        return ids.isEmpty() ? "无" : String.join("、", ids);
    }

    private static BizException forbiddenRole(long subsystemId, SubsystemRole role) {
        return new BizException(BizError.FORBIDDEN, "无权修改该系统的职责角色：" + role.label(),
            Map.of("subsystemId", subsystemId, "role", role.name()));
    }

    // ------------------------------------------------------------------ guards

    /**
     * Rejects blank/null entries of a per-role payload. Only an explicit {@code []} may clear a
     * role; silently dropping blanks would let {@code [""]} wipe a populated role.
     */
    private static void requireMemberIds(long subsystemId, SubsystemRole role,
                                         List<String> userIds) {
        for (String userId : userIds) {
            if (trimToNull(userId) == null) {
                throw new BizException(BizError.PARAM_INVALID, "成员工号不能为空",
                    Map.of("subsystemId", subsystemId, "role", role.name()));
            }
        }
    }

    /** A plain read of the subsystem; used by read paths that need no write serialization. */
    private SubsystemPO requireSubsystem(long subsystemId) {
        SubsystemPO po = subsystemMapper.selectById(subsystemId);
        if (po == null) {
            throw new BizException(BizError.PARAM_INVALID, "系统不存在",
                Map.of("subsystemId", subsystemId));
        }
        return po;
    }

    /**
     * Reads the subsystem row with {@code SELECT ... FOR UPDATE}. Both matrix writes call this
     * before reading matrix rows, so two saves on one subsystem serialize and each validates the
     * other's committed matrix. Must run inside a {@code @Transactional} method.
     */
    private SubsystemPO requireSubsystemForUpdate(long subsystemId) {
        SubsystemPO po = subsystemMapper.selectOne(Wrappers.<SubsystemPO>lambdaQuery()
            .eq(SubsystemPO::getId, subsystemId)
            .last("FOR UPDATE"));
        if (po == null) {
            throw new BizException(BizError.PARAM_INVALID, "系统不存在",
                Map.of("subsystemId", subsystemId));
        }
        return po;
    }

    private void assertInScope(long subsystemId) {
        List<Long> unitIds = unitMapper.selectList(Wrappers.<DeployUnitPO>lambdaQuery()
                .select(DeployUnitPO::getId)
                .eq(DeployUnitPO::getSubsystemId, subsystemId))
            .stream()
            .map(DeployUnitPO::getId)
            .toList();
        ScopeGuard.assertSubsystemInScope(subsystemId, unitIds, "职责矩阵");
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    /** Escapes LIKE metacharacters so the keyword matches literally ({@code ESCAPE '\\'}). */
    private static String escapeLike(String value) {
        return value.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }
}
