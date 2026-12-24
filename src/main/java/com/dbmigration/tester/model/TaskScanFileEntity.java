package com.dbmigration.tester.model;

public class TaskScanFileEntity {

  private String taskId;
  private String fileKey;
  private Long seq;
  private String resultJson;

  public TaskScanFileEntity() {}

  public TaskScanFileEntity(String taskId, String fileKey, Long seq, String resultJson) {
    this.taskId = taskId;
    this.fileKey = fileKey;
    this.seq = seq;
    this.resultJson = resultJson;
  }

  public String getTaskId() {
    return taskId;
  }

  public void setTaskId(String taskId) {
    this.taskId = taskId;
  }

  public String getFileKey() {
    return fileKey;
  }

  public void setFileKey(String fileKey) {
    this.fileKey = fileKey;
  }

  public Long getSeq() {
    return seq;
  }

  public void setSeq(Long seq) {
    this.seq = seq;
  }

  public String getResultJson() {
    return resultJson;
  }

  public void setResultJson(String resultJson) {
    this.resultJson = resultJson;
  }
}
