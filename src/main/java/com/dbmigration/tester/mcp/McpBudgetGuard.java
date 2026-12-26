package com.dbmigration.tester.mcp;

import static com.dbmigration.tester.util.JsonUtil.jo;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 128k 上下文 MCP 响应预算守卫：
 * - G_MCP 保留显式 JsonNull（修复 Oracle "" vs GaussDB null 右侧蒸发问题）
 * - stripEmptyObject 剔除非数据区 null/空串/次级装饰空数组
 * - estimateTokens 提供零依赖 BPE 加权 Token 估算
 * - 四级语义优先级裁剪 + 同级多数组对称缩容 + 强一致续读契约 + 结构化骨架兜底（废除双重转义 preview）
 */
public final class McpBudgetGuard {

  public static final int DEFAULT_MAX_RESPONSE_CHARS = 12000;
  public static final int MIN_RESPONSE_CHARS = 2000;
  public static final int MAX_RESPONSE_CHARS = 60000;

  // Compact Gson without pretty-printing, without HTML escaping (<, >, =, &), WITH nulls serialized
  // so JsonNull preserved inside PRESERVE_DATA_KEYS is never silently dropped.
  public static final Gson G_MCP =
      new GsonBuilder().disableHtmlEscaping().serializeNulls().create();

  // Tier 1: low-value / noisy / secondary arrays — trimmed or cleared first
  private static final Set<String> TIER1_ARRAY_KEYS =
      new HashSet<String>(
          Arrays.asList(
              "commonColumns",
              "referencedCommonColumns",
              "attempts",
              "reviewHistory",
              "branches",
              "importedCaseIds",
              "candidates"));

  // Non-paginated batch execution tools that must NEVER receive bogus hasMore/nextOffset hints
  private static final Set<String> NON_PAGINATED_BATCH_TOOLS =
      new HashSet<String>(
          Arrays.asList(
              "run_select_tests",
              "run_dml_rollback",
              "validate_test_parameters",
              "generate_test_parameters"));

  // Top-level paginated / batch arrays trimmed outer-first in Tier 2A
  private static final Set<String> OUTER_PAGE_ARRAY_KEYS =
      new HashSet<String>(Arrays.asList("items", "results", "commits", "clusters"));

  // Candidate top-level arrays evaluated by continuation contract (includes compact "rows")
  private static final String[] CONTINUATION_ARRAY_KEYS =
      new String[] {"items", "rows", "results", "commits", "clusters"};

  // Tier 2: primary and structural arrays subject to proportional / symmetric trimming
  private static final Set<String> TIER2_ARRAY_KEYS =
      new HashSet<String>(
          Arrays.asList(
              "items",
              "results",
              "rows",
              "tables",
              "columns",
              "referencedColumns",
              "onlyInOracle",
              "onlyInGauss",
              "typeDiffs",
              "columnMetaDiffs",
              "diffSamples",
              "beforeDiffSamples",
              "afterDiffSamples",
              "diffs",
              "fieldDiffs",
              "commits",
              "clusters",
              "indexes",
              "logs",
              "plan",
              "bindValues",
              "services",
              "sources"));

  // Arrays whose string cells may be truncated in Tier 3 if still over budget
  private static final Set<String> CELL_TRUNCATE_ARRAY_KEYS =
      new HashSet<String>(
          Arrays.asList(
              "rows",
              "diffSamples",
              "beforeDiffSamples",
              "afterDiffSamples",
              "diffs",
              "fieldDiffs",
              "bindValues"));

  private static final Set<String> SQL_STRING_KEYS =
      new HashSet<String>(
          Arrays.asList(
              "oldScript",
              "newScript",
              "renderedSql",
              "renderedOldSql",
              "renderedNewSql",
              "sql",
              "targetSql",
              "sqlDiff"));

  private static final Set<String> ERROR_STRING_KEYS =
      new HashSet<String>(Arrays.asList("sanitizedError", "error"));

  private static final Set<String> PRESERVE_DATA_KEYS =
      new HashSet<String>(
          Arrays.asList(
              "params",
              "rows",
              "columns",
              "diffSamples",
              "beforeDiffSamples",
              "afterDiffSamples",
              "fieldDiffs",
              "bindValues"));

  // Primary data arrays preserved even when empty so callers never hit missing-key issues;
  // secondary decorative arrays (onlyInOracle/onlyInGauss/typeDiffs/columnMetaDiffs/attempts/
  // reviewHistory/branches/commonColumns/referencedCommonColumns/errors etc.) are stripped when empty.
  private static final Set<String> PRESERVE_EMPTY_ARRAY_KEYS =
      new HashSet<String>(
          Arrays.asList(
              "items",
              "results",
              "rows",
              "columns",
              "tables",
              "services",
              "commits",
              "clusters",
              "logs",
              "batches"));

  private static final Set<String> FALLBACK_PROTECTED_KEYS =
      new HashSet<String>(
          Arrays.asList(
              "id",
              "caseId",
              "taskId",
              "batchId",
              "status",
              "ok",
              "errorCode",
              "failedSide",
              "category",
              "service",
              "name",
              "type",
              "mode",
              "side",
              "sourceId",
              "resumeHint",
              "nextHint"));

  private static final String[] FALLBACK_SCALAR_KEYS =
      new String[] {
        "status",
        "ok",
        "caseId",
        "taskId",
        "batchId",
        "service",
        "name",
        "type",
        "mode",
        "side",
        "sourceId",
        "errorCode",
        "failedSide",
        "category",
        "difference",
        "total",
        "totalCommits",
        "returnedCount",
        "offset",
        "limit",
        "hasMore",
        "nextOffset",
        "count",
        "passed",
        "failed",
        "review",
        "diff",
        "validCount",
        "readyCount",
        "oracleCount",
        "gaussCount",
        "oracleAffected",
        "gaussAffected"
      };

  private static final int MAX_TRIM_ROUNDS = 64;
  private static final int MAX_TRUNCATED_ARRAY_REPORT = 12;
  private static final int INNER_GROUP_PREFER_MIN_CHARS = 180;
  private static final String TRUNCATED_SUFFIX = "...(truncated)";
  private static final String HEAD_TAIL_MARKER = "...[已省略]...";

  private static final Pattern INDEX_SEGMENT_PATTERN = Pattern.compile("\\[\\d+\\]");
  private static final Pattern SIDE_SEGMENT_PATTERN =
      Pattern.compile("(^|\\.)(source|target)(?=\\.|$)");
  private static final Pattern ENGINE_SIDE_SEGMENT_PATTERN =
      Pattern.compile("(^|\\.)(oracle|gauss)(?=\\.|$)");
  private static final Pattern PHASE_SIDE_PATTERN =
      Pattern.compile("(^|\\.)(beforeOracle|beforeGauss|afterOracle|afterGauss)(?=\\.|$)");
  private static final Pattern PHASE_COMP_PATTERN =
      Pattern.compile("(^|\\.)(beforeComparison|afterComparison)(?=\\.|$)");
  private static final Pattern PHASE_SAMPLES_PATTERN =
      Pattern.compile("(^|\\.)(beforeDiffSamples|afterDiffSamples)(?=\\.|$)");
  private static final Pattern ONLY_IN_SIDE_PATTERN =
      Pattern.compile("(^|\\.)(onlyInOracle|onlyInGauss)(?=\\.|$)");

  private McpBudgetGuard() {}

  /**
   * 零依赖 BPE 加权 Token 估算器（适配 128k 中英文+JSON/SQL 混排）：
   * CJK (>= 0x2E80) * 0.75 + JSON 标点 ({}[]":,) * 0.55 + 其余 ASCII * 0.28，向上取整。
   */
  public static int estimateTokens(String text) {
    if (text == null || text.isEmpty()) {
      return 0;
    }
    double sum = 0.0d;
    int len = text.length();
    for (int i = 0; i < len; i++) {
      char c = text.charAt(i);
      if (c >= 0x2E80) {
        sum += 0.75d;
      } else if (c == '{'
          || c == '}'
          || c == '['
          || c == ']'
          || c == '"'
          || c == ':'
          || c == ',') {
        sum += 0.55d;
      } else {
        sum += 0.28d;
      }
    }
    return (int) Math.ceil(sum);
  }

  public static BudgetOutcome enforceBudget(JsonObject payload, int maxChars) {
    return enforceBudget(payload, maxChars, null);
  }

  public static BudgetOutcome enforceBudget(JsonObject payload, int maxChars, String toolName) {
    return enforceBudgetInternal(payload, maxChars, toolName, true);
  }

  static BudgetOutcome enforceBudgetInPlace(
      JsonObject ownedPayload, int maxChars, String toolName) {
    return enforceBudgetInternal(ownedPayload, maxChars, toolName, false);
  }

  private static BudgetOutcome enforceBudgetInternal(
      JsonObject payload, int maxChars, String toolName, boolean copyBeforeMutate) {
    JsonObject safePayload = payload == null ? new JsonObject() : payload;
    int estimatedRawChars = jsonLength(safePayload);
    if (estimatedRawChars <= maxChars) {
      String serialized = G_MCP.toJson(safePayload);
      if (serialized.length() <= maxChars) {
        return new BudgetOutcome(serialized, false, serialized.length(), 0, false);
      }
      estimatedRawChars = serialized.length();
    }
    int rawChars = estimatedRawChars;
    if (maxChars <= 0) {
      return new BudgetOutcome("", true, rawChars, 0, true);
    }
    if (maxChars == 1) {
      return new BudgetOutcome("0", true, rawChars, 0, true);
    }

    FallbackSnapshot fallbackSnap = captureFallbackSnapshot(safePayload);
    JsonObject working = copyBeforeMutate ? safePayload.deepCopy() : safePayload;
    Map<String, TrimRecord> trimRecords = new LinkedHashMap<String, TrimRecord>();
    if (maxChars < 120) {
      String hint = buildResumeHint(toolName, working);
      return buildStructuredFallback(working, fallbackSnap, trimRecords, maxChars, rawChars, 0, hint);
    }

    int metaReserve = Math.min(380, Math.max(80, maxChars / 6));
    int targetBudget = Math.max(40, maxChars - metaReserve);
    int currentLen = rawChars;

    // Tier 1: Priority cleanup / shrinking of low-value decorative & noisy arrays
    currentLen = runTier1Cleanup(working, targetBudget, currentLen, trimRecords);

    // Tier 2A: Outer-first shrinking for top-level paginated / batch arrays
    if (currentLen > targetBudget) {
      currentLen = runTier2OuterPages(working, targetBudget, currentLen, trimRecords, toolName);
    }

    // Tier 2B: Sibling-symmetric proportional shrinking across remaining arrays
    if (currentLen > targetBudget) {
      currentLen = runTier2Symmetric(working, targetBudget, currentLen, trimRecords);
    }

    // Tier 3: Oversized array cell truncation + proportional SQL scaling + head/tail error trim
    if (currentLen > targetBudget) {
      currentLen = runTier3Strings(working, targetBudget, currentLen);
    }

    int totalOmitted = sumOmitted(trimRecords);

    // Continuation contract: keep pagination / side counts consistent & attach tailored resumeHint
    applyContinuationContract(working, trimRecords, rawChars, maxChars, totalOmitted, toolName);

    String finalJson = G_MCP.toJson(working);
    if (finalJson.length() <= maxChars) {
      return new BudgetOutcome(finalJson, true, rawChars, totalOmitted, false);
    }

    // Polish pass before Tier 4: shed residual small overage caused by injected continuation metadata
    finalJson = runFinalPolish(working, maxChars, rawChars, trimRecords, toolName);
    totalOmitted = sumOmitted(trimRecords);
    if (finalJson != null && finalJson.length() <= maxChars) {
      return new BudgetOutcome(finalJson, true, rawChars, totalOmitted, false);
    }

    // Tier 4: Structured compact skeleton fallback (uses pre-mutation snapshot for error/clusters/truncatedArrays)
    String resumeHint = buildResumeHint(toolName, working);
    return buildStructuredFallback(
        working, fallbackSnap, trimRecords, maxChars, rawChars, totalOmitted, resumeHint);
  }

  private static int runTier1Cleanup(
      JsonObject working,
      int targetBudget,
      int currentLen,
      Map<String, TrimRecord> trimRecords) {
    int rounds = 0;
    while (currentLen > targetBudget && rounds < 12) {
      rounds++;
      List<ArrayEntry> entries = new ArrayList<ArrayEntry>();
      collectArrays(working, "", null, null, TIER1_ARRAY_KEYS, 1, entries);
      if (entries.isEmpty()) {
        break;
      }
      int totalBytes = 0;
      for (ArrayEntry e : entries) {
        totalBytes += e.serializedLength;
      }
      int overage = currentLen - targetBudget;
      boolean clearAll = overage >= (int) (totalBytes * 0.85d);
      double keepRatio =
          clearAll
              ? 0.0d
              : Math.max(0.0d, ((double) (totalBytes - overage) / (double) Math.max(1, totalBytes)) * 0.90d);

      int removedThisRound = 0;
      for (ArrayEntry e : entries) {
        int size = e.array.size();
        int targetSize = clearAll ? 0 : (int) Math.floor(size * keepRatio);
        if (targetSize >= size) {
          targetSize = size - 1;
        }
        if (targetSize < 0) {
          targetSize = 0;
        }
        int removed = trimArrayToSize(e, targetSize, trimRecords);
        removedThisRound += removed;
        if (e.array.size() == 0 && e.parentObject != null && e.key != null) {
          e.parentObject.remove(e.key);
        }
      }
      if (removedThisRound == 0) {
        break;
      }
      currentLen = jsonLength(working);
    }
    return currentLen;
  }

  private static int runTier2OuterPages(
      JsonObject working,
      int targetBudget,
      int currentLen,
      Map<String, TrimRecord> trimRecords,
      String toolName) {
    String tool = toolName == null ? "" : toolName.trim();
    boolean allowCompactRows =
        !NON_PAGINATED_BATCH_TOOLS.contains(tool)
            && !"query_test_data".equals(tool)
            && (working.has("offset") || working.has("hasMore"));
    int rounds = 0;
    while (currentLen > targetBudget && rounds < 16) {
      rounds++;
      ArrayEntry bestOuter = null;
      for (Map.Entry<String, JsonElement> entry : working.entrySet()) {
        String key = entry.getKey();
        if (!OUTER_PAGE_ARRAY_KEYS.contains(key) && !(allowCompactRows && "rows".equals(key))) {
          continue;
        }
        JsonElement val = entry.getValue();
        if (val == null || !val.isJsonArray()) {
          continue;
        }
        JsonArray arr = val.getAsJsonArray();
        if (arr.size() <= 1) {
          continue;
        }
        int len = jsonLength(arr);
        if (bestOuter == null || len > bestOuter.serializedLength) {
          bestOuter = new ArrayEntry(key, key, working, arr, len);
        }
      }
      if (bestOuter == null) {
        break;
      }
      int size = bestOuter.array.size();
      int overage = currentLen - targetBudget;
      int arrayBytes = Math.max(1, bestOuter.serializedLength);
      int targetSize;
      if (overage >= arrayBytes) {
        targetSize = 1;
      } else {
        double keepRatio = ((double) (arrayBytes - overage) / (double) arrayBytes) * 0.94d;
        targetSize = Math.max(1, (int) Math.floor(size * keepRatio));
        if (targetSize >= size) {
          targetSize = size - 1;
        }
      }
      int removed = trimArrayToSize(bestOuter, targetSize, trimRecords);
      if (removed == 0) {
        break;
      }
      currentLen = jsonLength(working);
    }
    return currentLen;
  }

  private static int runTier2Symmetric(
      JsonObject working,
      int targetBudget,
      int currentLen,
      Map<String, TrimRecord> trimRecords) {
    int rounds = 0;
    while (currentLen > targetBudget && rounds < MAX_TRIM_ROUNDS) {
      rounds++;
      List<ArrayEntry> all = new ArrayList<ArrayEntry>();
      collectArrays(working, "", null, null, TIER2_ARRAY_KEYS, 2, all);
      if (all.isEmpty()) {
        break;
      }

      // Group sibling arrays by normalized symmetry pattern (e.g. source.rows & target.rows,
      // tables[*].source.columns & tables[*].target.columns, tables[*].typeDiffs)
      Map<String, List<ArrayEntry>> groups = new LinkedHashMap<String, List<ArrayEntry>>();
      for (ArrayEntry entry : all) {
        String gk = symmetryGroupKey(entry.path);
        List<ArrayEntry> list = groups.get(gk);
        if (list == null) {
          list = new ArrayList<ArrayEntry>();
          groups.put(gk, list);
        }
        list.add(entry);
      }

      List<ArrayEntry> chosenGroup = pickBestSymmetricGroup(groups);
      if (chosenGroup == null || chosenGroup.isEmpty()) {
        break;
      }

      int groupBytes = 0;
      for (ArrayEntry e : chosenGroup) {
        groupBytes += e.serializedLength;
      }
      int overage = currentLen - targetBudget;
      double keepRatio;
      if (overage >= groupBytes) {
        keepRatio = 0.0d;
      } else {
        keepRatio = ((double) (groupBytes - overage) / (double) Math.max(1, groupBytes)) * 0.92d;
      }

      int removedThisRound = 0;
      for (ArrayEntry e : chosenGroup) {
        int size = e.array.size();
        if (size <= 1) {
          continue;
        }
        int targetSize = Math.max(1, (int) Math.floor(size * keepRatio));
        if (targetSize >= size) {
          targetSize = size - 1;
        }
        removedThisRound += trimArrayToSize(e, targetSize, trimRecords);
      }
      if (removedThisRound == 0) {
        break;
      }
      currentLen = jsonLength(working);
    }
    return currentLen;
  }

  private static List<ArrayEntry> pickBestSymmetricGroup(Map<String, List<ArrayEntry>> groups) {
    List<ArrayEntry> bestNonContainer = null;
    int bestNonContainerBytes = -1;
    List<ArrayEntry> bestFallback = null;
    int bestFallbackBytes = -1;

    for (Map.Entry<String, List<ArrayEntry>> entry : groups.entrySet()) {
      String groupKey = entry.getKey();
      List<ArrayEntry> list = entry.getValue();
      int totalBytes = 0;
      for (ArrayEntry ae : list) {
        totalBytes += ae.serializedLength;
      }
      boolean isContainer = "tables".equals(groupKey);
      if (!isContainer && totalBytes > bestNonContainerBytes) {
        bestNonContainer = list;
        bestNonContainerBytes = totalBytes;
      }
      if (totalBytes > bestFallbackBytes) {
        bestFallback = list;
        bestFallbackBytes = totalBytes;
      }
    }

    if (bestNonContainer != null && bestNonContainerBytes >= INNER_GROUP_PREFER_MIN_CHARS) {
      return bestNonContainer;
    }
    return bestFallback != null ? bestFallback : bestNonContainer;
  }

  private static int runTier3Strings(JsonObject working, int targetBudget, int currentLen) {
    // 3A. Truncate oversized cells inside data/diff arrays (300 chars) before shrinking SQL
    if (truncateArrayCells(working, null, 300)) {
      currentLen = jsonLength(working);
      if (currentLen <= targetBudget) {
        return currentLen;
      }
    }

    // 3B. Dynamically scale SQL strings proportionally to current overage (no 600-char cliff!)
    int sqlTotal = sumStringLengths(working, SQL_STRING_KEYS);
    if (sqlTotal > 0 && currentLen > targetBudget) {
      int overage = currentLen - targetBudget;
      if (overage < sqlTotal) {
        double ratio =
            Math.max(0.15d, ((double) (sqlTotal - overage) / (double) sqlTotal) * 0.94d);
        if (scaleSqlStringsProportionally(working, ratio, 200)) {
          currentLen = jsonLength(working);
          if (currentLen <= targetBudget) {
            return currentLen;
          }
        }
      }
      int[] sqlCaps = new int[] {2000, 1200, 800, 400, 200};
      for (int cap : sqlCaps) {
        if (truncateKeyedStrings(working, SQL_STRING_KEYS, cap, false)) {
          currentLen = jsonLength(working);
          if (currentLen <= targetBudget) {
            return currentLen;
          }
        }
      }
    }

    // 3C. Head-and-tail truncation for error strings (keep 45% head + ...[已省略]... + 45% tail)
    if (currentLen > targetBudget) {
      int[] errCaps = new int[] {1200, 800, 500, 300, 160};
      for (int cap : errCaps) {
        if (truncateKeyedStrings(working, ERROR_STRING_KEYS, cap, true)) {
          currentLen = jsonLength(working);
          if (currentLen <= targetBudget) {
            return currentLen;
          }
        }
      }
    }

    // 3D. Tighten array cell strings to 120 chars & trim other unusually long string fields (>400 -> 240)
    if (currentLen > targetBudget) {
      if (truncateArrayCells(working, null, 120)) {
        currentLen = jsonLength(working);
        if (currentLen <= targetBudget) {
          return currentLen;
        }
      }
      if (truncateOtherLongStrings(working, 400, 240)) {
        currentLen = jsonLength(working);
      }
    }
    return currentLen;
  }

  private static String runFinalPolish(
      JsonObject working,
      int maxChars,
      int rawChars,
      Map<String, TrimRecord> trimRecords,
      String toolName) {
    // Attempt 1-2 extra rounds of trimming targeting maxChars directly
    int currentLen = jsonLength(working);
    int polishTarget = Math.max(40, maxChars - 24);
    if (currentLen > maxChars) {
      currentLen = runTier2OuterPages(working, polishTarget, currentLen, trimRecords, toolName);
      if (currentLen > polishTarget) {
        currentLen = runTier2Symmetric(working, polishTarget, currentLen, trimRecords);
      }
      if (currentLen > polishTarget) {
        currentLen = runTier3Strings(working, polishTarget, currentLen);
      }
      applyContinuationContract(
          working, trimRecords, rawChars, maxChars, sumOmitted(trimRecords), toolName);
      if (jsonLength(working) <= maxChars) {
        String candidate = G_MCP.toJson(working);
        if (candidate.length() <= maxChars) {
          return candidate;
        }
      }
    }

    // Drop optional truncatedArrays map if that alone fits cleanly
    if (working.has("truncatedArrays")) {
      working.remove("truncatedArrays");
      if (jsonLength(working) <= maxChars) {
        String candidate = G_MCP.toJson(working);
        if (candidate.length() <= maxChars) {
          return candidate;
        }
      }
    }

    // Shorten resumeHint if needed
    if (working.has("resumeHint")) {
      working.addProperty("resumeHint", "已按预算裁剪，请分页或缩小范围");
      if (jsonLength(working) <= maxChars) {
        String candidate = G_MCP.toJson(working);
        if (candidate.length() <= maxChars) {
          return candidate;
        }
      }
    }
    return null;
  }

  private static void applyContinuationContract(
      JsonObject working,
      Map<String, TrimRecord> trimRecords,
      int rawChars,
      int maxChars,
      int totalOmitted,
      String toolName) {
    String tool = toolName == null ? "" : toolName.trim();
    boolean nonPaginatedTool =
        NON_PAGINATED_BATCH_TOOLS.contains(tool) || "query_test_data".equals(tool);

    // 1. Paginated top-level arrays (including compact "rows"): sync returnedCount, recompute hasMore, set nextOffset
    for (String pageKey : CONTINUATION_ARRAY_KEYS) {
      if (trimRecords.containsKey(pageKey)
          && working.has(pageKey)
          && working.get(pageKey).isJsonArray()) {
        JsonArray arr = working.getAsJsonArray(pageKey);
        int returned = arr.size();
        working.addProperty("returnedCount", returned);
        if (nonPaginatedTool) {
          working.remove("nextOffset");
        } else {
          boolean hasExplicitPagination =
              working.has("offset") || working.has("hasMore") || working.has("limit");
          boolean allowPagination;
          if ("rows".equals(pageKey)) {
            allowPagination = working.has("offset") || working.has("hasMore");
          } else if ("results".equals(pageKey)) {
            allowPagination = hasExplicitPagination;
          } else if ("commits".equals(pageKey)) {
            allowPagination =
                hasExplicitPagination || working.has("total") || working.has("totalCommits");
          } else {
            allowPagination = hasExplicitPagination || working.has("total");
          }
          if (allowPagination) {
            int offset = getIntOrDefault(working, "offset", 0);
            int origSize = trimRecords.get(pageKey).before;
            int fallbackTotal =
                ("commits".equals(pageKey) && working.has("totalCommits"))
                    ? getIntOrDefault(working, "totalCommits", offset + origSize)
                    : (offset + origSize);
            int total =
                working.has("total")
                    ? getIntOrDefault(working, "total", fallbackTotal)
                    : fallbackTotal;
            if (total < offset + origSize) {
              total = offset + origSize;
            }
            boolean hasMore = (offset + returned) < total;
            working.addProperty("hasMore", hasMore);
            if (hasMore) {
              working.addProperty("nextOffset", offset + returned);
            } else {
              working.remove("nextOffset");
            }
          }
        }
        break;
      }
    }

    // 2. Sync row counts on top-level rows & dual-side source.rows / target.rows
    if (trimRecords.containsKey("rows")
        && working.has("rows")
        && working.get("rows").isJsonArray()) {
      working.addProperty("returnedCount", working.getAsJsonArray("rows").size());
    }
    syncSideReturnedCount(working, "source", trimRecords);
    syncSideReturnedCount(working, "target", trimRecords);

    // 3. Detailed per-path truncatedArrays map
    JsonObject truncMap = buildTruncatedArraysObject(trimRecords);
    if (truncMap.size() > 0) {
      working.add("truncatedArrays", truncMap);
    } else {
      working.remove("truncatedArrays");
    }

    working.addProperty("truncated", true);
    if (totalOmitted > 0) {
      working.addProperty("omittedItems", totalOmitted);
    } else {
      working.remove("omittedItems");
    }
    working.addProperty("budgetChars", maxChars);
    working.addProperty("rawChars", rawChars);
    working.addProperty("resumeHint", buildResumeHint(toolName, working));
  }

  private static JsonObject buildTruncatedArraysObject(Map<String, TrimRecord> trimRecords) {
    JsonObject truncMap = new JsonObject();
    if (trimRecords == null || trimRecords.isEmpty()) {
      return truncMap;
    }
    int added = 0;
    for (TrimRecord rec : trimRecords.values()) {
      if (added >= MAX_TRUNCATED_ARRAY_REPORT) {
        break;
      }
      if (rec.before <= rec.returned) {
        continue;
      }
      JsonObject info = new JsonObject();
      info.addProperty("returned", rec.returned);
      info.addProperty("before", rec.before);
      truncMap.add(rec.path, info);
      added++;
    }
    return truncMap;
  }

  private static void syncSideReturnedCount(
      JsonObject working, String sideKey, Map<String, TrimRecord> trimRecords) {
    String path = sideKey + ".rows";
    if (!trimRecords.containsKey(path)) {
      return;
    }
    if (working.has(sideKey) && working.get(sideKey).isJsonObject()) {
      JsonObject sideObj = working.getAsJsonObject(sideKey);
      if (sideObj.has("rows") && sideObj.get("rows").isJsonArray()) {
        sideObj.addProperty("returnedCount", sideObj.getAsJsonArray("rows").size());
        sideObj.addProperty("truncated", true);
      }
    }
  }

  private static String buildResumeHint(String toolName, JsonObject working) {
    String tool = toolName == null ? "" : toolName.trim();

    if (!NON_PAGINATED_BATCH_TOOLS.contains(tool)
        && !"query_test_data".equals(tool)
        && working.has("nextOffset")
        && isNumberPrimitive(working.get("nextOffset"))) {
      int nextOffset = working.get("nextOffset").getAsInt();
      int returned = getIntOrDefault(working, "returnedCount", 10);
      int suggestedLimit = Math.max(5, returned);
      String base =
          "已按预算裁剪，续读请传 offset=" + nextOffset + ", limit=" + suggestedLimit;
      if ("analyze_failed_cases".equals(tool)) {
        return base + "；或传 view='clusters' / summaryOnly=true 聚合查看";
      }
      return base;
    }

    if ("get_case_detail".equals(tool)) {
      return "已按预算裁剪，可传 sqlView='diff' 或 includeMeta=false 缩减返回体积";
    }
    if ("get_table_metadata".equals(tool)) {
      return "已按预算裁剪，可传 mode='referenced' 或减少 tables 数量";
    }
    if ("run_select_tests".equals(tool)
        || "validate_test_parameters".equals(tool)
        || "generate_test_parameters".equals(tool)
        || "run_dml_rollback".equals(tool)) {
      return "已按预算裁剪，可传 onlyNonPass=true 或减少 caseIds 数量";
    }
    if ("query_test_data".equals(tool)) {
      return "已按预算裁剪，可减小 limit、精简查询列或调小 maxCellChars";
    }
    if ("compare_ad_hoc_sql".equals(tool) || "render_and_explain_sql".equals(tool)) {
      return "已按预算裁剪，请缩小查询列或结果行数后重试";
    }
    if ("analyze_failed_cases".equals(tool)) {
      return "已按预算裁剪，可传 view='clusters'、summaryOnly=true 或按 category/errorCode 过滤";
    }
    if ("scan_sql_changes".equals(tool)) {
      return "已按预算裁剪，请调 manage_task(action='scan_results') 分页读取扫描结果";
    }

    // Shape-based inference when toolName is omitted
    if (working.has("oldScript") || working.has("newScript")) {
      return "已按预算裁剪，可传 sqlView='diff' 或 includeMeta=false 缩减返回体积";
    }
    if (working.has("tables")) {
      return "已按预算裁剪，可传 mode='referenced' 或减少 tables 数量";
    }
    if (working.has("rows")
        || (working.has("source")
            && working.get("source").isJsonObject()
            && working.getAsJsonObject("source").has("rows"))) {
      return "已按预算裁剪，可减小 limit、精简查询列或调小 maxCellChars";
    }
    if (working.has("results")) {
      return "已按预算裁剪，可传 onlyNonPass=true 或减少 caseIds 数量";
    }
    return "已按预算裁剪，请增加过滤条件或缩小查询范围";
  }

  /**
   * Tier 4: Structured compact skeleton fallback (NO double-escaped "preview" string).
   * Uses pre-mutation snapshot so Tier 2/3/finalPolish never degrade error (up to 400 chars),
   * clusters (up to 5 items), summaryByCategory, or truncatedArrays before Tier 4 runs.
   * Guarantees valid JSON strictly <= maxChars (returns "0" for maxChars==1, "" for maxChars<=0).
   */
  private static BudgetOutcome buildStructuredFallback(
      JsonObject working,
      FallbackSnapshot snap,
      Map<String, TrimRecord> trimRecords,
      int maxChars,
      int rawChars,
      int omittedItems,
      String resumeHint) {
    if (maxChars <= 0) {
      return new BudgetOutcome("", true, rawChars, omittedItems, true);
    }
    if (maxChars == 1) {
      return new BudgetOutcome("0", true, rawChars, omittedItems, true);
    }

    JsonObject skel = new JsonObject();
    skel.addProperty("truncated", true);
    skel.addProperty("fallbackUsed", true);
    skel.addProperty("budgetChars", maxChars);
    skel.addProperty("rawChars", rawChars);

    if (jsonLength(skel) > maxChars) {
      JsonObject compact = jo("truncated", true, "fallbackUsed", true, "budgetChars", maxChars);
      String cJson = G_MCP.toJson(compact);
      if (cJson.length() <= maxChars) {
        return new BudgetOutcome(cJson, true, rawChars, omittedItems, true);
      }
      String tiny = "{\"truncated\":true,\"fallbackUsed\":true}";
      if (tiny.length() <= maxChars) {
        return new BudgetOutcome(tiny, true, rawChars, omittedItems, true);
      }
      String bare = "{\"truncated\":true}";
      if (bare.length() <= maxChars) {
        return new BudgetOutcome(bare, true, rawChars, omittedItems, true);
      }
      String emptyObj = "{}";
      return new BudgetOutcome(emptyObj, true, rawChars, omittedItems, true);
    }

    if (omittedItems > 0) {
      tryAdd(skel, "omittedItems", new JsonPrimitive(omittedItems), maxChars);
    }

    // Preserve tailored resumeHint (or shortened version if budget is very tight)
    if (resumeHint != null && !resumeHint.isEmpty()) {
      if (!tryAdd(skel, "resumeHint", new JsonPrimitive(resumeHint), maxChars)) {
        tryAdd(skel, "resumeHint", new JsonPrimitive("已触发骨架兜底，请缩小范围"), maxChars);
      }
    }

    // Preserve top-level high-value scalar & pagination fields (prefer updated continuation fields in working)
    for (String key : FALLBACK_SCALAR_KEYS) {
      JsonElement el = working.has(key) ? working.get(key) : null;
      if ((el == null || el.isJsonNull() || !el.isJsonPrimitive()) && snap != null) {
        el = snap.scalars.get(key);
      }
      if (el == null || el.isJsonNull() || !el.isJsonPrimitive()) {
        continue;
      }
      JsonElement val = el;
      if (el.getAsJsonPrimitive().isString()) {
        String sv = el.getAsString();
        if (sv.length() > 160) {
          val = new JsonPrimitive(truncatePlain(sv, 160));
        }
      }
      tryAdd(skel, key, val, maxChars);
    }

    // Preserve truncated sanitizedError / error (head + tail, up to 400 chars from pre-Tier3 snapshot)
    String errKey = snap != null ? snap.errorKey : null;
    String errText = snap != null ? snap.errorText : null;
    if (errKey == null || errText == null) {
      errKey =
          working.has("sanitizedError")
              ? "sanitizedError"
              : (working.has("error") ? "error" : null);
      if (errKey != null
          && working.get(errKey) != null
          && working.get(errKey).isJsonPrimitive()
          && working.get(errKey).getAsJsonPrimitive().isString()) {
        errText = working.get(errKey).getAsString();
      }
    }
    if (errKey != null && errText != null && !errText.isEmpty()) {
      int[] errCaps = new int[] {400, 240, 140, 80};
      for (int cap : errCaps) {
        if (tryAdd(skel, errKey, new JsonPrimitive(truncateHeadTail(errText, cap)), maxChars)) {
          break;
        }
      }
    }

    // Preserve summaryByCategory (from pre-mutation snapshot)
    JsonObject summarySrc =
        (snap != null && snap.summaryByCategory != null)
            ? snap.summaryByCategory
            : (working.has("summaryByCategory") && working.get("summaryByCategory").isJsonObject()
                ? working.getAsJsonObject("summaryByCategory")
                : null);
    if (summarySrc != null) {
      if (!tryAdd(skel, "summaryByCategory", summarySrc.deepCopy(), maxChars)) {
        JsonObject partial = new JsonObject();
        for (Map.Entry<String, JsonElement> e : summarySrc.entrySet()) {
          partial.add(e.getKey(), e.getValue().deepCopy());
          skel.add("summaryByCategory", partial);
          if (jsonLength(skel) > maxChars) {
            partial.remove(e.getKey());
            break;
          }
        }
        if (partial.size() == 0) {
          skel.remove("summaryByCategory");
        }
      }
    }

    // Preserve up to 5 compact cluster items (from pre-Tier2 snapshot so Tier 2 doesn't trim to 1)
    JsonArray srcClusters =
        (snap != null && snap.clusters != null)
            ? snap.clusters
            : (working.has("clusters") && working.get("clusters").isJsonArray()
                ? working.getAsJsonArray("clusters")
                : null);
    if (srcClusters != null && srcClusters.size() > 0) {
      JsonArray compactClusters = new JsonArray();
      int maxClusterPreview = Math.min(srcClusters.size(), 5);
      for (int i = 0; i < maxClusterPreview; i++) {
        JsonElement el = srcClusters.get(i);
        if (el == null || !el.isJsonObject()) {
          continue;
        }
        JsonObject compactItem = compactClusterForFallback(el.getAsJsonObject());
        compactClusters.add(compactItem);
        skel.add("clusters", compactClusters);
        if (jsonLength(skel) > maxChars) {
          compactClusters.remove(compactClusters.size() - 1);
          break;
        }
      }
      if (compactClusters.size() == 0) {
        skel.remove("clusters");
      }
    }

    // Include truncatedArrays built directly from trimRecords (survives runFinalPolish removal)
    JsonObject truncMap = buildTruncatedArraysObject(trimRecords);
    if (truncMap.size() == 0
        && working.has("truncatedArrays")
        && working.get("truncatedArrays").isJsonObject()) {
      truncMap = working.getAsJsonObject("truncatedArrays").deepCopy();
    }
    if (truncMap.size() > 0) {
      tryAdd(skel, "truncatedArrays", truncMap, maxChars);
    }

    // Reconcile pagination continuation fields against what skel ACTUALLY carries so callers
    // never advance past unreturned items (e.g. when items/rows/commits were dropped in Tier 4).
    reconcileFallbackPagination(skel, working, snap, maxChars);

    String outJson = G_MCP.toJson(skel);
    return new BudgetOutcome(outJson, true, rawChars, omittedItems, true);
  }

  private static void reconcileFallbackPagination(
      JsonObject skel, JsonObject working, FallbackSnapshot snap, int maxChars) {
    boolean hadPaginatedArray = false;
    for (String pageKey : CONTINUATION_ARRAY_KEYS) {
      if (working.has(pageKey) && working.get(pageKey).isJsonArray()) {
        hadPaginatedArray = true;
        break;
      }
    }
    if (!hadPaginatedArray) {
      return;
    }

    boolean hasClustersInSkel =
        skel.has("clusters") && skel.get("clusters").isJsonArray();
    int actualReturned = hasClustersInSkel ? skel.getAsJsonArray("clusters").size() : 0;
    int offset = getIntOrDefault(skel, "offset", getIntOrDefault(working, "offset", 0));
    int total =
        skel.has("total")
            ? getIntOrDefault(skel, "total", -1)
            : (skel.has("totalCommits") ? getIntOrDefault(skel, "totalCommits", -1) : -1);

    if (skel.has("returnedCount") || actualReturned > 0) {
      tryAdd(skel, "returnedCount", new JsonPrimitive(actualReturned), maxChars);
    }

    if (actualReturned == 0) {
      // No items were returned in fallback skeleton: remove nextOffset so caller doesn't skip offset!
      skel.remove("nextOffset");
      if (total > offset) {
        tryAdd(skel, "hasMore", new JsonPrimitive(true), maxChars);
      }
      String safeHint = "单条结果超出预算触发骨架兜底(返回0条)，请调小 limit 或调高 maxResponseChars 后从当前 offset 重试";
      if (!tryAdd(skel, "resumeHint", new JsonPrimitive(safeHint), maxChars)) {
        tryAdd(skel, "resumeHint", new JsonPrimitive("触发骨架兜底(返回0条)，请缩小范围或调高预算"), maxChars);
      }
    } else if (skel.has("nextOffset") || skel.has("hasMore")) {
      int nextOff = offset + actualReturned;
      boolean hasMore = total >= 0 ? nextOff < total : true;
      tryAdd(skel, "hasMore", new JsonPrimitive(hasMore), maxChars);
      if (hasMore) {
        tryAdd(skel, "nextOffset", new JsonPrimitive(nextOff), maxChars);
      } else {
        skel.remove("nextOffset");
      }
    }
  }

  private static FallbackSnapshot captureFallbackSnapshot(JsonObject source) {
    FallbackSnapshot snap = new FallbackSnapshot();
    if (source == null) {
      return snap;
    }
    for (String key : FALLBACK_SCALAR_KEYS) {
      if (source.has(key)) {
        JsonElement el = source.get(key);
        if (el != null && el.isJsonPrimitive()) {
          snap.scalars.put(key, el.deepCopy());
        }
      }
    }
    String errKey =
        source.has("sanitizedError")
            ? "sanitizedError"
            : (source.has("error") ? "error" : null);
    if (errKey != null
        && source.get(errKey) != null
        && source.get(errKey).isJsonPrimitive()
        && source.get(errKey).getAsJsonPrimitive().isString()) {
      snap.errorKey = errKey;
      snap.errorText = source.get(errKey).getAsString();
    }
    if (source.has("summaryByCategory") && source.get("summaryByCategory").isJsonObject()) {
      snap.summaryByCategory = source.getAsJsonObject("summaryByCategory").deepCopy();
    }
    if (source.has("clusters") && source.get("clusters").isJsonArray()) {
      JsonArray srcClusters = source.getAsJsonArray("clusters");
      JsonArray preview = new JsonArray();
      int limit = Math.min(srcClusters.size(), 5);
      for (int i = 0; i < limit; i++) {
        JsonElement el = srcClusters.get(i);
        if (el != null && el.isJsonObject()) {
          preview.add(el.deepCopy());
        }
      }
      if (preview.size() > 0) {
        snap.clusters = preview;
      }
    }
    return snap;
  }

  private static JsonObject compactClusterForFallback(JsonObject cluster) {
    JsonObject out = new JsonObject();
    String[] keys =
        new String[] {
          "clusterId", "category", "errorCode", "failedSide", "count", "template", "fingerprint"
        };
    for (String k : keys) {
      if (cluster.has(k) && cluster.get(k).isJsonPrimitive()) {
        JsonPrimitive p = cluster.get(k).getAsJsonPrimitive();
        if (p.isString() && p.getAsString().length() > 80) {
          out.addProperty(k, truncatePlain(p.getAsString(), 80));
        } else {
          out.add(k, p.deepCopy());
        }
      }
    }
    if (cluster.has("sampleCaseIds") && cluster.get("sampleCaseIds").isJsonArray()) {
      JsonArray srcIds = cluster.getAsJsonArray("sampleCaseIds");
      JsonArray ids = new JsonArray();
      for (int i = 0; i < Math.min(srcIds.size(), 2); i++) {
        ids.add(srcIds.get(i).deepCopy());
      }
      if (ids.size() > 0) {
        out.add("sampleCaseIds", ids);
      }
    }
    return out;
  }

  private static boolean tryAdd(JsonObject target, String key, JsonElement val, int maxChars) {
    JsonElement prev = target.get(key);
    target.add(key, val);
    if (jsonLength(target) <= maxChars) {
      return true;
    }
    if (prev == null) {
      target.remove(key);
    } else {
      target.add(key, prev);
    }
    return false;
  }

  private static int collectArrays(
      JsonElement node,
      String path,
      String currentKey,
      JsonObject parentObj,
      Set<String> allowedKeys,
      int minSize,
      List<ArrayEntry> out) {
    if (node == null || node.isJsonNull()) {
      return 4;
    }
    if (node.isJsonPrimitive()) {
      return jsonPrimitiveLength(node.getAsJsonPrimitive());
    }
    if (node.isJsonObject()) {
      JsonObject obj = node.getAsJsonObject();
      int len = 2;
      int count = 0;
      for (Map.Entry<String, JsonElement> entry : obj.entrySet()) {
        if (count > 0) {
          len++;
        }
        count++;
        String key = entry.getKey();
        len += jsonStringLength(key) + 1;
        String childPath = path.isEmpty() ? key : (path + "." + key);
        len += collectArrays(entry.getValue(), childPath, key, obj, allowedKeys, minSize, out);
      }
      return len;
    }
    if (node.isJsonArray()) {
      JsonArray arr = node.getAsJsonArray();
      int len = 2;
      int size = arr.size();
      for (int i = 0; i < size; i++) {
        if (i > 0) {
          len++;
        }
        JsonElement elem = arr.get(i);
        len += collectArrays(elem, path + "[" + i + "]", null, null, allowedKeys, minSize, out);
      }
      if (currentKey != null
          && allowedKeys.contains(currentKey)
          && size >= minSize) {
        out.add(new ArrayEntry(path, currentKey, parentObj, arr, len));
      }
      return len;
    }
    return jsonLength(node);
  }

  /**
   * 零分配精确 JSON 序列化长度估算（与 G_MCP.disableHtmlEscaping().serializeNulls() 保持一致），
   * 避免裁剪多轮循环中反复分配整树 JSON 字符串。
   */
  private static int jsonLength(JsonElement node) {
    if (node == null || node.isJsonNull()) {
      return 4;
    }
    if (node.isJsonPrimitive()) {
      return jsonPrimitiveLength(node.getAsJsonPrimitive());
    }
    if (node.isJsonArray()) {
      JsonArray arr = node.getAsJsonArray();
      int size = arr.size();
      int len = 2 + (size > 1 ? size - 1 : 0);
      for (int i = 0; i < size; i++) {
        len += jsonLength(arr.get(i));
      }
      return len;
    }
    if (node.isJsonObject()) {
      JsonObject obj = node.getAsJsonObject();
      int len = 2;
      int count = 0;
      for (Map.Entry<String, JsonElement> e : obj.entrySet()) {
        if (count > 0) {
          len++;
        }
        count++;
        len += jsonStringLength(e.getKey()) + 1 + jsonLength(e.getValue());
      }
      return len;
    }
    CharCounter counter = new CharCounter();
    G_MCP.toJson(node, counter);
    return counter.count;
  }

  private static int jsonPrimitiveLength(JsonPrimitive p) {
    if (p.isString()) {
      return jsonStringLength(p.getAsString());
    }
    if (p.isBoolean()) {
      return p.getAsBoolean() ? 4 : 5;
    }
    return p.getAsNumber().toString().length();
  }

  private static int jsonStringLength(String s) {
    if (s == null) {
      return 4;
    }
    int len = 2;
    int n = s.length();
    for (int i = 0; i < n; i++) {
      char c = s.charAt(i);
      if (c == '"' || c == '\\' || c == '\b' || c == '\t' || c == '\n' || c == '\f' || c == '\r') {
        len += 2;
      } else if (c < 0x20 || c == '\u2028' || c == '\u2029') {
        len += 6;
      } else {
        len++;
      }
    }
    return len;
  }

  private static int trimArrayToSize(
      ArrayEntry entry, int targetSize, Map<String, TrimRecord> trimRecords) {
    int size = entry.array.size();
    int safeTarget = Math.max(0, Math.min(size, targetSize));
    if (safeTarget >= size) {
      return 0;
    }
    TrimRecord rec = trimRecords.get(entry.path);
    if (rec == null) {
      rec = new TrimRecord(entry.path, size, size);
      trimRecords.put(entry.path, rec);
    }
    int removed = 0;
    while (entry.array.size() > safeTarget) {
      entry.array.remove(entry.array.size() - 1);
      removed++;
    }
    rec.returned = entry.array.size();
    purgeObsoleteChildRecords(entry.path, rec.returned, trimRecords);
    return removed;
  }

  /**
   * 当父数组（如 tables/results/items）被缩容到 newSize 时，
   * 清理已不存在的尾部元素对应的子路径 TrimRecord（避免幽灵 truncatedArrays 路径及重复计入 omittedItems）。
   */
  private static void purgeObsoleteChildRecords(
      String parentPath, int newSize, Map<String, TrimRecord> trimRecords) {
    if (parentPath == null || parentPath.isEmpty() || trimRecords.isEmpty()) {
      return;
    }
    String prefix = parentPath + "[";
    List<String> toRemove = null;
    for (String path : trimRecords.keySet()) {
      if (!path.startsWith(prefix)) {
        continue;
      }
      int closeBracket = path.indexOf(']', prefix.length());
      if (closeBracket <= prefix.length()) {
        continue;
      }
      try {
        int idx = Integer.parseInt(path.substring(prefix.length(), closeBracket));
        if (idx >= newSize) {
          if (toRemove == null) {
            toRemove = new ArrayList<String>();
          }
          toRemove.add(path);
        }
      } catch (NumberFormatException ignored) {
      }
    }
    if (toRemove != null) {
      for (String key : toRemove) {
        trimRecords.remove(key);
      }
    }
  }

  private static int sumOmitted(Map<String, TrimRecord> trimRecords) {
    int total = 0;
    for (TrimRecord rec : trimRecords.values()) {
      if (rec.before > rec.returned) {
        total += (rec.before - rec.returned);
      }
    }
    return total;
  }

  private static String symmetryGroupKey(String path) {
    if (path == null || path.isEmpty()) {
      return "";
    }
    String g = INDEX_SEGMENT_PATTERN.matcher(path).replaceAll("[*]");
    g = PHASE_SIDE_PATTERN.matcher(g).replaceAll("$1<side>");
    g = PHASE_COMP_PATTERN.matcher(g).replaceAll("$1<phase>Comparison");
    g = PHASE_SAMPLES_PATTERN.matcher(g).replaceAll("$1<phase>DiffSamples");
    g = ONLY_IN_SIDE_PATTERN.matcher(g).replaceAll("$1onlyIn<Side>");
    g = SIDE_SEGMENT_PATTERN.matcher(g).replaceAll("$1<side>");
    g = ENGINE_SIDE_SEGMENT_PATTERN.matcher(g).replaceAll("$1<side>");
    return g;
  }

  private static int sumStringLengths(JsonElement node, Set<String> targetKeys) {
    if (node == null || node.isJsonNull() || node.isJsonPrimitive()) {
      return 0;
    }
    int total = 0;
    if (node.isJsonObject()) {
      for (Map.Entry<String, JsonElement> e : node.getAsJsonObject().entrySet()) {
        JsonElement val = e.getValue();
        if (val != null
            && val.isJsonPrimitive()
            && val.getAsJsonPrimitive().isString()
            && targetKeys.contains(e.getKey())) {
          total += val.getAsString().length();
        } else {
          total += sumStringLengths(val, targetKeys);
        }
      }
    } else if (node.isJsonArray()) {
      for (JsonElement elem : node.getAsJsonArray()) {
        total += sumStringLengths(elem, targetKeys);
      }
    }
    return total;
  }

  private static boolean scaleSqlStringsProportionally(
      JsonElement node, double keepRatio, int minChars) {
    if (node == null || node.isJsonNull() || node.isJsonPrimitive()) {
      return false;
    }
    boolean changed = false;
    if (node.isJsonObject()) {
      JsonObject obj = node.getAsJsonObject();
      for (Map.Entry<String, JsonElement> entry : obj.entrySet()) {
        JsonElement val = entry.getValue();
        if (val != null
            && val.isJsonPrimitive()
            && val.getAsJsonPrimitive().isString()
            && SQL_STRING_KEYS.contains(entry.getKey())) {
          String str = val.getAsString();
          if (str.length() > minChars) {
            int cap = Math.max(minChars, (int) Math.floor(str.length() * keepRatio));
            if (cap < str.length()) {
              obj.addProperty(entry.getKey(), truncatePlain(str, cap));
              changed = true;
            }
          }
        } else if (scaleSqlStringsProportionally(val, keepRatio, minChars)) {
          changed = true;
        }
      }
    } else if (node.isJsonArray()) {
      for (JsonElement elem : node.getAsJsonArray()) {
        if (scaleSqlStringsProportionally(elem, keepRatio, minChars)) {
          changed = true;
        }
      }
    }
    return changed;
  }

  private static boolean truncateKeyedStrings(
      JsonElement node, Set<String> targetKeys, int maxLen, boolean headTail) {
    if (node == null || node.isJsonNull() || node.isJsonPrimitive()) {
      return false;
    }
    boolean changed = false;
    if (node.isJsonObject()) {
      JsonObject obj = node.getAsJsonObject();
      for (Map.Entry<String, JsonElement> entry : obj.entrySet()) {
        JsonElement val = entry.getValue();
        if (val != null
            && val.isJsonPrimitive()
            && val.getAsJsonPrimitive().isString()
            && targetKeys.contains(entry.getKey())) {
          String str = val.getAsString();
          if (str.length() > maxLen) {
            obj.addProperty(
                entry.getKey(),
                headTail ? truncateHeadTail(str, maxLen) : truncatePlain(str, maxLen));
            changed = true;
          }
        } else if (truncateKeyedStrings(val, targetKeys, maxLen, headTail)) {
          changed = true;
        }
      }
    } else if (node.isJsonArray()) {
      for (JsonElement elem : node.getAsJsonArray()) {
        if (truncateKeyedStrings(elem, targetKeys, maxLen, headTail)) {
          changed = true;
        }
      }
    }
    return changed;
  }

  private static boolean truncateArrayCells(JsonElement node, String currentKey, int maxCellLen) {
    if (node == null || node.isJsonNull() || node.isJsonPrimitive()) {
      return false;
    }
    boolean changed = false;
    if (node.isJsonObject()) {
      JsonObject obj = node.getAsJsonObject();
      for (Map.Entry<String, JsonElement> entry : obj.entrySet()) {
        String key = entry.getKey();
        JsonElement val = entry.getValue();
        if (val != null && val.isJsonArray() && CELL_TRUNCATE_ARRAY_KEYS.contains(key)) {
          if (truncateStringsInsideDataSubtree(val, maxCellLen)) {
            changed = true;
          }
        } else if (truncateArrayCells(val, key, maxCellLen)) {
          changed = true;
        }
      }
    } else if (node.isJsonArray()) {
      for (JsonElement elem : node.getAsJsonArray()) {
        if (truncateArrayCells(elem, currentKey, maxCellLen)) {
          changed = true;
        }
      }
    }
    return changed;
  }

  private static boolean truncateStringsInsideDataSubtree(JsonElement node, int maxCellLen) {
    if (node == null || node.isJsonNull() || node.isJsonPrimitive()) {
      return false;
    }
    boolean changed = false;
    if (node.isJsonArray()) {
      JsonArray arr = node.getAsJsonArray();
      for (int i = 0; i < arr.size(); i++) {
        JsonElement el = arr.get(i);
        if (el != null && el.isJsonPrimitive() && el.getAsJsonPrimitive().isString()) {
          String s = el.getAsString();
          if (s.length() > maxCellLen) {
            arr.set(i, new JsonPrimitive(truncatePlain(s, maxCellLen)));
            changed = true;
          }
        } else if (truncateStringsInsideDataSubtree(el, maxCellLen)) {
          changed = true;
        }
      }
    } else if (node.isJsonObject()) {
      JsonObject obj = node.getAsJsonObject();
      for (Map.Entry<String, JsonElement> e : obj.entrySet()) {
        JsonElement el = e.getValue();
        if (el != null && el.isJsonPrimitive() && el.getAsJsonPrimitive().isString()) {
          String s = el.getAsString();
          if (s.length() > maxCellLen) {
            obj.addProperty(e.getKey(), truncatePlain(s, maxCellLen));
            changed = true;
          }
        } else if (truncateStringsInsideDataSubtree(el, maxCellLen)) {
          changed = true;
        }
      }
    }
    return changed;
  }

  private static boolean truncateOtherLongStrings(
      JsonElement node, int thresholdChars, int maxLen) {
    if (node == null || node.isJsonNull() || node.isJsonPrimitive()) {
      return false;
    }
    boolean changed = false;
    if (node.isJsonObject()) {
      JsonObject obj = node.getAsJsonObject();
      for (Map.Entry<String, JsonElement> e : obj.entrySet()) {
        String key = e.getKey();
        JsonElement val = e.getValue();
        if (val != null
            && val.isJsonPrimitive()
            && val.getAsJsonPrimitive().isString()
            && !SQL_STRING_KEYS.contains(key)
            && !ERROR_STRING_KEYS.contains(key)
            && !FALLBACK_PROTECTED_KEYS.contains(key)) {
          String s = val.getAsString();
          if (s.length() > thresholdChars) {
            obj.addProperty(key, truncatePlain(s, maxLen));
            changed = true;
          }
        } else if (truncateOtherLongStrings(val, thresholdChars, maxLen)) {
          changed = true;
        }
      }
    } else if (node.isJsonArray()) {
      for (JsonElement el : node.getAsJsonArray()) {
        if (truncateOtherLongStrings(el, thresholdChars, maxLen)) {
          changed = true;
        }
      }
    }
    return changed;
  }

  static String truncatePlain(String text, int maxLen) {
    if (text == null) {
      return "";
    }
    if (text.length() <= maxLen) {
      return text;
    }
    if (maxLen <= TRUNCATED_SUFFIX.length()) {
      return safeSubstringEnd(text, Math.max(0, maxLen));
    }
    int cut = maxLen - TRUNCATED_SUFFIX.length();
    return safeSubstringEnd(text, cut) + TRUNCATED_SUFFIX;
  }

  /**
   * 首尾保留截断：保留前 45% + ...[已省略]... + 后 45%，保护尾部 GaussDB 报错与 Detail:/Hint:/Position:。
   */
  public static String truncateHeadTail(String text, int maxLen) {
    if (text == null) {
      return "";
    }
    if (text.length() <= maxLen) {
      return text;
    }
    if (maxLen <= HEAD_TAIL_MARKER.length() + 4) {
      return safeSubstringEnd(text, Math.max(0, maxLen));
    }
    int headLen = Math.max(1, (int) Math.floor(maxLen * 0.45d));
    int tailLen = Math.max(1, (int) Math.floor(maxLen * 0.45d));
    int available = maxLen - HEAD_TAIL_MARKER.length();
    if (headLen + tailLen > available) {
      headLen = Math.max(1, available / 2);
      tailLen = Math.max(1, available - headLen);
    }
    String head = safeSubstringEnd(text, headLen);
    int tailStart = Math.max(head.length(), text.length() - tailLen);
    if (tailStart < text.length() && Character.isLowSurrogate(text.charAt(tailStart))) {
      tailStart++;
    }
    String tail = tailStart < text.length() ? text.substring(tailStart) : "";
    return head + HEAD_TAIL_MARKER + tail;
  }

  private static String safeSubstringEnd(String s, int end) {
    int clamped = Math.max(0, Math.min(s.length(), end));
    if (clamped > 0 && Character.isHighSurrogate(s.charAt(clamped - 1))) {
      clamped--;
    }
    return s.substring(0, clamped);
  }

  private static boolean isNumberPrimitive(JsonElement el) {
    return el != null && el.isJsonPrimitive() && el.getAsJsonPrimitive().isNumber();
  }

  private static int getIntOrDefault(JsonObject obj, String key, int defaultVal) {
    if (obj == null || !obj.has(key)) {
      return defaultVal;
    }
    JsonElement el = obj.get(key);
    if (!isNumberPrimitive(el)) {
      return defaultVal;
    }
    try {
      return el.getAsInt();
    } catch (Exception ignored) {
      return defaultVal;
    }
  }

  public static JsonObject stripEmptyObject(JsonObject obj) {
    if (obj == null) {
      return new JsonObject();
    }
    JsonObject cleaned = new JsonObject();
    for (Map.Entry<String, JsonElement> e : obj.entrySet()) {
      String key = e.getKey();
      JsonElement val = e.getValue();
      if (val == null || val.isJsonNull()) {
        continue;
      }
      if (PRESERVE_DATA_KEYS.contains(key)) {
        cleaned.add(key, val.deepCopy());
        continue;
      }
      if (val.isJsonPrimitive()
          && val.getAsJsonPrimitive().isString()
          && val.getAsString().isEmpty()) {
        continue;
      }
      if (val.isJsonObject()) {
        JsonObject sub = stripEmptyObject(val.getAsJsonObject());
        if (sub.size() > 0) {
          cleaned.add(key, sub);
        }
      } else if (val.isJsonArray()) {
        JsonArray arrOut = new JsonArray();
        for (JsonElement item : val.getAsJsonArray()) {
          if (item == null || item.isJsonNull()) {
            continue;
          }
          if (item.isJsonObject()) {
            arrOut.add(stripEmptyObject(item.getAsJsonObject()));
          } else {
            arrOut.add(item.deepCopy());
          }
        }
        if (arrOut.size() > 0 || PRESERVE_EMPTY_ARRAY_KEYS.contains(key)) {
          cleaned.add(key, arrOut);
        }
      } else {
        cleaned.add(key, val.deepCopy());
      }
    }
    return cleaned;
  }

  public static int clamp(int value, int min, int max) {
    return Math.max(min, Math.min(max, value));
  }

  private static final class ArrayEntry {
    final String path;
    final String key;
    final JsonObject parentObject;
    final JsonArray array;
    final int serializedLength;

    ArrayEntry(
        String path,
        String key,
        JsonObject parentObject,
        JsonArray array,
        int serializedLength) {
      this.path = path;
      this.key = key;
      this.parentObject = parentObject;
      this.array = array;
      this.serializedLength = serializedLength;
    }
  }

  private static final class CharCounter implements Appendable {
    int count = 0;

    @Override
    public Appendable append(CharSequence csq) {
      count += csq == null ? 4 : csq.length();
      return this;
    }

    @Override
    public Appendable append(CharSequence csq, int start, int end) {
      count += csq == null ? 4 : Math.max(0, end - start);
      return this;
    }

    @Override
    public Appendable append(char c) {
      count++;
      return this;
    }
  }

  private static final class FallbackSnapshot {
    final Map<String, JsonElement> scalars = new LinkedHashMap<String, JsonElement>();
    String errorKey;
    String errorText;
    JsonObject summaryByCategory;
    JsonArray clusters;
  }

  private static final class TrimRecord {
    final String path;
    final int before;
    int returned;

    TrimRecord(String path, int before, int returned) {
      this.path = path;
      this.before = before;
      this.returned = returned;
    }
  }

  public static final class BudgetOutcome {
    public final String serializedJson;
    public final boolean truncated;
    public final int rawChars;
    public final int finalChars;
    public final int approxTokens;
    public final int omittedItems;
    public final boolean fallbackUsed;

    public BudgetOutcome(String serializedJson, boolean truncated) {
      this(serializedJson, truncated, serializedJson != null ? serializedJson.length() : 0);
    }

    public BudgetOutcome(String serializedJson, boolean truncated, int rawChars) {
      this(serializedJson, truncated, rawChars, 0, false);
    }

    public BudgetOutcome(
        String serializedJson,
        boolean truncated,
        int rawChars,
        int omittedItems,
        boolean fallbackUsed) {
      this.serializedJson = serializedJson == null ? "" : serializedJson;
      this.truncated = truncated;
      this.rawChars = rawChars;
      this.finalChars = this.serializedJson.length();
      this.approxTokens = estimateTokens(this.serializedJson);
      this.omittedItems = Math.max(0, omittedItems);
      this.fallbackUsed = fallbackUsed;
    }

    public String getSerializedJson() {
      return serializedJson;
    }

    public boolean isTruncated() {
      return truncated;
    }

    public int getRawChars() {
      return rawChars;
    }

    public int getFinalChars() {
      return finalChars;
    }

    public int getApproxTokens() {
      return approxTokens;
    }

    public int getOmittedItems() {
      return omittedItems;
    }

    public boolean isFallbackUsed() {
      return fallbackUsed;
    }
  }
}
