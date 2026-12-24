package com.dbmigration.tester.mapper;

import com.dbmigration.tester.model.ApiCaseEntity;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

@Mapper
public interface ApiCaseMapper {

  List<ApiCaseEntity> findAll();

  ApiCaseEntity findById(@Param("id") String id);

  int insert(ApiCaseEntity entity);

  int update(ApiCaseEntity entity);

  int deleteById(@Param("id") String id);
}
