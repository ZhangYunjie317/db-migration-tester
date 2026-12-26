package com.dbmigration.tester.model;

import java.util.Map;

public class McpAuditLogEntity {

  private Long seq;
  private String createdAt;
  private String tool;
  private String status;
  private Boolean ok = Boolean.TRUE;
  private Long ms = 0L;
  private Integer responseChars = 0;
  private Integer rawChars = 0;
  private Integer budgetChars = 0;
  private Integer approxTokens = 0;
  private Boolean truncated = Boolean.FALSE;
  private Boolean fallbackUsed = Boolean.FALSE;
  private Integer omittedItems = 0;
  private Boolean cacheHit;
  private String clientIp;
  private String protocolVersion;
  private String argsSummary;
  private String errorCode;
  private String errorCategory;
  private String errorMessage;

  public McpAuditLogEntity() {}

  public McpAuditLogEntity(
      Long seq,
      String createdAt,
      String tool,
      String status,
      Boolean ok,
      Long ms,
      Integer responseChars,
      Integer rawChars,
      Integer budgetChars,
      Integer approxTokens,
      Boolean truncated,
      Boolean fallbackUsed,
      Integer omittedItems,
      Boolean cacheHit,
      String clientIp,
      String protocolVersion,
      String argsSummary,
      String errorCode,
      String errorCategory,
      String errorMessage) {
    this.seq = seq;
    this.createdAt = createdAt;
    this.tool = tool;
    this.status = status;
    this.ok = ok == null ? Boolean.TRUE : ok;
    this.ms = ms == null ? 0L : ms;
    this.responseChars = responseChars == null ? 0 : responseChars;
    this.rawChars = rawChars == null ? 0 : rawChars;
    this.budgetChars = budgetChars == null ? 0 : budgetChars;
    this.approxTokens = approxTokens == null ? 0 : approxTokens;
    this.truncated = truncated == null ? Boolean.FALSE : truncated;
    this.fallbackUsed = fallbackUsed == null ? Boolean.FALSE : fallbackUsed;
    this.omittedItems = omittedItems == null ? 0 : omittedItems;
    this.cacheHit = cacheHit;
    this.clientIp = clientIp;
    this.protocolVersion = protocolVersion;
    this.argsSummary = argsSummary;
    this.errorCode = errorCode;
    this.errorCategory = errorCategory;
    this.errorMessage = errorMessage;
  }

  public Long getSeq() {
    return seq;
  }

  public void setSeq(Long seq) {
    this.seq = seq;
  }

  public String getCreatedAt() {
    return createdAt;
  }

  public void setCreatedAt(String createdAt) {
    this.createdAt = createdAt;
  }

  public String getTool() {
    return tool;
  }

  public void setTool(String tool) {
    this.tool = tool;
  }

  public String getStatus() {
    return status;
  }

  public void setStatus(String status) {
    this.status = status;
  }

  public Boolean getOk() {
    return ok;
  }

  public void setOk(Boolean ok) {
    this.ok = ok == null ? Boolean.TRUE : ok;
  }

  public Long getMs() {
    return ms;
  }

  public void setMs(Long ms) {
    this.ms = ms == null ? 0L : ms;
  }

  public Integer getResponseChars() {
    return responseChars;
  }

  public void setResponseChars(Integer responseChars) {
    this.responseChars = responseChars == null ? 0 : responseChars;
  }

  public Integer getRawChars() {
    return rawChars;
  }

  public void setRawChars(Integer rawChars) {
    this.rawChars = rawChars == null ? 0 : rawChars;
  }

  public Integer getBudgetChars() {
    return budgetChars;
  }

  public void setBudgetChars(Integer budgetChars) {
    this.budgetChars = budgetChars == null ? 0 : budgetChars;
  }

  public Integer getApproxTokens() {
    return approxTokens;
  }

  public void setApproxTokens(Integer approxTokens) {
    this.approxTokens = approxTokens == null ? 0 : approxTokens;
  }

  public Boolean getTruncated() {
    return truncated;
  }

  public void setTruncated(Boolean truncated) {
    this.truncated = truncated == null ? Boolean.FALSE : truncated;
  }

  public Boolean getFallbackUsed() {
    return fallbackUsed;
  }

  public void setFallbackUsed(Boolean fallbackUsed) {
    this.fallbackUsed = fallbackUsed == null ? Boolean.FALSE : fallbackUsed;
  }

  public Integer getOmittedItems() {
    return omittedItems;
  }

  public void setOmittedItems(Integer omittedItems) {
    this.omittedItems = omittedItems == null ? 0 : omittedItems;
  }

  public Boolean getCacheHit() {
    return cacheHit;
  }

  public void setCacheHit(Boolean cacheHit) {
    this.cacheHit = cacheHit;
  }

  public String getClientIp() {
    return clientIp;
  }

  public void setClientIp(String clientIp) {
    this.clientIp = clientIp;
  }

  public String getProtocolVersion() {
    return protocolVersion;
  }

  public void setProtocolVersion(String protocolVersion) {
    this.protocolVersion = protocolVersion;
  }

  public String getArgsSummary() {
    return argsSummary;
  }

  public void setArgsSummary(String argsSummary) {
    this.argsSummary = argsSummary;
  }

  public String getErrorCode() {
    return errorCode;
  }

  public void setErrorCode(String errorCode) {
    this.errorCode = errorCode;
  }

  public String getErrorCategory() {
    return errorCategory;
  }

  public void setErrorCategory(String errorCategory) {
    this.errorCategory = errorCategory;
  }

  public String getErrorMessage() {
    return errorMessage;
  }

  public void setErrorMessage(String errorMessage) {
    this.errorMessage = errorMessage;
  }

  public static class ToolAggregateStats {
    private String tool;
    private long calls;
    private long okCount;
    private long softFailCount;
    private long errorCount;
    private long truncatedCount;
    private long fallbackCount;
    private long totalResponseChars;
    private long totalTokens;
    private double avgResponseChars;
    private double avgMs;
    private long maxMs;
    private long cacheHits;
    private String lastCalledAt;

    public ToolAggregateStats() {}

    public static ToolAggregateStats fromMap(Map<String, Object> row) {
      ToolAggregateStats stats = new ToolAggregateStats();
      if (row == null) {
        return stats;
      }
      stats.setTool(strVal(row.get("tool")));
      stats.setCalls(longVal(row.get("calls")));
      stats.setOkCount(longVal(row.get("okCount")));
      stats.setSoftFailCount(longVal(row.get("softFailCount")));
      stats.setErrorCount(longVal(row.get("errorCount")));
      stats.setTruncatedCount(longVal(row.get("truncatedCount")));
      stats.setFallbackCount(longVal(row.get("fallbackCount")));
      stats.setTotalResponseChars(longVal(row.get("totalResponseChars")));
      stats.setTotalTokens(longVal(row.get("totalTokens")));
      stats.setAvgResponseChars(doubleVal(row.get("avgResponseChars")));
      stats.setAvgMs(doubleVal(row.get("avgMs")));
      stats.setMaxMs(longVal(row.get("maxMs")));
      stats.setCacheHits(longVal(row.get("cacheHits")));
      stats.setLastCalledAt(strVal(row.get("lastCalledAt")));
      return stats;
    }

    private static String strVal(Object v) {
      return v == null ? "" : String.valueOf(v);
    }

    private static long longVal(Object v) {
      if (v instanceof Number) {
        return ((Number) v).longValue();
      }
      if (v == null) {
        return 0L;
      }
      try {
        return Long.parseLong(String.valueOf(v));
      } catch (Exception e) {
        return 0L;
      }
    }

    private static double doubleVal(Object v) {
      if (v instanceof Number) {
        return ((Number) v).doubleValue();
      }
      if (v == null) {
        return 0.0;
      }
      try {
        return Double.parseDouble(String.valueOf(v));
      } catch (Exception e) {
        return 0.0;
      }
    }

    public String getTool() {
      return tool;
    }

    public void setTool(String tool) {
      this.tool = tool;
    }

    public long getCalls() {
      return calls;
    }

    public void setCalls(long calls) {
      this.calls = calls;
    }

    public long getOkCount() {
      return okCount;
    }

    public void setOkCount(long okCount) {
      this.okCount = okCount;
    }

    public long getSoftFailCount() {
      return softFailCount;
    }

    public void setSoftFailCount(long softFailCount) {
      this.softFailCount = softFailCount;
    }

    public long getErrorCount() {
      return errorCount;
    }

    public void setErrorCount(long errorCount) {
      this.errorCount = errorCount;
    }

    public long getTruncatedCount() {
      return truncatedCount;
    }

    public void setTruncatedCount(long truncatedCount) {
      this.truncatedCount = truncatedCount;
    }

    public long getFallbackCount() {
      return fallbackCount;
    }

    public void setFallbackCount(long fallbackCount) {
      this.fallbackCount = fallbackCount;
    }

    public long getTotalResponseChars() {
      return totalResponseChars;
    }

    public void setTotalResponseChars(long totalResponseChars) {
      this.totalResponseChars = totalResponseChars;
    }

    public long getTotalTokens() {
      return totalTokens;
    }

    public void setTotalTokens(long totalTokens) {
      this.totalTokens = totalTokens;
    }

    public double getAvgResponseChars() {
      return avgResponseChars;
    }

    public void setAvgResponseChars(double avgResponseChars) {
      this.avgResponseChars = avgResponseChars;
    }

    public double getAvgMs() {
      return avgMs;
    }

    public void setAvgMs(double avgMs) {
      this.avgMs = avgMs;
    }

    public long getMaxMs() {
      return maxMs;
    }

    public void setMaxMs(long maxMs) {
      this.maxMs = maxMs;
    }

    public long getCacheHits() {
      return cacheHits;
    }

    public void setCacheHits(long cacheHits) {
      this.cacheHits = cacheHits;
    }

    public String getLastCalledAt() {
      return lastCalledAt;
    }

    public void setLastCalledAt(String lastCalledAt) {
      this.lastCalledAt = lastCalledAt;
    }
  }
}
