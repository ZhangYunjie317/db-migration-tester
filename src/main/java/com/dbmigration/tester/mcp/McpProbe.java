package com.dbmigration.tester.mcp;

import static com.dbmigration.tester.util.JsonUtil.*;

import com.dbmigration.tester.service.JdbcConnectionManager;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Parse a small SELECT grammar and rebuild the query only from approved identifiers. */
final class McpProbe {
  private static final String ID = "[a-zA-Z_][a-zA-Z0-9_]{0,62}";
  private static final Pattern SELECT = Pattern.compile(
      "(?i)^select (.+?) from (" + ID + "\\." + ID + ")(?: where (.+))?$");
  private static final Pattern FILTER = Pattern.compile(
      "(?i)^(" + ID + ") *(?:(=|<>|>=|<=|>|<) *\\?|is (not )?null)$");

  private static String column(String field, JsonArray allowed) {
    require(field.matches(ID), "只允许明确的列名，不支持函数、星号或表达式");
    for (JsonElement name : allowed) {
      if (field.equalsIgnoreCase(name.getAsString())) return field.toLowerCase(Locale.ROOT);
    }
    throw new IllegalArgumentException("列未授权，请核对取数策略");
  }

  static JsonObject query(JdbcConnectionManager manager, JsonObject c, JsonObject policy,
      JsonObject q) throws Exception {
    String sql = s(q, "sql");
    require(sql.length() <= 2048, "取数 SQL 超长");
    Matcher parsed = SELECT.matcher(sql.trim().replaceAll("\\s+", " "));
    require(parsed.matches(), "仅允许 SELECT 列 FROM schema.table WHERE 列 = ?，条件用 AND 连接");
    String table = parsed.group(2).toLowerCase(Locale.ROOT);
    JsonArray allowed = arr(obj(policy, "tables"), table);
    require(allowed.size() > 0, "此表未授权");
    String shortName = table.substring(table.indexOf('.') + 1);
    boolean related = false;
    for (String ref : McpMetadataInspector.extractTables(s(c, "oldScript"), "")) {
      if (ref.equalsIgnoreCase(shortName) || ref.equalsIgnoreCase(table)) related = true;
    }
    require(related, "仅可查询该用例源端 SQL 的关联表");
    List<String> fields = new ArrayList<String>();
    for (String raw : parsed.group(1).split(",", -1)) {
      String name = column(raw.trim(), allowed);
      require(fields.size() < 8 && !fields.contains(name), "最多 8 个不重复字段");
      fields.add(name);
    }
    List<String> conditions = new ArrayList<String>();
    int count = 0;
    if (parsed.group(3) != null) {
      for (String raw : parsed.group(3).split("(?i) AND ", -1)) {
        Matcher filter = FILTER.matcher(raw);
        require(filter.matches(), "条件仅允许列与 ? 比较或 IS [NOT] NULL，不允许字面值");
        String name = column(filter.group(1), allowed);
        if (filter.group(2) == null) {
          conditions.add(name + (filter.group(3) == null ? " IS NULL" : " IS NOT NULL"));
        } else {
          conditions.add(name + " " + filter.group(2) + " ?");
          count++;
        }
      }
    }
    JsonArray args = arr(q, "args");
    require(count == args.size(), "请按 ? 顺序传入相同数量的 args");
    String statement = "SELECT " + String.join(",", fields) + " FROM " + table
        + (conditions.isEmpty() ? "" : " WHERE " + String.join(" AND ", conditions));
    JsonArray rows = new JsonArray();
    int limit = Math.min(10, Math.max(1, n(q, "limit", 3)));
    try (Connection con = manager.connect(s(c, "source"))) {
      con.setReadOnly(true);
      con.setAutoCommit(false);
      try (PreparedStatement ps = con.prepareStatement(statement)) {
        ps.setQueryTimeout(5);
        ps.setMaxRows(limit);
        for (int i = 0; i < count; i++) {
          require(args.get(i).isJsonPrimitive(), "args 仅接受字符串或数字");
          ps.setObject(i + 1, value(args.get(i)));
        }
        try (ResultSet rs = ps.executeQuery()) {
          while (rows.size() < limit && rs.next()) {
            JsonObject row = jo();
            for (int i = 0; i < fields.size(); i++) {
              int type = rs.getMetaData().getColumnType(i + 1);
              require(type != Types.BLOB && type != Types.CLOB && type != Types.NCLOB
                  && type != Types.SQLXML && type != Types.LONGVARBINARY, "不支持大对象取数");
              String val = rs.getString(i + 1);
              require(val == null || val.length() <= 256, "字段过长，请缩小列范围");
              row.addProperty(fields.get(i), val);
            }
            rows.add(row);
          }
        }
      } finally {
        con.rollback();
      }
    } catch (SQLException failure) {
      throw new IllegalArgumentException("取数失败，请核对字段、类型、只读权限或超时");
    }
    return jo("rows", rows, "count", rows.size(), "nextHint", rows.size() == 0
        ? "调整筛选条件，不重复相同查询" : "按字段映射 values，调用 validate_test_parameters 进行双库验证");
  }

  private McpProbe() {}
}
