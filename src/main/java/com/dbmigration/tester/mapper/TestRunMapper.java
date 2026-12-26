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

  List<String> findExistingIds(@Param("ids") Collection<String> ids);

  List<String> findAllIdsOrderBySeqDesc();

  List<TestRunEntity> findAllIdAndCreatedOrderBySeqDesc();

  TestRunEntity findLatestSummaryByCaseId(@Param("caseId") String caseId);

  List<TestRunEntity> findRecentSummaries(@Param("limit") int limit);

  List<TestRunEntity> findLatestSummariesByCaseIds(@Param("caseIds") Collection<String> caseIds);

  List<TestRunEntity> findLatestSummaryPerCase();

  List<TestRunEntity> findSummariesFiltered(
      @Param("caseId") String caseId,
      @Param("batchId") String batchId,
      @Param("keyword") String keyword,
      @Param("offset") int offset,
      @Param("limit") int limit);

  int countSummariesFiltered(
      @Param("caseId") String caseId,
      @Param("batchId") String batchId,
      @Param("keyword") String keyword);

  List<TestRunEntity> findSummariesByCaseOrBatch(
      @Param("caseId") String caseId,
      @Param("batchId") String batchId);

  int countAll();

  int insert(TestRunEntity entity);

  int update(TestRunEntity entity);

  int deleteById(@Param("id") String id);

  int deleteByIds(@Param("ids") Collection<String> ids);
}
