package com.dbmigration.tester.mapper;

import com.dbmigration.tester.model.PresetEntity;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

@Mapper
public interface PresetMapper {

  List<PresetEntity> findAll();

  PresetEntity findById(@Param("id") String id);

  List<PresetEntity> findByScope(@Param("scope") String scope);

  int insert(PresetEntity entity);

  int update(PresetEntity entity);

  int deleteById(@Param("id") String id);
}
