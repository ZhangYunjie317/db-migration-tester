package com.dbmigration.tester.model;

public class McpConfigEntity {

  private Integer id;
  private Boolean enabled;
  private String encryptedToken;
  private String guide;
  private String rulesJson;
  private String auditJson;

  public McpConfigEntity() {}

  public McpConfigEntity(
      Integer id,
      Boolean enabled,
      String encryptedToken,
      String guide,
      String rulesJson,
      String auditJson) {
    this.id = id;
    this.enabled = enabled;
    this.encryptedToken = encryptedToken;
    this.guide = guide;
    this.rulesJson = rulesJson;
    this.auditJson = auditJson;
  }

  public Integer getId() {
    return id;
  }

  public void setId(Integer id) {
    this.id = id;
  }

  public Boolean getEnabled() {
    return enabled;
  }

  public void setEnabled(Boolean enabled) {
    this.enabled = enabled;
  }

  public String getEncryptedToken() {
    return encryptedToken;
  }

  public void setEncryptedToken(String encryptedToken) {
    this.encryptedToken = encryptedToken;
  }

  public String getGuide() {
    return guide;
  }

  public void setGuide(String guide) {
    this.guide = guide;
  }

  public String getRulesJson() {
    return rulesJson;
  }

  public void setRulesJson(String rulesJson) {
    this.rulesJson = rulesJson;
  }

  public String getAuditJson() {
    return auditJson;
  }

  public void setAuditJson(String auditJson) {
    this.auditJson = auditJson;
  }
}
