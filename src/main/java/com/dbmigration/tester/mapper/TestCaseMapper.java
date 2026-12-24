package com.dbmigration.tester.mapper;

import com.dbmigration.tester.model.TestCaseEntity;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

@Mapper
public interface TestCaseMapper {

  List<TestCaseEntity> findAll();

  TestCaseEntity findById(@Param("id") String id);

  List<TestCaseEntity> findByGroupKey(@Param("groupKey") String groupKey);

  int insert(TestCaseEntity entity);

  int update(TestCaseEntity entity);

  int deleteById(@Param("id") String id);
}
