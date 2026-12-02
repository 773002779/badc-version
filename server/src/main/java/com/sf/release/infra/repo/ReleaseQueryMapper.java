package com.sf.release.infra.repo;

import com.sf.release.infra.repo.po.NodeTaskPO;
import com.sf.release.infra.repo.po.PipelineInstancePO;
import com.sf.release.infra.repo.po.PipelineNodePO;
import com.sf.release.infra.repo.po.ReleaseHeadRow;
import com.sf.release.infra.repo.po.ReleaseMemberRow;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

/**
 * Read-only SQL of the 发布内容 query (Task 16). It is a separate mapper on purpose: the write
 * mappers stay MyBatis-Plus {@code BaseMapper}s and this one owns the few hand-written reads
 * whose statement count is part of the contract.
 *
 * <p><strong>Query budget.</strong> The detail view must be aggregated in at most four
 * statements — one header join (which also carries the owning task id), one node read, one task
 * read and one member read — so there is no per-node or per-member query (no N+1).
 * {@code ReleaseQueryTest} counts the executed statements with a MyBatis interceptor.
 * The history view needs one ownership lookup plus one instance list, i.e. one statement more
 * than the ownership check alone.
 */
@Mapper
public interface ReleaseQueryMapper {

    /**
     * The 发布单 header with the newest pipeline instance of the order. The {@code LEFT JOIN}
     * keeps an order that has no execution readable, and {@code ORDER BY pi.id DESC LIMIT 1}
     * picks the newest one (the order id is the creation order, which is the execution order).
     *
     * <p>The unit and subsystem joins fall back to {@code deleted_unit}: after a unit is
     * hard-deleted the historical item keeps its {@code unit_id}, so the tombstone still resolves
     * the subsystem (and therefore {@code subsystemStatus}/{@code advisory}) instead of leaving it
     * null. The alias {@code du} is already the live unit, so the tombstone uses {@code del}.
     */
    @Select("""
        SELECT o.publish_no            AS publishNo,
               o.oa_ticket_no         AS oaTicketNo,
               o.planned_release_time AS plannedReleaseTime,
               o.emergency_release    AS emergencyRelease,
               o.emergency_reason     AS emergencyReason,
               o.emergency_by         AS emergencyBy,
               o.emergency_at         AS emergencyAt,
               i.unit_id              AS unitId,
               i.id                   AS itemId,
               i.task_id              AS taskId,
               i.gate_status          AS gateStatus,
               i.test_status          AS testStatus,
               s.status               AS subsystemStatus,
               pi.id                  AS instanceId,
               pi.pipeline_no         AS pipelineNo,
               pi.trigger_type        AS triggerType,
               pi.status              AS status,
               pi.status_reason       AS statusReason,
               pi.image_digest        AS imageDigest,
               pi.commit_sha          AS commitSha,
               pi.start_at            AS startAt,
               pi.end_at              AS endAt
        FROM release_order o
        JOIN release_item i ON i.id = o.item_id
        LEFT JOIN deploy_unit du ON du.id = i.unit_id
        LEFT JOIN deleted_unit del ON del.id = i.unit_id
        LEFT JOIN subsystem s ON s.id = COALESCE(du.subsystem_id, del.subsystem_id)
        LEFT JOIN pipeline_instance pi ON pi.order_id = o.id
        WHERE o.publish_no = #{publishNo}
        ORDER BY pi.id DESC
        LIMIT 1
        """)
    ReleaseHeadRow selectHeadRow(@Param("publishNo") String publishNo);

    /**
     * The deployment unit owning the 发布单, or {@code null} when the publish number is unknown.
     * Used by the instance history so the data-scope guard runs before the list is read.
     */
    @Select("""
        SELECT i.unit_id
        FROM release_order o
        JOIN release_item i ON i.id = o.item_id
        WHERE o.publish_no = #{publishNo}
        """)
    Long selectUnitId(@Param("publishNo") String publishNo);

    /** The nodes of one instance in pipeline order. */
    @Select("""
        SELECT id, instance_id, node_type, seq_no, status, started_at, finished_at
        FROM pipeline_node
        WHERE instance_id = #{instanceId}
        ORDER BY seq_no
        """)
    List<PipelineNodePO> selectNodes(@Param("instanceId") long instanceId);

    /**
     * The tasks of one instance, grouped in memory by node type. Ordered by id, which is the
     * pre-generation order of {@code PipelineFactory} (build task kinds, then deploy batches).
     */
    @Select("""
        SELECT id, instance_id, node_type, task_type, batch_no, target_id, status, attempt,
               external_id, external_url, result_summary, deadline_at, started_at, finished_at,
               duration_ms
        FROM node_task
        WHERE instance_id = #{instanceId}
        ORDER BY id
        """)
    List<NodeTaskPO> selectTasks(@Param("instanceId") long instanceId);

    /** Every execution of a 发布单, newest first (the instance id grows with creation). */
    @Select("""
        SELECT pi.id, pi.order_id, pi.pipeline_no, pi.trigger_type, pi.status,
               pi.start_at, pi.end_at
        FROM pipeline_instance pi
        JOIN release_order o ON o.id = pi.order_id
        WHERE o.publish_no = #{publishNo}
        ORDER BY pi.id DESC
        """)
    List<PipelineInstancePO> selectInstances(@Param("publishNo") String publishNo);

    /**
     * The members of the release task owning the item (P6-F design §2), joined to their user name
     * and ordered by {@code user_id}. One statement for both people columns: the service partitions
     * {@code TEST} / {@code OPS} in memory. The {@code LEFT JOIN} keeps a member whose user row was
     * removed; its name is then null instead of the member disappearing from the page.
     */
    @Select("""
        SELECT m.user_id AS userId,
               u.name    AS name,
               m.role    AS role
        FROM release_task_member m
        LEFT JOIN app_user u ON u.id = m.user_id
        WHERE m.task_id = #{taskId}
        ORDER BY m.user_id
        """)
    List<ReleaseMemberRow> selectMembers(@Param("taskId") long taskId);
}
