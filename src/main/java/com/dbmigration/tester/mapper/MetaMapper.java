package com.dbmigration.tester.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

@Mapper
public interface MetaMapper {

  String get(@Param("key") String key);

  int insert(@Param("key") String key, @Param("value") String value);

  int update(@Param("key") String key, @Param("value") String value);

  int delete(@Param("key") String key);
}
