package com.dbmigration.tester.model;

public class BatchEntity {

  private String id;
  private Long seq;
  private String name;
  private String note;
  private String timeStr;

  public BatchEntity() {}

  public BatchEntity(String id, Long seq, String name, String note, String timeStr) {
    this.id = id;
    this.seq = seq;
    this.name = name;
    this.note = note;
    this.timeStr = timeStr;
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

  public String getName() {
    return name;
  }

  public void setName(String name) {
    this.name = name;
  }

  public String getNote() {
    return note;
  }

  public void setNote(String note) {
    this.note = note;
  }

  public String getTimeStr() {
    return timeStr;
  }

  public void setTimeStr(String timeStr) {
    this.timeStr = timeStr;
  }
}
