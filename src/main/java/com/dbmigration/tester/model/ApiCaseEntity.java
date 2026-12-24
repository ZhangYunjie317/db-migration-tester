package com.dbmigration.tester.model;

public class ApiCaseEntity {

  private String id;
  private Long seq;
  private String payloadJson;

  public ApiCaseEntity() {}

  public ApiCaseEntity(String id, Long seq, String payloadJson) {
    this.id = id;
    this.seq = seq;
    this.payloadJson = payloadJson;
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
}
