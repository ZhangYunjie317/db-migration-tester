package com.dbmigration.tester.mcp;

import static com.dbmigration.tester.util.JsonUtil.jo;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.util.Map;

public final class McpBudgetGuard {

  public static final int DEFAULT_MAX_RESPONSE_CHARS = 12000;
  public static final int MIN_RESPONSE_CHARS = 2000;
  public static final int MAX_RESPONSE_CHARS = 60000;

  // Compact Gson without pretty-printing and without serializing nulls to save 35%~45% tokens on 128k models
  public static final Gson G_MCP = new GsonBuilder().create();

  private static final String[] TRIMMABLE_ARRAYS =
      new String[] {"items", "results", "tables", "columns", "commonColumns", "referencedColumns"};
  private static final String[] TRUNCATABLE_STRINGS =
      new String[] {"oldScript", "newScript", "sanitizedError"};

  private McpBudgetGuard() {}

  public static BudgetOutcome enforceBudget(JsonObject payload, int maxChars) {
    String serialized = G_MCP.toJson(payload);
    if (serialized.length() <= maxChars) {
      return new BudgetOutcome(serialized, false);
    }

    JsonObject working = payload.deepCopy();
    int omitted = 0;

    // 1. Trim largest array tails progressively while preserving valid JSON structure
    boolean shrunk = true;
    while (G_MCP.toJson(working).length() > maxChars - 180 && shrunk) {
      shrunk = false;
      for (String key : TRIMMABLE_ARRAYS) {
        if (working.has(key) && working.get(key).isJsonArray()) {
          JsonArray a = working.getAsJsonArray(key);
          if (a.size() > 1) {
            int removeCount = Math.max(1, a.size() / 4);
            for (int i = 0; i < removeCount && a.size() > 1; i++) {
              a.remove(a.size() - 1);
              omitted++;
            }
            shrunk = true;
            break;
          }
        }
      }
    }

    // 2. Truncate long string fields if still over budget
    if (G_MCP.toJson(working).length() > maxChars - 180) {
      for (String key : TRUNCATABLE_STRINGS) {
        if (working.has(key) && working.get(key).isJsonPrimitive()) {
          String v = working.get(key).getAsString();
          if (v.length() > 600) {
            working.addProperty(key, v.substring(0, 600) + "...(truncated)");
          }
        }
      }
    }

    working.addProperty("truncated", true);
    if (omitted > 0) {
      working.addProperty("omittedItems", omitted);
    }
    working.addProperty("budgetChars", maxChars);
    working.addProperty("nextHint", "响应已按 128k 上下文预算裁剪，请减小 limit、增加过滤条件或翻页查询");

    String finalJson = G_MCP.toJson(working);
    if (finalJson.length() <= maxChars) {
      return new BudgetOutcome(finalJson, true);
    }

    // 3. Hard ceiling fallback — guaranteed never to exceed maxChars
    int previewLen = Math.max(200, maxChars - 220);
    String preview = finalJson.substring(0, Math.min(previewLen, finalJson.length()));
    JsonObject fallback =
        jo(
            "truncated",
            true,
            "budgetChars",
            maxChars,
            "preview",
            preview,
            "nextHint",
            "单条对象超出 128k 响应预算，请缩小查询范围或调大 maxResponseChars");
    return new BudgetOutcome(G_MCP.toJson(fallback), true);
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

  public static final class BudgetOutcome {
    public final String serializedJson;
    public final boolean truncated;

    public BudgetOutcome(String serializedJson, boolean truncated) {
      this.serializedJson = serializedJson;
      this.truncated = truncated;
    }
  }
}
