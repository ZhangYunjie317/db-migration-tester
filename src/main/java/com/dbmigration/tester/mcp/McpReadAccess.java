package com.dbmigration.tester.mcp;

import static com.dbmigration.tester.util.JsonUtil.*;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/** Explicit opt-in, never derived from client arguments or web-editable rules. */
final class McpReadAccess {
  private final String secret;
  private final JsonObject sources;

  McpReadAccess(String secret, String config) {
    this.secret = secret;
    sources = config == null || config.trim().isEmpty() ? jo() : parse(config);
  }

  JsonObject authorize(String supplied, JsonObject c) {
    require(secret != null && secret.trim().length() >= 32 && supplied != null
        && MessageDigest.isEqual(secret.getBytes(StandardCharsets.UTF_8),
            supplied.getBytes(StandardCharsets.UTF_8)), "受控取数未启用或凭据无效");
    JsonObject policy = obj(sources, s(c, "source"));
    require(policy.size() > 0, "未授权此源库");
    return policy;
  }

  JsonObject filter(JsonObject policy, JsonObject c, JsonObject params) {
    JsonObject result = jo();
    for (JsonElement key : arr(obj(policy, "cases"), s(c, "id"))) {
      String name = key.getAsString();
      JsonElement v = params.get(name);
      if (v == null || v.isJsonNull() || v.toString().length() > 512) continue;
      boolean allowed = v.isJsonPrimitive();
      if (v.isJsonArray() && v.getAsJsonArray().size() <= 10) {
        allowed = true;
        for (JsonElement item : v.getAsJsonArray()) allowed &= item.isJsonPrimitive();
      }
      if (v.isJsonObject()) {
        JsonObject typed = v.getAsJsonObject();
        allowed = typed.size() == 2 && s(typed, "$type").matches("date|timestamp|decimal|long")
            && typed.has("value") && typed.get("value").isJsonPrimitive();
      }
      if (allowed) result.add(name, v.deepCopy());
    }
    require(result.size() > 0, "没有可回显的已授权参数，请检查用例编号和参数白名单");
    return result;
  }
}
