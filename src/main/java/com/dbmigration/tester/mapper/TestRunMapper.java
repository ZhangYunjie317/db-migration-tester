package com.dbmigration.tester.mapper;

import com.dbmigration.tester.model.TestRunEntity;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

@Mapper
public interface TestRunMapper {

  List<TestRunEntity> findAllSummaries();

  List<TestRunEntity> reportPage(@Param("batchId") String batchId, @Param("keyword") String keyword,
      @Param("latest") boolean latest, @Param("manual") boolean manual,
      @Param("keys") List<String> keys, @Param("exclude") boolean exclude,
      @Param("offset") int offset, @Param("limit") int limit);
  List<TestRunEntity> reportCounts(@Param("batchId") String batchId, @Param("keyword") String keyword,
      @Param("latest") boolean latest, @Param("manual") boolean manual);

  List<TestRunEntity> summariesByIds(@Param("ids") List<String> ids);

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

  List<TestRunEntity> findLatestSummaryPerCaseByService(@Param("service") String service);

  List<TestRunEntity> findLatestFailedSummaryPerCase(@Param("service") String service);

  List<TestRunEntity> findRunsMissingIndexMeta(@Param("limit") int limit);

  int updateIndexMeta(
      @Param("id") String id,
      @Param("service") String service,
      @Param("status") String status,
      @Param("passed") Boolean passed);

  int countSummariesForMcp(
      @Param("caseId") String caseId,
      @Param("batchId") String batchId,
      @Param("service") String service,
      @Param("status") String status,
      @Param("onlyFailed") boolean onlyFailed);

  List<TestRunEntity> findSummariesForMcp(
      @Param("caseId") String caseId,
      @Param("batchId") String batchId,
      @Param("service") String service,
      @Param("status") String status,
      @Param("onlyFailed") boolean onlyFailed,
      @Param("offset") int offset,
      @Param("limit") int limit);

  List<Map<String, Object>> aggregateStatusCountsForMcp(
      @Param("caseId") String caseId,
      @Param("batchId") String batchId,
      @Param("service") String service,
      @Param("status") String status,
      @Param("onlyFailed") boolean onlyFailed);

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
