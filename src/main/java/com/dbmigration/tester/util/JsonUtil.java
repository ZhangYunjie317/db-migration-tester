package com.dbmigration.tester.util;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import com.google.gson.JsonSyntaxException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.sql.Date;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

public final class JsonUtil {

  public static final long JS_MAX_SAFE_INTEGER = 9007199254740991L;
  private static final BigInteger JS_MAX_SAFE_BIGINT = BigInteger.valueOf(JS_MAX_SAFE_INTEGER);
  private static final BigInteger JS_MIN_SAFE_BIGINT = BigInteger.valueOf(-JS_MAX_SAFE_INTEGER);
  private static final BigDecimal JS_MAX_SAFE_DECIMAL = BigDecimal.valueOf(JS_MAX_SAFE_INTEGER);

  public static final Gson G =
      new GsonBuilder().serializeNulls().disableHtmlEscaping().setPrettyPrinting().create();
  public static final Gson G_COMPACT =
      new GsonBuilder().serializeNulls().disableHtmlEscaping().create();
  private static final DateTimeFormatter TIME_FMT =
      DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

  private JsonUtil() {}

  public static String s(JsonObject o, String k) {
    if (o == null || !o.has(k) || o.get(k).isJsonNull()) {
      return "";
    }
    JsonElement el = o.get(k);
    if (!el.isJsonPrimitive()) {
      throw new IllegalArgumentException("字段类型无效: " + k);
    }
    return el.getAsString();
  }

  public static boolean b(JsonObject o, String k) {
    if (o == null || !o.has(k) || o.get(k).isJsonNull()) {
      return false;
    }
    JsonElement el = o.get(k);
    if (!el.isJsonPrimitive()) {
      throw new IllegalArgumentException("字段类型无效: " + k);
    }
    return el.getAsBoolean();
  }

  public static int n(JsonObject o, String k, int d) {
    if (o == null || !o.has(k) || o.get(k).isJsonNull()) {
      return d;
    }
    JsonElement el = o.get(k);
    if (!el.isJsonPrimitive()) {
      throw new IllegalArgumentException("字段类型无效: " + k);
    }
    try {
      return el.getAsInt();
    } catch (Exception e) {
      return d;
    }
  }

  public static JsonArray arr(JsonObject o, String k) {
    return o != null && o.has(k) && o.get(k).isJsonArray()
        ? o.getAsJsonArray(k)
        : new JsonArray();
  }

  public static JsonObject obj(JsonObject o, String k) {
    return o != null && o.has(k) && o.get(k).isJsonObject()
        ? o.getAsJsonObject(k)
        : new JsonObject();
  }

  public static JsonObject jo(Object... a) {
    JsonObject o = new JsonObject();
    for (int i = 0; i < a.length; i += 2) {
      o.add((String) a[i], G.toJsonTree(a[i + 1]));
    }
    return o;
  }

  public static JsonObject parse(String x) {
    JsonElement el = parseElement(x);
    if (el == null || !el.isJsonObject()) {
      throw new IllegalArgumentException("请求体必须是 JSON 对象");
    }
    return el.getAsJsonObject();
  }

  public static JsonElement parseElement(String x) {
    if (x == null) {
      throw new JsonSyntaxException("请求体 JSON 格式无效");
    }
    try {
      return JsonParser.parseString(x);
    } catch (JsonParseException e) {
      throw new JsonSyntaxException("请求体 JSON 格式无效", e);
    }
  }

  public static String id() {
    return UUID.randomUUID().toString();
  }

  public static String now() {
    return LocalDateTime.now().format(TIME_FMT);
  }

  public static byte[] utf(String x) {
    return x == null ? new byte[0] : x.getBytes(StandardCharsets.UTF_8);
  }

  public static void require(boolean x, String m) {
    if (!x) {
      throw new IllegalArgumentException(m);
    }
  }

  public static String esc(String x) {
    if (x == null) {
      return "";
    }
    return x.replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
        .replace("'", "&#39;");
  }

  public static Object value(JsonElement e) {
    if (e == null || e.isJsonNull()) {
      return null;
    }
    if (e.isJsonObject()) {
      JsonObject typed = e.getAsJsonObject();
      if (typed.has("$type") && typed.has("value")) {
        if (typed.get("value").isJsonNull()) {
          return null;
        }
        String t = s(typed, "$type").trim().toLowerCase(Locale.ROOT);
        String v = s(typed, "value");
        if ("date".equals(t)) {
          String trimmed = v.trim();
          if (trimmed.length() > 10 && (trimmed.charAt(10) == ' ' || trimmed.charAt(10) == 'T')) {
            return Date.valueOf(trimmed.substring(0, 10));
          }
          return Date.valueOf(trimmed);
        }
        if ("timestamp".equals(t)) {
          String trimmed = v.trim();
          if (trimmed.endsWith("Z") || trimmed.endsWith("z")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
          }
          if (trimmed.length() == 10) {
            trimmed = trimmed + " 00:00:00";
          } else if (trimmed.length() >= 19 && trimmed.charAt(10) == 'T') {
            trimmed = trimmed.substring(0, 10) + " " + trimmed.substring(11);
          }
          return Timestamp.valueOf(trimmed);
        }
        if ("bytes".equals(t)) {
          return Base64.getDecoder().decode(v);
        }
        if ("decimal".equals(t)) {
          return new BigDecimal(v);
        }
        if ("long".equals(t)) {
          return Long.valueOf(v);
        }
        if ("int".equals(t) || "integer".equals(t)) {
          return Integer.valueOf(v);
        }
        if ("string".equals(t)) {
          return v;
        }
        if ("boolean".equals(t) || "bool".equals(t)) {
          return Boolean.valueOf(v);
        }
      }
      Map<String, Object> m = new LinkedHashMap<String, Object>();
      for (Map.Entry<String, JsonElement> x : typed.entrySet()) {
        m.put(x.getKey(), value(x.getValue()));
      }
      return m;
    }
    if (e.isJsonArray()) {
      List<Object> l = new ArrayList<Object>();
      for (JsonElement x : e.getAsJsonArray()) {
        l.add(value(x));
      }
      return l;
    }
    JsonPrimitive p = e.getAsJsonPrimitive();
    if (p.isBoolean()) {
      return p.getAsBoolean();
    }
    if (p.isNumber()) {
      String raw = p.getAsString();
      if (raw != null
          && raw.indexOf('.') < 0
          && raw.indexOf('e') < 0
          && raw.indexOf('E') < 0) {
        try {
          long lv = Long.parseLong(raw);
          if (lv >= Integer.MIN_VALUE && lv <= Integer.MAX_VALUE) {
            return Integer.valueOf((int) lv);
          }
          if (lv >= -JS_MAX_SAFE_INTEGER && lv <= JS_MAX_SAFE_INTEGER) {
            return Long.valueOf(lv);
          }
          return new BigDecimal(raw);
        } catch (NumberFormatException ignored) {
          return p.getAsBigDecimal();
        }
      }
      return p.getAsBigDecimal();
    }
    return p.getAsString();
  }

  /**
   * 面向 MCP JSON 输出的精度安全转换：对超出 JS 安全整数范围（|v| > 2^53-1）的 Long/BigInteger，
   * 或有效数字 > 15 位（及超大整型）的 BigDecimal 转为 String 输出，防止 JS JSON.parse 静默截断。
   */
  public static JsonElement toSafeMcpElement(Object value) {
    if (value == null) {
      return JsonNull.INSTANCE;
    }
    if (value instanceof JsonElement) {
      JsonElement el = (JsonElement) value;
      if (el.isJsonPrimitive() && el.getAsJsonPrimitive().isNumber()) {
        String raw = el.getAsJsonPrimitive().getAsString();
        try {
          return toSafeMcpElement(new BigDecimal(raw));
        } catch (NumberFormatException ignored) {
          return el;
        }
      }
      return el;
    }
    if (value instanceof Long) {
      long lv = ((Long) value).longValue();
      if (lv > JS_MAX_SAFE_INTEGER || lv < -JS_MAX_SAFE_INTEGER) {
        return new JsonPrimitive(Long.toString(lv));
      }
      return new JsonPrimitive((Long) value);
    }
    if (value instanceof BigInteger) {
      BigInteger bi = (BigInteger) value;
      if (bi.compareTo(JS_MAX_SAFE_BIGINT) > 0 || bi.compareTo(JS_MIN_SAFE_BIGINT) < 0) {
        return new JsonPrimitive(bi.toString());
      }
      return new JsonPrimitive(bi);
    }
    if (value instanceof BigDecimal) {
      BigDecimal bd = (BigDecimal) value;
      if (bd.compareTo(BigDecimal.ZERO) == 0) {
        return new JsonPrimitive(bd);
      }
      BigDecimal stripped = bd.stripTrailingZeros();
      boolean exceedsPrecision = stripped.precision() > 15;
      boolean exceedsSafeInt =
          stripped.scale() <= 0 && bd.abs().compareTo(JS_MAX_SAFE_DECIMAL) > 0;
      if (exceedsPrecision || exceedsSafeInt) {
        String text = (bd.scale() < -10 || bd.scale() > 100) ? bd.toString() : bd.toPlainString();
        return new JsonPrimitive(text);
      }
      return new JsonPrimitive(bd);
    }
    if (value instanceof Double) {
      Double d = (Double) value;
      if (d.isNaN() || d.isInfinite()) {
        return new JsonPrimitive(d.toString());
      }
      return new JsonPrimitive(d);
    }
    if (value instanceof Float) {
      Float f = (Float) value;
      if (f.isNaN() || f.isInfinite()) {
        return new JsonPrimitive(f.toString());
      }
      return new JsonPrimitive(f);
    }
    if (value instanceof Number) {
      return new JsonPrimitive((Number) value);
    }
    if (value instanceof Boolean) {
      return new JsonPrimitive((Boolean) value);
    }
    if (value instanceof String) {
      return new JsonPrimitive((String) value);
    }
    if (value instanceof Character) {
      return new JsonPrimitive((Character) value);
    }
    if (value instanceof java.sql.Timestamp) {
      String ts = value.toString();
      if (ts.endsWith(".0")) {
        ts = ts.substring(0, ts.length() - 2);
      }
      return new JsonPrimitive(ts);
    }
    if (value instanceof java.sql.Date || value instanceof java.sql.Time) {
      return new JsonPrimitive(value.toString());
    }
    return G_COMPACT.toJsonTree(value);
  }

  public static boolean has(JsonObject p, String name) {
    if (p == null || name == null || name.isEmpty()) {
      return false;
    }
    JsonObject cur = p;
    String[] parts = name.split("\\.");
    for (int i = 0; i < parts.length; i++) {
      if (!cur.has(parts[i])) {
        return false;
      }
      if (i < parts.length - 1) {
        if (!cur.get(parts[i]).isJsonObject()) {
          return false;
        }
        cur = obj(cur, parts[i]);
      }
    }
    return true;
  }

  public static void put(JsonObject o, String name, JsonElement v) {
    if (o == null || name == null || name.isEmpty()) {
      return;
    }
    JsonObject cur = o;
    String[] parts = name.split("\\.");
    for (int i = 0; i < parts.length - 1; i++) {
      if (!cur.has(parts[i]) || !cur.get(parts[i]).isJsonObject()) {
        cur.add(parts[i], new JsonObject());
      }
      cur = cur.getAsJsonObject(parts[i]);
    }
    cur.add(parts[parts.length - 1], v);
  }

  public static void merge(JsonObject dst, JsonObject src) {
    if (dst == null || src == null) {
      return;
    }
    for (Map.Entry<String, JsonElement> e : src.entrySet()) {
      if (e.getValue().isJsonObject()
          && dst.has(e.getKey())
          && dst.get(e.getKey()).isJsonObject()) {
        merge(obj(dst, e.getKey()), e.getValue().getAsJsonObject());
      } else {
        dst.add(e.getKey(), e.getValue().deepCopy());
      }
    }
  }
}
