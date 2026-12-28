package com.dbmigration.tester.config;

import java.nio.file.Path;
import java.nio.file.Paths;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

@Component
@ConfigurationProperties(prefix = "migration")
public class MigrationProperties {

  private String version = "0.10.0";
  private String dataDir = "migration-data";
  private int maxRows = 500;
  private int maxCellChars = 4096;
  private int queryTimeoutSeconds = 30;
  private int sampleTimeoutSeconds = 8;
  private String pdfFont = "";
  private String mcpAllowedOrigins = "";

  public String getVersion() {
    return version;
  }

  public void setVersion(String version) {
    this.version = version;
  }

  public String getDataDir() {
    return dataDir;
  }

  public void setDataDir(String dataDir) {
    this.dataDir = dataDir;
  }

  public int getMaxRows() {
    return maxRows;
  }

  public void setMaxRows(int maxRows) {
    this.maxRows = maxRows;
  }

  public int getMaxCellChars() {
    return maxCellChars;
  }

  public void setMaxCellChars(int maxCellChars) {
    this.maxCellChars = maxCellChars;
  }

  public int getQueryTimeoutSeconds() {
    return queryTimeoutSeconds;
  }

  public void setQueryTimeoutSeconds(int queryTimeoutSeconds) {
    this.queryTimeoutSeconds = queryTimeoutSeconds;
  }

  public int getSampleTimeoutSeconds() {
    return sampleTimeoutSeconds;
  }

  public void setSampleTimeoutSeconds(int sampleTimeoutSeconds) {
    this.sampleTimeoutSeconds = sampleTimeoutSeconds;
  }

  public String getPdfFont() {
    return pdfFont;
  }

  public void setPdfFont(String pdfFont) {
    this.pdfFont = pdfFont;
  }

  public String getMcpAllowedOrigins() {
    return mcpAllowedOrigins;
  }

  public void setMcpAllowedOrigins(String mcpAllowedOrigins) {
    this.mcpAllowedOrigins = mcpAllowedOrigins == null ? "" : mcpAllowedOrigins;
  }

  public Path getRootPath() {
    String dir = (dataDir == null || dataDir.trim().isEmpty()) ? "migration-data" : dataDir.trim();
    return Paths.get(dir).toAbsolutePath().normalize();
  }
}
