package com.dbmigration.tester.config;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

@Component
@ConfigurationProperties(prefix = "migration")
public class MigrationProperties {

  private String version = "0.3.1";
  private String dataDir = "migration-data";
  private boolean shared = false;
  private String sharedToken = "";
  private String allowedRoots = "";
  private boolean allowPrivateHttp = true;
  private int maxRows = 500;
  private int maxCellChars = 4096;
  private int queryTimeoutSeconds = 30;
  private int sampleTimeoutSeconds = 8;
  private String pdfFont = "";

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

  public boolean isShared() {
    return shared;
  }

  public void setShared(boolean shared) {
    this.shared = shared;
  }

  public String getSharedToken() {
    return sharedToken;
  }

  public void setSharedToken(String sharedToken) {
    this.sharedToken = sharedToken;
  }

  public String getAllowedRoots() {
    return allowedRoots;
  }

  public void setAllowedRoots(String allowedRoots) {
    this.allowedRoots = allowedRoots;
  }

  public boolean isAllowPrivateHttp() {
    return allowPrivateHttp;
  }

  public void setAllowPrivateHttp(boolean allowPrivateHttp) {
    this.allowPrivateHttp = allowPrivateHttp;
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

  public Path getRootPath() {
    String dir = (dataDir == null || dataDir.trim().isEmpty()) ? "migration-data" : dataDir.trim();
    return Paths.get(dir).toAbsolutePath().normalize();
  }

  public List<Path> getAllowedRootPaths() {
    List<Path> result = new ArrayList<Path>();
    if (allowedRoots == null || allowedRoots.trim().isEmpty()) {
      return result;
    }
    String[] parts = allowedRoots.split(",");
    for (String part : parts) {
      String trimmed = part.trim();
      if (!trimmed.isEmpty()) {
        result.add(Paths.get(trimmed).toAbsolutePath().normalize());
      }
    }
    return result;
  }
}
