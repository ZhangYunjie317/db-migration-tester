package com.dbmigration.tester.mapper;

import com.dbmigration.tester.model.McpAuditLogEntity;
import java.util.List;
import java.util.Map;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

@Mapper
public interface McpAuditLogMapper {

  void insert(McpAuditLogEntity entity);

  void insertBatch(@Param("list") List<McpAuditLogEntity> list);

  List<McpAuditLogEntity> query(
      @Param("tool") String tool,
      @Param("status") String status,
      @Param("keyword") String keyword,
      @Param("minMs") Long minMs,
      @Param("truncatedOnly") Boolean truncatedOnly,
      @Param("sortBy") String sortBy,
      @Param("sortDir") String sortDir,
      @Param("limit") int limit,
      @Param("offset") int offset);

  long count(
      @Param("tool") String tool,
      @Param("status") String status,
      @Param("keyword") String keyword,
      @Param("minMs") Long minMs,
      @Param("truncatedOnly") Boolean truncatedOnly);

  List<Map<String, Object>> aggregateByTool();

  List<Map<String, Object>> countRecentFailsByTool(@Param("sinceCreatedAt") String sinceCreatedAt);

  Map<String, Object> summaryStats();

  int pruneKeepLatest(@Param("keepCount") int keepCount);

  void deleteAll();

  long countAll();
}
