package com.sf.release.application;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.sf.release.application.audit.AuditCommand;
import com.sf.release.application.audit.AuditService;
import com.sf.release.common.BizError;
import com.sf.release.common.BizException;
import com.sf.release.domain.audit.AuditAction;
import com.sf.release.domain.matrix.SubsystemRole;
import com.sf.release.infra.repo.AppUserRepository;
import com.sf.release.infra.repo.DeployUnitMapper;
import com.sf.release.infra.repo.SubsystemMapper;
import com.sf.release.infra.repo.SubsystemRoleMapper;
import com.sf.release.infra.repo.po.DeployUnitPO;
import com.sf.release.infra.repo.po.MatrixUserRow;
import com.sf.release.infra.repo.po.SubsystemPO;
import com.sf.release.infra.repo.po.SubsystemRolePO;
import com.sf.release.infra.security.ScopeGuard;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 职责矩阵 use cases (slice ③): read a subsystem's nine-role matrix, replace it as a whole, and
 * answer "which systems does this person serve on".
 *
 * <p><strong>Whole replacement.</strong> {@link #save} validates every row and then deletes all
 * rows of the subsystem and inserts the new set in one transaction; a re-save with another
 * {@code PRIMARY_OPS} is therefore "换人", not an append. The primary-ops rule ("至多 1 人") is the
 * one uniqueness business rule of the matrix and answers {@link BizError#CONFLICT} (40002), the same
 * code the dictionary duplicate uses.
 *
 * <p><strong>Validation before any write.</strong> Roles go through {@link SubsystemRole#parse},
 * members through {@link AppUserRepository#existsActive}; an unknown role, an unknown/inactive user
 * or a duplicated {@code (role, user)} pair is a 40000. A rejected save leaves the previous matrix
 * untouched.
 *
 * <p><strong>Data scope.</strong> The matrix lives on a subsystem, and a caller reaches a subsystem
 * through its deployment units: {@link #view} and {@link #save} call
 * {@link ScopeGuard#assertSubsystemInScope} (40009). {@link #byUser} deliberately does not: the
 * requirement is "按人查相关系统", a directory lookup, not a write on a particular system; it is open
 * to every logged-in caller (the HTTP interceptor authenticates).
 *
 * <p><strong>Audit.</strong> A save writes one {@code RESOURCE_UPDATE} row with the bare subsystem
 * id as object id (the same convention as {@code SubsystemAppService}/{@code UnitAppService}, so the
 * audit page's object filter merges them) and the row count + role distribution before/after,
 * scoped to the subsystem so the audit page shows the change next to the resource.
 */
@Service
public class SubsystemMatrixService {

    private static final Logger log = LoggerFactory.getLogger(SubsystemMatrixService.class);

    private final SubsystemMapper subsystemMapper;
    private final DeployUnitMapper unitMapper;
    private final SubsystemRoleMapper roleMapper;
    private final AppUserRepository users;
    private final AuditService audit;

    public SubsystemMatrixService(SubsystemMapper subsystemMapper, DeployUnitMapper unitMapper,
                                  SubsystemRoleMapper roleMapper, AppUserRepository users,
                                  AuditService audit) {
        this.subsystemMapper = subsystemMapper;
        this.unitMapper = unitMapper;
        this.roleMapper = roleMapper;
        this.users = users;
        this.audit = audit;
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
     * @throws BizException 40000 the subsystem does not exist; 40009 the subsystem is outside the
     *                      caller's data scope
     */
    public List<MatrixRow> view(long subsystemId) {
        requireSubsystem(subsystemId);
        assertInScope(subsystemId);
        return matrixRows(subsystemId);
    }

    /**
     * Replaces the whole matrix of one subsystem.
     *
     * @param rows the complete new assignment set; an <em>explicit</em> empty list clears the
     *             matrix, {@code null} is a 40000 (an omitted body must never wipe data)
     * @return the saved matrix (same shape as {@link #view})
     * @throws BizException 40000 a null row set, unknown subsystem/role/user, a duplicate pair or a
     *                      blank member; 40002 more than one {@code PRIMARY_OPS}; 40009 no data scope
     */
    @Transactional
    public List<MatrixRow> save(long subsystemId, List<Row> rows) {
        if (rows == null) {
            throw new BizException(BizError.PARAM_INVALID, "职责行不能为空；如需清空请传空列表",
                Map.of("subsystemId", subsystemId));
        }
        SubsystemPO subsystem = requireSubsystem(subsystemId);
        assertInScope(subsystemId);
        List<SubsystemRolePO> replacements = validate(subsystemId, rows);
        Map<String, Object> before = distribution(roleMapper.selectBySubsystem(subsystemId));

        roleMapper.delete(Wrappers.<SubsystemRolePO>lambdaQuery()
            .eq(SubsystemRolePO::getSubsystemId, subsystemId));
        for (SubsystemRolePO po : replacements) {
            roleMapper.insert(po);
        }

        audit.record(AuditCommand.of(AuditAction.RESOURCE_UPDATE, String.valueOf(subsystemId),
                subsystem.getName(), "更新职责矩阵：" + subsystem.getName())
            .before(before)
            .after(distribution(replacements))
            .scopeSubsystemId(subsystemId)
            .build());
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

    private List<SubsystemRolePO> validate(long subsystemId, List<Row> rows) {
        List<SubsystemRolePO> replacements = new ArrayList<>(rows.size());
        Set<String> seen = new HashSet<>();
        Set<String> checkedUsers = new HashSet<>();
        int primaryOps = 0;
        for (Row row : rows) {
            if (row == null) {
                throw new BizException(BizError.PARAM_INVALID, "职责行不能为空",
                    Map.of("subsystemId", subsystemId));
            }
            SubsystemRole role = SubsystemRole.parse(row.role());
            String userId = trimToNull(row.userId());
            if (userId == null) {
                throw new BizException(BizError.PARAM_INVALID, "成员工号不能为空",
                    Map.of("role", role.name()));
            }
            // The unique key uk_matrix collates case-insensitively; dedupe on the same normalized
            // key so "u-dev" and "U-DEV" are a 40000 instead of a DuplicateKey 50000.
            String userKey = userId.toLowerCase(Locale.ROOT);
            if (role == SubsystemRole.PRIMARY_OPS) {
                primaryOps++;
            }
            if (!seen.add(role.name() + "\u0000" + userKey)) {
                throw new BizException(BizError.PARAM_INVALID,
                    "成员重复分配同一角色：" + userId + "/" + role.name(),
                    Map.of("role", role.name(), "userId", userId));
            }
            if (checkedUsers.add(userKey) && !users.existsActive(userId)) {
                throw new BizException(BizError.PARAM_INVALID, "成员不存在或已停用：" + userId,
                    Map.of("userId", userId));
            }
            replacements.add(SubsystemRolePO.of(subsystemId, userId, role));
        }
        if (primaryOps > 1) {
            throw new BizException(BizError.CONFLICT, "主运维至多配置 1 人，当前 " + primaryOps + " 人",
                Map.of("role", SubsystemRole.PRIMARY_OPS.name(), "count", primaryOps));
        }
        return replacements;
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

    /**
     * The audited shape of a matrix: the row count and the number of holders per role (only roles
     * with at least one holder). The nine-role order keeps the JSON readable.
     */
    private static Map<String, Object> distribution(List<SubsystemRolePO> rows) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (SubsystemRole role : SubsystemRole.values()) {
            counts.put(role.name(), 0);
        }
        for (SubsystemRolePO po : rows) {
            SubsystemRole role;
            try {
                role = SubsystemRole.parse(po.getRole());
            } catch (BizException ex) {
                continue;
            }
            counts.merge(role.name(), 1, Integer::sum);
        }
        Map<String, Object> answer = new LinkedHashMap<>();
        answer.put("rows", rows.size());
        Map<String, Integer> present = new LinkedHashMap<>();
        counts.forEach((role, count) -> {
            if (count > 0) {
                present.put(role, count);
            }
        });
        answer.put("roles", present);
        return answer;
    }

    // ------------------------------------------------------------------ guards

    private SubsystemPO requireSubsystem(long subsystemId) {
        SubsystemPO po = subsystemMapper.selectById(subsystemId);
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
