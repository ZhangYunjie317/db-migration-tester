package com.dbmigration.tester.model;

public class AsyncTaskEntity {

  private String id;
  private Long epoch;
  private String type;
  private String state;
  private String infoJson;
  private String requestJson;

  public AsyncTaskEntity() {}

  public AsyncTaskEntity(
      String id, Long epoch, String type, String state, String infoJson, String requestJson) {
    this.id = id;
    this.epoch = epoch;
    this.type = type;
    this.state = state;
    this.infoJson = infoJson;
    this.requestJson = requestJson;
  }

  public String getId() {
    return id;
  }

  public void setId(String id) {
    this.id = id;
  }

  public Long getEpoch() {
    return epoch;
  }

  public void setEpoch(Long epoch) {
    this.epoch = epoch;
  }

  public String getType() {
    return type;
  }

  public void setType(String type) {
    this.type = type;
  }

  public String getState() {
    return state;
  }

  public void setState(String state) {
    this.state = state;
  }

  public String getInfoJson() {
    return infoJson;
  }

  public void setInfoJson(String infoJson) {
    this.infoJson = infoJson;
  }

  public String getRequestJson() {
    return requestJson;
  }

  public void setRequestJson(String requestJson) {
    this.requestJson = requestJson;
  }
}
