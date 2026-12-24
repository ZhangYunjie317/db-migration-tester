package com.dbmigration.tester.mapper;

import com.dbmigration.tester.model.DriverEntity;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

@Mapper
public interface DriverMapper {

  List<DriverEntity> findAll();

  DriverEntity findById(@Param("id") String id);

  int insert(DriverEntity entity);

  int update(DriverEntity entity);

  int deleteById(@Param("id") String id);
}
