package com.dbmigration.tester.service;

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
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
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
import org.springframework.stereotype.Service;

@Service
public class HttpTestService {

  private static final int CONNECT_TIMEOUT_MS = 10000;
  private static final int SOCKET_TIMEOUT_MS = 30000;
  private static final int MAX_RESPONSE_BYTES = 1024 * 1024;
  private static final Set<String> ALLOWED_METHODS =
      Collections.unmodifiableSet(
          new HashSet<String>(
              Arrays.asList("GET", "POST", "PUT", "DELETE", "PATCH", "HEAD", "OPTIONS")));
  private static final Set<String> BLOCKED_METADATA_IPS =
      Collections.unmodifiableSet(
          new HashSet<String>(Arrays.asList("169.254.169.254", "169.254.170.2")));
  private static final byte[] AWS_IPV6_METADATA =
      new byte[] {
        (byte) 0xfd, 0x00, 0x0e, (byte) 0xc2, 0x00, 0x00, 0x00, 0x00,
        0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x02, 0x54
      };

  private final MigrationProperties migrationProperties;
  private final StateService stateService;
  private final CloseableHttpClient httpClient;
  private final Object apiUpdateLock = new Object();

  public HttpTestService(
      MigrationProperties migrationProperties,
      StateService stateService) {
    this.migrationProperties = migrationProperties;
    this.stateService = stateService;
    RequestConfig requestConfig =
        RequestConfig.custom()
            .setConnectTimeout(CONNECT_TIMEOUT_MS)
            .setConnectionRequestTimeout(CONNECT_TIMEOUT_MS)
            .setSocketTimeout(SOCKET_TIMEOUT_MS)
            .setRedirectsEnabled(false)
            .build();
    this.httpClient =
        HttpClients.custom()
            .setDefaultRequestConfig(requestConfig)
            .disableRedirectHandling()
            .build();
  }

  public JsonObject apiRun(JsonObject req) throws Exception {
    require(b(req, "confirm"), "请确认 HTTP 请求可能产生业务写入");
    JsonObject c = stateService.getItem("apis", s(req, "id")).deepCopy();
    JsonObject before = c.deepCopy();
    String only = s(req, "side");
    for (String side : new String[] {"oracle", "gauss"}) {
      if (only.isEmpty() || only.equals(side)) {
        require(!s(c, side + "Base").trim().isEmpty(), "请先保存 " + side + " 服务地址");
      }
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
    for (String side : new String[] {"oracle", "gauss"}) {
      String base = s(c, side + "Base");
      if (base.isEmpty() || (!only.isEmpty() && !only.equals(side))) {
        continue;
      }
      try {
        JsonObject x = executeHttp(base, c);
        c.add(side + "Response", x);
        run.add(side, x);
      } catch (Exception e) {
        run.add(side, jo("error", e.toString()));
        c.remove(side + "Response");
      }
    }
    JsonObject a = obj(c, "oracleResponse");
    JsonObject z = obj(c, "gaussResponse");
    String status = "等待另一环境";
    if (a.has("code") && z.has("code")) {
      boolean eq = s(a, "code").equals(s(z, "code")) && s(a, "body").equals(s(z, "body"));
      try {
        JsonElement x = JsonParser.parseString(s(a, "body"));
        JsonElement y = JsonParser.parseString(s(z, "body"));
        for (String k : s(c, "ignore").split(",")) {
          String trimmed = k.trim();
          if (!trimmed.isEmpty()) {
            if (x.isJsonObject()) {
              x.getAsJsonObject().remove(trimmed);
            }
            if (y.isJsonObject()) {
              y.getAsJsonObject().remove(trimmed);
            }
          }
        }
        eq = s(a, "code").equals(s(z, "code")) && x.equals(y);
      } catch (Exception ignored) {
      }
      status =
          eq
              ? (n(a, "code", 0) >= 200 && n(a, "code", 0) < 300 ? "响应一致" : "相同错误响应，待确认")
              : "响应差异";
      run.add("comparison", jo("oracleTime", s(a, "time"), "gaussTime", s(z, "time")));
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

    String lookupHost = host.trim();
    if (lookupHost.startsWith("[") && lookupHost.endsWith("]")) {
      lookupHost = lookupHost.substring(1, lookupHost.length() - 1);
    }

    InetAddress[] addresses = InetAddress.getAllByName(lookupHost);
    require(addresses != null && addresses.length > 0, "无法解析目标主机");
    for (InetAddress addr : addresses) {
      validateAddress(addr);
    }
    return parsed.toURI();
  }

  private void validateAddress(InetAddress addr) {
    String ip = addr.getHostAddress();
    int zoneIdx = ip.indexOf('%');
    if (zoneIdx >= 0) {
      ip = ip.substring(0, zoneIdx);
    }
    byte[] raw = addr.getAddress();
    boolean isCloudMetadata =
        BLOCKED_METADATA_IPS.contains(ip)
            || Arrays.equals(raw, AWS_IPV6_METADATA)
            || addr.isLinkLocalAddress()
            || addr.isMulticastAddress();
    require(!isCloudMetadata, "禁止访问云元数据或链路本地地址");

    if (!migrationProperties.isAllowPrivateHttp()) {
      boolean isPrivateOrLocal =
          addr.isLoopbackAddress()
              || addr.isSiteLocalAddress()
              || addr.isAnyLocalAddress()
              || isUniqueLocalIpv6(raw);
      require(!isPrivateOrLocal, "当前策略禁止访问内网或本地地址");
    }
  }

  private static boolean isUniqueLocalIpv6(byte[] raw) {
    return raw != null && raw.length == 16 && (raw[0] & 0xfe) == 0xfc;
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

  @PreDestroy
  public void shutdown() {
    try {
      httpClient.close();
    } catch (IOException ignored) {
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
