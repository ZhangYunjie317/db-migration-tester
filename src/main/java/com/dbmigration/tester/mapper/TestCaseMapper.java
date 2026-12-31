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

  List<TestCaseEntity> queryCases(
      @Param("service") String service,
      @Param("status") String status,
      @Param("keyword") String keyword,
      @Param("pending") Boolean pending,
      @Param("offset") int offset,
      @Param("limit") int limit);

  int countCases(
      @Param("service") String service,
      @Param("status") String status,
      @Param("keyword") String keyword,
      @Param("pending") Boolean pending);

  List<TestCaseEntity> queryCasesAll(
      @Param("service") String service,
      @Param("status") String status,
      @Param("keyword") String keyword,
      @Param("pending") Boolean pending);

  int countAll();

  int countPending();

  List<String> findDistinctServices();

  List<TestCaseEntity> findAllIdAndPayload();

  int countBySourceId(@Param("sourceId") String sourceId);

  List<TestCaseEntity> findBySourceIdLike(@Param("sourceId") String sourceId);

  int insert(TestCaseEntity entity);

  int update(TestCaseEntity entity);

  int updateParams(@Param("id") String id, @Param("previous") String previous,
      @Param("payload") String payload, @Param("pending") boolean pending,
      @Param("status") String status, @Param("updatedAt") String updatedAt);

  int markReady(@Param("id") String id, @Param("previous") String previous,
      @Param("payload") String payload, @Param("updatedAt") String updatedAt);

  int deleteById(@Param("id") String id);

  List<TestCaseEntity> findWithReview();
}
