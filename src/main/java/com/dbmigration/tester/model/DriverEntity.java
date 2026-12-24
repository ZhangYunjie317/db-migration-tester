package com.dbmigration.tester.model;

public class DriverEntity {

  private String id;
  private String name;
  private String driverClass;
  private String fileName;
  private String createdAt;

  public DriverEntity() {}

  public DriverEntity(
      String id, String name, String driverClass, String fileName, String createdAt) {
    this.id = id;
    this.name = name;
    this.driverClass = driverClass;
    this.fileName = fileName;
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

  public String getDriverClass() {
    return driverClass;
  }

  public void setDriverClass(String driverClass) {
    this.driverClass = driverClass;
  }

  public String getFileName() {
    return fileName;
  }

  public void setFileName(String fileName) {
    this.fileName = fileName;
  }

  public String getCreatedAt() {
    return createdAt;
  }

  public void setCreatedAt(String createdAt) {
    this.createdAt = createdAt;
  }
}
