package com.dbmigration.tester.model;

public class TestCaseEntity {

  private String id;
  private Long seq;
  private String payloadJson;
  private String service;
  private String status;
  private Boolean pending;
  private String groupKey;
  private String scanId;
  private String updatedAt;

  public TestCaseEntity() {}

  public TestCaseEntity(
      String id,
      Long seq,
      String payloadJson,
      String service,
      String status,
      Boolean pending,
      String groupKey,
      String scanId,
      String updatedAt) {
    this.id = id;
    this.seq = seq;
    this.payloadJson = payloadJson;
    this.service = service;
    this.status = status;
    this.pending = pending;
    this.groupKey = groupKey;
    this.scanId = scanId;
    this.updatedAt = updatedAt;
  }

  public String getId() {
    return id;
  }

  public void setId(String id) {
    this.id = id;
  }

  public Long getSeq() {
    return seq;
  }

  public void setSeq(Long seq) {
    this.seq = seq;
  }

  public String getPayloadJson() {
    return payloadJson;
  }

  public void setPayloadJson(String payloadJson) {
    this.payloadJson = payloadJson;
  }

  public String getService() {
    return service;
  }

  public void setService(String service) {
    this.service = service;
  }

  public String getStatus() {
    return status;
  }

  public void setStatus(String status) {
    this.status = status;
  }

  public Boolean getPending() {
    return pending;
  }

  public void setPending(Boolean pending) {
    this.pending = pending;
  }

  public String getGroupKey() {
    return groupKey;
  }

  public void setGroupKey(String groupKey) {
    this.groupKey = groupKey;
  }

  public String getScanId() {
    return scanId;
  }

  public void setScanId(String scanId) {
    this.scanId = scanId;
  }

  public String getUpdatedAt() {
    return updatedAt;
  }

  public void setUpdatedAt(String updatedAt) {
    this.updatedAt = updatedAt;
  }
}
