package com.dbmigration.tester.model;

public class DataSourceEntity {

  private String id;
  private String name;
  private String driverId;
  private String role;
  private String schemaName;
  private String url;
  private String username;
  private String encryptedPassword;
  private String createdAt;

  public DataSourceEntity() {}

  public DataSourceEntity(
      String id,
      String name,
      String driverId,
      String role,
      String url,
      String username,
      String encryptedPassword,
      String createdAt) {
    this.id = id;
    this.name = name;
    this.driverId = driverId;
    this.role = role;
    this.url = url;
    this.username = username;
    this.encryptedPassword = encryptedPassword;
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

  public String getDriverId() {
    return driverId;
  }

  public void setDriverId(String driverId) {
    this.driverId = driverId;
  }

  public String getSchemaName() {
    return schemaName;
  }

  public void setSchemaName(String schemaName) {
    this.schemaName = schemaName;
  }

  public String getRole() {
    return role;
  }

  public void setRole(String role) {
    this.role = role;
  }

  public String getUrl() {
    return url;
  }

  public void setUrl(String url) {
    this.url = url;
  }

  public String getUsername() {
    return username;
  }

  public void setUsername(String username) {
    this.username = username;
  }

  public String getEncryptedPassword() {
    return encryptedPassword;
  }

  public void setEncryptedPassword(String encryptedPassword) {
    this.encryptedPassword = encryptedPassword;
  }

  public String getCreatedAt() {
    return createdAt;
  }

  public void setCreatedAt(String createdAt) {
    this.createdAt = createdAt;
  }
}
