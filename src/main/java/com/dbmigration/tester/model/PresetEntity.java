package com.dbmigration.tester.model;

public class PresetEntity {

  private String id;
  private String scope;
  private String paramsJson;

  public PresetEntity() {}

  public PresetEntity(String id, String scope, String paramsJson) {
    this.id = id;
    this.scope = scope;
    this.paramsJson = paramsJson;
  }

  public String getId() {
    return id;
  }

  public void setId(String id) {
    this.id = id;
  }

  public String getScope() {
    return scope;
  }

  public void setScope(String scope) {
    this.scope = scope;
  }

  public String getParamsJson() {
    return paramsJson;
  }

  public void setParamsJson(String paramsJson) {
    this.paramsJson = paramsJson;
  }
}
