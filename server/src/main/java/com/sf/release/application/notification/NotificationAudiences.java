package com.sf.release.application.notification;

import com.sf.release.domain.approval.ApprovalRole;
import com.sf.release.domain.task.MemberRole;

import java.util.Collection;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;

/**
 * The audience factories the trigger points use (design section 3/4). Each one captures only the
 * ids the event supplies; {@link NotificationRecipientResolver} reads the authoritative rows inside
 * the notification transaction.
 */
public final class NotificationAudiences {

    private NotificationAudiences() {
    }

    /** Task members of {@code roles} plus the task creator (4.1); needs the order to reach its task. */
    public static NotificationAudience taskMembers(long orderId, Set<MemberRole> roles) {
        Set<MemberRole> wanted = roles == null || roles.isEmpty()
            ? Set.of() : EnumSet.copyOf(roles);
        return (resolver, baseBody) -> resolver.taskRecipients(orderId, wanted)
            .stream().map(user -> new NotificationTarget(user, null)).toList();
    }

    /** The first pending step's role holders, with the system-owner fallback (4.2). */
    public static NotificationAudience approvalPending(long orderId, ApprovalRole role) {
        return (resolver, baseBody) -> resolver.approvalPendingTargets(orderId, role, baseBody);
    }

    /** The users granting {@code control:approve} plus the system owner (4.2, waiver). */
    public static NotificationAudience waiverApprovers(long itemId) {
        return (resolver, baseBody) -> resolver.waiverRecipients(itemId)
            .stream().map(user -> new NotificationTarget(user, null)).toList();
    }

    /**
     * The P6-E reminder audience: the effective approver list of the pending step's role, else the
     * system owner. The list is the P6-B settings view, resolved by the caller before {@code notify}.
     */
    public static NotificationAudience approvalReminder(String ownerId, List<String> approvers) {
        List<String> effective = approvers == null ? List.of() : List.copyOf(approvers);
        return (resolver, baseBody) ->
            resolver.approvalReminderTargets(ownerId, effective, baseBody);
    }

    /** The P6-E escalation audience: the ADMIN users plus the system owner (design §3). */
    public static NotificationAudience approvalEscalate(String ownerId, List<String> adminUserIds) {
        List<String> admins = adminUserIds == null ? List.of() : List.copyOf(adminUserIds);
        return (resolver, baseBody) -> resolver.approvalEscalateTargets(ownerId, admins);
    }

    /** The frozen scope's in-flight releases, aggregated per person (4.3); {@code 0} = global. */
    public static NotificationAudience freeze(long scopeSubsystemId) {
        long scope = Math.max(scopeSubsystemId, 0L);
        return (resolver, baseBody) -> resolver.freezeTargets(scope, baseBody);
    }

    /** The rollback audience of ROLLBACK_DONE (section 3). */
    public static NotificationAudience rollback(long unitId, Long sourceOrderId, String requestedBy) {
        return (resolver, baseBody) -> resolver
            .rollbackRecipients(unitId, sourceOrderId, requestedBy).stream()
            .map(user -> new NotificationTarget(user, null)).toList();
    }

    /** The unit owner plus the in-flight creators, with the system-owner fallback (4.4). */
    public static NotificationAudience lockTimeout(long unitId) {
        return (resolver, baseBody) -> resolver.lockTimeoutRecipients(unitId).stream()
            .map(user -> new NotificationTarget(user, null)).toList();
    }

    /**
     * The members of {@code roles} of one release task plus its creator (P5-B close). The task-scoped
     * twin of {@link #taskMembers(long, Set)}: a closed 变更项 knows its task, not a 发布单.
     */
    public static NotificationAudience taskMembersOfTask(long taskId, Set<MemberRole> roles) {
        Set<MemberRole> wanted = roles == null || roles.isEmpty()
            ? Set.of() : EnumSet.copyOf(roles);
        return (resolver, baseBody) -> resolver.taskRecipientsOfTask(taskId, wanted).stream()
            .map(user -> new NotificationTarget(user, null)).toList();
    }

    /** Every member of an archived task plus its creator, with the system-owner fallback (P5-B). */
    public static NotificationAudience taskArchived(long taskId) {
        return (resolver, baseBody) -> resolver.taskArchivedRecipients(taskId).stream()
            .map(user -> new NotificationTarget(user, null)).toList();
    }

    /**
     * An explicit list of user ids (system-workspace duty-matrix change): the trigger already knows
     * who held the role before and after, so no resolver query is needed. Blanks are dropped and the
     * same id is sent to one person only.
     */
    public static NotificationAudience users(Collection<String> userIds) {
        List<String> ids = userIds == null ? List.of() : userIds.stream()
            .filter(id -> id != null && !id.isBlank()).distinct().toList();
        return (resolver, baseBody) -> ids.stream()
            .map(id -> new NotificationTarget(id, null)).toList();
    }
}
