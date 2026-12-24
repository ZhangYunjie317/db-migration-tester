package com.dbmigration.tester.service;

import static com.dbmigration.tester.util.JsonUtil.G_COMPACT;
import static com.dbmigration.tester.util.JsonUtil.arr;
import static com.dbmigration.tester.util.JsonUtil.b;
import static com.dbmigration.tester.util.JsonUtil.id;
import static com.dbmigration.tester.util.JsonUtil.jo;
import static com.dbmigration.tester.util.JsonUtil.n;
import static com.dbmigration.tester.util.JsonUtil.now;
import static com.dbmigration.tester.util.JsonUtil.obj;
import static com.dbmigration.tester.util.JsonUtil.require;
import static com.dbmigration.tester.util.JsonUtil.s;
import static com.dbmigration.tester.util.JsonUtil.utf;

import com.dbmigration.tester.config.MigrationProperties;
import com.dbmigration.tester.engine.SqlExecutionEngine;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;
import javax.annotation.PreDestroy;
import org.apache.http.HttpEntity;
import org.apache.http.client.config.RequestConfig;
import org.apache.http.client.methods.CloseableHttpResponse;
import org.apache.http.client.methods.HttpEntityEnclosingRequestBase;
import org.apache.http.client.methods.HttpGet;
import org.apache.http.client.methods.HttpHead;
import org.apache.http.client.methods.HttpPatch;
import org.apache.http.client.methods.HttpPost;
import org.apache.http.client.methods.HttpPut;
import org.apache.http.client.methods.HttpRequestBase;
import org.apache.http.entity.ByteArrayEntity;
import org.apache.http.impl.client.CloseableHttpClient;
import org.apache.http.impl.client.HttpClients;
import org.apache.http.impl.conn.PoolingHttpClientConnectionManager;
import org.springframework.stereotype.Service;

@Service
public class HttpTestService {

  private static final int CONNECT_TIMEOUT_MS = 10000;
  private static final int SOCKET_TIMEOUT_MS = 30000;
  private static final int MAX_RESPONSE_BYTES = 1024 * 1024;
  private static final int MAX_FIELD_DIFFS = 50;
  private static final int MAX_DIFF_VALUE_CHARS = 200;
  private static final int BATCH_CONCURRENCY = 4;
  private static final int SIDE_POOL_THREADS = 8;

  private static final Pattern ARRAY_INDEX_PATTERN = Pattern.compile("\\[(\\d+)\\]");
  private static final Pattern DIGITS_PATTERN = Pattern.compile("^\\d+$");
  private static final Set<String> ALLOWED_METHODS =
      Collections.unmodifiableSet(
          new HashSet<String>(
              Arrays.asList("GET", "POST", "PUT", "DELETE", "PATCH", "HEAD", "OPTIONS")));

  private final StateService stateService;
  private final CloseableHttpClient httpClient;
  private final ExecutorService sideExecutor;
  private final ExecutorService batchExecutor;
  private final Object apiUpdateLock = new Object();

  public HttpTestService(
      MigrationProperties migrationProperties,
      StateService stateService) {
    this.stateService = stateService;
    PoolingHttpClientConnectionManager cm = new PoolingHttpClientConnectionManager();
    cm.setMaxTotal(32);
    cm.setDefaultMaxPerRoute(16);
    RequestConfig requestConfig =
        RequestConfig.custom()
            .setConnectTimeout(CONNECT_TIMEOUT_MS)
            .setConnectionRequestTimeout(CONNECT_TIMEOUT_MS)
            .setSocketTimeout(SOCKET_TIMEOUT_MS)
            .setRedirectsEnabled(false)
            .build();
    this.httpClient =
        HttpClients.custom()
            .setConnectionManager(cm)
            .setDefaultRequestConfig(requestConfig)
            .disableRedirectHandling()
            .build();
    this.sideExecutor =
        Executors.newFixedThreadPool(SIDE_POOL_THREADS, daemonThreadFactory("http-side-"));
    this.batchExecutor =
        Executors.newFixedThreadPool(BATCH_CONCURRENCY, daemonThreadFactory("http-batch-"));
  }

  public JsonObject apiRun(JsonObject req) throws Exception {
    require(b(req, "confirm"), "请确认 HTTP 请求可能产生业务写入");
    JsonObject c = stateService.getItem("apis", s(req, "id")).deepCopy();
    JsonObject before = c.deepCopy();
    String only = s(req, "side").trim();

    // Build effective execution config with optional base URL / header overrides without mutating saved case
    JsonObject effective = c.deepCopy();
    String oracleBase = resolveBase(req, c, "oracleBase");
    String gaussBase = resolveBase(req, c, "gaussBase");
    effective.addProperty("oracleBase", oracleBase);
    effective.addProperty("gaussBase", gaussBase);
    effective.add("headers", mergeHeaders(obj(c, "headers"), obj(req, "headers")));

    if (only.isEmpty() || "oracle".equals(only)) {
      require(!oracleBase.isEmpty(), "请先保存 oracle 服务地址");
    }
    if (only.isEmpty() || "gauss".equals(only)) {
      require(!gaussBase.isEmpty(), "请先保存 gauss 服务地址");
    }

    JsonObject run =
        jo(
            "id",
            id(),
            "caseId",
            s(c, "id"),
            "name",
            s(c, "method") + " " + s(c, "path"),
            "time",
            now(),
            "type",
            "HTTP");

    boolean runOracle = (only.isEmpty() || "oracle".equals(only)) && !oracleBase.isEmpty();
    boolean runGauss = (only.isEmpty() || "gauss".equals(only)) && !gaussBase.isEmpty();

    if (runOracle && runGauss) {
      final JsonObject oracleCase = effective.deepCopy();
      final JsonObject gaussCase = effective.deepCopy();
      Future<SideOutcome> oracleFuture =
          sideExecutor.submit(
              new Callable<SideOutcome>() {
                @Override
                public SideOutcome call() {
                  return runSideSafely(oracleBase, oracleCase);
                }
              });
      Future<SideOutcome> gaussFuture =
          sideExecutor.submit(
              new Callable<SideOutcome>() {
                @Override
                public SideOutcome call() {
                  return runSideSafely(gaussBase, gaussCase);
                }
              });
      applySideOutcome("oracle", awaitSideOutcome(oracleFuture), c, run);
      applySideOutcome("gauss", awaitSideOutcome(gaussFuture), c, run);
    } else {
      if (runOracle) {
        applySideOutcome("oracle", runSideSafely(oracleBase, effective), c, run);
      }
      if (runGauss) {
        applySideOutcome("gauss", runSideSafely(gaussBase, effective), c, run);
      }
    }

    JsonObject a = obj(c, "oracleResponse");
    JsonObject z = obj(c, "gaussResponse");
    String status = "等待另一环境";
    if (a.has("code") && z.has("code")) {
      String oraCode = s(a, "code");
      String gauCode = s(z, "code");
      String oraBody = s(a, "body");
      String gauBody = s(z, "body");
      boolean codeEq = oraCode.equals(gauCode);
      boolean eq = codeEq && oraBody.equals(gauBody);
      JsonArray fieldDiffs = new JsonArray();

      if (!codeEq) {
        fieldDiffs.add(jo("path", "$status", "oracle", oraCode, "gauss", gauCode));
      }

      boolean jsonParsed = false;
      try {
        JsonElement x = JsonParser.parseString(oraBody);
        JsonElement y = JsonParser.parseString(gauBody);
        jsonParsed = true;
        List<List<String>> ignorePaths = parseIgnorePaths(s(c, "ignore"));
        for (List<String> pathSegments : ignorePaths) {
          stripIgnoredPath(x, pathSegments, 0);
          stripIgnoredPath(y, pathSegments, 0);
        }
        boolean bodyEq = x.equals(y);
        eq = codeEq && bodyEq;
        if (!bodyEq) {
          collectFieldDiffs("", x, y, fieldDiffs, MAX_FIELD_DIFFS);
        }
      } catch (Exception ignored) {
        if (!jsonParsed && !oraBody.equals(gauBody) && fieldDiffs.size() < MAX_FIELD_DIFFS) {
          fieldDiffs.add(
              jo(
                  "path",
                  "$body",
                  "oracle",
                  truncateText(oraBody, MAX_DIFF_VALUE_CHARS),
                  "gauss",
                  truncateText(gauBody, MAX_DIFF_VALUE_CHARS)));
        }
      }

      status =
          eq
              ? (n(a, "code", 0) >= 200 && n(a, "code", 0) < 300 ? "响应一致" : "相同错误响应，待确认")
              : "响应差异";
      JsonObject comparison = jo("oracleTime", s(a, "time"), "gaussTime", s(z, "time"));
      if (!eq && fieldDiffs.size() > 0) {
        comparison.add("fieldDiffs", fieldDiffs);
      }
      run.add("comparison", comparison);
    }
    if ((run.has("oracle") && obj(run, "oracle").has("error"))
        || (run.has("gauss") && obj(run, "gauss").has("error"))) {
      status = "执行失败";
    }
    run.addProperty("status", status);

    synchronized (apiUpdateLock) {
      JsonObject live = null;
      try {
        live = stateService.getItem("apis", s(c, "id"));
      } catch (IllegalArgumentException ignored) {
        live = null;
      }
      if (live != null && live.equals(before)) {
        stateService.putApiDirect(c);
      }
    }
    stateService.persistRun(run, SqlExecutionEngine.summary(run));
    return run;
  }

  public JsonObject apiBatchRun(final JsonObject req) throws Exception {
    require(b(req, "confirm"), "请确认 HTTP 请求可能产生业务写入");

    final List<String> targetIds = new ArrayList<String>();
    JsonArray requestedIds = arr(req, "ids");
    if (requestedIds.size() > 0) {
      for (JsonElement el : requestedIds) {
        if (el != null && !el.isJsonNull()) {
          String caseId = el.getAsString().trim();
          if (!caseId.isEmpty() && !targetIds.contains(caseId)) {
            targetIds.add(caseId);
          }
        }
      }
    } else {
      for (JsonObject api : stateService.listItems("apis")) {
        String caseId = s(api, "id").trim();
        if (!caseId.isEmpty() && !targetIds.contains(caseId)) {
          targetIds.add(caseId);
        }
      }
    }
    require(!targetIds.isEmpty(), "没有可执行的 HTTP 接口用例");

    final String side = s(req, "side").trim();
    final String oracleBaseOverride = s(req, "oracleBase").trim();
    final String gaussBaseOverride = s(req, "gaussBase").trim();
    final JsonObject commonHeaders =
        req.has("headers") && req.get("headers").isJsonObject()
            ? obj(req, "headers").deepCopy()
            : null;

    List<Future<JsonObject>> futures = new ArrayList<Future<JsonObject>>(targetIds.size());
    for (final String caseId : targetIds) {
      futures.add(
          batchExecutor.submit(
              new Callable<JsonObject>() {
                @Override
                public JsonObject call() {
                  try {
                    JsonObject singleReq = new JsonObject();
                    singleReq.addProperty("id", caseId);
                    singleReq.addProperty("confirm", true);
                    if (!side.isEmpty()) {
                      singleReq.addProperty("side", side);
                    }
                    if (!oracleBaseOverride.isEmpty()) {
                      singleReq.addProperty("oracleBase", oracleBaseOverride);
                    }
                    if (!gaussBaseOverride.isEmpty()) {
                      singleReq.addProperty("gaussBase", gaussBaseOverride);
                    }
                    if (commonHeaders != null && commonHeaders.size() > 0) {
                      singleReq.add("headers", commonHeaders.deepCopy());
                    }
                    return apiRun(singleReq);
                  } catch (Exception e) {
                    return jo(
                        "caseId",
                        caseId,
                        "type",
                        "HTTP",
                        "status",
                        "执行失败",
                        "error",
                        e.getMessage() != null ? e.getMessage() : e.toString());
                  }
                }
              }));
    }

    JsonArray results = new JsonArray();
    int passed = 0;
    int diff = 0;
    int failed = 0;
    for (int i = 0; i < futures.size(); i++) {
      String caseId = targetIds.get(i);
      JsonObject item;
      try {
        item = futures.get(i).get();
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        item = jo("caseId", caseId, "type", "HTTP", "status", "执行失败", "error", "批量执行被中断");
      } catch (ExecutionException e) {
        Throwable cause = e.getCause() != null ? e.getCause() : e;
        item =
            jo(
                "caseId",
                caseId,
                "type",
                "HTTP",
                "status",
                "执行失败",
                "error",
                cause.getMessage() != null ? cause.getMessage() : cause.toString());
      }
      String st = s(item, "status");
      if ("响应一致".equals(st)) {
        passed++;
      } else if ("响应差异".equals(st) || "相同错误响应，待确认".equals(st)) {
        diff++;
      } else if ("执行失败".equals(st)) {
        failed++;
      }
      results.add(item);
    }

    return jo(
        "total",
        targetIds.size(),
        "passed",
        passed,
        "diff",
        diff,
        "failed",
        failed,
        "results",
        results);
  }

  public JsonObject executeHttp(String base, JsonObject c) throws Exception {
    String targetUrl =
        base.trim().replaceAll("/+$", "") + "/" + s(c, "path").replaceFirst("^/+", "");
    URI uri = validateTargetUrl(targetUrl);

    String method = s(c, "method").toUpperCase(Locale.ROOT);
    require(ALLOWED_METHODS.contains(method), "HTTP 方法不支持");

    HttpRequestBase request = buildRequest(method, uri);
    String body = s(c, "body");
    boolean hasEntity =
        !body.isEmpty()
            && !"GET".equals(method)
            && !"HEAD".equals(method)
            && request instanceof HttpEntityEnclosingRequestBase;

    for (Map.Entry<String, JsonElement> h : obj(c, "headers").entrySet()) {
      String headerName = h.getKey();
      if (hasEntity
          && ("Content-Length".equalsIgnoreCase(headerName)
              || "Transfer-Encoding".equalsIgnoreCase(headerName))) {
        continue;
      }
      if (h.getValue() != null && !h.getValue().isJsonNull()) {
        request.setHeader(headerName, h.getValue().getAsString());
      }
    }

    if (hasEntity) {
      ((HttpEntityEnclosingRequestBase) request).setEntity(new ByteArrayEntity(utf(body)));
    }

    long start = System.nanoTime();
    try (CloseableHttpResponse response = httpClient.execute(request)) {
      int code = response.getStatusLine().getStatusCode();
      HttpEntity entity = response.getEntity();
      String result = "";
      if (entity != null) {
        try (InputStream in = entity.getContent()) {
          result = in == null ? "" : readUtf8Limited(in, MAX_RESPONSE_BYTES);
        }
      }
      return jo(
          "code",
          code,
          "body",
          result,
          "ms",
          (System.nanoTime() - start) / 1000000L,
          "time",
          now());
    }
  }

  public URI validateTargetUrl(String targetUrl) throws Exception {
    URL parsed = new URL(targetUrl);
    String protocol = parsed.getProtocol();
    require(
        "http".equalsIgnoreCase(protocol) || "https".equalsIgnoreCase(protocol), "仅允许 HTTP(S)");
    String host = parsed.getHost();
    require(host != null && !host.trim().isEmpty(), "目标地址缺少主机名");
    return parsed.toURI();
  }

  private SideOutcome runSideSafely(String base, JsonObject caseObj) {
    try {
      return SideOutcome.success(executeHttp(base, caseObj));
    } catch (Exception e) {
      return SideOutcome.failure(e.toString());
    }
  }

  private SideOutcome awaitSideOutcome(Future<SideOutcome> future) {
    try {
      return future.get();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return SideOutcome.failure(e.toString());
    } catch (ExecutionException e) {
      Throwable cause = e.getCause() != null ? e.getCause() : e;
      return SideOutcome.failure(cause.toString());
    }
  }

  private void applySideOutcome(
      String side, SideOutcome outcome, JsonObject savedCase, JsonObject run) {
    if (outcome.response != null) {
      savedCase.add(side + "Response", outcome.response);
      run.add(side, outcome.response);
    } else {
      run.add(side, jo("error", outcome.error));
      savedCase.remove(side + "Response");
    }
  }

  private static String resolveBase(JsonObject req, JsonObject savedCase, String field) {
    String override = s(req, field).trim();
    if (!override.isEmpty()) {
      return override;
    }
    return s(savedCase, field).trim();
  }

  private static JsonObject mergeHeaders(JsonObject savedHeaders, JsonObject reqHeaders) {
    JsonObject merged = savedHeaders == null ? new JsonObject() : savedHeaders.deepCopy();
    if (reqHeaders != null) {
      for (Map.Entry<String, JsonElement> entry : reqHeaders.entrySet()) {
        if (entry.getValue() != null && !entry.getValue().isJsonNull()) {
          merged.add(entry.getKey(), entry.getValue().deepCopy());
        }
      }
    }
    return merged;
  }

  static List<List<String>> parseIgnorePaths(String rawIgnore) {
    List<List<String>> paths = new ArrayList<List<String>>();
    if (rawIgnore == null || rawIgnore.trim().isEmpty()) {
      return paths;
    }
    for (String entry : rawIgnore.split("[,;\\r\\n]+")) {
      String expr = entry.trim();
      if (expr.isEmpty()) {
        continue;
      }
      if (expr.startsWith("$.")) {
        expr = expr.substring(2);
      } else if (expr.startsWith("$")) {
        expr = expr.substring(1);
      }
      expr = expr.replace("[*]", ".*").replace("[]", ".*");
      expr = ARRAY_INDEX_PATTERN.matcher(expr).replaceAll(".$1");
      List<String> segments = new ArrayList<String>();
      for (String seg : expr.split("\\.")) {
        String trimmed = seg.trim();
        if (!trimmed.isEmpty()) {
          segments.add(trimmed);
        }
      }
      if (!segments.isEmpty()) {
        paths.add(segments);
      }
    }
    return paths;
  }

  static void stripIgnoredPath(JsonElement current, List<String> segments, int index) {
    if (current == null || current.isJsonNull() || index >= segments.size()) {
      return;
    }
    String seg = segments.get(index);
    boolean isLast = index == segments.size() - 1;

    if (current.isJsonObject()) {
      JsonObject obj = current.getAsJsonObject();
      if ("*".equals(seg)) {
        if (isLast) {
          List<String> keys = new ArrayList<String>(obj.keySet());
          for (String k : keys) {
            obj.remove(k);
          }
        } else {
          for (Map.Entry<String, JsonElement> entry : obj.entrySet()) {
            stripIgnoredPath(entry.getValue(), segments, index + 1);
          }
        }
      } else if (obj.has(seg)) {
        if (isLast) {
          obj.remove(seg);
        } else {
          stripIgnoredPath(obj.get(seg), segments, index + 1);
        }
      }
      return;
    }

    if (current.isJsonArray()) {
      JsonArray array = current.getAsJsonArray();
      if ("*".equals(seg)) {
        if (isLast) {
          while (array.size() > 0) {
            array.remove(array.size() - 1);
          }
        } else {
          for (int i = 0; i < array.size(); i++) {
            stripIgnoredPath(array.get(i), segments, index + 1);
          }
        }
      } else if (DIGITS_PATTERN.matcher(seg).matches()) {
        int idx = Integer.parseInt(seg);
        if (idx >= 0 && idx < array.size()) {
          if (isLast) {
            array.remove(idx);
          } else {
            stripIgnoredPath(array.get(idx), segments, index + 1);
          }
        }
      } else {
        // Also tolerate omitting [] before a nested object field on array elements
        for (int i = 0; i < array.size(); i++) {
          stripIgnoredPath(array.get(i), segments, index);
        }
      }
    }
  }

  static void collectFieldDiffs(
      String path, JsonElement ora, JsonElement gau, JsonArray diffs, int maxDiffs) {
    if (diffs.size() >= maxDiffs) {
      return;
    }
    if (ora == null && gau == null) {
      return;
    }
    if (ora != null && gau != null && ora.equals(gau)) {
      return;
    }
    if (ora == null || gau == null || ora.isJsonNull() || gau.isJsonNull()) {
      diffs.add(
          jo(
              "path",
              path.isEmpty() ? "$" : path,
              "oracle",
              summarizeDiffValue(ora),
              "gauss",
              summarizeDiffValue(gau)));
      return;
    }
    if (ora.isJsonObject() && gau.isJsonObject()) {
      JsonObject oraObj = ora.getAsJsonObject();
      JsonObject gauObj = gau.getAsJsonObject();
      Set<String> allKeys = new LinkedHashSet<String>(oraObj.keySet());
      allKeys.addAll(gauObj.keySet());
      for (String key : allKeys) {
        if (diffs.size() >= maxDiffs) {
          return;
        }
        String childPath = path.isEmpty() ? key : path + "." + key;
        JsonElement oChild = oraObj.has(key) ? oraObj.get(key) : null;
        JsonElement gChild = gauObj.has(key) ? gauObj.get(key) : null;
        collectFieldDiffs(childPath, oChild, gChild, diffs, maxDiffs);
      }
      return;
    }
    if (ora.isJsonArray() && gau.isJsonArray()) {
      JsonArray oraArr = ora.getAsJsonArray();
      JsonArray gauArr = gau.getAsJsonArray();
      int maxLen = Math.max(oraArr.size(), gauArr.size());
      for (int i = 0; i < maxLen; i++) {
        if (diffs.size() >= maxDiffs) {
          return;
        }
        String itemPath = (path.isEmpty() ? "$" : path) + "[" + i + "]";
        JsonElement oItem = i < oraArr.size() ? oraArr.get(i) : null;
        JsonElement gItem = i < gauArr.size() ? gauArr.get(i) : null;
        collectFieldDiffs(itemPath, oItem, gItem, diffs, maxDiffs);
      }
      return;
    }
    diffs.add(
        jo(
            "path",
            path.isEmpty() ? "$" : path,
            "oracle",
            summarizeDiffValue(ora),
            "gauss",
            summarizeDiffValue(gau)));
  }

  private static String summarizeDiffValue(JsonElement el) {
    if (el == null) {
      return "<缺失>";
    }
    if (el.isJsonNull()) {
      return "null";
    }
    String raw = G_COMPACT.toJson(el);
    return truncateText(raw, MAX_DIFF_VALUE_CHARS);
  }

  private static String truncateText(String text, int maxChars) {
    if (text == null) {
      return "";
    }
    return text.length() <= maxChars ? text : text.substring(0, maxChars) + "...";
  }

  private static HttpRequestBase buildRequest(String method, URI uri) {
    if ("GET".equals(method)) {
      return new HttpGet(uri);
    }
    if ("POST".equals(method)) {
      return new HttpPost(uri);
    }
    if ("PUT".equals(method)) {
      return new HttpPut(uri);
    }
    if ("PATCH".equals(method)) {
      return new HttpPatch(uri);
    }
    if ("HEAD".equals(method)) {
      return new HttpHead(uri);
    }
    if ("DELETE".equals(method)) {
      return new CustomEntityRequest("DELETE", uri);
    }
    if ("OPTIONS".equals(method)) {
      return new CustomEntityRequest("OPTIONS", uri);
    }
    throw new IllegalArgumentException("HTTP 方法不支持");
  }

  private static String readUtf8Limited(InputStream in, int maxBytes) throws IOException {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    byte[] buf = new byte[8192];
    int len;
    while ((len = in.read(buf)) != -1) {
      if (out.size() + len > maxBytes) {
        throw new IOException("内容超过限制");
      }
      out.write(buf, 0, len);
    }
    return new String(out.toByteArray(), StandardCharsets.UTF_8);
  }

  private static ThreadFactory daemonThreadFactory(final String prefix) {
    final AtomicInteger seq = new AtomicInteger(1);
    return new ThreadFactory() {
      @Override
      public Thread newThread(Runnable r) {
        Thread t = new Thread(r, prefix + seq.getAndIncrement());
        t.setDaemon(true);
        return t;
      }
    };
  }

  @PreDestroy
  public void shutdown() {
    batchExecutor.shutdownNow();
    sideExecutor.shutdownNow();
    try {
      httpClient.close();
    } catch (IOException ignored) {
    }
  }

  private static final class SideOutcome {
    final JsonObject response;
    final String error;

    private SideOutcome(JsonObject response, String error) {
      this.response = response;
      this.error = error;
    }

    static SideOutcome success(JsonObject response) {
      return new SideOutcome(response, null);
    }

    static SideOutcome failure(String error) {
      return new SideOutcome(null, error);
    }
  }

  private static final class CustomEntityRequest extends HttpEntityEnclosingRequestBase {
    private final String methodName;

    CustomEntityRequest(String methodName, URI uri) {
      this.methodName = methodName;
      setURI(uri);
    }

    @Override
    public String getMethod() {
      return methodName;
    }
  }
}
