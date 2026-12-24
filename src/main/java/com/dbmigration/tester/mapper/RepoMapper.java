package com.dbmigration.tester.mapper;

import com.dbmigration.tester.model.RepoEntity;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

@Mapper
public interface RepoMapper {

  List<RepoEntity> findAll();

  RepoEntity findById(@Param("id") String id);

  int countBySourceOrTarget(@Param("sourceId") String sourceId);

  int insert(RepoEntity entity);

  int update(RepoEntity entity);

  int deleteById(@Param("id") String id);
}
