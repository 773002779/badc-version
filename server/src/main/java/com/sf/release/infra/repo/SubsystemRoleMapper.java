package com.sf.release.infra.repo;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.sf.release.infra.repo.po.MatrixUserRow;
import com.sf.release.infra.repo.po.SubsystemRolePO;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

/**
 * MyBatis-Plus mapper for {@code subsystem_role} (V37): the duty matrix. One row is one user
 * holding one role on one subsystem; the two natural reads are "the matrix of a subsystem" and
 * "the systems a user serves on". Insert/delete come from {@link BaseMapper}.
 */
@Mapper
public interface SubsystemRoleMapper extends BaseMapper<SubsystemRolePO> {

    /**
     * Every assignment of one subsystem, in the nine-role order of the spec (PM → PRODUCT →
     * DEV_LEAD → DEV → TEST → OPS_LEAD → OPS_MASTER → PRIMARY_OPS → BACKUP_OPS) so the matrix
     * page groups roles the way the design lists them, then by user and id for a stable order.
     */
    @Select("SELECT * FROM subsystem_role WHERE subsystem_id = #{subsystemId}"
        + " ORDER BY FIELD(role, 'PM', 'PRODUCT', 'DEV_LEAD', 'DEV', 'TEST', 'OPS_LEAD',"
        + " 'OPS_MASTER', 'PRIMARY_OPS', 'BACKUP_OPS'), user_id, id")
    List<SubsystemRolePO> selectBySubsystem(@Param("subsystemId") long subsystemId);

    /** Every assignment of one user, grouped by subsystem for a stable read. */
    @Select("SELECT * FROM subsystem_role WHERE user_id = #{userId}"
        + " ORDER BY subsystem_id, role, id")
    List<SubsystemRolePO> selectByUser(@Param("userId") String userId);

    /**
     * Every assignment whose member matches a type-ahead keyword, joined to {@code app_user} for
     * the display name. {@code idPattern} is an 工号 prefix, {@code namePattern} a 姓名 substring;
     * both are pre-escaped by the caller ({@code ESCAPE '\\'}).
     *
     * <p><strong>The matrix own history is the candidate set.</strong> This query reads
     * {@code subsystem_role} directly instead of the 20-row {@code app_user} type-ahead: a person
     * whose name matches more than 20 colleagues, or who has since been deactivated, must still be
     * found here. There is deliberately no status filter; a protective {@code LIMIT 200} bounds the
     * directory read (a broader keyword needs a more precise term or the second-phase paging).
     *
     * @param role optional role name; {@code null} means every role
     */
    @Select("SELECT sr.subsystem_id AS subsystemId, sr.user_id AS userId, sr.role AS role,"
        + " u.name AS userName"
        + " FROM subsystem_role sr JOIN app_user u ON u.id = sr.user_id"
        + " WHERE (u.id LIKE #{idPattern} ESCAPE '\\\\'"
        + " OR u.name LIKE #{namePattern} ESCAPE '\\\\')"
        + " AND (#{role} IS NULL OR sr.role = #{role})"
        + " ORDER BY FIELD(sr.role, 'PM', 'PRODUCT', 'DEV_LEAD', 'DEV', 'TEST', 'OPS_LEAD',"
        + " 'OPS_MASTER', 'PRIMARY_OPS', 'BACKUP_OPS'), sr.subsystem_id, sr.user_id, sr.id"
        + " LIMIT 200")
    List<MatrixUserRow> selectByKeyword(@Param("idPattern") String idPattern,
                                        @Param("namePattern") String namePattern,
                                        @Param("role") String role);

    /**
     * Whether {@code role} is staffed by at least one <strong>ACTIVE</strong> person on
     * {@code subsystemId}. The nine-role completeness gate of the production submission only asks
     * "at least one holder", never "how many"; a matrix row whose holder has since been deactivated
     * does not count, so a system cannot enter production through a departed employee.
     */
    @Select("SELECT EXISTS(SELECT 1 FROM subsystem_role sr"
        + " JOIN app_user u ON u.id = sr.user_id"
        + " WHERE sr.subsystem_id = #{subsystemId} AND sr.role = #{role}"
        + " AND u.status = 'ACTIVE')")
    boolean existsBySubsystemAndRole(@Param("subsystemId") long subsystemId,
                                     @Param("role") String role);
}
