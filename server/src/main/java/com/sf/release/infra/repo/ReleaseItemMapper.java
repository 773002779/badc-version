package com.sf.release.infra.repo;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.sf.release.infra.repo.po.ReleaseItemPO;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

/** MyBatis-Plus mapper for {@code release_item}. */
@Mapper
public interface ReleaseItemMapper extends BaseMapper<ReleaseItemPO> {

    /**
     * The 变更项 of one system that still block taking it offline. The status list is exactly
     * {@link com.sf.release.domain.task.ItemStatus#isBlocking()} ({@code !isDone() && !isTerminal()}):
     * {@code DONE} is the success end and {@code GATE_FAILED/FAILED/REJECTED/CLOSED/TERMINATED/
     * ROLLED_BACK} are the closed-out side ends. Keep this list in sync with that method — it is
     * the source of truth, not this SQL.
     */
    @Select("SELECT * FROM release_item i"
        + " WHERE EXISTS (SELECT 1 FROM deploy_unit u WHERE u.id = i.unit_id"
        + "               AND u.subsystem_id = #{subsystemId})"
        + " AND i.status NOT IN ('DONE','GATE_FAILED','FAILED','REJECTED','CLOSED',"
        + "                      'TERMINATED','ROLLED_BACK')")
    List<ReleaseItemPO> selectBlockingBySubsystem(@Param("subsystemId") long subsystemId);

    /**
     * The 变更项 of one deployment unit that still block hard-deleting it. The status list is
     * exactly {@link com.sf.release.domain.task.ItemStatus#isBlocking()} ({@code !isDone() &&
     * !isTerminal()}), the same list as {@link #selectBlockingBySubsystem}; keep the two in sync.
     */
    @Select("SELECT * FROM release_item WHERE unit_id = #{unitId}"
        + " AND status NOT IN"
        + " ('DONE','GATE_FAILED','FAILED','REJECTED','CLOSED','TERMINATED','ROLLED_BACK')")
    List<ReleaseItemPO> selectBlockingByUnit(@Param("unitId") long unitId);
}