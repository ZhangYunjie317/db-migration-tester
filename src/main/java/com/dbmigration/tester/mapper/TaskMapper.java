package com.dbmigration.tester.mapper;

import com.dbmigration.tester.model.AsyncTaskEntity;
import com.dbmigration.tester.model.TaskScanFileEntity;
import com.dbmigration.tester.model.TestCaseEntity;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

@Mapper
public interface TaskMapper {

  List<AsyncTaskEntity> findAllTasks();

  AsyncTaskEntity findTaskById(@Param("id") String id);

  int insertTask(AsyncTaskEntity entity);

  int updateTask(AsyncTaskEntity entity);

  int updateTaskProgress(AsyncTaskEntity entity);

  List<TestCaseEntity> findCasesByIds(@Param("ids") List<String> ids);

  int deleteTaskById(@Param("id") String id);

  int deleteTasksByIds(@Param("ids") List<String> ids);

  List<TaskScanFileEntity> findScanFilesByTaskId(@Param("taskId") String taskId);

  TaskScanFileEntity findScanFile(@Param("taskId") String taskId, @Param("fileKey") String fileKey);

  int insertScanFile(TaskScanFileEntity entity);

  int updateScanFile(TaskScanFileEntity entity);

  int deleteScanFilesByTaskId(@Param("taskId") String taskId);

  int deleteScanFilesByTaskIds(@Param("taskIds") List<String> taskIds);
}
