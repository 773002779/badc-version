package com.sf.release.infra.repo;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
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
     * Whether {@code role} is staffed on {@code subsystemId} at all. The nine-role completeness gate
     * of the production submission only asks "at least one holder", never "how many".
     */
    @Select("SELECT EXISTS(SELECT 1 FROM subsystem_role"
        + " WHERE subsystem_id = #{subsystemId} AND role = #{role})")
    boolean existsBySubsystemAndRole(@Param("subsystemId") long subsystemId,
                                     @Param("role") String role);
}
