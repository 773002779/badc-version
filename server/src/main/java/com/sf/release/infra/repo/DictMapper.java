package com.sf.release.infra.repo;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.sf.release.infra.repo.po.DictPO;
import org.apache.ibatis.annotations.Mapper;

/** MyBatis-Plus mapper for {@code app_dict}; CRUD plus the picker query via {@code selectList}. */
@Mapper
public interface DictMapper extends BaseMapper<DictPO> {
}
