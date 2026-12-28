package com.dbmigration.tester.model;

public class RepoEntity {

  private String id;
  private String name;
  private String project;
  private String path;
  private String sourceId;
  private String targetId;
  private String createdAt;
  private String apiEnv;
  public String getApiEnv() { return apiEnv; }
  public void setApiEnv(String apiEnv) { this.apiEnv = apiEnv; }

  public RepoEntity() {}

  public RepoEntity(
      String id,
      String name,
      String project,
      String path,
      String sourceId,
      String targetId,
      String createdAt) {
    this.id = id;
    this.name = name;
    this.project = project;
    this.path = path;
    this.sourceId = sourceId;
    this.targetId = targetId;
    this.createdAt = createdAt;
  }

  public String getId() {
    return id;
  }

  public void setId(String id) {
    this.id = id;
  }

  public String getName() {
    return name;
  }

  public void setName(String name) {
    this.name = name;
  }

  public String getProject() {
    return project;
  }

  public void setProject(String project) {
    this.project = project;
  }

  public String getPath() {
    return path;
  }

  public void setPath(String path) {
    this.path = path;
  }

  public String getSourceId() {
    return sourceId;
  }

  public void setSourceId(String sourceId) {
    this.sourceId = sourceId;
  }

  public String getTargetId() {
    return targetId;
  }

  public void setTargetId(String targetId) {
    this.targetId = targetId;
  }

  public String getCreatedAt() {
    return createdAt;
  }

  public void setCreatedAt(String createdAt) {
    this.createdAt = createdAt;
  }
}
