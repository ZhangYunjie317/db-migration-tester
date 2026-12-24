package com.dbmigration.tester.engine;

import static com.dbmigration.tester.util.JsonUtil.arr;
import static com.dbmigration.tester.util.JsonUtil.has;
import static com.dbmigration.tester.util.JsonUtil.require;
import static com.dbmigration.tester.util.JsonUtil.value;

import com.dbmigration.tester.model.BoundSqlResult;
import com.dbmigration.tester.util.OgnlSafetyGuard;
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
import org.springframework.stereotype.Component;

/**
 * MyBatis 动态 SQL 渲染器与参数名提取器。
 */
@Component
public class MyBatisSqlRenderer {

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
  private static final Pattern FOREACH_COLLECTION_PATTERN =
      Pattern.compile("(?i)<foreach\\b[^>]*\\bcollection\\s*=\\s*[\"']([a-zA-Z_][\\w.]*)[\"']");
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

  @SuppressWarnings("unchecked")
  public BoundSqlResult render(String script, JsonObject params) {
    require(script != null && !script.trim().isEmpty(), "缺少 SQL");
    require(!script.contains("${"), "原样替换 ${} 需要先人工展开为可信 SQL");
    OgnlSafetyGuard.validateScript(script);

    JsonObject safeParams = params == null ? new JsonObject() : params;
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

    Matcher m = HASH_PARAM_PATTERN.matcher(text);
    while (m.find()) {
      addIfParam(names, m.group(1));
    }

    Matcher fm = FOREACH_COLLECTION_PATTERN.matcher(text);
    while (fm.find()) {
      addIfParam(names, fm.group(1));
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
        addIfParam(names, lhs.group(1));
      }
      Matcher rhs = RHS_CMP_PATTERN.matcher(cleaned);
      while (rhs.find()) {
        addIfParam(names, rhs.group(1));
      }
      Matcher mc = METHOD_CALL_PARAM_PATTERN.matcher(cleaned);
      while (mc.find()) {
        addIfParam(names, mc.group(1));
      }
    }

    return names;
  }

  private static void addIfParam(Set<String> target, String candidate) {
    if (candidate == null || candidate.isEmpty()) {
      return;
    }
    String root = candidate.contains(".") ? candidate.substring(0, candidate.indexOf('.')) : candidate;
    if (OGNL_KEYWORDS.contains(root.toLowerCase(java.util.Locale.ROOT))) {
      return;
    }
    target.add(candidate);
  }
}
