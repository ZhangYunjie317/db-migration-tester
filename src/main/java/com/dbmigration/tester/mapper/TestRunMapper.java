package com.dbmigration.tester.mapper;

import com.dbmigration.tester.model.TestRunEntity;
import java.util.Collection;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

@Mapper
public interface TestRunMapper {

  List<TestRunEntity> findAllSummaries();

  List<TestRunEntity> findAllFull();

  TestRunEntity findById(@Param("id") String id);

  List<TestRunEntity> findByIds(@Param("ids") Collection<String> ids);

  List<String> findAllIdsOrderBySeqDesc();

  int countAll();

  int insert(TestRunEntity entity);

  int update(TestRunEntity entity);

  int deleteById(@Param("id") String id);

  int deleteByIds(@Param("ids") Collection<String> ids);
}
