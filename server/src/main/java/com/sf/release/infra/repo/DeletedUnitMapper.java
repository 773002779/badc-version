package com.sf.release.infra.repo;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.sf.release.infra.repo.po.DeletedUnitPO;
import org.apache.ibatis.annotations.Mapper;

/**
 * MyBatis-Plus mapper for {@code deleted_unit} (V41). The tombstone is inserted once per deleted
 * unit and never updated; the history queries read it as the fallback for a dangling
 * {@code unit_id}.
 */
@Mapper
public interface DeletedUnitMapper extends BaseMapper<DeletedUnitPO> {
}
