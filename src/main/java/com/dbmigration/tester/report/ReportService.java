package com.dbmigration.tester.report;

import static com.dbmigration.tester.util.JsonUtil.G;
import static com.dbmigration.tester.util.JsonUtil.arr;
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
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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

  private final MigrationProperties migrationProperties;
  private final StateService stateService;

  public ReportService(
      MigrationProperties migrationProperties,
      StateService stateService) {
    this.migrationProperties = migrationProperties;
    this.stateService = stateService;
  }

  public byte[] generateReport(String format, JsonObject req) throws Exception {
    List<String> ids = new ArrayList<String>();
    if (req != null && req.has("ids")) {
      for (JsonElement el : arr(req, "ids")) {
        if (el != null && !el.isJsonNull()) {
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

    if ("pdf".equals(format)) {
      return pdf(picked);
    }
    if ("xlsx".equals(format)) {
      return xlsx(picked);
    }
    if ("json".equals(format)) {
      return json(picked);
    }
    if ("html".equals(format)) {
      return html(picked);
    }
    throw new IllegalArgumentException("格式不支持");
  }

  public String contentType(String format) {
    if ("pdf".equals(format)) {
      return "application/pdf";
    }
    if ("json".equals(format)) {
      return "application/json";
    }
    if ("html".equals(format)) {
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
    return "共 " + picked.size() + " 条记录 · " + counts;
  }

  private String sql(JsonObject r, String side) {
    return s(obj(r, side), "sql");
  }

  private String delta(JsonObject r) {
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

  private String batchLabel(JsonObject r) {
    String label = stateService.getBatchLabel(s(r, "batch"));
    return label == null || label.isEmpty() ? "单次" : label;
  }

  private List<String[]> rowsForExport(List<JsonObject> picked) {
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
          "GaussDB 已提交"
        });
    for (JsonObject r : picked) {
      JsonObject t = SqlExecutionEngine.summary(r);
      rows.add(
          new String[] {
            s(r, "time"),
            batchLabel(r),
            s(r, "service"),
            s(r, "name"),
            s(r, "status"),
            s(r, "difference"),
            s(t, "oracleCount") + s(t, "oracleAffected"),
            s(t, "gaussCount") + s(t, "gaussAffected"),
            SqlExecutionEngine.brief(r),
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
    rows.add(new String[] {overview(picked)});
    return rows;
  }

  private byte[] json(List<JsonObject> picked) {
    JsonArray array = new JsonArray();
    for (JsonObject item : picked) {
      JsonObject r = item.deepCopy();
      r.addProperty("sqlDiff", delta(r));
      r.addProperty("batchName", batchLabel(r));
      r.addProperty("brief", SqlExecutionEngine.brief(r));
      array.add(r);
    }
    return utf(G.toJson(array));
  }

  private byte[] html(List<JsonObject> picked) {
    StringBuilder out =
        new StringBuilder(
            "<!doctype html><meta charset=utf-8><title>回归测试报告</title><style>body{font:14px"
                + " system-ui;margin:5%;color:#163450}article{padding:14px;border-bottom:1px"
                + " solid"
                + " #c8d6e2}pre{white-space:pre-wrap;overflow-wrap:anywhere}b{color:#126655}</style><h1>回归测试报告</h1><p>"
                + esc(overview(picked))
                + "</p>");
    for (JsonObject r : picked) {
      out.append("<article><h3>")
          .append(esc(s(r, "name")))
          .append(" · ")
          .append(esc(s(r, "status")))
          .append("</h3><p>")
          .append(esc(batchLabel(r) + " · " + s(r, "time") + " " + s(r, "difference")))
          .append("</p><b>")
          .append(esc(SqlExecutionEngine.brief(r)))
          .append("</b><pre>")
          .append(esc(delta(r)))
          .append("</pre><details><summary>完整记录</summary><pre>")
          .append(esc(G.toJson(r)))
          .append("</pre></details></article>");
    }
    return utf(out.toString());
  }

  private byte[] xlsx(List<JsonObject> picked) throws IOException {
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
      for (String[] row : rowsForExport(picked)) {
        sheet.append("<row r=\"").append(++idx).append("\">");
        for (int i = 0; i < row.length; i++) {
          String raw = row[i] == null ? "" : row[i];
          String v = raw.replaceAll("[\\x00-\\x08\\x0B\\x0C\\x0E-\\x1F]", "");
          if (v.length() > 32000) {
            v = v.substring(0, 32000);
          }
          sheet
              .append("<c r=\"")
              .append((char) ('A' + i))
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

  private byte[] pdf(List<JsonObject> picked) throws Exception {
    try (PDDocument d = new PDDocument()) {
      PDFont font = null;
      String fontPath =
          migrationProperties.getPdfFont() == null ? "" : migrationProperties.getPdfFont().trim();
      if (!fontPath.isEmpty()) {
        font = PDType0Font.load(d, new File(fontPath));
      } else {
        try (InputStream in =
            ReportService.class.getResourceAsStream("/fonts/NotoSansSC-Regular.ttf")) {
          if (in != null) {
            font = PDType0Font.load(d, in, true);
            fontPath = "embedded";
          }
        }
      }
      if (font == null) {
        font = PDType1Font.HELVETICA;
      }

      List<String> lines = new ArrayList<String>();
      lines.add("数据库迁移测试报告 / " + now());
      lines.add(overview(picked));
      for (JsonObject r : picked) {
        lines.add(
            batchLabel(r) + " | " + s(r, "time") + " | " + s(r, "name") + " | " + s(r, "status"));
        lines.add(s(r, "difference") + " " + SqlExecutionEngine.brief(r));
        lines.add(delta(r));
      }

      List<String> wrapped = new ArrayList<String>();
      for (String rawLine : lines) {
        String l = rawLine.replaceAll("[\\p{Cntrl}]", " ");
        if (fontPath.isEmpty()) {
          StringBuilder q = new StringBuilder();
          for (char ch : l.toCharArray()) {
            q.append(
                ch >= 32 && ch < 127 ? String.valueOf(ch) : String.format("\\u%04x", (int) ch));
          }
          l = q.toString();
        }
        StringBuilder line = new StringBuilder();
        for (int k = 0; k < l.length(); ) {
          int cp = l.codePointAt(k);
          k += Character.charCount(cp);
          String ch = new String(Character.toChars(cp));
          try {
            font.getStringWidth(ch);
          } catch (Exception e) {
            ch = "?";
          }
          if (font.getStringWidth(line.toString() + ch) * 9 / 1000 > 520) {
            wrapped.add(line.toString());
            line.setLength(0);
          }
          line.append(ch);
        }
        wrapped.add(line.toString());
      }

      for (int i = 0; i < wrapped.size(); i += 45) {
        PDPage page = new PDPage();
        d.addPage(page);
        try (PDPageContentStream cs = new PDPageContentStream(d, page)) {
          cs.beginText();
          cs.setFont(font, 9);
          cs.newLineAtOffset(38, 750);
          for (int j = i; j < Math.min(i + 45, wrapped.size()); j++) {
            cs.showText(wrapped.get(j));
            cs.newLineAtOffset(0, -15);
          }
          cs.endText();
        }
      }

      ByteArrayOutputStream out = new ByteArrayOutputStream();
      d.save(out);
      return out.toByteArray();
    }
  }

  private static void zipEntry(ZipOutputStream z, String name, String content) throws IOException {
    z.putNextEntry(new ZipEntry(name));
    z.write(utf(content));
    z.closeEntry();
  }
}
