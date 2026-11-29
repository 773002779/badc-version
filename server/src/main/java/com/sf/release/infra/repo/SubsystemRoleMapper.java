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

    /** Every assignment of one subsystem, grouped by role for the matrix page. */
    @Select("SELECT * FROM subsystem_role WHERE subsystem_id = #{subsystemId}"
        + " ORDER BY role, user_id, id")
    List<SubsystemRolePO> selectBySubsystem(@Param("subsystemId") long subsystemId);

    /** Every assignment of one user, grouped by subsystem for a stable read. */
    @Select("SELECT * FROM subsystem_role WHERE user_id = #{userId}"
        + " ORDER BY subsystem_id, role, id")
    List<SubsystemRolePO> selectByUser(@Param("userId") String userId);
}
