import com.github.javaparser.*;
import com.github.javaparser.ast.body.*;
import com.github.javaparser.ast.expr.*;
import com.google.gson.*;
import com.sun.net.httpserver.*;
import java.io.*;
import java.net.*;
import java.nio.file.*;
import java.security.*;
import java.sql.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.*;
import java.util.zip.*;
import javax.crypto.*;
import javax.crypto.spec.*;
import javax.xml.parsers.*;
import javax.xml.transform.*;
import org.apache.ibatis.mapping.*;
import org.eclipse.jgit.lib.*;
import org.eclipse.jgit.revwalk.*;
import org.eclipse.jgit.treewalk.*;
import org.w3c.dom.*;

class Reports extends App {

  static final ThreadLocal<JsonArray> selected = new ThreadLocal<>();

  static String overview() {
    Map<String, Integer> counts = new LinkedHashMap<>();
    for (JsonElement row : selected.get())
      counts.merge(s(row.getAsJsonObject(), "status"), 1, Integer::sum);
    return "共 " + selected.get().size() + " 条记录 · " + counts;
  }

  static String sql(JsonObject r, String side) {
    return s(obj(r, side), "sql");
  }

  static String delta(JsonObject r) {
    String a = sql(r, "old"), z = sql(r, "new");
    if (a.equals(z)) return "SQL 无变化";
    int begin = 0, end = 0, len = Math.min(a.length(), z.length());
    while (begin < len && a.charAt(begin) == z.charAt(begin)) begin++;
    while (end < len - begin && a.charAt(a.length() - end - 1) == z.charAt(z.length() - end - 1))
      end++;
    return "− "
        + a.substring(begin, a.length() - end)
        + "  →  + "
        + z.substring(begin, z.length() - end);
  }

  static String batch(JsonObject r) {
    synchronized (LOCK) {
      for (JsonElement e : arr(state, "batches"))
        if (s(e.getAsJsonObject(), "id").equals(s(r, "batch")))
          return s(e.getAsJsonObject(), "name") + " " + s(e.getAsJsonObject(), "note");
    }
    return "单次";
  }

  static List<String[]> rowsForExport() {
    List<String[]> l = new ArrayList<>();
    l.add(
        new String[] {
          "时间",
          "批次 / 备注",
          "微服务",
          "测试项",
          "执行结果",
          "数据差异",
          "Oracle 行数",
          "GaussDB 行数",
          "失败原因",
          "SQL 差异",
          "原 SQL",
          "新 SQL",
          "复测关联",
          "记录 ID",
          "用例分支",
          "执行方式",
          "Oracle 已提交",
          "GaussDB 已提交"
        });
    for (JsonElement e : selected.get()) {
      JsonObject r = e.getAsJsonObject(), t = Engine.summary(r);
      l.add(
          new String[] {
            s(r, "time"),
            batch(r),
            s(r, "service"),
            s(r, "name"),
            s(r, "status"),
            s(r, "difference"),
            s(t, "oracleCount") + s(t, "oracleAffected"),
            s(t, "gaussCount") + s(t, "gaussAffected"),
            Engine.brief(r),
            delta(r),
            sql(r, "old"),
            sql(r, "new"),
            s(r, "retryId") + s(r, "retryOf"),
            s(r, "id"),
            s(r, "variant"),
            s(r, "mode"),
            s(r, "oracleCommitted"),
            s(r, "gaussCommitted")
          });
    }
    l.add(new String[] {overview()});
    return l;
  }

  static byte[] make(String format, JsonObject q) throws Exception {
    Set<String> ids = new HashSet<>();
    for (JsonElement el : arr(q, "ids")) ids.add(el.getAsString());
    JsonArray picked = new JsonArray();
    synchronized (LOCK) {
      for (JsonElement el : arr(state, "runs")) {
        JsonObject row = el.getAsJsonObject();
        if (!q.has("ids") || ids.contains(s(row, "id"))) picked.add(row.deepCopy());
      }
    }
    require(picked.size() > 0, "请选择测试记录");
    for (int i = 0; i < picked.size(); i++)
      picked.set(i, Engine.full(picked.get(i).getAsJsonObject()));
    selected.set(picked);
    try {
      switch (format) {
        case "pdf":
          return pdf();
        case "xlsx":
          return xlsx();
        case "json":
          for (JsonElement el : picked) {
            JsonObject r = el.getAsJsonObject();
            r.addProperty("sqlDiff", delta(r));
            r.addProperty("batchName", batch(r));
            r.addProperty("brief", Engine.brief(r));
          }
          return utf(G.toJson(picked));
        case "html":
          StringBuilder out =
              new StringBuilder(
                  "<!doctype html><meta charset=utf-8><title>回归测试报告</title><style>body{font:14px"
                      + " system-ui;margin:5%;color:#163450}article{padding:14px;border-bottom:1px"
                      + " solid"
                      + " #c8d6e2}pre{white-space:pre-wrap;overflow-wrap:anywhere}b{color:#126655}</style><h1>回归测试报告</h1><p>"
                      + esc(overview())
                      + "</p>");
          for (JsonElement el : picked) {
            JsonObject r = el.getAsJsonObject();
            out.append(
                "<article><h3>"
                    + esc(s(r, "name"))
                    + " · "
                    + esc(s(r, "status"))
                    + "</h3><p>"
                    + esc(batch(r) + " · " + s(r, "time") + " " + s(r, "difference"))
                    + "</p><b>"
                    + esc(Engine.brief(r))
                    + "</b><pre>"
                    + esc(delta(r))
                    + "</pre><details><summary>完整记录</summary><pre>"
                    + esc(G.toJson(r))
                    + "</pre></details></article>");
          }
          return utf(out.toString());
        default:
          throw new IllegalArgumentException("格式不支持");
      }
    } finally {
      selected.remove();
    }
  }

  static void export(HttpExchange x, String fmt, JsonObject q) throws Exception {
    byte[] out = make(fmt, q);
    x.getResponseHeaders()
        .set("Content-Disposition", "attachment; filename=migration-report." + fmt);
    send(
        x,
        200,
        fmt.equals("pdf")
            ? "application/pdf"
            : fmt.equals("json")
                ? "application/json"
                : fmt.equals("html")
                    ? "text/html;charset=utf-8"
                    : "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
        out);
  }
}
