package com.dbmigration.tester.report;

import static com.dbmigration.tester.util.JsonUtil.G;
import static com.dbmigration.tester.util.JsonUtil.arr;
import static com.dbmigration.tester.util.JsonUtil.b;
import static com.dbmigration.tester.util.JsonUtil.esc;
import static com.dbmigration.tester.util.JsonUtil.now;
import static com.dbmigration.tester.util.JsonUtil.obj;
import static com.dbmigration.tester.util.JsonUtil.require;
import static com.dbmigration.tester.util.JsonUtil.s;
import static com.dbmigration.tester.util.JsonUtil.utf;

import com.dbmigration.tester.config.MigrationProperties;
import com.dbmigration.tester.engine.SqlExecutionEngine;
import com.dbmigration.tester.service.StateService;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDFont;
import org.apache.pdfbox.pdmodel.font.PDType0Font;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.springframework.stereotype.Service;

@Service
public class ReportService {

  private static final Set<String> SUPPORTED_FORMATS =
      Collections.unmodifiableSet(
          new HashSet<String>(Arrays.asList("pdf", "xlsx", "json", "html")));
  private static final Object FONT_CACHE_LOCK = new Object();
  private static volatile byte[] cachedEmbeddedFontBytes;
  private static volatile boolean embeddedFontLoaded;

  private final MigrationProperties migrationProperties;
  private final StateService stateService;

  public ReportService(
      MigrationProperties migrationProperties,
      StateService stateService) {
    this.migrationProperties = migrationProperties;
    this.stateService = stateService;
  }

  public static String normalizeFormat(String format) {
    String normalized = format == null ? "" : format.trim().toLowerCase(Locale.ROOT);
    require(SUPPORTED_FORMATS.contains(normalized), "格式不支持");
    return normalized;
  }

  public byte[] generateReport(String format, JsonObject req) throws Exception {
    String fmt = normalizeFormat(format);

    List<String> ids = new ArrayList<String>();
    boolean custom = req != null && req.has("reportScope");
    if (custom && !"selected".equals(s(req, "reportScope"))) {
      require(java.util.Arrays.asList("all", "filtered", "batch").contains(s(req,"reportScope")), "导出范围无效");
      if ("batch".equals(s(req, "reportScope"))) require(!s(req,"batchId").isEmpty(), "请选择批次");
      for (JsonElement row : arr(stateService.reportPage(req, 0, Integer.MAX_VALUE), "items")) {
        ids.add(s(row.getAsJsonObject(), "id"));
      }
    } else if (req != null && req.has("ids")) {
      for (JsonElement el : arr(req, "ids")) {
        if (el != null && !el.isJsonNull()) {
          require(el.isJsonPrimitive(), "字段类型无效: ids");
          ids.add(el.getAsString());
        }
      }
    } else {
      for (JsonObject run : stateService.listItems("runs")) {
        String runId = s(run, "id");
        if (!runId.isEmpty()) {
          ids.add(runId);
        }
      }
    }
    List<JsonObject> picked = stateService.getFullRunsByIds(ids);
    require(picked != null && !picked.isEmpty(), "请选择测试记录");

    if (custom) {
      java.util.Map<String,JsonObject> cache = new java.util.HashMap<>();
      for (int i=0;i<picked.size();i++) {
        JsonObject row = picked.get(i);
        boolean raw = b(req,"includeRaw") && ("html".equals(fmt) || "json".equals(fmt));
        if (!raw) {
          JsonObject source = row.deepCopy();
          source.remove("stored");
          JsonObject summary = SqlExecutionEngine.summary(source);
          summary.addProperty("stored",true);
          for (String field : new String[]{"old","new"}) {
            JsonObject safe = new JsonObject();
            if (b(req,"includeSql")) safe.addProperty("sql", s(obj(row,field),"sql"));
            if (b(req,"includeParams")) safe.add("values", arr(obj(row,field),"values"));
            summary.add(field,safe);
          }
          if (!b(req,"includeDiff")) {
            summary.remove("difference");
            summary.remove("brief");
          }
          picked.set(i,summary);
          row = summary;
        }
        if (b(req,"includeDecision")) {
          stateService.attachDecision(row,cache);
          if (s(row,"review").isEmpty()) row.addProperty("review", "未人工标注");
        }
      }
      stateService.attachRetries(picked, false);
    }
    BatchLabelResolver batchLabels = new BatchLabelResolver(stateService);

    if ("pdf".equals(fmt)) {
      return pdf(picked, batchLabels);
    }
    if ("xlsx".equals(fmt)) {
      return xlsx(picked, batchLabels);
    }
    if ("json".equals(fmt)) {
      return json(picked, batchLabels);
    }
    boolean includeRaw = req == null || !req.has("includeRaw") || b(req, "includeRaw");
    return html(picked, includeRaw, batchLabels);
  }

  private static String argsText(JsonObject r, String side) {
    return obj(r,side).has("values") ? G.toJson(obj(r,side).get("values")) : "";
  }

  private static String reviewText(JsonObject r) {
    String retry = s(r,"retryStatus").isEmpty() ? "" : "复测 " + s(r,"retryStatus") + " " + s(r,"retryTime");
    String review = s(r,"review");
    if (!review.isEmpty() && !review.equals(s(r,"acceptance"))) review += " · " + s(r,"acceptance");
    return String.join(" ", retry, review, s(r,"reviewNote"), argsText(r,"old"), argsText(r,"new")).trim();
  }

  public String contentType(String format) {
    String fmt = format == null ? "" : format.trim().toLowerCase(Locale.ROOT);
    if ("pdf".equals(fmt)) {
      return "application/pdf";
    }
    if ("json".equals(fmt)) {
      return "application/json;charset=utf-8";
    }
    if ("html".equals(fmt)) {
      return "text/html;charset=utf-8";
    }
    return "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
  }

  private String overview(List<JsonObject> picked) {
    Map<String, Integer> counts = new LinkedHashMap<String, Integer>();
    for (JsonObject row : picked) {
      String status = s(row, "status");
      Integer prev = counts.get(status);
      counts.put(status, prev == null ? 1 : prev + 1);
    }
    int[] totals = tallyCounts(picked);
    int compared = totals[1] + totals[2] + totals[3];
    String rate = compared == 0 ? "—"
        : String.format(java.util.Locale.ROOT, "%.1f%%", 100.0 * totals[1] / compared);
    return "共 " + picked.size() + " 条记录 · 本次导出通过率 " + rate
        + "（含空结果一致 " + counts.getOrDefault("空结果一致", 0) + " 条，不含跳过） · " + counts;
  }

  private String sql(JsonObject r, String side) {
    return s(obj(r, side), "sql");
  }

  private static String reportBrief(JsonObject r) {
    return r.has("brief") ? s(r,"brief") : SqlExecutionEngine.brief(r);
  }

  private String delta(JsonObject r) {
    if (!obj(r,"old").has("sql") && !obj(r,"new").has("sql")) return "";
    String a = sql(r, "old");
    String z = sql(r, "new");
    if (a.equals(z)) {
      return "SQL 无变化";
    }
    int begin = 0;
    int end = 0;
    int len = Math.min(a.length(), z.length());
    while (begin < len && a.charAt(begin) == z.charAt(begin)) {
      begin++;
    }
    while (end < len - begin && a.charAt(a.length() - end - 1) == z.charAt(z.length() - end - 1)) {
      end++;
    }
    return "− "
        + a.substring(begin, a.length() - end)
        + "  →  + "
        + z.substring(begin, z.length() - end);
  }

  private static final class BatchLabelResolver {
    private final StateService stateService;
    private final Map<String, String> labels;
    private final boolean bulkLoaded;

    BatchLabelResolver(StateService stateService) {
      this.stateService = stateService;
      List<JsonObject> batches = stateService.listItems("batches");
      if (batches != null && !batches.isEmpty()) {
        this.labels = new HashMap<String, String>(batches.size() * 2);
        for (JsonObject b : batches) {
          String bid = s(b, "id");
          if (!bid.isEmpty()) {
            this.labels.put(bid, s(b, "name") + " " + s(b, "note"));
          }
        }
        this.bulkLoaded = true;
      } else {
        this.labels = new HashMap<String, String>();
        this.bulkLoaded = false;
      }
    }

    String resolve(JsonObject r) {
      String bid = s(r, "batch");
      if (bid.isEmpty()) {
        return "单次";
      }
      String label = labels.get(bid);
      if (label != null) {
        return label.isEmpty() ? "单次" : label;
      }
      if (bulkLoaded) {
        return "单次";
      }
      String fetched = stateService.getBatchLabel(bid);
      String normalized = (fetched == null || fetched.isEmpty()) ? "单次" : fetched;
      labels.put(bid, normalized);
      return normalized;
    }
  }

  private List<String[]> rowsForExport(List<JsonObject> picked, BatchLabelResolver batchLabels) {
    List<String[]> rows = new ArrayList<String[]>();
    rows.add(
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
          "GaussDB 已提交", "当前验收", "备注", "源端参数", "目标端参数", "人工结论", "复测结果", "复测时间"
        });
    for (JsonObject r : picked) {
      JsonObject t = SqlExecutionEngine.summary(r);
      rows.add(
          new String[] {
            s(r, "time"),
            batchLabels.resolve(r),
            s(r, "service"),
            s(r, "name"),
            s(r, "status"),
            s(r, "difference"),
            s(t, "oracleCount") + s(t, "oracleAffected"),
            s(t, "gaussCount") + s(t, "gaussAffected"),
            reportBrief(r),
            delta(r),
            sql(r, "old"),
            sql(r, "new"),
            s(r, "retryId") + s(r, "retryOf"),
            s(r, "id"),
            s(r, "variant"),
            s(r, "mode"),
            s(r, "oracleCommitted"),
            s(r, "gaussCommitted"), s(r,"acceptance"), s(r,"reviewNote"),
            argsText(r,"old"), argsText(r,"new"), s(r,"review"), s(r,"retryStatus"), s(r,"retryTime")
          });
    }
    rows.add(new String[] {overview(picked)});
    return rows;
  }

  private byte[] json(List<JsonObject> picked, BatchLabelResolver batchLabels) {
    JsonArray array = new JsonArray();
    for (JsonObject item : picked) {
      JsonObject r = item.deepCopy();
      r.addProperty("sqlDiff", delta(r));
      r.addProperty("batchName", batchLabels.resolve(r));
      r.addProperty("brief", reportBrief(r));
      array.add(r);
    }
    return utf(G.toJson(array));
  }

  private int[] tallyCounts(List<JsonObject> picked) {
    int passed = 0;
    int review = 0;
    int failed = 0;
    for (JsonObject r : picked) {
      String st = s(r, "status");
      if ("跳过".equals(st)) continue;
      if (isPassed(st)) {
        passed++;
      } else if (st.contains("失败")) {
        failed++;
      } else {
        review++;
      }
    }
    return new int[] {picked.size(), passed, review, failed};
  }

  private static boolean isPassed(String status) {
    return "执行通过".equals(status) || "测试通过".equals(status)
        || "响应一致".equals(status) || "空结果一致".equals(status);
  }

  private static String statusBadgeClass(String status) {
    if ("跳过".equals(status)) return "badge-skip";
    if (isPassed(status)) {
      return "badge-pass";
    }
    if (status != null && status.contains("失败")) {
      return "badge-fail";
    }
    return "badge-review";
  }

  private byte[] html(
      List<JsonObject> picked, boolean includeRaw, BatchLabelResolver batchLabels) {
    int[] kpi = tallyCounts(picked);
    StringBuilder out =
        new StringBuilder(
            "<!doctype html><meta charset=utf-8><title>回归测试报告</title><style>"
                + "body{font:14px/1.6 system-ui,-apple-system,sans-serif;margin:32px auto;max-width:1080px;padding:0 20px;color:#163450;background:#f8fafc}"
                + "h1{margin:0 0 8px;font-size:22px}"
                + ".meta{color:#4b6584;margin:0 0 16px}"
                + ".kpi-bar{display:flex;gap:12px;flex-wrap:wrap;margin:16px 0 22px}"
                + ".kpi{flex:1;min-width:140px;background:#fff;border:1px solid #d7e2ec;border-radius:8px;padding:12px 16px}"
                + ".kpi-label{font-size:12px;color:#5c748c}"
                + ".kpi-val{font-size:22px;font-weight:700;margin-top:2px}"
                + ".kpi-pass .kpi-val{color:#0f7a53}"
                + ".kpi-review .kpi-val{color:#b26a00}"
                + ".kpi-fail .kpi-val{color:#c62828}"
                + "article{background:#fff;border:1px solid #d7e2ec;border-radius:8px;padding:16px;margin-bottom:14px}"
                + "article h3{margin:0 0 8px;display:flex;align-items:center;gap:10px;flex-wrap:wrap;font-size:16px}"
                + ".badge{display:inline-block;padding:2px 9px;border-radius:999px;font-size:12px;font-weight:600}"
                + ".badge-pass{background:#e8f7f0;color:#0f7a53}"
                + ".badge-review{background:#fff4e5;color:#b26a00}"
                + ".badge-fail{background:#fdecec;color:#c62828}"
                + ".badge-skip{background:#edf1f5;color:#52657a}"
                + "pre{white-space:pre-wrap;overflow-wrap:anywhere;background:#f4f7fa;padding:10px 12px;border-radius:6px;border:1px solid #e2ebf2}"
                + "b{color:#126655}"
                + "</style><h1>回归测试报告</h1>"
                + "<p class=\"meta\">生成时间："
                + esc(now())
                + " · "
                + esc(overview(picked))
                + "</p>"
                + "<div class=\"kpi-bar\">"
                + "<div class=\"kpi\"><div class=\"kpi-label\">总计</div><div class=\"kpi-val\">"
                + kpi[0]
                + "</div></div>"
                + "<div class=\"kpi kpi-pass\"><div class=\"kpi-label\">通过</div><div class=\"kpi-val\">"
                + kpi[1]
                + "</div></div>"
                + "<div class=\"kpi kpi-review\"><div class=\"kpi-label\">需复核 / 差异</div><div class=\"kpi-val\">"
                + kpi[2]
                + "</div></div>"
                + "<div class=\"kpi kpi-fail\"><div class=\"kpi-label\">失败</div><div class=\"kpi-val\">"
                + kpi[3]
                + "</div></div>"
                + "</div>");
    for (JsonObject r : picked) {
      String st = s(r, "status");
      out.append("<article><h3><span>")
          .append(esc(s(r, "name")))
          .append("</span><span class=\"badge ")
          .append(statusBadgeClass(st))
          .append("\">")
          .append(esc(st))
          .append("</span></h3><p>")
          .append(esc(batchLabels.resolve(r) + " · " + s(r, "time") + " " + s(r, "difference") + " " + reviewText(r)))
          .append("</p><b>")
          .append(esc(reportBrief(r)))
          .append("</b><pre>")
          .append(esc(delta(r)))
          .append("</pre>");
      if (!sql(r,"old").isEmpty() || !sql(r,"new").isEmpty()) {
        out.append("<pre>").append(esc(sql(r,"old"))).append("<br>").append(esc(sql(r,"new"))).append("</pre>");
      }
      if (includeRaw) {
        out.append("<details><summary>完整记录</summary><pre>")
            .append(esc(G.toJson(r)))
            .append("</pre></details>");
      }
      out.append("</article>");
    }
    return utf(out.toString());
  }

  static String excelColName(int zeroBasedIndex) {
    int n = zeroBasedIndex;
    StringBuilder sb = new StringBuilder();
    while (n >= 0) {
      sb.append((char) ('A' + (n % 26)));
      n = (n / 26) - 1;
    }
    return sb.reverse().toString();
  }

  private byte[] xlsx(List<JsonObject> picked, BatchLabelResolver batchLabels) throws IOException {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    try (ZipOutputStream z = new ZipOutputStream(out)) {
      zipEntry(
          z,
          "[Content_Types].xml",
          "<Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\"><Default"
              + " Extension=\"rels\""
              + " ContentType=\"application/vnd.openxmlformats-package.relationships+xml\"/><Default"
              + " Extension=\"xml\" ContentType=\"application/xml\"/><Override"
              + " PartName=\"/xl/workbook.xml\""
              + " ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml\"/><Override"
              + " PartName=\"/xl/worksheets/sheet1.xml\""
              + " ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml\"/></Types>");
      zipEntry(
          z,
          "_rels/.rels",
          "<Relationships"
              + " xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\"><Relationship"
              + " Id=\"rId1\""
              + " Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument\""
              + " Target=\"xl/workbook.xml\"/></Relationships>");
      zipEntry(
          z,
          "xl/workbook.xml",
          "<workbook xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\""
              + " xmlns:r=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships\"><sheets><sheet"
              + " name=\"测试结果\" sheetId=\"1\" r:id=\"rId1\"/></sheets></workbook>");
      zipEntry(
          z,
          "xl/_rels/workbook.xml.rels",
          "<Relationships"
              + " xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\"><Relationship"
              + " Id=\"rId1\""
              + " Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet\""
              + " Target=\"worksheets/sheet1.xml\"/></Relationships>");
      StringBuilder sheet =
          new StringBuilder(
              "<worksheet"
                  + " xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\"><sheetData>");
      int idx = 0;
      for (String[] row : rowsForExport(picked, batchLabels)) {
        sheet.append("<row r=\"").append(++idx).append("\">");
        for (int i = 0; i < row.length; i++) {
          String raw = row[i] == null ? "" : row[i];
          String v = raw.replaceAll("[\\x00-\\x08\\x0B\\x0C\\x0E-\\x1F]", "");
          if (v.length() > 32000) {
            v = v.substring(0, 32000);
          }
          sheet
              .append("<c r=\"")
              .append(excelColName(i))
              .append(idx)
              .append("\" t=\"inlineStr\"><is><t xml:space=\"preserve\">")
              .append(esc(v))
              .append("</t></is></c>");
        }
        sheet.append("</row>");
      }
      zipEntry(z, "xl/worksheets/sheet1.xml", sheet.append("</sheetData></worksheet>").toString());
    }
    return out.toByteArray();
  }

  private static final String PDF_SECTION_SEP = "\u0000__PDF_SECTION_SEP__";

  private static byte[] loadEmbeddedFontBytes() throws IOException {
    if (embeddedFontLoaded) {
      return cachedEmbeddedFontBytes;
    }
    synchronized (FONT_CACHE_LOCK) {
      if (embeddedFontLoaded) {
        return cachedEmbeddedFontBytes;
      }
      try (InputStream in =
          ReportService.class.getResourceAsStream("/fonts/NotoSansSC-Regular.ttf")) {
        if (in != null) {
          ByteArrayOutputStream out = new ByteArrayOutputStream(1024 * 1024);
          byte[] buf = new byte[16384];
          int len;
          while ((len = in.read(buf)) != -1) {
            out.write(buf, 0, len);
          }
          cachedEmbeddedFontBytes = out.toByteArray();
        }
      } finally {
        embeddedFontLoaded = true;
      }
      return cachedEmbeddedFontBytes;
    }
  }

  private byte[] pdf(List<JsonObject> picked, BatchLabelResolver batchLabels) throws Exception {
    try (PDDocument d = new PDDocument()) {
      PDFont font = null;
      String fontPath =
          migrationProperties.getPdfFont() == null ? "" : migrationProperties.getPdfFont().trim();
      if (!fontPath.isEmpty()) {
        font = PDType0Font.load(d, new File(fontPath));
      } else {
        byte[] fontBytes = loadEmbeddedFontBytes();
        if (fontBytes != null && fontBytes.length > 0) {
          font = PDType0Font.load(d, new ByteArrayInputStream(fontBytes), true);
          fontPath = "embedded";
        }
      }
      if (font == null) {
        font = PDType1Font.HELVETICA;
      }

      final boolean asciiOnly = fontPath.isEmpty();
      final float fontSize = 9f;
      final float maxWidth = 520f;
      final Map<Integer, Float> widthCache = new HashMap<Integer, Float>();
      final Map<Integer, String> glyphCache = new HashMap<Integer, String>();
      float fallbackWidth;
      try {
        fallbackWidth = font.getStringWidth("?") * fontSize / 1000f;
      } catch (Exception e) {
        fallbackWidth = 5f;
      }

      int[] kpi = tallyCounts(picked);
      List<String> lines = new ArrayList<String>();
      lines.add("数据库迁移测试报告 / " + now());
      lines.add(
          "汇总：总计 "
              + kpi[0]
              + " | 通过 "
              + kpi[1]
              + " | 复核/差异 "
              + kpi[2]
              + " | 失败 "
              + kpi[3]
              + " ("
              + overview(picked)
              + ")");
      lines.add(PDF_SECTION_SEP);
      for (int idx = 0; idx < picked.size(); idx++) {
        JsonObject r = picked.get(idx);
        lines.add(
            batchLabels.resolve(r)
                + " | "
                + s(r, "time")
                + " | "
                + s(r, "name")
                + " | "
                + s(r, "status"));
        lines.add(s(r, "difference") + " " + reportBrief(r));
        if (!sql(r,"old").isEmpty()) lines.add(sql(r,"old"));
        if (!sql(r,"new").isEmpty()) lines.add(sql(r,"new"));
        if (!reviewText(r).isEmpty()) lines.add(reviewText(r));
        lines.add(delta(r));
        if (idx < picked.size() - 1) {
          lines.add(PDF_SECTION_SEP);
        }
      }

      List<String> wrapped = new ArrayList<String>();
      for (String rawLine : lines) {
        if (PDF_SECTION_SEP.equals(rawLine)) {
          wrapped.add(PDF_SECTION_SEP);
          continue;
        }
        String l = sanitizePdfLine(rawLine, asciiOnly);
        StringBuilder line = new StringBuilder();
        float lineWidth = 0f;
        for (int k = 0; k < l.length(); ) {
          int cp = l.codePointAt(k);
          k += Character.charCount(cp);
          Float cachedW = widthCache.get(cp);
          String ch;
          float w;
          if (cachedW != null) {
            w = cachedW.floatValue();
            ch = glyphCache.get(cp);
          } else {
            String candidate = new String(Character.toChars(cp));
            try {
              w = font.getStringWidth(candidate) * fontSize / 1000f;
              ch = candidate;
            } catch (Exception e) {
              w = fallbackWidth;
              ch = "?";
            }
            widthCache.put(cp, w);
            glyphCache.put(cp, ch);
          }
          if (line.length() > 0 && lineWidth + w > maxWidth) {
            wrapped.add(line.toString());
            line.setLength(0);
            lineWidth = 0f;
          }
          line.append(ch);
          lineWidth += w;
        }
        wrapped.add(line.toString());
      }

      final int linesPerPage = 44;
      final int totalPages = Math.max(1, (wrapped.size() + linesPerPage - 1) / linesPerPage);
      for (int pageIdx = 0; pageIdx < totalPages; pageIdx++) {
        int start = pageIdx * linesPerPage;
        int end = Math.min(start + linesPerPage, wrapped.size());
        PDPage page = new PDPage();
        d.addPage(page);
        try (PDPageContentStream cs = new PDPageContentStream(d, page)) {
          // 1. Draw subtle section separator lines and footer rule outside text block
          cs.setStrokingColor(200f / 255f, 214f / 255f, 226f / 255f);
          cs.setLineWidth(0.6f);
          for (int j = start; j < end; j++) {
            if (PDF_SECTION_SEP.equals(wrapped.get(j))) {
              float sepY = 750f - (j - start) * 15f + 3f;
              cs.moveTo(38f, sepY);
              cs.lineTo(574f, sepY);
              cs.stroke();
            }
          }
          cs.moveTo(38f, 46f);
          cs.lineTo(574f, 46f);
          cs.stroke();

          // 2. Render text content and footer page number
          cs.beginText();
          cs.setFont(font, fontSize);
          cs.newLineAtOffset(38f, 750f);
          for (int j = start; j < end; j++) {
            String row = wrapped.get(j);
            if (!PDF_SECTION_SEP.equals(row)) {
              cs.showText(row);
            }
            cs.newLineAtOffset(0f, -15f);
          }
          cs.endText();

          String footer =
              asciiOnly
                  ? "Page " + (pageIdx + 1) + " / " + totalPages
                  : "第 " + (pageIdx + 1) + " / " + totalPages + " 页";
          cs.beginText();
          cs.setFont(font, 8f);
          cs.newLineAtOffset(270f, 32f);
          cs.showText(footer);
          cs.endText();
        }
      }

      ByteArrayOutputStream out = new ByteArrayOutputStream();
      d.save(out);
      return out.toByteArray();
    }
  }

  private static String sanitizePdfLine(String rawLine, boolean asciiOnly) {
    String l = rawLine == null ? "" : rawLine.replaceAll("[\\p{Cntrl}]", " ");
    if (!asciiOnly) {
      return l;
    }
    StringBuilder q = new StringBuilder(l.length());
    for (int i = 0; i < l.length(); i++) {
      char ch = l.charAt(i);
      q.append(ch >= 32 && ch < 127 ? String.valueOf(ch) : String.format("\\u%04x", (int) ch));
    }
    return q.toString();
  }

  private static void zipEntry(ZipOutputStream z, String name, String content) throws IOException {
    z.putNextEntry(new ZipEntry(name));
    z.write(utf(content));
    z.closeEntry();
  }
}
