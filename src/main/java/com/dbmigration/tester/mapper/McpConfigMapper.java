package com.dbmigration.tester.mapper;

import com.dbmigration.tester.model.McpConfigEntity;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

@Mapper
public interface McpConfigMapper {

  McpConfigEntity findDefault();

  McpConfigEntity findById(@Param("id") int id);

  int insert(McpConfigEntity entity);

  int update(McpConfigEntity entity);

  int updateAudit(@Param("id") int id, @Param("auditJson") String auditJson);
}
