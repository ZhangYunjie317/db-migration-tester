package com.dbmigration.tester.mcp;

import static com.dbmigration.tester.util.JsonUtil.arr;
import static com.dbmigration.tester.util.JsonUtil.b;
import static com.dbmigration.tester.util.JsonUtil.jo;
import static com.dbmigration.tester.util.JsonUtil.n;
import static com.dbmigration.tester.util.JsonUtil.obj;
import static com.dbmigration.tester.util.JsonUtil.require;
import static com.dbmigration.tester.util.JsonUtil.s;

import com.dbmigration.tester.engine.MyBatisSqlRenderer;
import com.dbmigration.tester.engine.SqlClassifier;
import com.dbmigration.tester.model.BoundSqlResult;
import com.dbmigration.tester.service.JdbcConnectionManager;
import com.dbmigration.tester.service.JdbcExecutionGuard;
import com.dbmigration.tester.service.StateService;
import com.dbmigration.tester.util.JsonUtil;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLWarning;
import java.sql.Statement;
import java.sql.Time;
import java.sql.Timestamp;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.RejectedExecutionHandler;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

/**
 * MCP 高杠杆工作流核心静态工具模块（供 McpBridgeService 直接委托调用）：
 * 1. buildSqlView: SQL 差异补丁生成器（LCS Unified Diff + 相似度自动回退）
 * 2. analyzeFailedRuns: 失败/差异用例根因聚类诊断引擎（批量预取 + 根因簇聚合）
 * 3. renderAndExplain: 只读 MyBatis 渲染 + 安全 EXPLAIN + 双库兼容参数诊断
 * 4. buildCompactCasesResponse: 列式紧凑列表格式化（省 ~60% Token）
 */
public final class McpWorkflowHelpers {

  private static final int DEFAULT_MAX_SQL_CHARS = 3000;
  private static final int DIFF_CONTEXT_LINES = 2;
  private static final double MIN_DIFF_SIMILARITY = 0.40d;
  private static final int MAX_LCS_CELLS = 250000;
  private static final String TRUNCATED_SUFFIX = "...(truncated)";

  private static final int MAX_ANALYZE_FULL_RUNS = 500;
  private static final int MAX_ANALYZE_SCAN_RUNS_FILTERED = 1500;
  private static final int ANALYZE_FULL_RUN_BATCH_SIZE = 50;
  private static final int DEFAULT_ANALYZE_LIMIT = 20;
  private static final int MAX_ANALYZE_LIMIT = 200;
  private static final int MAX_CLUSTER_SAMPLES = 3;
  private static final int MAX_CLUSTER_TABLES = 8;
  private static final int MAX_SAMPLE_ERROR_CHARS = 300;

  private static final int MAX_RENDERED_SQL_CHARS = 4000;
  private static final int MAX_RENDER_BIND_VALUES = 50;
  private static final int MAX_BIND_CELL_CHARS = 200;
  private static final int MAX_EXPLAIN_LINES = 40;
  private static final int MAX_EXPLAIN_LINE_CHARS = 200;
  private static final int EXPLAIN_QUERY_TIMEOUT_SEC = 15;
  private static final long EXPLAIN_PARALLEL_TIMEOUT_MS = (EXPLAIN_QUERY_TIMEOUT_SEC + 10L) * 1000L;
  private static final Object EXPLAIN_EXECUTOR_LOCK = new Object();
  private static volatile ThreadPoolExecutor explainExecutor;

  private static ThreadPoolExecutor getExplainExecutor() {
    ThreadPoolExecutor pool = explainExecutor;
    if (pool != null && !pool.isShutdown()) {
      return pool;
    }
    synchronized (EXPLAIN_EXECUTOR_LOCK) {
      pool = explainExecutor;
      if (pool == null || pool.isShutdown()) {
        pool = createExplainExecutor();
        explainExecutor = pool;
      }
      return pool;
    }
  }

  public static void shutdown() {
    ThreadPoolExecutor pool;
    synchronized (EXPLAIN_EXECUTOR_LOCK) {
      pool = explainExecutor;
      explainExecutor = null;
    }
    if (pool != null) {
      pool.shutdown();
      try {
        if (!pool.awaitTermination(2L, TimeUnit.SECONDS)) {
          pool.shutdownNow();
        }
      } catch (InterruptedException ie) {
        Thread.currentThread().interrupt();
        pool.shutdownNow();
      }
    }
  }

  private static final int EXPLAIN_POOL_THREADS = 8;
  private static final int EXPLAIN_QUEUE_CAPACITY = 64;

  private static ThreadPoolExecutor createExplainExecutor() {
    final AtomicInteger seq = new AtomicInteger(1);
    ThreadPoolExecutor pool =
        new ThreadPoolExecutor(
            EXPLAIN_POOL_THREADS,
            EXPLAIN_POOL_THREADS,
            60L,
            TimeUnit.SECONDS,
            new ArrayBlockingQueue<Runnable>(EXPLAIN_QUEUE_CAPACITY),
            new ThreadFactory() {
              @Override
              public Thread newThread(Runnable r) {
                Thread t = new Thread(r, "dmt-mcp-explain-" + seq.getAndIncrement());
                t.setDaemon(true);
                return t;
              }
            },
            new RejectedExecutionHandler() {
              @Override
              public void rejectedExecution(Runnable r, ThreadPoolExecutor executor) {
                throw new RejectedExecutionException("EXPLAIN 诊断并发队列已满，请降低并发后重试");
              }
            });
    pool.allowCoreThreadTimeOut(true);
    return pool;
  }

  static JsonObject getPoolMetrics() {
    ThreadPoolExecutor pool = explainExecutor;
    if (pool == null) {
      return jo(
          "name", "mcp-explain",
          "active", 0,
          "poolSize", 0,
          "maxPoolSize", EXPLAIN_POOL_THREADS,
          "queueSize", 0,
          "queueCapacity", EXPLAIN_QUEUE_CAPACITY);
    }
    int qSize = pool.getQueue() == null ? 0 : pool.getQueue().size();
    return jo(
        "name", "mcp-explain",
        "active", pool.getActiveCount(),
        "poolSize", pool.getPoolSize(),
        "maxPoolSize", pool.getMaximumPoolSize(),
        "queueSize", qSize,
        "queueCapacity", EXPLAIN_QUEUE_CAPACITY);
  }

  private static final Pattern ISO_DATE_PATTERN =
      Pattern.compile("^\\d{4}-\\d{2}-\\d{2}(?:[ T]\\d{2}:\\d{2}:\\d{2}(?:\\.\\d{1,9})?)?$");
  private static final Pattern ISO_TIMESTAMP_PATTERN =
      Pattern.compile(
          "^\\d{4}-\\d{2}-\\d{2}(?:[ T]\\d{2}:\\d{2}:\\d{2}(?:\\.\\d{1,9})?)?[Zz]?$");

  private static final String[] COMPACT_CASE_COLUMNS =
      new String[] {"id", "name", "service", "kind", "status", "pending", "paramCount"};

  private McpWorkflowHelpers() {}

  // =========================================================================
  // 1. SQL 差异补丁生成器（供 get_case_detail(sqlView="diff")）
  // =========================================================================

  /**
   * 按指定视图模式生成 SQL 视图：
   * - diff（默认）：完全相等仅输出一份 sql；一方为空或行相似度 < 40% 回退 full；其余输出带 2 行上下文的 Unified Diff
   * - full / old / new / none：按需返回对应脚本文本
   */
  public static JsonObject buildSqlView(
      String oldScript, String newScript, String sqlView, int maxSqlChars) {
    String view =
        (sqlView == null || sqlView.trim().isEmpty())
            ? "diff"
            : sqlView.trim().toLowerCase(Locale.ROOT);
    require(
        "diff".equals(view)
            || "full".equals(view)
            || "old".equals(view)
            || "new".equals(view)
            || "none".equals(view),
        "sqlView 仅支持 diff/full/old/new/none");

    int cap = maxSqlChars > 0 ? maxSqlChars : DEFAULT_MAX_SQL_CHARS;
    String oldRaw = oldScript == null ? "" : oldScript;
    String newRaw = newScript == null ? "" : newScript;
    String normOld = normalizeLineEndings(oldRaw);
    String normNew = normalizeLineEndings(newRaw);
    boolean identical = normOld.equals(normNew);

    JsonObject out = new JsonObject();
    if ("none".equals(view)) {
      out.addProperty("sqlView", "none");
      out.addProperty("scriptsIdentical", identical);
      return out;
    }

    if ("old".equals(view)) {
      String o = truncateSql(oldRaw, cap);
      out.addProperty("sqlView", "old");
      out.addProperty("oldScript", o);
      if (o.length() != oldRaw.length()) {
        out.addProperty("sqlTruncated", true);
      }
      return out;
    }

    if ("new".equals(view)) {
      String nStr = truncateSql(newRaw, cap);
      out.addProperty("sqlView", "new");
      out.addProperty("newScript", nStr);
      if (nStr.length() != newRaw.length()) {
        out.addProperty("sqlTruncated", true);
      }
      return out;
    }

    if ("full".equals(view)) {
      return buildFullSqlView(oldRaw, newRaw, identical, cap);
    }

    // sqlView == "diff"
    if (identical) {
      String single = truncateSql(newRaw, cap);
      out.addProperty("sqlView", "diff");
      out.addProperty("scriptsIdentical", true);
      out.addProperty("sql", single);
      if (single.length() != newRaw.length()) {
        out.addProperty("sqlTruncated", true);
      }
      if (oldRaw.length() > 0) {
        out.addProperty("savedChars", Math.max(0, (oldRaw.length() + newRaw.length()) - single.length()));
      }
      return out;
    }

    if (normOld.trim().isEmpty() || normNew.trim().isEmpty()) {
      return buildFullSqlView(oldRaw, newRaw, false, cap);
    }

    String[] oldLines = normOld.split("\n", -1);
    String[] newLines = normNew.split("\n", -1);
    int m = oldLines.length;
    int nLen = newLines.length;

    // Trim shared prefix and suffix first to shrink LCS DP dramatically
    int prefix = 0;
    int minLen = Math.min(m, nLen);
    while (prefix < minLen && oldLines[prefix].equals(newLines[prefix])) {
      prefix++;
    }
    int suffix = 0;
    while (suffix < (minLen - prefix)
        && oldLines[m - 1 - suffix].equals(newLines[nLen - 1 - suffix])) {
      suffix++;
    }

    int oldMidLen = m - prefix - suffix;
    int newMidLen = nLen - prefix - suffix;
    long midCells = (long) oldMidLen * (long) newMidLen;

    List<DiffOp> ops;
    int matchedLines;
    if (midCells <= MAX_LCS_CELLS) {
      int[][] dp = computeLcsMatrix(oldLines, prefix, oldMidLen, newLines, prefix, newMidLen);
      matchedLines = prefix + dp[0][0] + suffix;
      double similarity = (double) matchedLines / (double) Math.max(1, Math.max(m, nLen));
      if (similarity < MIN_DIFF_SIMILARITY) {
        return buildFullSqlView(oldRaw, newRaw, false, cap);
      }
      ops = buildEditOpsFromLcs(oldLines, newLines, prefix, suffix, oldMidLen, newMidLen, dp);
    } else {
      int approxMidMatches = estimateMultisetMatches(oldLines, prefix, oldMidLen, newLines, prefix, newMidLen);
      matchedLines = prefix + approxMidMatches + suffix;
      double similarity = (double) matchedLines / (double) Math.max(1, Math.max(m, nLen));
      if (similarity < MIN_DIFF_SIMILARITY) {
        return buildFullSqlView(oldRaw, newRaw, false, cap);
      }
      ops = buildCoarseEditOps(oldLines, newLines, prefix, suffix, oldMidLen, newMidLen);
    }

    int changedLines = 0;
    for (int i = 0; i < ops.size(); i++) {
      if (ops.get(i).type != ' ') {
        changedLines++;
      }
    }

    String rawDiff = formatUnifiedDiff(ops, DIFF_CONTEXT_LINES);
    String finalDiff = truncateSql(rawDiff, cap);
    int savedChars = Math.max(0, (oldRaw.length() + newRaw.length()) - finalDiff.length());

    out.addProperty("sqlView", "diff");
    out.addProperty("scriptsIdentical", false);
    out.addProperty("sqlDiff", finalDiff);
    out.addProperty("oldLines", m);
    out.addProperty("newLines", nLen);
    out.addProperty("changedLines", changedLines);
    out.addProperty("savedChars", savedChars);
    if (finalDiff.length() != rawDiff.length()) {
      out.addProperty("sqlTruncated", true);
    }
    return out;
  }

  private static JsonObject buildFullSqlView(
      String oldRaw, String newRaw, boolean identical, int cap) {
    JsonObject out = new JsonObject();
    String o = truncateSql(oldRaw, cap);
    String nStr = truncateSql(newRaw, cap);
    out.addProperty("sqlView", "full");
    out.addProperty("scriptsIdentical", identical);
    out.addProperty("oldScript", o);
    out.addProperty("newScript", nStr);
    if (o.length() != oldRaw.length() || nStr.length() != newRaw.length()) {
      out.addProperty("sqlTruncated", true);
    }
    return out;
  }

  private static int[][] computeLcsMatrix(
      String[] oldLines,
      int oldStart,
      int oldLen,
      String[] newLines,
      int newStart,
      int newLen) {
    int[][] dp = new int[oldLen + 1][newLen + 1];
    for (int i = oldLen - 1; i >= 0; i--) {
      String ol = oldLines[oldStart + i];
      int[] row = dp[i];
      int[] nextRow = dp[i + 1];
      for (int j = newLen - 1; j >= 0; j--) {
        if (ol.equals(newLines[newStart + j])) {
          row[j] = nextRow[j + 1] + 1;
        } else {
          row[j] = nextRow[j] >= row[j + 1] ? nextRow[j] : row[j + 1];
        }
      }
    }
    return dp;
  }

  private static List<DiffOp> buildEditOpsFromLcs(
      String[] oldLines,
      String[] newLines,
      int prefix,
      int suffix,
      int oldMidLen,
      int newMidLen,
      int[][] dp) {
    List<DiffOp> ops = new ArrayList<DiffOp>(oldLines.length + newLines.length);
    for (int p = 0; p < prefix; p++) {
      ops.add(new DiffOp(' ', p + 1, p + 1, oldLines[p]));
    }
    int i = 0;
    int j = 0;
    while (i < oldMidLen && j < newMidLen) {
      int oldIdx = prefix + i;
      int newIdx = prefix + j;
      if (oldLines[oldIdx].equals(newLines[newIdx])) {
        ops.add(new DiffOp(' ', oldIdx + 1, newIdx + 1, oldLines[oldIdx]));
        i++;
        j++;
      } else if (dp[i + 1][j] >= dp[i][j + 1]) {
        ops.add(new DiffOp('-', oldIdx + 1, newIdx + 1, oldLines[oldIdx]));
        i++;
      } else {
        ops.add(new DiffOp('+', oldIdx + 1, newIdx + 1, newLines[newIdx]));
        j++;
      }
    }
    while (i < oldMidLen) {
      int oldIdx = prefix + i;
      ops.add(new DiffOp('-', oldIdx + 1, prefix + j + 1, oldLines[oldIdx]));
      i++;
    }
    while (j < newMidLen) {
      int newIdx = prefix + j;
      ops.add(new DiffOp('+', prefix + i + 1, newIdx + 1, newLines[newIdx]));
      j++;
    }
    int oldSuffixStart = oldLines.length - suffix;
    int newSuffixStart = newLines.length - suffix;
    for (int k = 0; k < suffix; k++) {
      ops.add(
          new DiffOp(
              ' ', oldSuffixStart + k + 1, newSuffixStart + k + 1, oldLines[oldSuffixStart + k]));
    }
    return ops;
  }

  private static List<DiffOp> buildCoarseEditOps(
      String[] oldLines,
      String[] newLines,
      int prefix,
      int suffix,
      int oldMidLen,
      int newMidLen) {
    List<DiffOp> ops = new ArrayList<DiffOp>(oldLines.length + newLines.length);
    for (int p = 0; p < prefix; p++) {
      ops.add(new DiffOp(' ', p + 1, p + 1, oldLines[p]));
    }
    for (int i = 0; i < oldMidLen; i++) {
      int oldIdx = prefix + i;
      ops.add(new DiffOp('-', oldIdx + 1, prefix + 1, oldLines[oldIdx]));
    }
    for (int j = 0; j < newMidLen; j++) {
      int newIdx = prefix + j;
      ops.add(new DiffOp('+', prefix + oldMidLen + 1, newIdx + 1, newLines[newIdx]));
    }
    int oldSuffixStart = oldLines.length - suffix;
    int newSuffixStart = newLines.length - suffix;
    for (int k = 0; k < suffix; k++) {
      ops.add(
          new DiffOp(
              ' ', oldSuffixStart + k + 1, newSuffixStart + k + 1, oldLines[oldSuffixStart + k]));
    }
    return ops;
  }

  private static int estimateMultisetMatches(
      String[] oldLines,
      int oldStart,
      int oldLen,
      String[] newLines,
      int newStart,
      int newLen) {
    Map<String, Integer> freq = new HashMap<String, Integer>(Math.min(oldLen * 2, 1024));
    for (int i = 0; i < oldLen; i++) {
      String line = oldLines[oldStart + i];
      Integer c = freq.get(line);
      freq.put(line, c == null ? Integer.valueOf(1) : Integer.valueOf(c.intValue() + 1));
    }
    int matches = 0;
    for (int j = 0; j < newLen; j++) {
      String line = newLines[newStart + j];
      Integer c = freq.get(line);
      if (c != null && c.intValue() > 0) {
        matches++;
        freq.put(line, Integer.valueOf(c.intValue() - 1));
      }
    }
    return matches;
  }

  private static String formatUnifiedDiff(List<DiffOp> ops, int contextLines) {
    if (ops.isEmpty()) {
      return "";
    }
    List<int[]> ranges = new ArrayList<int[]>();
    int total = ops.size();
    for (int idx = 0; idx < total; idx++) {
      if (ops.get(idx).type != ' ') {
        int lo = Math.max(0, idx - contextLines);
        int hi = Math.min(total - 1, idx + contextLines);
        if (!ranges.isEmpty() && lo <= ranges.get(ranges.size() - 1)[1] + 1) {
          int[] prev = ranges.get(ranges.size() - 1);
          if (hi > prev[1]) {
            prev[1] = hi;
          }
        } else {
          ranges.add(new int[] {lo, hi});
        }
      }
    }
    if (ranges.isEmpty()) {
      return "";
    }

    StringBuilder sb = new StringBuilder();
    for (int r = 0; r < ranges.size(); r++) {
      int[] range = ranges.get(r);
      int start = range[0];
      int end = range[1];
      int oldStart = -1;
      int newStart = -1;
      int oldCount = 0;
      int newCount = 0;
      for (int k = start; k <= end; k++) {
        DiffOp op = ops.get(k);
        if (op.type == ' ' || op.type == '-') {
          if (oldStart < 0) {
            oldStart = op.oldLineNo;
          }
          oldCount++;
        }
        if (op.type == ' ' || op.type == '+') {
          if (newStart < 0) {
            newStart = op.newLineNo;
          }
          newCount++;
        }
      }
      if (oldStart < 0) {
        oldStart = Math.max(0, ops.get(start).oldLineNo - 1);
      }
      if (newStart < 0) {
        newStart = Math.max(0, ops.get(start).newLineNo - 1);
      }
      if (sb.length() > 0) {
        sb.append('\n');
      }
      sb.append("@@ -")
          .append(oldStart)
          .append(',')
          .append(oldCount)
          .append(" +")
          .append(newStart)
          .append(',')
          .append(newCount)
          .append(" @@");
      for (int k = start; k <= end; k++) {
        DiffOp op = ops.get(k);
        sb.append('\n').append(op.type).append(op.text);
      }
    }
    return sb.toString();
  }

  private static String normalizeLineEndings(String text) {
    if (text == null || text.isEmpty()) {
      return "";
    }
    return text.replace("\r\n", "\n").replace('\r', '\n');
  }

  private static String truncateSql(String text, int maxChars) {
    if (text == null) {
      return "";
    }
    if (maxChars <= 0 || text.length() <= maxChars) {
      return text;
    }
    if (maxChars <= TRUNCATED_SUFFIX.length()) {
      return text.substring(0, maxChars);
    }
    return text.substring(0, maxChars - TRUNCATED_SUFFIX.length()) + TRUNCATED_SUFFIX;
  }

  private static final class DiffOp {
    final char type;
    final int oldLineNo;
    final int newLineNo;
    final String text;

    DiffOp(char type, int oldLineNo, int newLineNo, String text) {
      this.type = type;
      this.oldLineNo = oldLineNo;
      this.newLineNo = newLineNo;
      this.text = text;
    }
  }

  // =========================================================================
  // 2. 失败用例根因聚类诊断引擎（供 analyze_failed_cases）
  // =========================================================================

  /**
   * 判定执行状态是否为通过态（包含“空结果一致”，彻底修复误报为失败问题）。
   */
  public static boolean isPassStatus(String status) {
    return "执行通过".equals(status)
        || "测试通过".equals(status)
        || "响应一致".equals(status)
        || "空结果一致".equals(status);
  }

  /**
   * 失败/差异运行记录批量加载与根因聚类引擎：
   * - 放行通过态：执行通过 / 测试通过 / 响应一致 / 空结果一致
   * - 一次性调用 stateService.getFullRunMapByIds 批量预取完整详情（上限 500 条），消除 N+1 CLOB 读取
   * - 首部固定先放 totalFailed / clusterCount / summaryByCategory，确保预算裁剪绝不先砍摘要
   */
  public static JsonObject analyzeFailedRuns(
      List<JsonObject> runSummaries,
      StateService stateService,
      String serviceFilter,
      String batchIdFilter,
      String categoryFilter,
      String errorCodeFilter,
      String failedSideFilter,
      String tableFilter,
      String keywordFilter,
      String view,
      boolean summaryOnly,
      int limit,
      int offset) {
    String resolvedView =
        (view == null || view.trim().isEmpty()) ? "clusters" : view.trim().toLowerCase(Locale.ROOT);
    require("clusters".equals(resolvedView) || "items".equals(resolvedView), "view 仅支持 clusters/items");

    int safeLimit = limit <= 0 ? DEFAULT_ANALYZE_LIMIT : Math.min(limit, MAX_ANALYZE_LIMIT);
    int safeOffset = Math.max(0, offset);

    String svcLower = trimLower(serviceFilter);
    String batchTrim = trimOrEmpty(batchIdFilter);
    String catLower = trimLower(categoryFilter);
    String codeUpper = trimUpper(errorCodeFilter);
    String sideLower = trimLower(failedSideFilter);
    String tableUpper = trimUpper(tableFilter);
    String kwLower = trimLower(keywordFilter);

    List<JsonObject> sourceList =
        runSummaries == null ? Collections.<JsonObject>emptyList() : runSummaries;
    List<JsonObject> matchedFailed = new ArrayList<JsonObject>();
    for (int i = 0; i < sourceList.size(); i++) {
      JsonObject run = sourceList.get(i);
      if (run == null) {
        continue;
      }
      if (!svcLower.isEmpty() && !s(run, "service").toLowerCase(Locale.ROOT).contains(svcLower)) {
        continue;
      }
      if (!batchTrim.isEmpty() && !batchTrim.equals(s(run, "batch").trim())) {
        continue;
      }
      String status = s(run, "status");
      String diff = s(run, "difference");
      String rawErr = !s(run, "error").isEmpty() ? s(run, "error") : s(run, "brief");
      if (isPassStatus(status) && rawErr.isEmpty() && McpSanitizer.isPassDifference(diff)) {
        continue;
      }
      if (!sideLower.isEmpty()) {
        String summarySide = extractSummaryKnownSide(run);
        if (!summarySide.isEmpty() && !matchesFailedSide(summarySide, sideLower)) {
          continue;
        }
      }
      if (!codeUpper.isEmpty() && !rawErr.isEmpty()) {
        String knownCode = McpSanitizer.extractErrorCode(rawErr);
        if ((knownCode.startsWith("ORA-")
                || knownCode.startsWith("GAUSS-")
                || knownCode.startsWith("OG-")
                || knownCode.startsWith("PLS-"))
            && !knownCode.toUpperCase(Locale.ROOT).contains(codeUpper)) {
          continue;
        }
      }
      matchedFailed.add(run);
    }

    boolean hasDetailedFilter =
        !catLower.isEmpty()
            || !codeUpper.isEmpty()
            || !sideLower.isEmpty()
            || !tableUpper.isEmpty()
            || !kwLower.isEmpty();
    int maxScanCap = hasDetailedFilter ? MAX_ANALYZE_SCAN_RUNS_FILTERED : MAX_ANALYZE_FULL_RUNS;
    int scanLimit = Math.min(matchedFailed.size(), maxScanCap);

    Map<String, Integer> categoryCounts = new LinkedHashMap<String, Integer>();
    List<EnrichedFailure> enrichedList =
        new ArrayList<EnrichedFailure>(Math.min(scanLimit, MAX_ANALYZE_FULL_RUNS));

    int scannedCount = 0;
    for (int batchStart = 0;
        batchStart < scanLimit && enrichedList.size() < MAX_ANALYZE_FULL_RUNS;
        batchStart += ANALYZE_FULL_RUN_BATCH_SIZE) {
      int batchEnd = Math.min(batchStart + ANALYZE_FULL_RUN_BATCH_SIZE, scanLimit);
      List<String> batchIds = new ArrayList<String>(batchEnd - batchStart);
      for (int i = batchStart; i < batchEnd; i++) {
        JsonObject summary = matchedFailed.get(i);
        boolean alreadyFull =
            summary.has("oracle")
                || summary.has("gauss")
                || summary.has("old")
                || summary.has("new");
        // For summaryOnly=true without table/keyword detail filters, error runs that already carry
        // error text and known failed side in summary_json need zero detail_json CLOB reads.
        boolean canSkipClobForSummaryOnly = false;
        if (summaryOnly && tableUpper.isEmpty() && kwLower.isEmpty() && !alreadyFull) {
          String stType = s(summary, "type");
          String sumErr = !s(summary, "error").isEmpty() ? s(summary, "error") : s(summary, "brief");
          String knownSide = extractSummaryKnownSide(summary);
          if (!"HTTP".equalsIgnoreCase(stType) && !sumErr.isEmpty() && !knownSide.isEmpty()) {
            canSkipClobForSummaryOnly = true;
          }
        }
        String rid = s(summary, "id").trim();
        if (!alreadyFull && !canSkipClobForSummaryOnly && !rid.isEmpty()) {
          batchIds.add(rid);
        }
      }

      Map<String, JsonObject> fullRunMap = Collections.emptyMap();
      if (stateService != null && !batchIds.isEmpty()) {
        Map<String, JsonObject> loaded = stateService.getFullRunMapByIds(batchIds);
        if (loaded != null) {
          fullRunMap = loaded;
        }
      }

      for (int i = batchStart; i < batchEnd && enrichedList.size() < MAX_ANALYZE_FULL_RUNS; i++) {
        scannedCount++;
        JsonObject summary = matchedFailed.get(i);
        String rid = s(summary, "id").trim();
        JsonObject fullRun = rid.isEmpty() ? null : fullRunMap.get(rid);
        JsonObject detailSource = (fullRun != null && fullRun.size() > 0) ? fullRun : summary;

        JsonObject compact = McpSanitizer.compactWithFullRun(summary, fullRun, true);
        String category = s(compact, "category").trim();
        if (category.isEmpty()) {
          category = "其他异常";
          compact.addProperty("category", category);
        }

        String failedSide = s(compact, "failedSide").trim();
        if (failedSide.isEmpty() && !s(detailSource, "side").trim().isEmpty()) {
          failedSide = s(detailSource, "side").trim();
          compact.addProperty("failedSide", failedSide);
        }

        String sanitizedError = s(compact, "sanitizedError").trim();
        String errorCode = s(compact, "errorCode").trim();
        if (errorCode.isEmpty() && !sanitizedError.isEmpty()) {
          errorCode = McpSanitizer.extractErrorCode(sanitizedError);
          if (!errorCode.isEmpty()) {
            compact.addProperty("errorCode", errorCode);
          }
        }
        String fingerprint =
            sanitizedError.isEmpty() ? "" : McpSanitizer.normalizeErrorFingerprint(sanitizedError);
        String diffSubtype = resolveDiffSubtype(compact, detailSource);
        List<String> tables = extractTablesFromRun(detailSource);

        if (!catLower.isEmpty() && !category.toLowerCase(Locale.ROOT).contains(catLower)) {
          continue;
        }
        if (!codeUpper.isEmpty() && !errorCode.toUpperCase(Locale.ROOT).contains(codeUpper)) {
          continue;
        }
        if (!sideLower.isEmpty() && !matchesFailedSide(failedSide, sideLower)) {
          continue;
        }
        if (!tableUpper.isEmpty() && !matchesTableFilter(tables, tableUpper)) {
          continue;
        }
        if (!kwLower.isEmpty()
            && !matchesKeywordFilter(compact, sanitizedError, errorCode, category, tables, kwLower)) {
          continue;
        }

        Integer prevCount = categoryCounts.get(category);
        categoryCounts.put(
            category,
            prevCount == null ? Integer.valueOf(1) : Integer.valueOf(prevCount.intValue() + 1));
        enrichedList.add(
            new EnrichedFailure(
                compact,
                category,
                failedSide,
                errorCode,
                sanitizedError,
                fingerprint,
                diffSubtype,
                tables));
      }
    }

    Map<String, ClusterAccumulator> clusterMap = new LinkedHashMap<String, ClusterAccumulator>();
    for (int i = 0; i < enrichedList.size(); i++) {
      EnrichedFailure ef = enrichedList.get(i);
      String key = buildClusterKey(ef);
      ClusterAccumulator acc = clusterMap.get(key);
      if (acc == null) {
        acc = new ClusterAccumulator(ef);
        clusterMap.put(key, acc);
      }
      acc.add(ef);
    }

    List<ClusterAccumulator> sortedClusters =
        new ArrayList<ClusterAccumulator>(clusterMap.values());
    Collections.sort(
        sortedClusters,
        new Comparator<ClusterAccumulator>() {
          @Override
          public int compare(ClusterAccumulator a, ClusterAccumulator b) {
            return Integer.compare(b.count, a.count);
          }
        });

    // Sort summaryByCategory by descending count for quick 128k triage
    List<Map.Entry<String, Integer>> catEntries =
        new ArrayList<Map.Entry<String, Integer>>(categoryCounts.entrySet());
    Collections.sort(
        catEntries,
        new Comparator<Map.Entry<String, Integer>>() {
          @Override
          public int compare(Map.Entry<String, Integer> a, Map.Entry<String, Integer> b) {
            return Integer.compare(b.getValue().intValue(), a.getValue().intValue());
          }
        });
    JsonObject summaryByCategory = new JsonObject();
    for (int i = 0; i < catEntries.size(); i++) {
      Map.Entry<String, Integer> entry = catEntries.get(i);
      summaryByCategory.addProperty(entry.getKey(), entry.getValue().intValue());
    }

    // Place totalFailed, clusterCount, summaryByCategory FIRST so budget guard never drops summary!
    JsonObject out = new JsonObject();
    out.addProperty("totalFailed", enrichedList.size());
    out.addProperty("clusterCount", sortedClusters.size());
    out.add("summaryByCategory", summaryByCategory);
    if (matchedFailed.size() > scannedCount) {
      out.addProperty("analyzedCap", scannedCount);
      out.addProperty("rawFailedCount", matchedFailed.size());
    }

    if (summaryOnly) {
      out.addProperty("summaryOnly", true);
      out.addProperty(
          "nextHint",
          enrichedList.isEmpty()
              ? "没有匹配的失败/差异记录。可用 get_test_results 查看运行历史"
              : "共命中 "
                  + enrichedList.size()
                  + " 条失败/差异记录（聚合为 "
                  + sortedClusters.size()
                  + " 个根因簇）；传 summaryOnly=false 查看 Top 根因簇");
      return out;
    }

    if ("items".equals(resolvedView)) {
      int total = enrichedList.size();
      int from = Math.min(safeOffset, total);
      int to = Math.min(from + safeLimit, total);
      JsonArray itemsArr = new JsonArray();
      for (int i = from; i < to; i++) {
        itemsArr.add(enrichedList.get(i).compact);
      }
      out.addProperty("view", "items");
      out.addProperty("total", total);
      out.addProperty("offset", from);
      out.addProperty("limit", safeLimit);
      out.addProperty("returnedCount", itemsArr.size());
      out.addProperty("hasMore", to < total);
      out.add("items", itemsArr);
      out.addProperty(
          "nextHint",
          total == 0
              ? "没有匹配的失败/差异记录。可用 get_test_results 查看运行历史"
              : "对目标 caseId 调 get_case_detail(sqlView='diff', includeMeta=true) 定位差异，或切 view='clusters' 按根因聚类");
      return out;
    }

    int totalClusters = sortedClusters.size();
    int from = Math.min(safeOffset, totalClusters);
    int to = Math.min(from + safeLimit, totalClusters);
    JsonArray clustersArr = new JsonArray();
    for (int i = from; i < to; i++) {
      clustersArr.add(sortedClusters.get(i).toJson("C" + (i + 1)));
    }
    out.addProperty("view", "clusters");
    out.addProperty("total", totalClusters);
    out.addProperty("offset", from);
    out.addProperty("limit", safeLimit);
    out.addProperty("returnedCount", clustersArr.size());
    out.addProperty("hasMore", to < totalClusters);
    out.add("clusters", clustersArr);
    out.addProperty(
        "nextHint",
        totalClusters == 0
            ? "没有匹配的失败/差异记录。可用 get_test_results 查看运行历史"
            : "按 count 降序优先处理 Top 根因簇：对 sampleCaseIds[0] 调 get_case_detail(sqlView='diff', includeMeta=true)，或传 view='items' 看逐条明细");
    return out;
  }

  private static String resolveDiffSubtype(JsonObject compact, JsonObject detailSource) {
    if ("HTTP".equalsIgnoreCase(s(compact, "type"))
        || "HTTP".equalsIgnoreCase(s(detailSource, "type"))
        || "响应差异".equals(s(compact, "status"))
        || "相同错误响应，待确认".equals(s(compact, "status"))) {
      return "httpDiff";
    }
    JsonObject comparison = obj(detailSource, "comparison");
    if (b(compact, "emptyNullOnly") || b(comparison, "emptyNullOnly")) {
      return "emptyNullOnly";
    }
    if (b(compact, "midnightTimeOnly") || b(comparison, "midnightTimeOnly")) {
      return "midnightTimeOnly";
    }
    String status = s(compact, "status");
    String diff = s(compact, "difference");
    String diffHint = s(compact, "diffHint");
    if ((comparison.has("structureEqual") && !b(comparison, "structureEqual"))
        || status.contains("结构")
        || diff.contains("结构")
        || diffHint.contains("列结构")
        || diffHint.contains("列顺序")) {
      return "structureDiff";
    }
    JsonObject alignment = obj(detailSource, "alignment");
    boolean rowOrderOnly =
        diffHint.contains("仅返回行顺序不同")
            || (alignment.has("pairs")
                && n(alignment, "diffs", 0) == 0
                && comparison.has("rowsEqual")
                && !b(comparison, "rowsEqual")
                && (!comparison.has("countEqual") || b(comparison, "countEqual"))
                && (!comparison.has("structureEqual") || b(comparison, "structureEqual")));
    if (rowOrderOnly) {
      return "rowOrderOnly";
    }
    return "valueDiff";
  }

  private static List<String> extractTablesFromRun(JsonObject detailSource) {
    if (detailSource == null || detailSource.size() == 0) {
      return Collections.emptyList();
    }
    String oldSql = s(obj(detailSource, "old"), "sql");
    String newSql = s(obj(detailSource, "new"), "sql");
    if (oldSql.isEmpty()) {
      oldSql = s(detailSource, "oldScript");
    }
    if (newSql.isEmpty()) {
      newSql = s(detailSource, "newScript");
    }
    if (oldSql.isEmpty() && newSql.isEmpty()) {
      return Collections.emptyList();
    }
    return McpMetadataInspector.extractTables(oldSql, newSql);
  }

  private static String extractSummaryKnownSide(JsonObject run) {
    if (run == null) {
      return "";
    }
    String explicit = s(run, "failedSide").trim();
    if (!explicit.isEmpty()) {
      return explicit;
    }
    String side = s(run, "side").trim();
    if (!side.isEmpty()) {
      return side;
    }
    String brief = s(run, "brief").trim();
    if (brief.startsWith("Oracle · ")) {
      return "Oracle";
    }
    if (brief.startsWith("GaussDB · ")) {
      return "GaussDB";
    }
    if (brief.startsWith("Oracle / GaussDB · ")) {
      return "Oracle / GaussDB";
    }
    return "";
  }

  private static boolean matchesFailedSide(String failedSide, String filterLower) {
    String sideLower = failedSide == null ? "" : failedSide.toLowerCase(Locale.ROOT);
    if (sideLower.contains(filterLower)) {
      return true;
    }
    if ("source".equals(filterLower) && sideLower.contains("oracle")) {
      return true;
    }
    if ("target".equals(filterLower) && sideLower.contains("gauss")) {
      return true;
    }
    return false;
  }

  private static boolean matchesTableFilter(List<String> tables, String wantUpper) {
    for (int i = 0; i < tables.size(); i++) {
      String t = tables.get(i);
      if (t != null && t.toUpperCase(Locale.ROOT).contains(wantUpper)) {
        return true;
      }
    }
    return false;
  }

  private static boolean matchesKeywordFilter(
      JsonObject compact,
      String sanitizedError,
      String errorCode,
      String category,
      List<String> tables,
      String kwLower) {
    if (s(compact, "name").toLowerCase(Locale.ROOT).contains(kwLower)
        || s(compact, "caseId").toLowerCase(Locale.ROOT).contains(kwLower)
        || s(compact, "service").toLowerCase(Locale.ROOT).contains(kwLower)
        || s(compact, "difference").toLowerCase(Locale.ROOT).contains(kwLower)
        || s(compact, "diffHint").toLowerCase(Locale.ROOT).contains(kwLower)
        || sanitizedError.toLowerCase(Locale.ROOT).contains(kwLower)
        || errorCode.toLowerCase(Locale.ROOT).contains(kwLower)
        || category.toLowerCase(Locale.ROOT).contains(kwLower)) {
      return true;
    }
    for (int i = 0; i < tables.size(); i++) {
      String t = tables.get(i);
      if (t != null && t.toLowerCase(Locale.ROOT).contains(kwLower)) {
        return true;
      }
    }
    return false;
  }

  private static String buildClusterKey(EnrichedFailure ef) {
    if (!ef.sanitizedError.isEmpty()) {
      return ef.failedSide + "|" + ef.errorCode + "|" + ef.fingerprint;
    }
    String primaryTable = ef.tables.isEmpty() ? "" : ef.tables.get(0).toUpperCase(Locale.ROOT);
    return "DIFF|" + ef.diffSubtype + "|" + primaryTable;
  }

  private static String buildClusterRecoveryHint(
      boolean isErrorCluster, String category, String errorCode, String diffSubtype) {
    if (!isErrorCluster) {
      if ("emptyNullOnly".equals(diffSubtype)) {
        return "仅 Oracle 空串与 GaussDB NULL 差异：可传 compareOptions:{\"emptyStringAsNull\":true} 复核或用 NVL/NULLIF 对齐";
      }
      if ("midnightTimeOnly".equals(diffSubtype)) {
        return "仅日期 00:00:00 尾缀差异：可传 compareOptions:{\"ignoreMidnightTime\":true} 复核或统一 TO_CHAR 格式";
      }
      if ("rowOrderOnly".equals(diffSubtype)) {
        return "仅返回行顺序不同：检查 ORDER BY 缺失、字符排序规则或 NULLS FIRST/LAST 差异";
      }
      if ("structureDiff".equals(diffSubtype)) {
        return "列结构或列顺序不一致：调 get_case_detail(includeMeta=true) 核对双端列定义并调整 SQL 列别名/顺序";
      }
      if ("httpDiff".equals(diffSubtype)) {
        return "HTTP 响应差异：核对 oracleCode/gaussCode 与 fieldDiffs 定位接口序列化或上游 SQL 差异";
      }
      return "数据值或行数差异：对 sampleCaseIds[0] 调 get_case_detail(sqlView='diff') 核对 diffSamples，再用 compare_ad_hoc_sql 验证改写";
    }
    if ("函数不兼容".equals(category)) {
      return "方言函数不兼容：用 render_and_explain_sql(includeCompatParams=true) 核对 sql_compatibility 并替换为兼容函数";
    }
    if ("表、Schema 或权限".equals(category)) {
      return "表/Schema/权限问题：调 get_table_metadata 或检查数据源 Schema 与目标库 search_path 配置";
    }
    if ("数据类型或隐式转换".equals(category)) {
      return "类型或隐式转换异常：调 get_case_detail(includeMeta=true) 核对字段精度及参数 $type，必要时显式 CAST";
    }
    if ("日期或时间参数".equals(category)) {
      return "日期时间解析差异：参数使用 {$type:'date'|'timestamp',value:'...'} 并核对 NLS_DATE_FORMAT 与 TO_DATE";
    }
    if ("字段或映射".equals(category)) {
      return "字段不存在或别名错误：调 get_table_metadata(mode='diff') 核对双端列名差异";
    }
    if ("SQL 语法差异".equals(category)) {
      return "SQL 语法差异：用 render_and_explain_sql 核对渲染后 SQL 并改写 Oracle 特有语法（如 ROWNUM/CONNECT BY/(+)）";
    }
    if ("参数缺失或绑定错误".equals(category)) {
      return "参数缺失或绑定失败：用 get_case_detail 核对 paramNames，并用 validate_test_parameters 补全验证";
    }
    if ("执行超时".equals(category)) {
      return "执行超时：调 render_and_explain_sql(explain=true) 检查索引命中与执行计划";
    }
    if (errorCode != null && !errorCode.isEmpty()) {
      return "聚焦 " + errorCode + "：对 sampleCaseIds[0] 调 get_case_detail 与 render_and_explain_sql 定位报错位置";
    }
    return "对 sampleCaseIds[0] 调 get_case_detail(sqlView='diff', includeMeta=true) 排查根因";
  }

  private static final class EnrichedFailure {
    final JsonObject compact;
    final String category;
    final String failedSide;
    final String errorCode;
    final String sanitizedError;
    final String fingerprint;
    final String diffSubtype;
    final List<String> tables;

    EnrichedFailure(
        JsonObject compact,
        String category,
        String failedSide,
        String errorCode,
        String sanitizedError,
        String fingerprint,
        String diffSubtype,
        List<String> tables) {
      this.compact = compact;
      this.category = category;
      this.failedSide = failedSide;
      this.errorCode = errorCode;
      this.sanitizedError = sanitizedError;
      this.fingerprint = fingerprint;
      this.diffSubtype = diffSubtype;
      this.tables = tables == null ? Collections.<String>emptyList() : tables;
    }
  }

  private static final class ClusterAccumulator {
    final boolean isErrorCluster;
    final String category;
    String failedSide;
    String errorCode;
    final String diffSubtype;
    final String template;
    String sampleError;
    int count = 0;
    final Set<String> tables = new LinkedHashSet<String>();
    final Set<String> sampleCaseIds = new LinkedHashSet<String>();
    final Set<String> sampleRunIds = new LinkedHashSet<String>();

    ClusterAccumulator(EnrichedFailure first) {
      this.isErrorCluster = !first.sanitizedError.isEmpty();
      this.category = first.category;
      this.failedSide = first.failedSide;
      this.errorCode = first.errorCode;
      this.diffSubtype = first.diffSubtype;
      if (this.isErrorCluster) {
        this.template = !first.fingerprint.isEmpty() ? first.fingerprint : first.sanitizedError;
        this.sampleError = McpBudgetGuard.truncateHeadTail(first.sanitizedError, MAX_SAMPLE_ERROR_CHARS);
      } else {
        String primaryTable = first.tables.isEmpty() ? "" : first.tables.get(0);
        this.template = primaryTable.isEmpty() ? first.diffSubtype : (first.diffSubtype + " @ " + primaryTable);
        String hint = firstNonEmpty(s(first.compact, "diffHint"), s(first.compact, "difference"), s(first.compact, "status"));
        this.sampleError = McpBudgetGuard.truncateHeadTail(hint, MAX_SAMPLE_ERROR_CHARS);
      }
    }

    void add(EnrichedFailure ef) {
      count++;
      if ((failedSide == null || failedSide.isEmpty()) && !ef.failedSide.isEmpty()) {
        failedSide = ef.failedSide;
      }
      if ((errorCode == null || errorCode.isEmpty()) && !ef.errorCode.isEmpty()) {
        errorCode = ef.errorCode;
      }
      for (int i = 0; i < ef.tables.size() && tables.size() < MAX_CLUSTER_TABLES; i++) {
        String t = ef.tables.get(i);
        if (t != null && !t.isEmpty()) {
          tables.add(t);
        }
      }
      String cid = s(ef.compact, "caseId").trim();
      if (!cid.isEmpty() && sampleCaseIds.size() < MAX_CLUSTER_SAMPLES) {
        sampleCaseIds.add(cid);
      }
      String rid = s(ef.compact, "id").trim();
      if (!rid.isEmpty() && sampleRunIds.size() < MAX_CLUSTER_SAMPLES) {
        sampleRunIds.add(rid);
      }
    }

    JsonObject toJson(String clusterId) {
      JsonObject out = new JsonObject();
      out.addProperty("clusterId", clusterId);
      out.addProperty("count", count);
      out.addProperty("category", category);
      out.addProperty("failedSide", failedSide == null ? "" : failedSide);
      out.addProperty("errorCode", errorCode == null ? "" : errorCode);
      if (!isErrorCluster) {
        out.addProperty("diffSubtype", diffSubtype);
      }
      out.addProperty("template", template);
      out.add("tables", toJsonStringArray(tables));
      out.add("sampleCaseIds", toJsonStringArray(sampleCaseIds));
      out.add("sampleRunIds", toJsonStringArray(sampleRunIds));
      out.addProperty("sampleError", sampleError == null ? "" : sampleError);
      out.addProperty(
          "recoveryHint",
          buildClusterRecoveryHint(isErrorCluster, category, errorCode, diffSubtype));
      return out;
    }
  }

  // =========================================================================
  // 3. 只读渲染 + EXPLAIN + 双库兼容参数诊断（供 render_and_explain_sql）
  // =========================================================================

  /**
   * 一步只读诊断：
   * 1) MyBatis 动态 SQL 渲染（禁 <bind> + OGNL 沙箱）
   * 2) 只读 EXPLAIN 执行计划（强制 assertReadOnlyProbeSafe，严禁 ANALYZE/写语句；Oracle/PG-Gauss 只读回滚；单侧异常优雅隔离）
   * 3) 双库兼容参数探查（Oracle NLS_* 与 GaussDB sql_compatibility/behavior_compat_options/search_path）
   */
  public static JsonObject renderAndExplain(
      MyBatisSqlRenderer renderer,
      JdbcConnectionManager connManager,
      McpMetadataInspector metadataInspector,
      StateService stateService,
      JsonObject args) {
    require(renderer != null, "缺少 MyBatisSqlRenderer");
    JsonObject q = args == null ? new JsonObject() : args;

    String side = s(q, "side").trim().toLowerCase(Locale.ROOT);
    if (side.isEmpty()) {
      side = "both";
    }
    require(
        "both".equals(side) || "source".equals(side) || "target".equals(side),
        "side 仅支持 both/source/target");

    String caseId = s(q, "caseId").trim();
    JsonObject baseCase = null;
    if (!caseId.isEmpty()) {
      require(stateService != null, "缺少 StateService，无法按 caseId 读取用例");
      baseCase = stateService.getItem("cases", caseId);
    }

    String service = s(q, "service").trim();
    JsonObject serviceRepo =
        (!service.isEmpty() && stateService != null)
            ? findUniqueRepoByService(stateService, service)
            : null;

    String sourceId =
        firstNonEmpty(
            s(q, "sourceId"),
            baseCase != null ? s(baseCase, "source") : "",
            serviceRepo != null ? s(serviceRepo, "source") : "");
    String targetId =
        firstNonEmpty(
            s(q, "targetId"),
            baseCase != null ? s(baseCase, "target") : "",
            serviceRepo != null ? s(serviceRepo, "target") : "");

    String singleScript = firstNonEmpty(s(q, "script"), s(q, "sql"));
    String oldScript =
        firstNonEmpty(
            s(q, "oldScript"),
            baseCase != null ? s(baseCase, "oldScript") : "",
            singleScript);
    String newScript =
        firstNonEmpty(
            s(q, "newScript"),
            baseCase != null ? s(baseCase, "newScript") : "",
            singleScript);

    JsonObject params = resolveParamsObject(q, baseCase);

    boolean hasSource = !sourceId.isEmpty() && !"target".equals(side);
    boolean hasTarget = !targetId.isEmpty() && !"source".equals(side);
    boolean hasAnyDataSource = hasSource || hasTarget;

    boolean explainExplicit = q.has("explain") && !q.get("explain").isJsonNull();
    boolean doExplain = explainExplicit ? b(q, "explain") : hasAnyDataSource;
    boolean includeCompat =
        q.has("includeCompatParams") && !q.get("includeCompatParams").isJsonNull()
            ? b(q, "includeCompatParams")
            : hasAnyDataSource;

    require(
        !oldScript.isEmpty() || !newScript.isEmpty() || includeCompat,
        "请至少提供 caseId、script/sql、oldScript/newScript 或开启 includeCompatParams");

    JsonObject out = new JsonObject();
    if (!caseId.isEmpty()) {
      out.addProperty("caseId", caseId);
    }
    if (!service.isEmpty()) {
      out.addProperty("service", service);
    }

    // Step 1: Render MyBatis SQL with allowBind=false (strict OGNL sandbox)
    BoundSqlResult oldBound = null;
    BoundSqlResult newBound = null;
    if (!oldScript.isEmpty() && !"target".equals(side)) {
      oldBound = renderer.render(oldScript, params, false);
    }
    if (!newScript.isEmpty() && !"source".equals(side)) {
      if (oldBound != null && newScript.equals(oldScript)) {
        newBound = oldBound;
      } else {
        newBound = renderer.render(newScript, params, false);
      }
    }

    BoundSqlResult primaryBound = newBound != null ? newBound : oldBound;
    if (primaryBound != null) {
      JsonObject primaryRender = formatRenderedBound(primaryBound);
      out.add("renderedSql", primaryRender.get("renderedSql"));
      out.add("bindCount", primaryRender.get("bindCount"));
      out.add("bindValues", primaryRender.get("bindValues"));
      if (primaryRender.has("kind")) {
        out.add("kind", primaryRender.get("kind"));
      }
      if (primaryRender.has("kindError")) {
        out.add("kindError", primaryRender.get("kindError"));
      }
      if (primaryRender.has("missingParams")) {
        out.add("missingParams", primaryRender.get("missingParams"));
      }
    }

    if (oldBound != null && newBound != null) {
      boolean sameRendered =
          oldBound == newBound
              || (safeStr(oldBound.sql).equals(safeStr(newBound.sql))
                  && oldBound.values.equals(newBound.values));
      if (sameRendered) {
        out.addProperty("scriptsIdentical", true);
      } else {
        out.addProperty("scriptsIdentical", false);
        out.add("oracleRender", formatRenderedBound(oldBound));
        out.add("gaussRender", formatRenderedBound(newBound));
      }
    } else if (oldBound != null) {
      out.add("oracleRender", formatRenderedBound(oldBound));
    } else if (newBound != null) {
      out.add("gaussRender", formatRenderedBound(newBound));
    }

    // Step 2: Optional Read-Only EXPLAIN pre-validation
    if (doExplain) {
      String dmlKind = !explainExplicit ? detectDmlKind(oldBound, newBound) : null;
      if (dmlKind != null) {
        doExplain = false;
        out.addProperty(
            "explainSkippedReason",
            "当前 SQL 为写操作（"
                + dmlKind
                + "），未显式指定 explain=true 时默认跳过只读 EXPLAIN；已返回渲染 SQL 与双库兼容参数");
      } else {
        // Pre-validate read-only safety on all rendered SQLs to hard-block write/unsafe statements
        if (oldBound != null) {
          SqlClassifier.assertReadOnlyProbeSafe(oldBound.sql);
        }
        if (newBound != null && newBound != oldBound) {
          SqlClassifier.assertReadOnlyProbeSafe(newBound.sql);
        }
      }
    }

    // Step 2 & 3: Run EXPLAIN (source/target) + compatParams (source/target) in parallel
    boolean runOraExplain = doExplain && connManager != null && hasSource && oldBound != null;
    boolean runGauExplain = doExplain && connManager != null && hasTarget && newBound != null;
    if (doExplain && connManager == null) {
      if (hasSource && oldBound != null) {
        out.addProperty("oracleExplainError", "缺少 JdbcConnectionManager，无法执行源库 EXPLAIN");
      }
      if (hasTarget && newBound != null) {
        out.addProperty("gaussExplainError", "缺少 JdbcConnectionManager，无法执行目标库 EXPLAIN");
      }
    }

    boolean runSrcCompat = includeCompat && metadataInspector != null && hasSource;
    boolean runTgtCompat = includeCompat && metadataInspector != null && hasTarget;

    final BoundSqlResult fOldBound = oldBound;
    final BoundSqlResult fNewBound = newBound;
    final String fSourceId = sourceId;
    final String fTargetId = targetId;

    ExplainTaskHandle oraExplainTask = null;
    ExplainTaskHandle gauExplainTask = null;
    CompatTaskHandle srcCompatTask = null;
    CompatTaskHandle tgtCompatTask = null;

    long deadlineNanos =
        System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(EXPLAIN_PARALLEL_TIMEOUT_MS);

    try {
      if (runOraExplain) {
        try {
          oraExplainTask = submitExplainTask(connManager, renderer, fSourceId, fOldBound);
        } catch (RejectedExecutionException ree) {
          out.addProperty("oracleExplainError", "EXPLAIN 诊断并发队列已满，请降低并发后重试");
        }
      }
      if (runGauExplain) {
        try {
          gauExplainTask = submitExplainTask(connManager, renderer, fTargetId, fNewBound);
        } catch (RejectedExecutionException ree) {
          out.addProperty("gaussExplainError", "EXPLAIN 诊断并发队列已满，请降低并发后重试");
        }
      }
      if (runSrcCompat) {
        try {
          srcCompatTask = submitCompatTask(metadataInspector, fSourceId);
        } catch (RejectedExecutionException ree) {
          srcCompatTask = null;
        }
      }
      if (runTgtCompat) {
        try {
          tgtCompatTask = submitCompatTask(metadataInspector, fTargetId);
        } catch (RejectedExecutionException ree) {
          tgtCompatTask = null;
        }
      }

      if (oraExplainTask != null) {
        ExplainOutcome oraRes = awaitExplainTask(oraExplainTask, deadlineNanos);
        if (oraRes.error != null) {
          out.addProperty("oracleExplainError", oraRes.error);
        } else {
          out.add("oracleExplain", oraRes.payload);
        }
      }
      if (gauExplainTask != null) {
        ExplainOutcome gauRes = awaitExplainTask(gauExplainTask, deadlineNanos);
        if (gauRes.error != null) {
          out.addProperty("gaussExplainError", gauRes.error);
        } else {
          out.add("gaussExplain", gauRes.payload);
        }
      }

      if (includeCompat && metadataInspector != null && hasAnyDataSource) {
        JsonObject compatParams = new JsonObject();
        JsonArray combinedHints = new JsonArray();
        JsonObject srcCompat = null;
        JsonObject tgtCompat = null;

        if (srcCompatTask != null) {
          srcCompat = awaitCompatTask(srcCompatTask, fSourceId, deadlineNanos);
          compatParams.add("source", srcCompat);
          appendUniqueHints(combinedHints, arr(srcCompat, "hints"));
        } else if (runSrcCompat) {
          srcCompat = jo("ok", false, "sourceId", fSourceId, "error", "兼容参数探查并发队列已满，请稍后重试");
          compatParams.add("source", srcCompat);
        }
        if (tgtCompatTask != null) {
          tgtCompat = awaitCompatTask(tgtCompatTask, fTargetId, deadlineNanos);
          compatParams.add("target", tgtCompat);
          appendUniqueHints(combinedHints, arr(tgtCompat, "hints"));
        } else if (runTgtCompat) {
          tgtCompat = jo("ok", false, "sourceId", fTargetId, "error", "兼容参数探查并发队列已满，请稍后重试");
          compatParams.add("target", tgtCompat);
        }
        if (srcCompat != null && tgtCompat != null && b(srcCompat, "ok") && b(tgtCompat, "ok")) {
          appendCrossDialectHints(combinedHints, obj(srcCompat, "params"), obj(tgtCompat, "params"));
        }
        if (combinedHints.size() > 0) {
          compatParams.add("migrationHints", combinedHints);
        }
        out.add("compatParams", compatParams);
      }
    } finally {
      if (oraExplainTask != null && !oraExplainTask.future.isDone()) {
        oraExplainTask.abort();
      }
      if (gauExplainTask != null && !gauExplainTask.future.isDone()) {
        gauExplainTask.abort();
      }
      if (srcCompatTask != null && !srcCompatTask.future.isDone()) {
        srcCompatTask.abort();
      }
      if (tgtCompatTask != null && !tgtCompatTask.future.isDone()) {
        tgtCompatTask.abort();
      }
    }

    out.addProperty(
        "nextHint",
        hasAnyDataSource
            ? "只读诊断完成；如需双库实跑比对结果集，请调用 compare_ad_hoc_sql"
            : "渲染完成；传入 caseId / service / sourceId / targetId 可联动只读 EXPLAIN 与双库兼容参数诊断");
    return out;
  }

  private static String detectDmlKind(BoundSqlResult oldBound, BoundSqlResult newBound) {
    for (BoundSqlResult b : new BoundSqlResult[] {oldBound, newBound}) {
      if (b == null || b.sql == null || b.sql.trim().isEmpty()) {
        continue;
      }
      String kind = SqlClassifier.kind(b.sql);
      if ("INSERT".equals(kind)
          || "UPDATE".equals(kind)
          || "DELETE".equals(kind)
          || "MERGE".equals(kind)) {
        return kind;
      }
    }
    return null;
  }

  private static ExplainTaskHandle submitExplainTask(
      final JdbcConnectionManager connManager,
      final MyBatisSqlRenderer renderer,
      final String sourceId,
      final BoundSqlResult bound) {
    final JdbcExecutionGuard guard = new JdbcExecutionGuard();
    Future<ExplainOutcome> future =
        getExplainExecutor()
            .submit(
                new Callable<ExplainOutcome>() {
                  @Override
                  public ExplainOutcome call() {
                    try {
                      return executeReadOnlyExplain(connManager, renderer, sourceId, bound, guard);
                    } finally {
                      guard.markDone();
                    }
                  }
                });
    guard.bindFuture(future);
    return new ExplainTaskHandle(future, guard);
  }

  private static ExplainOutcome awaitExplainTask(ExplainTaskHandle handle, long deadlineNanos) {
    try {
      long remainMs = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime()));
      return handle.future.get(remainMs, TimeUnit.MILLISECONDS);
    } catch (TimeoutException te) {
      handle.abort();
      return new ExplainOutcome(null, "EXPLAIN 执行超时");
    } catch (InterruptedException ie) {
      Thread.currentThread().interrupt();
      handle.abort();
      return new ExplainOutcome(null, "EXPLAIN 执行被中断");
    } catch (ExecutionException ee) {
      handle.abort();
      Throwable cause = ee.getCause() != null ? ee.getCause() : ee;
      String raw = cause.getMessage() != null ? cause.getMessage() : cause.toString();
      String sanitized = McpSanitizer.sanitizeError(raw);
      return new ExplainOutcome(null, sanitized.isEmpty() ? "EXPLAIN 执行失败" : sanitized);
    } catch (Exception e) {
      handle.abort();
      String raw = e.getMessage() != null ? e.getMessage() : e.toString();
      String sanitized = McpSanitizer.sanitizeError(raw);
      return new ExplainOutcome(null, sanitized.isEmpty() ? "EXPLAIN 执行失败" : sanitized);
    }
  }

  private static CompatTaskHandle submitCompatTask(
      final McpMetadataInspector metadataInspector, final String sourceId) {
    final JdbcExecutionGuard guard = new JdbcExecutionGuard();
    Future<JsonObject> future =
        getExplainExecutor()
            .submit(
                new Callable<JsonObject>() {
                  @Override
                  public JsonObject call() {
                    try {
                      JsonObject res = metadataInspector.inspectCompatParams(sourceId, guard);
                      if (res == null) {
                        res = metadataInspector.inspectCompatParams(sourceId);
                      }
                      return res;
                    } finally {
                      guard.markDone();
                    }
                  }
                });
    guard.bindFuture(future);
    return new CompatTaskHandle(future, guard);
  }

  private static JsonObject awaitCompatTask(
      CompatTaskHandle handle, String sourceId, long deadlineNanos) {
    try {
      long remainMs = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime()));
      return handle.future.get(remainMs, TimeUnit.MILLISECONDS);
    } catch (TimeoutException te) {
      handle.abort();
      return jo("ok", false, "sourceId", sourceId, "error", "兼容参数探查超时");
    } catch (InterruptedException ie) {
      Thread.currentThread().interrupt();
      handle.abort();
      return jo("ok", false, "sourceId", sourceId, "error", "兼容参数探查被中断");
    } catch (Exception e) {
      handle.abort();
      Throwable cause = (e instanceof ExecutionException && e.getCause() != null) ? e.getCause() : e;
      String msg =
          McpSanitizer.sanitizeError(
              cause.getMessage() != null ? cause.getMessage() : cause.toString());
      return jo("ok", false, "sourceId", sourceId, "error", msg.isEmpty() ? "兼容参数探查失败" : msg);
    }
  }

  private static final class ExplainTaskHandle {
    final Future<ExplainOutcome> future;
    final JdbcExecutionGuard guard;

    ExplainTaskHandle(Future<ExplainOutcome> future, JdbcExecutionGuard guard) {
      this.future = future;
      this.guard = guard;
    }

    void abort() {
      guard.abort();
    }
  }

  private static final class CompatTaskHandle {
    final Future<JsonObject> future;
    final JdbcExecutionGuard guard;

    CompatTaskHandle(Future<JsonObject> future, JdbcExecutionGuard guard) {
      this.future = future;
      this.guard = guard;
    }

    void abort() {
      guard.abort();
    }
  }

  private static JsonObject resolveParamsObject(JsonObject q, JsonObject baseCase) {
    JsonElement el = null;
    if (q.has("params") && !q.get("params").isJsonNull()) {
      el = q.get("params");
    } else if (q.has("values") && !q.get("values").isJsonNull()) {
      el = q.get("values");
    }
    if (el != null) {
      require(el.isJsonObject(), "params/values 必须为 JSON 对象");
      return el.getAsJsonObject().deepCopy();
    }
    if (baseCase != null) {
      return obj(baseCase, "params").deepCopy();
    }
    return new JsonObject();
  }

  private static JsonObject findUniqueRepoByService(StateService stateService, String service) {
    List<JsonObject> repos = stateService.listItems("repos");
    List<JsonObject> exactMatches = new ArrayList<JsonObject>();
    List<JsonObject> ciMatches = new ArrayList<JsonObject>();
    List<String> available = new ArrayList<String>();
    if (repos != null) {
      for (int i = 0; i < repos.size(); i++) {
        JsonObject repo = repos.get(i);
        String name = s(repo, "name").trim();
        if (!name.isEmpty() && available.size() < 15) {
          available.add(name);
        }
        if (name.equals(service)) {
          exactMatches.add(repo);
        } else if (name.equalsIgnoreCase(service)) {
          ciMatches.add(repo);
        }
      }
    }
    if (exactMatches.size() == 1) {
      return exactMatches.get(0);
    }
    if (exactMatches.isEmpty() && ciMatches.size() == 1) {
      return ciMatches.get(0);
    }
    String availHint =
        available.isEmpty() ? "当前尚无已配置微服务" : "可用服务: " + available;
    throw new IllegalArgumentException(
        "服务不存在或重名: " + service + "（" + availHint + "，请先调用 list_services 确认）");
  }

  private static JsonObject formatRenderedBound(BoundSqlResult bound) {
    JsonObject out = new JsonObject();
    String sql = bound.sql == null ? "" : bound.sql;
    out.addProperty("renderedSql", truncateSql(sql, MAX_RENDERED_SQL_CHARS));
    try {
      out.addProperty("kind", SqlClassifier.kind(sql));
    } catch (Exception e) {
      out.addProperty("kindError", McpSanitizer.sanitizeValidationMessage(e.getMessage()));
    }
    int bindCount = bound.values == null ? 0 : bound.values.size();
    out.addProperty("bindCount", bindCount);

    JsonArray bindValues = new JsonArray();
    if (bound.values != null && !bound.values.isEmpty()) {
      int cap = Math.min(bound.values.size(), MAX_RENDER_BIND_VALUES);
      for (int i = 0; i < cap; i++) {
        JsonElement safeEl = JsonUtil.toSafeMcpElement(bound.values.get(i));
        bindValues.add(McpSanitizer.sanitizeSampleCell(safeEl, MAX_BIND_CELL_CHARS));
      }
    }
    out.add("bindValues", bindValues);

    if (bound.missing != null && !bound.missing.isEmpty()) {
      out.add("missingParams", toJsonStringArray(bound.missing));
    }
    return out;
  }

  private static ExplainOutcome executeReadOnlyExplain(
      JdbcConnectionManager connManager,
      MyBatisSqlRenderer renderer,
      String sourceId,
      BoundSqlResult bound,
      JdbcExecutionGuard guard) {
    long start = System.nanoTime();
    try {
      if (guard.isCancelled() || Thread.currentThread().isInterrupted()) {
        return new ExplainOutcome(null, "EXPLAIN 执行被中断");
      }
      renderer.checkRequired(bound);
      SqlClassifier.assertReadOnlyProbeSafe(bound.sql);
      String cleanSql = McpProbe.stripTrailingSemicolon(bound.sql);

      try (Connection con = connManager.connect(sourceId)) {
        guard.bindConnection(con);
        if (guard.isCancelled() || Thread.currentThread().isInterrupted()) {
          JdbcConnectionManager.markPoisoned(con);
          return new ExplainOutcome(null, "EXPLAIN 执行被中断");
        }
        try {
          DatabaseMetaData md = con.getMetaData();
          String prod =
              (md != null && md.getDatabaseProductName() != null)
                  ? md.getDatabaseProductName().toLowerCase(Locale.ROOT)
                  : "";
          String url =
              (md != null && md.getURL() != null) ? md.getURL().toLowerCase(Locale.ROOT) : "";

          boolean isOracle = prod.contains("oracle") || url.startsWith("jdbc:oracle:");
          boolean isDm =
              !isOracle
                  && (prod.contains("dm dbms")
                      || prod.contains("dameng")
                      || "dm".equals(prod)
                      || url.startsWith("jdbc:dm:"));
          boolean isPgGauss =
              !isOracle
                  && !isDm
                  && (prod.contains("gauss")
                      || prod.contains("postgre")
                      || url.startsWith("jdbc:opengauss:")
                      || url.startsWith("jdbc:postgresql:"));
          boolean isH2 =
              !isOracle
                  && !isDm
                  && !isPgGauss
                  && (prod.equals("h2") || url.startsWith("jdbc:h2:"));

          String oracleStmtId = null;
          String oracleExplainBody = null;
          String oraclePlanTable = "SYS.PLAN_TABLE$";
          String explainSql;
          if (isOracle) {
            oracleStmtId = "DMT_" + UUID.randomUUID().toString().replace("-", "").substring(0, 20);
            oracleExplainBody = replacePlaceholdersForOracleExplain(cleanSql);
            explainSql =
                "EXPLAIN PLAN SET STATEMENT_ID = '"
                    + oracleStmtId
                    + "' INTO SYS.PLAN_TABLE$ FOR "
                    + oracleExplainBody;
          } else if (isDm) {
            String dmExplainBody = bindLiteralsForDmExplain(cleanSql, bound);
            if (dmExplainBody == null) {
              return new ExplainOutcome(
                  null,
                  "DM8 EXPLAIN 暂不支持当前复杂绑定参数类型（如超长二进制或自定义对象），请改用无参或标量参数 SQL");
            }
            explainSql = "EXPLAIN " + dmExplainBody;
          } else if (isPgGauss) {
            explainSql = "EXPLAIN (COSTS true) " + cleanSql;
          } else {
            explainSql = "EXPLAIN " + cleanSql;
          }
          require(SqlClassifier.isSafeExplain(explainSql), "安全拦截：EXPLAIN 语句未通过只读安全校验");

          JsonArray planLines = new JsonArray();
          boolean[] truncatedFlag = new boolean[] {false};
          boolean txEnabled = false;
          boolean prevAutoCommit = true;
          boolean autoCommitChanged = false;

          try {
            if (isOracle || isPgGauss || isDm) {
              try {
                prevAutoCommit = con.getAutoCommit();
              } catch (Throwable ignored) {
                prevAutoCommit = true;
              }
              if (prevAutoCommit) {
                con.setAutoCommit(false);
                autoCommitChanged = true;
              }
              txEnabled = true;
              if (isPgGauss) {
                try (Statement ro = con.createStatement()) {
                  guard.bindStatement(ro);
                  ro.setQueryTimeout(EXPLAIN_QUERY_TIMEOUT_SEC);
                  ro.execute("SET TRANSACTION READ ONLY");
                } finally {
                  guard.clearStatement(null);
                }
              }
            }

            if (isOracle) {
              // Oracle EXPLAIN PLAN treats :p1..:pN as symbolic bind placeholders.
              // Must execute via plain Statement (NOT PreparedStatement), otherwise ojdbc8
              // parses :p1 as a JDBC bind variable and throws ORA-17041.
              // Prefer SYS.PLAN_TABLE$ (built-in GTT granted to PUBLIC since 10g) so
              // ALTER SESSION SET CURRENT_SCHEMA cannot split EXPLAIN vs DBMS_XPLAN across
              // an outdated user-schema PLAN_TABLE; fall back to PLAN_TABLE on ORA-00942/01031.
              try {
                executeOracleExplainStatement(con, explainSql, guard);
              } catch (Exception firstErr) {
                if (isOraclePlanTableAccessError(firstErr) && !guard.isCancelled()) {
                  oraclePlanTable = "PLAN_TABLE";
                  String fallbackExplainSql =
                      "EXPLAIN PLAN SET STATEMENT_ID = '"
                          + oracleStmtId
                          + "' FOR "
                          + oracleExplainBody;
                  require(
                      SqlClassifier.isSafeExplain(fallbackExplainSql),
                      "安全拦截：EXPLAIN 语句未通过只读安全校验");
                  executeOracleExplainStatement(con, fallbackExplainSql, guard);
                } else {
                  throw firstErr;
                }
              }
              String displayTableArg =
                  "SYS.PLAN_TABLE$".equals(oraclePlanTable) ? "'SYS.PLAN_TABLE$'" : "NULL";
              try (PreparedStatement disp =
                  con.prepareStatement(
                      "SELECT PLAN_TABLE_OUTPUT FROM TABLE(DBMS_XPLAN.DISPLAY("
                          + displayTableArg
                          + ", ?, 'TYPICAL'))")) {
                guard.bindStatement(disp);
                if (guard.isCancelled() || Thread.currentThread().isInterrupted()) {
                  return new ExplainOutcome(null, "EXPLAIN 执行被中断");
                }
                disp.setQueryTimeout(EXPLAIN_QUERY_TIMEOUT_SEC);
                disp.setString(1, oracleStmtId);
                try (ResultSet rs = disp.executeQuery()) {
                  collectPlanLines(rs, planLines, truncatedFlag);
                }
              } finally {
                guard.clearStatement(null);
              }
              if (planLines.size() == 1
                  && planLines.get(0).getAsString().startsWith("Error: cannot fetch plan")) {
                return new ExplainOutcome(null, planLines.get(0).getAsString());
              }
            } else if (isDm) {
              // DM8 JDBC PreparedStatement rejects EXPLAIN with "执行未准备SQL语句" or "序列号无效".
              // Execute via plain Statement.executeQuery with safely inlined literal parameters.
              executeDmExplainStatement(con, explainSql, guard, planLines, truncatedFlag);
            } else {
              try {
                executeStandardExplainQuery(
                    con, explainSql, bound, isPgGauss, false, guard, planLines, truncatedFlag);
              } catch (Exception firstErr) {
                if (isPgGauss && isPgIndeterminateParamTypeError(firstErr) && !guard.isCancelled()) {
                  // PG/openGauss aborts open tx on 42P18; roll back and retry with VARCHAR null binds
                  try {
                    con.rollback();
                  } catch (Throwable rbErr) {
                    JdbcConnectionManager.markPoisoned(con);
                    throw firstErr;
                  }
                  if (txEnabled) {
                    try (Statement roRetry = con.createStatement()) {
                      guard.bindStatement(roRetry);
                      roRetry.setQueryTimeout(EXPLAIN_QUERY_TIMEOUT_SEC);
                      roRetry.execute("SET TRANSACTION READ ONLY");
                    } finally {
                      guard.clearStatement(null);
                    }
                  }
                  planLines = new JsonArray();
                  truncatedFlag[0] = false;
                  executeStandardExplainQuery(
                      con, explainSql, bound, isPgGauss, true, guard, planLines, truncatedFlag);
                } else {
                  throw firstErr;
                }
              }
            }
          } finally {
            guard.clearStatement(null);
            boolean poisoned = JdbcConnectionManager.isPoisoned(con);
            if (isOracle && oracleStmtId != null && !poisoned && !guard.isCancelled()) {
              try (PreparedStatement del =
                  con.prepareStatement(
                      "DELETE FROM " + oraclePlanTable + " WHERE STATEMENT_ID = ?")) {
                del.setQueryTimeout(5);
                del.setString(1, oracleStmtId);
                del.executeUpdate();
              } catch (Throwable ignored) {
              }
            }
            if (txEnabled) {
              guard.safeEndReadOnlyTx(con, prevAutoCommit, autoCommitChanged);
            } else if (guard.isCancelled() || Thread.currentThread().isInterrupted()) {
              JdbcConnectionManager.markPoisoned(con);
            }
          }

          long ms = (System.nanoTime() - start) / 1000000L;
          String dialect =
              isOracle
                  ? "oracle"
                  : isDm ? "dm" : isPgGauss ? "gaussdb" : isH2 ? "h2" : "other";
          JsonObject payload =
              jo(
                  "sourceId", sourceId,
                  "dialect", dialect,
                  "lineCount", planLines.size(),
                  "plan", planLines,
                  "ms", ms);
          if (truncatedFlag[0]) {
            payload.addProperty("planTruncated", true);
          }
          return new ExplainOutcome(payload, null);
        } finally {
          guard.clearConnection();
        }
      }
    } catch (Exception e) {
      String raw = e.getMessage() != null ? e.getMessage() : e.toString();
      String sanitized = McpSanitizer.sanitizeError(raw);
      return new ExplainOutcome(null, sanitized.isEmpty() ? "EXPLAIN 执行失败" : sanitized);
    }
  }

  private static void collectPlanLines(
      ResultSet rs, JsonArray planLines, boolean[] truncatedFlag) throws Exception {
    while (rs.next()) {
      String cell = rs.getString(1);
      if (cell == null) {
        continue;
      }
      String[] splitLines = normalizeLineEndings(cell).split("\n", -1);
      for (int i = 0; i < splitLines.length; i++) {
        if (planLines.size() >= MAX_EXPLAIN_LINES) {
          truncatedFlag[0] = true;
          return;
        }
        planLines.add(truncateLine(splitLines[i], MAX_EXPLAIN_LINE_CHARS));
      }
    }
  }

  private static void executeStandardExplainQuery(
      Connection con,
      String explainSql,
      BoundSqlResult bound,
      boolean pgFamily,
      boolean forceVarcharNull,
      JdbcExecutionGuard guard,
      JsonArray planLines,
      boolean[] truncatedFlag)
      throws Exception {
    try (PreparedStatement ps =
        prepareExplainStatement(
            con, explainSql, bound, pgFamily, forceVarcharNull, EXPLAIN_QUERY_TIMEOUT_SEC)) {
      guard.bindStatement(ps);
      if (guard.isCancelled() || Thread.currentThread().isInterrupted()) {
        throw new InterruptedException("EXPLAIN 执行被中断");
      }
      try (ResultSet rs = ps.executeQuery()) {
        collectPlanLines(rs, planLines, truncatedFlag);
      }
    } finally {
      guard.clearStatement(null);
    }
  }

  private static void executeOracleExplainStatement(
      Connection con, String explainSql, JdbcExecutionGuard guard) throws Exception {
    try (Statement st = con.createStatement()) {
      st.setQueryTimeout(EXPLAIN_QUERY_TIMEOUT_SEC);
      guard.bindStatement(st);
      if (guard.isCancelled() || Thread.currentThread().isInterrupted()) {
        throw new InterruptedException("EXPLAIN 执行被中断");
      }
      st.execute(explainSql);
    } finally {
      guard.clearStatement(null);
    }
  }

  private static void executeDmExplainStatement(
      Connection con,
      String explainSql,
      JdbcExecutionGuard guard,
      JsonArray planLines,
      boolean[] truncatedFlag)
      throws Exception {
    try (Statement st = con.createStatement()) {
      st.setQueryTimeout(EXPLAIN_QUERY_TIMEOUT_SEC);
      guard.bindStatement(st);
      if (guard.isCancelled() || Thread.currentThread().isInterrupted()) {
        throw new InterruptedException("EXPLAIN 执行被中断");
      }
      try (ResultSet rs = st.executeQuery(explainSql)) {
        if (rs != null) {
          collectPlanLines(rs, planLines, truncatedFlag);
        }
      }
      if (planLines.size() == 0) {
        try {
          while (!truncatedFlag[0] && st.getMoreResults()) {
            try (ResultSet extraRs = st.getResultSet()) {
              if (extraRs != null) {
                collectPlanLines(extraRs, planLines, truncatedFlag);
              }
            }
          }
        } catch (Throwable ignored) {
        }
      }
      if (planLines.size() == 0) {
        try {
          collectWarningLines(st.getWarnings(), planLines, truncatedFlag);
          if (planLines.size() == 0) {
            collectWarningLines(con.getWarnings(), planLines, truncatedFlag);
          }
        } catch (Throwable ignored) {
        }
      }
    } finally {
      guard.clearStatement(null);
    }
  }

  private static void collectWarningLines(
      SQLWarning warning, JsonArray planLines, boolean[] truncatedFlag) {
    SQLWarning cur = warning;
    int guardCount = 0;
    while (cur != null && guardCount < 64 && !truncatedFlag[0]) {
      guardCount++;
      String msg = cur.getMessage();
      if (msg != null && !msg.trim().isEmpty()) {
        String[] splitLines = normalizeLineEndings(msg).split("\n", -1);
        for (int i = 0; i < splitLines.length; i++) {
          if (planLines.size() >= MAX_EXPLAIN_LINES) {
            truncatedFlag[0] = true;
            return;
          }
          planLines.add(truncateLine(splitLines[i], MAX_EXPLAIN_LINE_CHARS));
        }
      }
      cur = cur.getNextWarning();
    }
  }

  /**
   * 将达梦 DM8 EXPLAIN 主体中位于非注释、非字面量、非双引号标识符位置的 `?` 安全替换为字面量，
   * 规避 DM8 JDBC 对带参/无参 PreparedStatement EXPLAIN 报「序列号无效」/「执行未准备SQL语句」。
   * 若存在无法安全字面量化的复杂参数（如含空字节字符串、超长二进制、非有限浮点或自定义对象），返回 {@code null}。
   */
  static String bindLiteralsForDmExplain(String sql, BoundSqlResult bound) {
    if (sql == null || sql.indexOf('?') < 0) {
      return sql == null ? "" : sql;
    }
    int len = sql.length();
    StringBuilder out = new StringBuilder(len + 32);
    int paramIdx = 0;
    int i = 0;
    while (i < len) {
      char c = sql.charAt(i);
      if (c == '-' && i + 1 < len && sql.charAt(i + 1) == '-') {
        int start = i;
        i += 2;
        while (i < len && sql.charAt(i) != '\n' && sql.charAt(i) != '\r') {
          i++;
        }
        out.append(sql, start, i);
      } else if (c == '/' && i + 1 < len && sql.charAt(i + 1) == '*') {
        int start = i;
        i += 2;
        while (i < len) {
          if (sql.charAt(i) == '*' && i + 1 < len && sql.charAt(i + 1) == '/') {
            i += 2;
            break;
          }
          i++;
        }
        out.append(sql, start, i);
      } else if (c == '\'' || c == '"') {
        char quote = c;
        int start = i;
        i++;
        while (i < len) {
          if (sql.charAt(i) == quote) {
            if (i + 1 < len && sql.charAt(i + 1) == quote) {
              i += 2;
              continue;
            }
            i++;
            break;
          }
          i++;
        }
        out.append(sql, start, i);
      } else if ((c == 'q' || c == 'Q')
          && i + 2 < len
          && sql.charAt(i + 1) == '\''
          && (i == 0
              || !(Character.isLetterOrDigit(sql.charAt(i - 1))
                  || sql.charAt(i - 1) == '_'
                  || sql.charAt(i - 1) == '$')
              || ((sql.charAt(i - 1) == 'n' || sql.charAt(i - 1) == 'N')
                  && (i == 1
                      || !(Character.isLetterOrDigit(sql.charAt(i - 2))
                          || sql.charAt(i - 2) == '_'
                          || sql.charAt(i - 2) == '$'))))) {
        int start = i;
        char open = sql.charAt(i + 2);
        char close =
            open == '['
                ? ']'
                : open == '{' ? '}' : open == '(' ? ')' : open == '<' ? '>' : open;
        i += 3;
        while (i < len) {
          if (sql.charAt(i) == close && i + 1 < len && sql.charAt(i + 1) == '\'') {
            i += 2;
            break;
          }
          i++;
        }
        out.append(sql, start, i);
      } else if (c == '?') {
        Object val =
            (bound != null && bound.values != null && paramIdx < bound.values.size())
                ? bound.values.get(paramIdx)
                : null;
        int jdbcType =
            (bound != null && bound.types != null && paramIdx < bound.types.size())
                ? bound.types.get(paramIdx).intValue()
                : Types.NULL;
        String literal = formatDmExplainLiteral(val, jdbcType);
        if (literal == null) {
          return null;
        }
        out.append(literal);
        paramIdx++;
        i++;
      } else {
        out.append(c);
        i++;
      }
    }
    return out.toString();
  }

  private static String formatDmExplainLiteral(Object v, int jdbcType) {
    if (v == null) {
      return "NULL";
    }
    if (v instanceof Boolean) {
      return ((Boolean) v).booleanValue() ? "TRUE" : "FALSE";
    }
    if (v instanceof BigDecimal) {
      return ((BigDecimal) v).toPlainString();
    }
    if (v instanceof Double) {
      double d = ((Double) v).doubleValue();
      if (Double.isNaN(d) || Double.isInfinite(d)) {
        return null;
      }
      return BigDecimal.valueOf(d).toPlainString();
    }
    if (v instanceof Float) {
      float f = ((Float) v).floatValue();
      if (Float.isNaN(f) || Float.isInfinite(f)) {
        return null;
      }
      return Float.toString(f);
    }
    if (v instanceof Number) {
      return v.toString();
    }
    if (v instanceof Timestamp) {
      return "TIMESTAMP '" + v.toString().replace("'", "''") + "'";
    }
    if (v instanceof Date) {
      return "DATE '" + v.toString().replace("'", "''") + "'";
    }
    if (v instanceof Time) {
      return "TIME '" + v.toString().replace("'", "''") + "'";
    }
    if (v instanceof java.util.Date) {
      return "TIMESTAMP '" + new Timestamp(((java.util.Date) v).getTime()).toString() + "'";
    }
    if (v instanceof byte[]) {
      byte[] bytes = (byte[]) v;
      if (bytes.length > 256) {
        return null;
      }
      StringBuilder hex = new StringBuilder(bytes.length * 2 + 12);
      hex.append("HEXTORAW('");
      final char[] digits = "0123456789ABCDEF".toCharArray();
      for (int idx = 0; idx < bytes.length; idx++) {
        int b = bytes[idx] & 0xFF;
        hex.append(digits[b >>> 4]).append(digits[b & 0x0F]);
      }
      hex.append("')");
      return hex.toString();
    }
    if (v instanceof String) {
      String text = (String) v;
      if (text.indexOf('\0') >= 0 || text.length() > 4000) {
        return null;
      }
      if (jdbcType == Types.DATE || jdbcType == Types.TIMESTAMP) {
        Object temporal = parseIsoTemporal(text, jdbcType);
        if (temporal instanceof Date) {
          return "DATE '" + temporal.toString() + "'";
        }
        if (temporal instanceof Timestamp) {
          return "TIMESTAMP '" + temporal.toString() + "'";
        }
      }
      return "'" + text.replace("'", "''") + "'";
    }
    return null;
  }

  private static boolean isOraclePlanTableAccessError(Throwable t) {
    Throwable cur = t;
    while (cur != null) {
      if (cur instanceof java.sql.SQLException) {
        int code = ((java.sql.SQLException) cur).getErrorCode();
        if (code == 942 || code == 1031) {
          return true;
        }
      }
      String msg = cur.getMessage();
      if (msg != null && (msg.contains("ORA-00942") || msg.contains("ORA-01031"))) {
        return true;
      }
      cur = cur.getCause();
    }
    return false;
  }

  private static boolean isPgIndeterminateParamTypeError(Throwable t) {
    Throwable cur = t;
    while (cur != null) {
      if (cur instanceof java.sql.SQLException) {
        String state = ((java.sql.SQLException) cur).getSQLState();
        if ("42P18".equals(state)) {
          return true;
        }
      }
      String msg = cur.getMessage();
      if (msg != null && msg.toLowerCase(Locale.ROOT).contains("could not determine data type of parameter")) {
        return true;
      }
      cur = cur.getCause();
    }
    return false;
  }

  /**
   * 将 Oracle EXPLAIN PLAN 主体中位于非注释、非字面量、非双引号标识符位置的 `?` 替换为 `:p1, :p2, ...`，
   * 规避 ojdbc8 对 EXPLAIN PLAN 绑定参数报 ORA-01006 / Invalid column index。
   */
  static String replacePlaceholdersForOracleExplain(String sql) {
    if (sql == null || sql.indexOf('?') < 0) {
      return sql == null ? "" : sql;
    }
    int len = sql.length();
    StringBuilder out = new StringBuilder(len + 16);
    int paramIdx = 1;
    int i = 0;
    while (i < len) {
      char c = sql.charAt(i);
      if (c == '-' && i + 1 < len && sql.charAt(i + 1) == '-') {
        int start = i;
        i += 2;
        while (i < len && sql.charAt(i) != '\n' && sql.charAt(i) != '\r') {
          i++;
        }
        out.append(sql, start, i);
      } else if (c == '/' && i + 1 < len && sql.charAt(i + 1) == '*') {
        int start = i;
        i += 2;
        while (i < len) {
          if (sql.charAt(i) == '*' && i + 1 < len && sql.charAt(i + 1) == '/') {
            i += 2;
            break;
          }
          i++;
        }
        out.append(sql, start, i);
      } else if (c == '\'' || c == '"') {
        char quote = c;
        int start = i;
        i++;
        while (i < len) {
          if (sql.charAt(i) == quote) {
            if (i + 1 < len && sql.charAt(i + 1) == quote) {
              i += 2;
              continue;
            }
            i++;
            break;
          }
          i++;
        }
        out.append(sql, start, i);
      } else if ((c == 'q' || c == 'Q')
          && i + 2 < len
          && sql.charAt(i + 1) == '\''
          && (i == 0
              || !(Character.isLetterOrDigit(sql.charAt(i - 1))
                  || sql.charAt(i - 1) == '_'
                  || sql.charAt(i - 1) == '$')
              || ((sql.charAt(i - 1) == 'n' || sql.charAt(i - 1) == 'N')
                  && (i == 1
                      || !(Character.isLetterOrDigit(sql.charAt(i - 2))
                          || sql.charAt(i - 2) == '_'
                          || sql.charAt(i - 2) == '$'))))) {
        int start = i;
        char open = sql.charAt(i + 2);
        char close = open == '[' ? ']' : open == '{' ? '}' : open == '(' ? ')' : open == '<' ? '>' : open;
        i += 3;
        while (i < len) {
          if (sql.charAt(i) == close && i + 1 < len && sql.charAt(i + 1) == '\'') {
            i += 2;
            break;
          }
          i++;
        }
        out.append(sql, start, i);
      } else if (c == '?') {
        out.append(":p").append(paramIdx++);
        i++;
      } else {
        out.append(c);
        i++;
      }
    }
    return out.toString();
  }

  private static PreparedStatement prepareExplainStatement(
      Connection con,
      String explainSql,
      BoundSqlResult bound,
      boolean pgFamily,
      boolean forceVarcharNull,
      int timeoutSeconds)
      throws Exception {
    PreparedStatement ps = con.prepareStatement(explainSql);
    ps.setQueryTimeout(timeoutSeconds);
    if (bound != null && bound.values != null) {
      for (int i = 0; i < bound.values.size(); i++) {
        Object v = bound.values.get(i);
        int jdbcType =
            (bound.types != null && i < bound.types.size())
                ? bound.types.get(i).intValue()
                : Types.NULL;
        if (v == null) {
          if (jdbcType == Types.NULL) {
            if (pgFamily && !forceVarcharNull) {
              ps.setObject(i + 1, null);
            } else {
              ps.setNull(i + 1, Types.VARCHAR);
            }
          } else {
            ps.setNull(i + 1, jdbcType);
          }
        } else if (v instanceof String && (jdbcType == Types.DATE || jdbcType == Types.TIMESTAMP)) {
          Object temporal = parseIsoTemporal((String) v, jdbcType);
          if (temporal instanceof Date) {
            ps.setDate(i + 1, (Date) temporal);
          } else if (temporal instanceof Timestamp) {
            ps.setTimestamp(i + 1, (Timestamp) temporal);
          } else {
            ps.setObject(i + 1, v);
          }
        } else {
          ps.setObject(i + 1, v);
        }
      }
    }
    return ps;
  }

  private static Object parseIsoTemporal(String raw, int jdbcType) {
    if (raw == null) {
      return null;
    }
    String text = raw.trim();
    if (text.isEmpty()) {
      return null;
    }
    try {
      if (jdbcType == Types.DATE && ISO_DATE_PATTERN.matcher(text).matches()) {
        return Date.valueOf(text.substring(0, 10));
      }
      if (jdbcType == Types.TIMESTAMP && ISO_TIMESTAMP_PATTERN.matcher(text).matches()) {
        String normalized = text;
        if (normalized.endsWith("Z") || normalized.endsWith("z")) {
          normalized = normalized.substring(0, normalized.length() - 1);
        }
        if (normalized.length() == 10) {
          normalized = normalized + " 00:00:00";
        } else if (normalized.length() >= 19 && normalized.charAt(10) == 'T') {
          normalized = normalized.substring(0, 10) + " " + normalized.substring(11);
        }
        return Timestamp.valueOf(normalized);
      }
    } catch (Exception ignored) {
    }
    return null;
  }

  private static void appendUniqueHints(JsonArray target, JsonArray source) {
    if (source == null || source.size() == 0) {
      return;
    }
    Set<String> seen = new LinkedHashSet<String>();
    for (int i = 0; i < target.size(); i++) {
      JsonElement el = target.get(i);
      if (el != null && el.isJsonPrimitive()) {
        seen.add(el.getAsString());
      }
    }
    for (int i = 0; i < source.size(); i++) {
      JsonElement el = source.get(i);
      if (el != null && el.isJsonPrimitive()) {
        String text = el.getAsString();
        if (seen.add(text)) {
          target.add(text);
        }
      }
    }
  }

  private static void appendCrossDialectHints(
      JsonArray hints, JsonObject srcParams, JsonObject tgtParams) {
    String oraNlsLen = s(srcParams, "NLS_LENGTH_SEMANTICS");
    String gauCompat = s(tgtParams, "sql_compatibility");
    String gauBehavior = s(tgtParams, "behavior_compat_options");
    if ("CHAR".equalsIgnoreCase(oraNlsLen) && !gauCompat.isEmpty()) {
      appendSingleHint(
          hints,
          "Oracle 使用 CHAR 长度语义，迁移至 GaussDB 时请检查多字节字符列宽及截断风险");
    }
    if (!gauBehavior.isEmpty() && !gauBehavior.toLowerCase(Locale.ROOT).contains("accept_empty_str")) {
      appendSingleHint(
          hints,
          "GaussDB behavior_compat_options 未含 accept_empty_str：空串与 NULL 语义需重点关注");
    }
  }

  private static void appendSingleHint(JsonArray target, String hint) {
    if (hint == null || hint.isEmpty()) {
      return;
    }
    for (int i = 0; i < target.size(); i++) {
      JsonElement el = target.get(i);
      if (el != null && el.isJsonPrimitive() && hint.equals(el.getAsString())) {
        return;
      }
    }
    target.add(hint);
  }

  private static String truncateLine(String line, int maxChars) {
    if (line == null) {
      return "";
    }
    if (line.length() <= maxChars) {
      return line;
    }
    if (maxChars <= 3) {
      return line.substring(0, Math.max(0, maxChars));
    }
    return line.substring(0, maxChars - 3) + "...";
  }

  private static final class ExplainOutcome {
    final JsonObject payload;
    final String error;

    ExplainOutcome(JsonObject payload, String error) {
      this.payload = payload;
      this.error = error;
    }
  }

  // =========================================================================
  // 4. 列式紧凑列表格式化（供 get_pending_cases(format="compact")）
  // =========================================================================

  /**
   * 将用例摘要列表转换为列式紧凑格式以节省 ~60% Token：
   * {columns: ["id","name","service","kind","status","pending","paramCount"], rows: [[...], ...]}
   * 保留 total / offset / limit / returnedCount / hasMore。
   */
  public static JsonObject buildCompactCasesResponse(
      JsonObject pageResult, List<JsonObject> summarizedItems) {
    List<JsonObject> items = summarizedItems;
    if (items == null) {
      items = new ArrayList<JsonObject>();
      if (pageResult != null && pageResult.has("items") && pageResult.get("items").isJsonArray()) {
        JsonArray raw = pageResult.getAsJsonArray("items");
        for (int i = 0; i < raw.size(); i++) {
          JsonElement el = raw.get(i);
          if (el != null && el.isJsonObject()) {
            items.add(el.getAsJsonObject());
          }
        }
      }
    }

    JsonArray columns = new JsonArray();
    for (int i = 0; i < COMPACT_CASE_COLUMNS.length; i++) {
      columns.add(COMPACT_CASE_COLUMNS[i]);
    }

    JsonArray rows = new JsonArray();
    for (int i = 0; i < items.size(); i++) {
      JsonObject item = items.get(i);
      if (item == null) {
        continue;
      }
      String idVal = firstNonEmpty(s(item, "id"), s(item, "caseId"));
      String nameVal = s(item, "name");
      String serviceVal = s(item, "service");
      String kindVal = s(item, "kind");
      if (kindVal.isEmpty()) {
        kindVal = McpMetadataInspector.safeSqlKind(s(item, "oldScript"), s(item, "newScript"));
      }
      String statusVal = s(item, "status");
      boolean pendingVal = b(item, "pending");
      int paramCount = resolveParamCount(item);

      JsonArray row = new JsonArray();
      row.add(idVal);
      row.add(nameVal);
      row.add(serviceVal);
      row.add(kindVal);
      row.add(statusVal);
      row.add(pendingVal);
      row.add(paramCount);
      rows.add(row);
    }

    int returnedCount = rows.size();
    int offset = pageResult != null ? Math.max(0, n(pageResult, "offset", 0)) : 0;
    int limit = pageResult != null ? n(pageResult, "limit", returnedCount) : returnedCount;
    int total =
        pageResult != null ? n(pageResult, "total", offset + returnedCount) : returnedCount;
    boolean hasMore =
        (pageResult != null && pageResult.has("hasMore") && !pageResult.get("hasMore").isJsonNull())
            ? b(pageResult, "hasMore")
            : (offset + returnedCount < total);

    JsonObject out = new JsonObject();
    out.addProperty("format", "compact");
    out.addProperty("total", total);
    out.addProperty("offset", offset);
    out.addProperty("limit", limit);
    out.addProperty("returnedCount", returnedCount);
    out.addProperty("hasMore", hasMore);
    out.add("columns", columns);
    out.add("rows", rows);

    if (pageResult != null) {
      String taskId = s(pageResult, "taskId").trim();
      if (!taskId.isEmpty()) {
        out.addProperty("taskId", taskId);
      }
      String nextHint = s(pageResult, "nextHint").trim();
      if (!nextHint.isEmpty()) {
        out.addProperty("nextHint", nextHint);
      }
    }
    return out;
  }

  private static int resolveParamCount(JsonObject item) {
    if (item == null) {
      return 0;
    }
    if (item.has("paramCount") && item.get("paramCount").isJsonPrimitive()) {
      return Math.max(0, n(item, "paramCount", 0));
    }
    if (item.has("paramNames") && item.get("paramNames").isJsonArray()) {
      return item.getAsJsonArray("paramNames").size();
    }
    if (item.has("params") && !item.get("params").isJsonNull()) {
      JsonElement p = item.get("params");
      if (p.isJsonArray()) {
        return p.getAsJsonArray().size();
      }
      if (p.isJsonObject()) {
        return p.getAsJsonObject().size();
      }
    }
    return 0;
  }

  // =========================================================================
  // Common internal helpers
  // =========================================================================

  private static JsonArray toJsonStringArray(Iterable<String> items) {
    JsonArray arr = new JsonArray();
    if (items != null) {
      for (String item : items) {
        if (item != null) {
          arr.add(item);
        }
      }
    }
    return arr;
  }

  private static String firstNonEmpty(String... candidates) {
    if (candidates == null) {
      return "";
    }
    for (int i = 0; i < candidates.length; i++) {
      String c = candidates[i];
      if (c != null && !c.trim().isEmpty()) {
        return c.trim();
      }
    }
    return "";
  }

  private static String safeStr(String text) {
    return text == null ? "" : text;
  }

  private static String trimOrEmpty(String text) {
    return text == null ? "" : text.trim();
  }

  private static String trimLower(String text) {
    return text == null ? "" : text.trim().toLowerCase(Locale.ROOT);
  }

  private static String trimUpper(String text) {
    return text == null ? "" : text.trim().toUpperCase(Locale.ROOT);
  }
}
