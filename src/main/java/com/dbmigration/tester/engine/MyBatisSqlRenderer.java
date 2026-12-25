package com.dbmigration.tester.engine;

import static com.dbmigration.tester.util.JsonUtil.arr;
import static com.dbmigration.tester.util.JsonUtil.has;
import static com.dbmigration.tester.util.JsonUtil.require;
import static com.dbmigration.tester.util.JsonUtil.value;

import com.dbmigration.tester.model.BoundSqlResult;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.sql.Types;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.apache.ibatis.mapping.BoundSql;
import org.apache.ibatis.mapping.ParameterMapping;
import org.apache.ibatis.reflection.MetaObject;
import org.apache.ibatis.scripting.xmltags.XMLLanguageDriver;
import org.apache.ibatis.session.Configuration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * MyBatis 动态 SQL 渲染器与参数名提取器。
 */
@Component
public class MyBatisSqlRenderer {

  private static final Logger log = LoggerFactory.getLogger(MyBatisSqlRenderer.class);
  private static final Pattern HASH_PARAM_PATTERN =
      Pattern.compile("#\\{\\s*([a-zA-Z_][\\w.]*)");
  private static final Pattern TEST_ATTR_PATTERN =
      Pattern.compile("(?i)\\btest\\s*=\\s*(?:\"([^\"]+)\"|'([^']+)')");
  private static final Pattern LHS_CMP_PATTERN =
      Pattern.compile("\\b([a-zA-Z_]\\w*(?:\\.\\w+)*)\\s*(?:!=|==|>=|<=|>|<)");
  private static final Pattern RHS_CMP_PATTERN =
      Pattern.compile("(?:!=|==|>=|<=|>|<)\\s*([a-zA-Z_]\\w*(?:\\.\\w+)*)\\b");
  private static final Pattern METHOD_CALL_PARAM_PATTERN =
      Pattern.compile("\\b([a-zA-Z_]\\w*(?:\\.\\w+)*)\\.(?:size|length|isEmpty)\\s*\\(");
  private static final Pattern FOREACH_TAG_PATTERN =
      Pattern.compile("(?is)<foreach\\b[^>]*>");
  private static final Pattern FOREACH_ATTR_PATTERN =
      Pattern.compile("(?i)\\b(collection|item|index)\\s*=\\s*(?:\"([^\"]+)\"|'([^']+)')");
  private static final Pattern MYBATIS_DYNAMIC_TAG_PATTERN =
      Pattern.compile(
          "(?is)<(if|where|foreach|choose|when|otherwise|trim|set)\\b[^>]*>[\\s\\S]*?</\\1\\s*>"
              + "|<bind\\b[^>]*/>"
              + "|<!\\[CDATA\\[");
  private static final Set<String> OGNL_KEYWORDS =
      new HashSet<String>(
          Arrays.asList(
              "null",
              "true",
              "false",
              "and",
              "or",
              "not",
              "in",
              "eq",
              "ne",
              "gt",
              "lt",
              "gte",
              "lte",
              "empty",
              "new",
              "instanceof"));

  private static final Pattern CONSTANT = Pattern.compile(
      "('?)\\$\\{@([A-Za-z_][\\w.]*@[A-Za-z_]\\w*)\\}\\1");

  private final JsonObject constants;

  public MyBatisSqlRenderer() {
    this.constants = parseConstantsSafely(System.getenv("DBMT_SQL_CONSTANTS"), false);
  }

  MyBatisSqlRenderer(String config) {
    this.constants = parseConstantsSafely(config, true);
  }

  private static JsonObject parseConstantsSafely(String config, boolean strict) {
    if (config == null || config.trim().isEmpty()) {
      return new JsonObject();
    }
    try {
      JsonElement parsed = com.dbmigration.tester.util.JsonUtil.parseElement(config);
      if (parsed == null || !parsed.isJsonObject()) {
        throw new IllegalArgumentException(
            "环境变量 DBMT_SQL_CONSTANTS 必须为 JSON 对象（例如 {\"pkg.Cls@KEY\":\"VAL\"}）");
      }
      return parsed.getAsJsonObject();
    } catch (IllegalArgumentException e) {
      if (strict) {
        throw e;
      }
      log.warn("环境变量 DBMT_SQL_CONSTANTS 配置非法，已忽略静态常量配置: {}", e.getMessage());
      return new JsonObject();
    } catch (Exception e) {
      String msg =
          "环境变量 DBMT_SQL_CONSTANTS 配置了非法 JSON，请检查格式（例如 {\"pkg.Cls@KEY\":\"VAL\"}）: "
              + e.getMessage();
      if (strict) {
        throw new IllegalArgumentException(msg, e);
      }
      log.warn("{}，已忽略静态常量配置", msg);
      return new JsonObject();
    }
  }

  public static String ensureScriptWrapper(String script) {
    if (script == null) {
      return "";
    }
    String trimmed = script.trim();
    if (trimmed.isEmpty() || trimmed.startsWith("<script>")) {
      return script;
    }
    if (trimmed.regionMatches(true, 0, "<script>", 0, 8)) {
      return "<script>" + trimmed.substring(8).replaceFirst("(?i)</script>\\s*$", "</script>");
    }
    if (MYBATIS_DYNAMIC_TAG_PATTERN.matcher(trimmed).find()) {
      return "<script>" + trimmed + "</script>";
    }
    return script;
  }

  private String bindConstants(String script, JsonObject params) {
    Matcher matcher = CONSTANT.matcher(script);
    StringBuffer sql = new StringBuffer();
    int index = 0;
    while (matcher.find()) {
      String key = matcher.group(2);
      JsonObject local = com.dbmigration.tester.util.JsonUtil.obj(params, "_constants");
      JsonObject source = local.has(key) ? local : constants;
      require(source.has(key) && source.get(key).isJsonPrimitive(),
          "常量未配置：" + key + "，请核对业务源码，在 values._constants 或 DBMT_SQL_CONSTANTS 配置标量值");
      String name = "__dbmtConstant" + index++;
      require(!params.has(name) && !script.contains(name), "常量绑定名称冲突");
      params.add(name, source.get(key));
      matcher.appendReplacement(sql, Matcher.quoteReplacement("#{" + name + "}"));
    }
    return matcher.appendTail(sql).toString();
  }

  @SuppressWarnings("unchecked")
  public BoundSqlResult render(String script, JsonObject params) {
    require(script != null && !script.trim().isEmpty(), "缺少 SQL");
    JsonObject safeParams = params == null ? new JsonObject() : params;
    if (script.contains("${")) {
      safeParams = safeParams.deepCopy();
      script = bindConstants(script, safeParams);
      require(!script.contains("${"), "仅支持已配置的静态常量，动态 SQL 片段需人工展开");
    }
    script = ensureScriptWrapper(script);
    BoundSqlResult b = new BoundSqlResult();
    String trimmed = script.trim();

    if (!trimmed.contains("#{") && !trimmed.startsWith("<script>")) {
      b.sql = trimmed;
      String stripped = SqlClassifier.stripCommentsAndLiterals(b.sql);
      if (stripped.contains("?") && arr(safeParams, "_args").size() == 0) {
        b.missing.add("_args");
      }
      for (JsonElement e : arr(safeParams, "_args")) {
        b.values.add(value(e));
      }
      return b;
    }

    Configuration c = new Configuration();
    Object converted = value(safeParams);
    Map<String, Object> map =
        converted instanceof Map
            ? (Map<String, Object>) converted
            : new LinkedHashMap<String, Object>();
    BoundSql bs = new XMLLanguageDriver().createSqlSource(c, script, Map.class).getBoundSql(map);
    b.sql = bs.getSql().trim();
    MetaObject m = c.newMetaObject(map);
    for (ParameterMapping p : bs.getParameterMappings()) {
      String name = p.getProperty();
      if (!bs.hasAdditionalParameter(name) && !has(safeParams, name)) {
        b.missing.add(name);
      }
      b.names.add(name);
      b.types.add(p.getJdbcType() == null ? Types.VARCHAR : p.getJdbcType().TYPE_CODE);
      b.values.add(
          bs.hasAdditionalParameter(name) ? bs.getAdditionalParameter(name) : m.getValue(name));
    }
    return b;
  }

  public void checkRequired(BoundSqlResult... bounds) {
    Set<String> missing = new LinkedHashSet<String>();
    if (bounds != null) {
      for (BoundSqlResult b : bounds) {
        if (b != null && b.missing != null) {
          missing.addAll(b.missing);
        }
      }
    }
    require(
        missing.isEmpty(),
        "缺少绑定参数 " + String.join(", ", missing) + "，如需传空值请在 JSON 中显式填写 null");
  }

  public Set<String> extractParamNames(String text) {
    Set<String> names = new LinkedHashSet<String>();
    if (text == null || text.isEmpty()) {
      return names;
    }

    Set<String> foreachAliases = new HashSet<String>();
    Set<String> foreachCollections = new LinkedHashSet<String>();
    Matcher tagMatcher = FOREACH_TAG_PATTERN.matcher(text);
    while (tagMatcher.find()) {
      Matcher attrMatcher = FOREACH_ATTR_PATTERN.matcher(tagMatcher.group());
      while (attrMatcher.find()) {
        String attrName = attrMatcher.group(1).toLowerCase(java.util.Locale.ROOT);
        String attrVal = attrMatcher.group(2) != null ? attrMatcher.group(2) : attrMatcher.group(3);
        if (attrVal == null) {
          continue;
        }
        String cleanVal = attrVal.trim();
        if (cleanVal.isEmpty()) {
          continue;
        }
        if ("collection".equals(attrName)) {
          foreachCollections.add(cleanVal);
        } else if ("item".equals(attrName) || "index".equals(attrName)) {
          foreachAliases.add(cleanVal);
        }
      }
    }

    Matcher m = HASH_PARAM_PATTERN.matcher(text);
    while (m.find()) {
      addIfParam(names, m.group(1), foreachAliases);
    }

    for (String col : foreachCollections) {
      addIfParam(names, col, foreachAliases);
    }

    Matcher tm = TEST_ATTR_PATTERN.matcher(text);
    while (tm.find()) {
      String expr = tm.group(1) != null ? tm.group(1) : tm.group(2);
      if (expr == null || expr.isEmpty()) {
        continue;
      }
      String cleaned = expr.replaceAll("'(?:''|[^'])*'", "''");
      Matcher lhs = LHS_CMP_PATTERN.matcher(cleaned);
      while (lhs.find()) {
        addIfParam(names, lhs.group(1), foreachAliases);
      }
      Matcher rhs = RHS_CMP_PATTERN.matcher(cleaned);
      while (rhs.find()) {
        addIfParam(names, rhs.group(1), foreachAliases);
      }
      Matcher mc = METHOD_CALL_PARAM_PATTERN.matcher(cleaned);
      while (mc.find()) {
        addIfParam(names, mc.group(1), foreachAliases);
      }
    }

    return names;
  }

  private static void addIfParam(Set<String> target, String candidate, Set<String> excludedRoots) {
    if (candidate == null || candidate.isEmpty()) {
      return;
    }
    String root = candidate.contains(".") ? candidate.substring(0, candidate.indexOf('.')) : candidate;
    if (OGNL_KEYWORDS.contains(root.toLowerCase(java.util.Locale.ROOT))) {
      return;
    }
    if (excludedRoots != null && excludedRoots.contains(root)) {
      return;
    }
    target.add(candidate);
  }
}
