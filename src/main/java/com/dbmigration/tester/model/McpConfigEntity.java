package com.dbmigration.tester.model;

public class McpConfigEntity {

  private Integer id;
  private Boolean enabled;
  private String encryptedToken;
  private String guide;
  private String rulesJson;
  private String auditJson;
  private Integer maxResponseChars;
  private Boolean compactCatalog = Boolean.TRUE;
  private String disabledToolsJson = "[]";
  private Integer metaCacheTtlSeconds = 300;
  private Integer auditRetentionCount = 1000;

  public McpConfigEntity() {}

  public McpConfigEntity(
      Integer id,
      Boolean enabled,
      String encryptedToken,
      String guide,
      String rulesJson,
      String auditJson) {
    this(id, enabled, encryptedToken, guide, rulesJson, auditJson, 12000);
  }

  public McpConfigEntity(
      Integer id,
      Boolean enabled,
      String encryptedToken,
      String guide,
      String rulesJson,
      String auditJson,
      Integer maxResponseChars) {
    this(
        id,
        enabled,
        encryptedToken,
        guide,
        rulesJson,
        auditJson,
        maxResponseChars,
        Boolean.TRUE,
        "[]",
        300,
        1000);
  }

  public McpConfigEntity(
      Integer id,
      Boolean enabled,
      String encryptedToken,
      String guide,
      String rulesJson,
      String auditJson,
      Integer maxResponseChars,
      Boolean compactCatalog,
      String disabledToolsJson,
      Integer metaCacheTtlSeconds,
      Integer auditRetentionCount) {
    this.id = id;
    this.enabled = enabled;
    this.encryptedToken = encryptedToken;
    this.guide = guide;
    this.rulesJson = rulesJson;
    this.auditJson = auditJson;
    this.maxResponseChars = maxResponseChars;
    this.compactCatalog = compactCatalog;
    this.disabledToolsJson = disabledToolsJson;
    this.metaCacheTtlSeconds = metaCacheTtlSeconds;
    this.auditRetentionCount = auditRetentionCount;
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

  public Integer getMaxResponseChars() {
    return maxResponseChars;
  }

  public void setMaxResponseChars(Integer maxResponseChars) {
    this.maxResponseChars = maxResponseChars;
  }

  public Boolean getCompactCatalog() {
    return compactCatalog;
  }

  public void setCompactCatalog(Boolean compactCatalog) {
    this.compactCatalog = compactCatalog;
  }

  public String getDisabledToolsJson() {
    return disabledToolsJson;
  }

  public void setDisabledToolsJson(String disabledToolsJson) {
    this.disabledToolsJson = disabledToolsJson;
  }

  public Integer getMetaCacheTtlSeconds() {
    return metaCacheTtlSeconds;
  }

  public void setMetaCacheTtlSeconds(Integer metaCacheTtlSeconds) {
    this.metaCacheTtlSeconds = metaCacheTtlSeconds;
  }

  public Integer getAuditRetentionCount() {
    return auditRetentionCount;
  }

  public void setAuditRetentionCount(Integer auditRetentionCount) {
    this.auditRetentionCount = auditRetentionCount;
  }
}
