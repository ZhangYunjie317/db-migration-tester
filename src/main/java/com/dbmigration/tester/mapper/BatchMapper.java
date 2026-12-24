package com.dbmigration.tester.mapper;

import com.dbmigration.tester.model.BatchEntity;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

@Mapper
public interface BatchMapper {

  List<BatchEntity> findAll();

  BatchEntity findById(@Param("id") String id);

  int insert(BatchEntity entity);

  int update(BatchEntity entity);

  int deleteById(@Param("id") String id);
}
