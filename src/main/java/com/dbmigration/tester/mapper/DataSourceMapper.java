package com.dbmigration.tester.mapper;

import com.dbmigration.tester.model.DataSourceEntity;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

@Mapper
public interface DataSourceMapper {

  List<DataSourceEntity> findAll();

  DataSourceEntity findById(@Param("id") String id);

  List<DataSourceEntity> findByDriverId(@Param("driverId") String driverId);

  int countByDriverId(@Param("driverId") String driverId);

  int insert(DataSourceEntity entity);

  int update(DataSourceEntity entity);

  int deleteById(@Param("id") String id);
}
