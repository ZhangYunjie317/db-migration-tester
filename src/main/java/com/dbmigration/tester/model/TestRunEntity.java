package com.dbmigration.tester.model;

public class TestRunEntity {

  private String id;
  private Long seq;
  private String caseId;
  private String batchId;
  private String summaryJson;
  private String detailJson;
  private String createdAt;
  private String service;
  private String status;
  private Boolean passed;

  public TestRunEntity() {}

  public TestRunEntity(
      String id,
      Long seq,
      String caseId,
      String batchId,
      String summaryJson,
      String detailJson,
      String createdAt) {
    this.id = id;
    this.seq = seq;
    this.caseId = caseId;
    this.batchId = batchId;
    this.summaryJson = summaryJson;
    this.detailJson = detailJson;
    this.createdAt = createdAt;
  }

  public TestRunEntity(
      String id,
      Long seq,
      String caseId,
      String batchId,
      String summaryJson,
      String detailJson,
      String createdAt,
      String service,
      String status,
      Boolean passed) {
    this(id, seq, caseId, batchId, summaryJson, detailJson, createdAt);
    this.service = service;
    this.status = status;
    this.passed = passed;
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

  public String getCaseId() {
    return caseId;
  }

  public void setCaseId(String caseId) {
    this.caseId = caseId;
  }

  public String getBatchId() {
    return batchId;
  }

  public void setBatchId(String batchId) {
    this.batchId = batchId;
  }

  public String getSummaryJson() {
    return summaryJson;
  }

  public void setSummaryJson(String summaryJson) {
    this.summaryJson = summaryJson;
  }

  public String getDetailJson() {
    return detailJson;
  }

  public void setDetailJson(String detailJson) {
    this.detailJson = detailJson;
  }

  public String getCreatedAt() {
    return createdAt;
  }

  public void setCreatedAt(String createdAt) {
    this.createdAt = createdAt;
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

  public Boolean getPassed() {
    return passed;
  }

  public void setPassed(Boolean passed) {
    this.passed = passed;
  }
}
