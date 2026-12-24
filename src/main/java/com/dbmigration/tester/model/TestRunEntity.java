package com.dbmigration.tester.model;

public class TestRunEntity {

  private String id;
  private Long seq;
  private String caseId;
  private String batchId;
  private String summaryJson;
  private String detailJson;
  private String createdAt;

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
}
