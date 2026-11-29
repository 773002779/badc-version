package com.sf.release.application;

import com.sf.release.common.BizError;
import com.sf.release.common.BizException;
import com.sf.release.domain.matrix.SubsystemRole;
import com.sf.release.infra.repo.AppUserRepository;
import com.sf.release.infra.repo.po.SubsystemRolePO;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Shared validation of a complete duty matrix: system creation and matrix saves use the same
 * rules, so a created system can never hold a row a save would refuse.
 *
 * <p>A row is one parsed role plus the raw 工号. The validator enforces the matrix contract of
 * {@link SubsystemMatrixService}: an unknown/inactive member, a blank member or a duplicated
 * {@code (role, user)} pair is a 40000; more than one {@code PRIMARY_OPS} is a 40002; and C20
 * forbids one person holding development and operations roles on the same subsystem (40000).
 * The Chinese messages stay byte-for-byte as before — the existing matrix tests assert them.
 */
final class MatrixRules {

    /**
     * The development roles of C20 (发起代码版本变更) and the operations roles (生产发布/执行).
     * One person may not hold both groups on the same subsystem.
     */
    private static final Set<SubsystemRole> DEV_ROLES =
        EnumSet.of(SubsystemRole.DEV_LEAD, SubsystemRole.DEV);
    private static final Set<SubsystemRole> OPS_ROLES = EnumSet.of(SubsystemRole.OPS_LEAD,
        SubsystemRole.OPS_MASTER, SubsystemRole.PRIMARY_OPS, SubsystemRole.BACKUP_OPS);

    private MatrixRules() {
    }

    /** One matrix row to validate: the parsed role and the member's 工号. */
    record Assignment(SubsystemRole role, String userId) {
    }

    /**
     * Validates every row and returns the persisted rows to insert, in input order.
     *
     * @param subsystemId the subsystem the rows belong to, echoed in rejections
     * @param rows        the complete assignment set; a null element is a 40000
     * @param users       the active-user directory used for member validation
     * @throws BizException 40000 an invalid row; 40002 more than one {@code PRIMARY_OPS}
     */
    static List<SubsystemRolePO> validate(long subsystemId, List<Assignment> rows,
                                          AppUserRepository users) {
        List<SubsystemRolePO> replacements = new ArrayList<>(rows.size());
        Set<String> seen = new HashSet<>();
        Set<String> checkedUsers = new HashSet<>();
        Map<String, EnumSet<SubsystemRole>> rolesByUser = new LinkedHashMap<>();
        Map<String, String> userLabels = new LinkedHashMap<>();
        int primaryOps = 0;
        for (Assignment row : rows) {
            if (row == null) {
                throw new BizException(BizError.PARAM_INVALID, "职责行不能为空",
                    Map.of("subsystemId", subsystemId));
            }
            SubsystemRole role = row.role();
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
            rolesByUser.computeIfAbsent(userKey, key -> EnumSet.noneOf(SubsystemRole.class))
                .add(role);
            userLabels.putIfAbsent(userKey, userId);
            replacements.add(SubsystemRolePO.of(subsystemId, userId, role));
        }
        rejectDevOpsConflict(rolesByUser, userLabels);
        if (primaryOps > 1) {
            throw new BizException(BizError.CONFLICT, "主运维至多配置 1 人，当前 " + primaryOps + " 人",
                Map.of("role", SubsystemRole.PRIMARY_OPS.name(), "count", primaryOps));
        }
        return replacements;
    }

    /**
     * C20: one person may not be both a developer and an operator on the same subsystem. The
     * global interceptor cannot see matrix roles (they are not platform roles), so the matrix
     * write is the only place this separation can be enforced before it becomes
     * "发起变更 → 发布 → 执行生产".
     */
    private static void rejectDevOpsConflict(Map<String, EnumSet<SubsystemRole>> rolesByUser,
                                             Map<String, String> userLabels) {
        for (Map.Entry<String, EnumSet<SubsystemRole>> entry : rolesByUser.entrySet()) {
            EnumSet<SubsystemRole> held = entry.getValue();
            boolean developer = held.stream().anyMatch(DEV_ROLES::contains);
            boolean operator = held.stream().anyMatch(OPS_ROLES::contains);
            if (!developer || !operator) {
                continue;
            }
            String userId = userLabels.getOrDefault(entry.getKey(), entry.getKey());
            List<String> roles = held.stream().map(Enum::name).sorted().toList();
            throw new BizException(BizError.PARAM_INVALID,
                "按 C20，同一人在同一系统不能同时担任研发与运维角色：" + userId
                    + "（" + String.join("、", roles) + "）",
                Map.of("userId", userId, "roles", roles));
        }
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
