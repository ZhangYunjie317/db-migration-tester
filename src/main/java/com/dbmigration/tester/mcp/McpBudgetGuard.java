package com.dbmigration.tester.mcp;

import static com.dbmigration.tester.util.JsonUtil.jo;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

public final class McpBudgetGuard {

  public static final int DEFAULT_MAX_RESPONSE_CHARS = 12000;
  public static final int MIN_RESPONSE_CHARS = 2000;
  public static final int MAX_RESPONSE_CHARS = 60000;

  // Compact Gson without pretty-printing, without HTML escaping (<, >, =, &), and without nulls
  public static final Gson G_MCP = new GsonBuilder().disableHtmlEscaping().create();

  private static final Set<String> TRIMMABLE_ARRAY_KEYS =
      new HashSet<String>(
          Arrays.asList(
              "items",
              "results",
              "rows",
              "tables",
              "columns",
              "commonColumns",
              "referencedColumns",
              "referencedCommonColumns",
              "onlyInOracle",
              "onlyInGauss",
              "typeDiffs",
              "columnMetaDiffs",
              "candidates",
              "diffSamples",
              "beforeDiffSamples",
              "afterDiffSamples",
              "commits"));

  private static final Set<String> TRUNCATABLE_STRING_KEYS =
      new HashSet<String>(
          Arrays.asList("oldScript", "newScript", "sanitizedError", "error", "renderedSql"));

  private static final Set<String> PRESERVE_DATA_KEYS =
      new HashSet<String>(
          Arrays.asList(
              "params",
              "rows",
              "columns",
              "diffSamples",
              "beforeDiffSamples",
              "afterDiffSamples",
              "bindValues"));

  private static final int INNER_ARRAY_PREFER_MIN_CHARS = 300;
  private static final int MAX_TRIM_ROUNDS = 32;
  private static final String FALLBACK_HINT =
      "单条对象超出 128k 响应预算，请缩小查询范围或调大 maxResponseChars";

  private McpBudgetGuard() {}

  public static BudgetOutcome enforceBudget(JsonObject payload, int maxChars) {
    String serialized = G_MCP.toJson(payload);
    int rawChars = serialized.length();
    if (rawChars <= maxChars) {
      return new BudgetOutcome(serialized, false, rawChars);
    }

    JsonObject working = payload.deepCopy();
    int omitted = 0;
    int targetBudget = Math.max(0, maxChars - 180);
    int currentLen = serialized.length();

    // 1. Recursively trim largest trimmable array tails using overage / avg-element-length
    //    estimation so large payloads converge in 1~3 rounds instead of O(N^2) serializations.
    int rounds = 0;
    while (currentLen > targetBudget && rounds < MAX_TRIM_ROUNDS) {
      rounds++;
      ArrayCandidate best = findBestCandidate(working, null);
      if (best == null || best.array.size() <= 1) {
        break;
      }
      JsonArray target = best.array;
      int size = target.size();
      int overage = currentLen - targetBudget;
      int avgElemLen = Math.max(1, best.serializedLength / size);
      int estimatedRemove = (overage + avgElemLen - 1) / avgElemLen;
      int removeCount = Math.max(1, Math.min(size - 1, estimatedRemove));
      int before = size;
      for (int i = 0; i < removeCount && target.size() > 1; i++) {
        target.remove(target.size() - 1);
        omitted++;
      }
      if (target.size() == before) {
        break;
      }
      currentLen = G_MCP.toJson(working).length();
    }

    // 2. Recursively truncate long string fields if still over budget
    if (currentLen > targetBudget) {
      truncateLongStrings(working, 600);
    }

    working.addProperty("truncated", true);
    if (omitted > 0) {
      working.addProperty("omittedItems", omitted);
    }
    working.addProperty("budgetChars", maxChars);
    working.addProperty("nextHint", "响应已按 128k 上下文预算裁剪，请减小 limit、增加过滤条件或翻页查询");

    String finalJson = G_MCP.toJson(working);
    if (finalJson.length() <= maxChars) {
      return new BudgetOutcome(finalJson, true, rawChars);
    }

    // 3. Hard ceiling fallback — binary search on actual serialized length so output is
    //    strictly guaranteed <= maxChars regardless of JSON/Unicode escaping expansion.
    return new BudgetOutcome(buildBoundedFallback(finalJson, maxChars), true, rawChars);
  }

  private static ArrayCandidate findBestCandidate(JsonElement node, String currentKey) {
    if (node == null || node.isJsonNull() || node.isJsonPrimitive()) {
      return null;
    }
    if (node.isJsonObject()) {
      ArrayCandidate best = null;
      for (Map.Entry<String, JsonElement> entry : node.getAsJsonObject().entrySet()) {
        ArrayCandidate child = findBestCandidate(entry.getValue(), entry.getKey());
        if (isBetterCandidate(child, best)) {
          best = child;
        }
      }
      return best;
    }
    if (node.isJsonArray()) {
      JsonArray arr = node.getAsJsonArray();
      ArrayCandidate bestChild = null;
      for (JsonElement elem : arr) {
        ArrayCandidate child = findBestCandidate(elem, null);
        if (isBetterCandidate(child, bestChild)) {
          bestChild = child;
        }
      }
      // Prefer trimming large nested arrays (e.g. tables[*].source.columns) before dropping outer entries
      if (bestChild != null && bestChild.serializedLength >= INNER_ARRAY_PREFER_MIN_CHARS) {
        return bestChild;
      }
      if (arr.size() > 1 && currentKey != null && TRIMMABLE_ARRAY_KEYS.contains(currentKey)) {
        return new ArrayCandidate(arr, G_MCP.toJson(arr).length());
      }
      return bestChild;
    }
    return null;
  }

  private static boolean isBetterCandidate(ArrayCandidate cand, ArrayCandidate currentBest) {
    if (cand == null) {
      return false;
    }
    if (currentBest == null) {
      return true;
    }
    return cand.serializedLength > currentBest.serializedLength;
  }

  private static void truncateLongStrings(JsonElement node, int maxLen) {
    if (node == null || node.isJsonNull() || node.isJsonPrimitive()) {
      return;
    }
    if (node.isJsonObject()) {
      JsonObject obj = node.getAsJsonObject();
      for (Map.Entry<String, JsonElement> entry : obj.entrySet()) {
        JsonElement val = entry.getValue();
        if (val != null
            && val.isJsonPrimitive()
            && val.getAsJsonPrimitive().isString()
            && TRUNCATABLE_STRING_KEYS.contains(entry.getKey())) {
          String str = val.getAsString();
          if (str.length() > maxLen) {
            obj.addProperty(entry.getKey(), str.substring(0, maxLen) + "...(truncated)");
          }
        } else {
          truncateLongStrings(val, maxLen);
        }
      }
    } else if (node.isJsonArray()) {
      for (JsonElement elem : node.getAsJsonArray()) {
        truncateLongStrings(elem, maxLen);
      }
    }
  }

  private static String buildBoundedFallback(String sourceJson, int maxChars) {
    JsonObject base =
        jo(
            "truncated",
            true,
            "budgetChars",
            maxChars,
            "preview",
            "",
            "nextHint",
            FALLBACK_HINT);
    String baseJson = G_MCP.toJson(base);
    if (baseJson.length() > maxChars) {
      JsonObject minimal = jo("truncated", true, "budgetChars", maxChars);
      String minJson = G_MCP.toJson(minimal);
      if (minJson.length() <= maxChars) {
        return minJson;
      }
      String bare = "{\"truncated\":true}";
      return bare.length() <= maxChars ? bare : bare.substring(0, Math.max(0, maxChars));
    }

    int lo = 0;
    int hi = Math.min(sourceJson.length(), maxChars);
    String best = baseJson;
    while (lo <= hi) {
      int mid = (lo + hi) >>> 1;
      int end = mid;
      if (end > 0 && Character.isHighSurrogate(sourceJson.charAt(end - 1))) {
        end--;
      }
      JsonObject candidate =
          jo(
              "truncated",
              true,
              "budgetChars",
              maxChars,
              "preview",
              sourceJson.substring(0, end),
              "nextHint",
              FALLBACK_HINT);
      String serialized = G_MCP.toJson(candidate);
      if (serialized.length() <= maxChars) {
        best = serialized;
        lo = mid + 1;
      } else {
        hi = mid - 1;
      }
    }
    return best;
  }

  public static JsonObject stripEmptyObject(JsonObject obj) {
    if (obj == null) {
      return new JsonObject();
    }
    JsonObject cleaned = new JsonObject();
    for (Map.Entry<String, JsonElement> e : obj.entrySet()) {
      JsonElement val = e.getValue();
      if (val == null || val.isJsonNull()) {
        continue;
      }
      if (PRESERVE_DATA_KEYS.contains(e.getKey())) {
        cleaned.add(e.getKey(), val.deepCopy());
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
          cleaned.add(e.getKey(), sub);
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
            arrOut.add(item);
          }
        }
        cleaned.add(e.getKey(), arrOut);
      } else {
        cleaned.add(e.getKey(), val);
      }
    }
    return cleaned;
  }

  public static int clamp(int value, int min, int max) {
    return Math.max(min, Math.min(max, value));
  }

  private static final class ArrayCandidate {
    final JsonArray array;
    final int serializedLength;

    ArrayCandidate(JsonArray array, int serializedLength) {
      this.array = array;
      this.serializedLength = serializedLength;
    }
  }

  public static final class BudgetOutcome {
    public final String serializedJson;
    public final boolean truncated;
    public final int rawChars;

    public BudgetOutcome(String serializedJson, boolean truncated) {
      this(serializedJson, truncated, serializedJson != null ? serializedJson.length() : 0);
    }

    public BudgetOutcome(String serializedJson, boolean truncated, int rawChars) {
      this.serializedJson = serializedJson;
      this.truncated = truncated;
      this.rawChars = rawChars;
    }
  }
}
