"use strict";
const $ = (id) => {
    const modal = document.getElementById("dialog");
    return (
      (modal?.open && modal.querySelector("#" + CSS.escape(id))) ||
      document.getElementById(id)
    );
  },
  token = document.querySelector("meta[name=app-token]").content,
  pages = [
    ["home", "工作台"],
    ["drivers", "驱动管理"],
    ["sources", "数据源管理"],
    ["repos", "项目与微服务"],
    ["scan", "Git 变更分析"],
    ["jobs", "任务中心"],
    ["cases", "SQL 测试"],
    ["preset", "参数配置"],
    ["apis", "接口测试"],
    ["runs", "结果与报告"],
    ["mcp", "MCP 工具"],
  ];
let S = { drivers: [], sources: [], repos: [], cases: [], runs: [], apis: [] },
  page = "home",
  discovered = [],
  projectRoot = "",
  scanResult = [],
  scanChanges = [];
// Keep large database identifiers and decimal values intact on round trips through the editor.
function parseExact(text) {
  if (!/\d{15}|\d+\.\d{9}/.test(text)) return JSON.parse(text);
  if (typeof JSON.rawJSON === "function") {
    return JSON.parse(text, (_, v, ctx) =>
      typeof v === "number" &&
      ctx?.source &&
      (!Number.isSafeInteger(v) || ctx.source.length >= 16)
        ? JSON.rawJSON(ctx.source)
        : v,
    );
  }
  // Legacy browsers cannot attach number tokens directly. Use the same typed-value convention as dates.
  JSON.parse(text);
  return JSON.parse(
    text.replace(
      /"(?:[^"\\]|\\.)*"|-?(?:0|[1-9]\d*)(?:\.\d+)?(?:[Ee][+-]?\d+)?/g,
      (n) =>
        n[0] === '"' || (n.length < 16 && Number.isSafeInteger(Number(n)))
          ? n
          : JSON.stringify({ $type: "decimal", value: n }),
    ),
  );
}
const h = (x) =>
    String(
      JSON.isRawJSON?.(x)
        ? x.rawJSON
        : x?.$type === "decimal"
          ? x.value
          : (x ?? ""),
    ).replace(
      /[&<>"']/g,
      (c) =>
        ({
          "&": "&amp;",
          "<": "&lt;",
          ">": "&gt;",
          '"': "&quot;",
          "'": "&#39;",
        })[c],
    ),
  j = (x) => JSON.stringify(x, null, 2),
  v = (id) => $(id).value,
  chk = (id) => $(id).checked;
function note(msg, bad = false) {
  $("notice").textContent = msg;
  $("notice").className = bad ? "error" : "";
}
async function api(path, data = {}, raw = false) {
  const r = await fetch("/api/" + path, {
    method: "POST",
    headers: { "X-App-Token": token, "Content-Type": "application/json" },
    body: JSON.stringify(data),
  });
  if (raw) {
    if (!r.ok) throw Error((await r.json()).error);
    return r.blob();
  }
  const result = parseExact(await r.text());
  if (!r.ok) throw Error(result.error || r.statusText);
  return result;
}
async function work(f) {
  try {
    note("处理中，请稍候…");
    await f();
    if ($("notice").textContent === "处理中，请稍候…") note("");
  } catch (e) {
    note(e.message, true);
    if ($("dialog").open) {
      $("modal-notice").textContent = e.message;
      $("dialog").scrollTop = 0;
    } else if ($("notice").getBoundingClientRect().bottom < 0)
      $("notice").scrollIntoView({ block: "start" });
  }
}
async function refresh() {
  const where = page,
    num = ++refreshNumber;
  const [state, jobs] = await Promise.all([api("state"), api("tasks")]);
  if (num !== refreshNumber || where !== page) return;
  S = state;
  tasks = jobs;
  const existing = new Set(S.cases.map((c) => c.id));
  for (let id of selected) if (!existing.has(id)) selected.delete(id);
  sortJobs();
  render();
  if (page === "mcp") await loadMcp();
}
let refreshNumber = 0;
function save(type, item) {
  const where = page,
    draft = type === "cases" ? drafts.get(item.id) : null;
  refreshNumber++;
  return api("save", { type, item }).then((s) => {
    S = s;
    if (type === "cases") {
      if (item.id && drafts.get(item.id) === draft) drafts.delete(item.id);
      if (!item.id && page === "cases") {
        const newest = S.cases[S.cases.length - 1];
        caseSearch = caseFilter = caseService = "";
        selectedId = newest.id;
        cur = Math.floor(
          caseGroups().findIndex((g) => g.some((x) => x.id === selectedId)) /
            25,
        );
      }
    }
    if (where === page) render();
  });
}
const btn = (t, fn, cls = "quiet") =>
  '<button class="' +
  cls +
  '" data-action="' +
  h(fn) +
  '">' +
  h(t) +
  "</button>";
const opts = (list, sel) =>
  '<option value="">请选择</option>' +
  list
    .map(
      (x) =>
        '<option value="' +
        h(x.id) +
        '" ' +
        (x.id === sel ? "selected" : "") +
        ">" +
        h(x.name) +
        "</option>",
    )
    .join("");
const field = (id, label, value = "", type = "text") =>
  '<label for="' +
  id +
  '">' +
  h(label) +
  '</label><input id="' +
  id +
  '" type="' +
  type +
  '" value="' +
  h(value) +
  '">';
const area = (id, label, value = "") =>
  '<label for="' +
  id +
  '">' +
  h(label) +
  '</label><textarea id="' +
  id +
  '">' +
  h(value) +
  "</textarea>";
const select = (id, label, options) =>
  '<label for="' +
  id +
  '">' +
  h(label) +
  '</label><select id="' +
  id +
  '">' +
  options +
  "</select>";
const card = (title, body) =>
  '<div class="card"><h2>' + h(title) + "</h2>" + body + "</div>";
const badge = (s) =>
  '<span class="badge ' +
  (/完成|就绪|执行通过/.test(s) || s === "测试通过" || s === "响应一致"
    ? "pass"
    : /失败|单边/.test(s)
      ? "fail"
      : /差异|待|部分/.test(s)
        ? "warning"
        : "") +
  '">' +
  h(s) +
  "</span>";
const table = (heads, rows) =>
  '<div class="table-wrap"><table><thead><tr>' +
  heads.map((x) => "<th>" + h(x) + "</th>").join("") +
  "</tr></thead><tbody>" +
  (rows.length
    ? rows
        .map(
          (r) => "<tr>" + r.map((c) => "<td>" + c + "</td>").join("") + "</tr>",
        )
        .join("")
    : '<tr><td colspan="' +
      heads.length +
      '" class="muted">暂无记录</td></tr>') +
  "</tbody></table></div>";
const by = (type, id) => S[type].find((x) => x.id === id) || {};
function modal(html) {
  $("modal-notice").textContent = "";
  $("dialog-body").innerHTML = html;
  if (!$("dialog").open) $("dialog").showModal();
  $("dialog").scrollTop = 0;
}
function close() {
  if ($("dialog").open) $("dialog").close();
}
function go(p) {
  page = p;
  note("");
  render();
  if (p === "mcp") work(loadMcp);
  if (p === "jobs") poll();
  if (["cases", "runs", "home"].includes(p)) work(refresh);
  window.scrollTo(0, 0);
}
function render() {
  $("nav").innerHTML = pages
    .map(
      ([k, t]) =>
        '<button class="' +
        (k === page ? "active" : "") +
        '" data-action="go:' +
        k +
        '">' +
        h(t) +
        "</button>",
    )
    .join("");
  $("title").textContent = pages.find((x) => x[0] === page)[1];
  let out = "";
  if (page === "home") out = dashboard();
  if (page === "drivers")
    out =
      card(
        "上传 JDBC 驱动",
        '<div class="subtle">仅加载行内批准的可信 JAR。可自动识别 SPI 驱动类，也可以手动填写。</div><label>驱动 JAR</label><input id="driverFile" type="file" accept=".jar">' +
          field("driverClass", "驱动类（可留空自动识别）") +
          '<label class="check"><input id="trusted" type="checkbox">确认此文件是可信 JDBC 驱动</label>' +
          btn("上传", "upload", "primary"),
      ) +
      card(
        "已安装驱动",
        table(
          ["文件", "驱动类", "操作"],
          S.drivers.map((x) => [
            h(x.name),
            h(x.class),
            btn("删除", "delete:drivers:" + x.id),
          ]),
        ),
      );
  if (page === "sources")
    out = card(
      "数据源",
      '<div class="toolbar">' +
        btn("新增数据源", "sourceEdit:", "primary") +
        "</div>" +
        table(
          ["名称", "JDBC URL", "用户", "驱动", "操作"],
          S.sources.map((x) => [
            h(x.name),
            h(x.url),
            h(x.user),
            h(by("drivers", x.driver).name),
            btn("连接测试", "test:" + x.id) +
              btn("编辑", "sourceEdit:" + x.id) +
              btn("删除", "delete:sources:" + x.id),
          ]),
        ),
    );
  if (page === "repos")
    out =
      card(
        "发现微服务",
        field("root", "服务器上的项目根目录或仓库路径", projectRoot) +
          btn("发现 Git 仓库", "discover", "primary") +
          (discovered.length
            ? '<div class="subtle">选择要加入的本地仓库</div>' +
              discovered
                .map(
                  (x, i) =>
                    '<label class="check"><input type="checkbox" class="repo-check" value="' +
                    i +
                    '" checked>' +
                    h(x.name) +
                    " · " +
                    h(x.path) +
                    "</label>",
                )
                .join("") +
              btn("添加所选", "addRepos", "primary")
            : "") +
          btn("手动添加", "repoEdit:"),
      ) +
      card(
        "已添加微服务",
        table(
          ["名称", "项目 / 路径", "Oracle", "GaussDB", "操作"],
          S.repos.map((x) => [
            h(x.name),
            h(x.project || "默认项目") + "<br>" + h(x.path),
            h(by("sources", x.source).name),
            h(by("sources", x.target).name),
            btn("编辑", "repoEdit:" + x.id) +
              btn("删除", "delete:repos:" + x.id),
          ]),
        ),
      );
  if (page === "scan")
    out =
      card(
        "选择微服务和版本",
        '<div class="subtle">每个微服务可选择不同 Commit。扫描仅读取版本快照，不切换本地分支。</div>' +
          S.repos
            .map(
              (x) =>
                '<div class="box"><label class="check"><input type="checkbox" class="scan-check" value="' +
                x.id +
                '">' +
                h(x.name) +
                "</label>" +
                btn("读取 Commit", "loadCommits:" + x.id) +
                '<div id="commit-' +
                x.id +
                '">' +
                field("before-" + x.id, "改造前 Commit") +
                field("after-" + x.id, "改造后 Commit") +
                "</div></div>",
            )
            .join("") +
          '<label class="check"><input type="checkbox" id="deep">深度分析接口调用（较慢，默认仅扫描 SQL）</label>' +
          btn("扫描所选微服务", "scan", "primary"),
      ) +
      '<div id="job-panel">' +
      jobList(true) +
      "</div>" +
      card(
        "变更结果",
        '<div class="toolbar">' +
          btn("全选 / 取消", "toggleScan") +
          btn("将勾选变更加入测试用例", "importCases", "primary") +
          '<span class="muted">' +
          scanResult.length +
          " 个待测试项 / " +
          scanChanges.length +
          " 个修改文件</span></div>" +
          table(
            ["选择", "SQL / 文件", "状态", "操作"],
            scanResult.map((x, i) => [
              '<input type="checkbox" class="case-check" value="' +
                i +
                '" checked>',
              h(x.name) +
                '<br><span class="muted">' +
                h(x.service) +
                " · " +
                h(x.path) +
                "</span>",
              badge(x.status),
              btn("查看差异", "previewScan:" + i),
            ]),
          ) +
          "<details><summary>全部文件变化</summary><pre>" +
          h(j(scanChanges)) +
          "</pre></details>",
      );
  if (page === "cases") out = casePage();
  if (page === "jobs") out = '<div id="job-panel">' + jobList() + "</div>";
  if (page === "preset") out = presets();
  if (page === "mcp")
    out = '<div id="mcp-body" class="card">正在读取本机 MCP 配置…</div>';
  if (page === "apis")
    out = card(
      "HTTP 接口回归",
      '<div class="toolbar">' +
        btn("新增接口用例", "apiEdit:", "primary") +
        "</div>" +
        table(
          ["方法", "路径", "关联 SQL", "操作"],
          S.apis.map((x) => [
            badge(x.method),
            h(x.path),
            h(by("cases", x.caseId).name),
            btn("编辑 / 执行", "apiEdit:" + x.id) +
              btn("关联 SQL", "caseEdit:" + x.caseId) +
              btn("删除", "delete:apis:" + x.id),
          ]),
        ),
    );
  if (page === "runs") out = reports();
  $("content").innerHTML = out;
  if (page === "cases") restoreDraft();
  if (page === "scan") restoreScan();
}
function runTable(r) {
  return table(
    ["执行时间", "测试项", "状态", "操作"],
    r.map((x) => [
      h(x.time),
      h(x.name),
      badge(x.status),
      btn("详情", "runDetail:" + x.id) +
        (by("cases", x.caseId).id
          ? btn("重新测试", "caseEdit:" + x.caseId)
          : ""),
    ]),
  );
}
function sourceEdit(id) {
  let x = by("sources", id);
  modal(
    "<h2>数据源配置</h2>" +
      field("sname", "名称", x.name) +
      select("sdriver", "驱动", opts(S.drivers, x.driver)) +
      select(
        "srole",
        "角色",
        '<option value="">未指定</option><option value="source" ' +
          (x.role === "source" ? "selected" : "") +
          '>Oracle / 源</option><option value="target" ' +
          (x.role === "target" ? "selected" : "") +
          ">GaussDB / 目标</option>",
      ) +
      field("surl", "JDBC URL", x.url) +
      "<details><summary>用主机、端口和服务名生成 Oracle 地址</summary>" +
      field("odbhost", "主机") +
      field("odbport", "端口", "1521") +
      field("odbname", "服务名或 SID") +
      select(
        "odbmode",
        "连接方式",
        '<option value="service">Service Name</option><option value="sid">SID</option>',
      ) +
      btn("填入连接串", "jdbc") +
      "</details>" +
      field("suser", "数据库用户", x.user) +
      field("spass", "密码（编辑时留空保留原密码）", "", "password") +
      btn("保存", "sourceSave:" + id, "primary"),
  );
}
function repoEdit(id) {
  let x = by("repos", id);
  modal(
    "<h2>微服务配置</h2>" +
      field("rname", "名称", x.name) +
      field("rproject", "项目名称", x.project) +
      field("rpath", "本地 Git 仓库路径", x.path) +
      select("rsource", "Oracle 源数据源", opts(S.sources, x.source)) +
      select("rtarget", "GaussDB 目标数据源", opts(S.sources, x.target)) +
      btn("保存", "repoSave:" + id, "primary"),
  );
}
function caseForm(id) {
  let x = by("cases", id);
  return (
    "<h2>SQL 测试用例</h2>" +
    (id
      ? '<div id="draftNotice" hidden>当前用例有未保存的修改，关闭网页后将丢失。 ' +
        btn("放弃修改", "discard:" + id) +
        "</div>"
      : "") +
    caseMeta(x) +
    "" +
    field("cname", "测试项名称", x.name) +
    select("csource", "Oracle 数据源", opts(S.sources, x.source)) +
    select("ctarget", "GaussDB 数据源", opts(S.sources, x.target)) +
    '<div class="split"><div>' +
    area("cold", "Oracle SQL / MyBatis script", x.oldScript) +
    "</div><div>" +
    area("cnew", "GaussDB SQL / MyBatis script", x.newScript) +
    "</div></div><details><summary>Git 原始 Mapper 与识别说明</summary><pre>" +
    h(x.oldRaw || "") +
    "</pre><pre>" +
    h(x.newRaw || "") +
    "</pre><div>" +
    h(x.warning) +
    "</div></details>" +
    area(
      "cparams",
      '绑定参数 JSON；直接 JDBC ? 使用 {"_args":[...]}',
      j(x.params || {}),
    ) +
    '<div class="toolbar">' +
    btn("辅助识别数据源", "infer:" + id) +
    btn("自动生成候选", "generate:" + id) +
    btn("预览最终 SQL", "render:" + id) +
    '</div><div id="candidates"></div><div id="preview"></div><details><summary>自定义验证查询</summary><div class="split"><div>' +
    area("cverify1", "Oracle 自定义验证 SELECT（可选）", x.oldVerify) +
    "</div><div>" +
    area("cverify2", "GaussDB 自定义验证 SELECT（可选）", x.newVerify) +
    '</div></div></details><div class="subtle">增删改需确认。真实写入可能导致数据变化及单边提交。仅连接测试库。</div><label class="check"><input id="commit" type="checkbox" checked>真实写入（取消则执行后回滚）</label><label class="check"><input id="write" type="checkbox">确认允许本次增删改</label><label class="check"><input id="risk" type="checkbox">二次确认高风险或无法估算的写入</label><div class="toolbar">' +
    btn("保存用例", "caseSave:" + id, "primary") +
    btn("另存为独立用例", "caseCopy:" + id) +
    btn("立即执行", "caseRun:" + id, "primary") +
    "</div><details><summary>关联接口候选</summary>" +
    ((x.endpoints || [])
      .map(
        (e, i) =>
          '<div class="box">' +
          badge(e.method) +
          " " +
          h(e.path) +
          " · " +
          h(e.controller) +
          '<br><span class="muted">' +
          h(e.confidence) +
          "</span> " +
          btn("创建接口用例", "linkApi:" + id + ":" + i) +
          "</div>",
      )
      .join("") ||
      '<span class="muted">未识别到关联接口，可以在接口模块手工创建。</span>') +
    S.apis
      .filter((a) => a.caseId === id)
      .map((a) => btn("打开 " + a.path, "apiEdit:" + a.id))
      .join("") +
    "</details>"
  );
}
function currentCase(id) {
  let params;
  try {
    params = parseExact(v("cparams"));
    if (
      JSON.isRawJSON?.(params) ||
      params === null ||
      typeof params !== "object" ||
      Array.isArray(params)
    )
      throw Error();
  } catch (e) {
    throw Error('绑定参数需填写 JSON 对象，例如 {"id":10}。无参数时填 {}。');
  }
  const saved = by("cases", id),
    unchanged = saved.id && !drafts.has(id);
  return {
    ...by("cases", id),
    id,
    name: v("cname").trim(),
    source: v("csource"),
    target: v("ctarget"),
    oldScript: v("cold"),
    newScript: v("cnew"),
    params,
    oldVerify: v("cverify1"),
    newVerify: v("cverify2"),
    commit: chk("commit"),
    confirmWrite: chk("write"),
    confirmRisk: chk("risk"),
    status: unchanged ? saved.status : "人工填写",
    pending: unchanged ? !!saved.pending : false,
    origin: unchanged ? saved.origin : "人工填写",
  };
}
function apiEdit(id, preset = {}) {
  let x = { ...by("apis", id), ...preset };
  modal(
    "<h2>HTTP 接口用例</h2>" +
      select(
        "amethod",
        "HTTP 方法",
        ["GET", "POST", "PUT", "DELETE", "PATCH", "HEAD", "OPTIONS"]
          .map(
            (m) =>
              "<option " +
              (m === x.method ? "selected" : "") +
              ">" +
              m +
              "</option>",
          )
          .join(""),
      ) +
      field("apath", "接口路径（含查询参数）", x.path) +
      select("acase", "关联 SQL", opts(S.cases, x.caseId)) +
      field("aoracle", "Oracle 版本服务地址", x.oracleBase) +
      field("agauss", "GaussDB 版本服务地址", x.gaussBase) +
      area(
        "ahead",
        "请求头 JSON（会本地保存，请勿填写长期敏感凭据）",
        j(x.headers || {}),
      ) +
      area("abody", "请求体", x.body) +
      field("aignore", "忽略顶层 JSON 字段，逗号分隔", x.ignore) +
      btn("保存", "apiSave:" + id, "primary") +
      (id
        ? '<label class="check"><input id="aconfirm" type="checkbox">确认请求可能产生业务写入</label><div class="toolbar">' +
          btn("执行两端", "apiRun:" + id + ":") +
          btn("只执行 Oracle", "apiRun:" + id + ":oracle") +
          btn("只执行 GaussDB", "apiRun:" + id + ":gauss") +
          "</div>"
        : "") +
      "<pre>" +
      h(j({ oracle: x.oracleResponse, gauss: x.gaussResponse })) +
      "</pre>",
  );
}

let candidateParams = [];
async function action(a) {
  const [op, id = "", extra = ""] = a.split(":");
  if (v2Ops[op]) return work(() => v2Ops[op](id, extra));
  if (op === "go") {
    go(id);
    return;
  }
  if (op === "sourceEdit") {
    sourceEdit(id);
    return;
  }
  if (op === "repoEdit") {
    repoEdit(id);
    return;
  }
  if (op === "caseEdit") {
    caseEdit(id);
    return;
  }
  if (op === "apiEdit") {
    apiEdit(id);
    return;
  }
  if (op === "runDetail") {
    detail(by("runs", id));
    return;
  }
  if (op === "previewScan") {
    detail(scanResult[Number(id)]);
    return;
  }
  await work(async () => {
    switch (op) {
      case "upload": {
        let f = $("driverFile").files[0];
        if (!f || !chk("trusted")) throw Error("请选择并确认可信驱动");
        const r = await fetch("/api/upload", {
          method: "POST",
          headers: {
            "X-App-Token": token,
            "X-Driver-Name": encodeURIComponent(f.name),
            "X-Name-Encoding": "uri",
            "X-Driver-Class": v("driverClass"),
            "X-Trusted": "true",
          },
          body: f,
        });
        let x = await r.json();
        if (!r.ok) throw Error(x.error);
        await refresh();
        break;
      }
      case "sourceSave":
        await save("sources", {
          id,
          name: v("sname").trim(),
          driver: v("sdriver"),
          role: v("srole"),
          url: v("surl").trim(),
          user: v("suser"),
          password: v("spass"),
        });
        close();
        break;
      case "test": {
        let x = await api("testConnection", { id });
        note(x.message + " · " + x.product + " " + x.version);
        break;
      }
      case "discover":
        projectRoot = v("root").trim();
        discovered = await api("discover", { path: projectRoot });
        if (!discovered.length)
          note("该目录下未发现 Git 仓库，请核对路径。", true);
        render();
        break;
      case "addRepos":
        if (!document.querySelector(".repo-check:checked"))
          throw Error("请先勾选微服务");
        for (const ch of document.querySelectorAll(".repo-check:checked")) {
          let x = discovered[Number(ch.value)];
          if (!S.repos.some((y) => y.path === x.path)) await save("repos", x);
        }
        discovered = [];
        render();
        break;
      case "repoSave":
        await save("repos", {
          id,
          name: v("rname"),
          project: v("rproject"),
          path: v("rpath"),
          source: v("rsource"),
          target: v("rtarget"),
        });
        close();
        break;
      case "delete":
        if (confirm("确认删除记录？")) {
          S = await api("delete", { type: id, id: extra });
          if (id === "cases") {
            selected.delete(extra);
            drafts.delete(extra);
          }
          render();
        }
        break;
      case "loadCommits": {
        const panel = $("commit-" + id);
        let x = await api("commits", { path: by("repos", id).path });
        if (!panel || panel !== $("commit-" + id)) return;
        scanLists.set(id, x);
        scanSettings.set(id, {
          before: x[0]?.parent || "",
          after: x[0]?.id || "",
          checked: true,
        });
        showCommits(id);
        break;
      }
      case "scan": {
        let q = Array.from(
          document.querySelectorAll(".scan-check:checked"),
        ).map((ch) => {
          let x = by("repos", ch.value);
          return {
            ...x,
            before: v("before-" + x.id).trim(),
            after: v("after-" + x.id).trim(),
          };
        });
        if (!q.length) throw Error("请选择微服务");
        for (const r of q)
          if (!r.before || !r.after || r.before === r.after)
            throw Error(r.name + " 请指定两个不同版本，首次提交没有父提交");
        scanResult = [];
        scanChanges = [];
        await launch({ type: "扫描", repos: q, deep: chk("deep") });
        break;
      }
      case "importCases": {
        let list = Array.from(
          document.querySelectorAll(".case-check:checked"),
        ).map((c) => scanResult[Number(c.value)]);
        if (!list.length) throw Error("请先勾选变更");
        await api("import", {
          scanId: list[0].scanId,
          ids: list.map((x) => x.id),
        });
        selected.clear();
        selectedId = list[0].id;
        caseSearch = caseFilter = caseService = "";
        cur = 0;
        go("cases");
        break;
      }
      case "caseCopy": {
        let c = currentCase(id);
        c.id = "";
        c.name += " / 分支";
        await save("cases", c);
        close();
        break;
      }
      case "caseSave":
        await save("cases", currentCase(id));
        note("用例已保存");
        close();
        break;
      case "render":
        {
          let target = $("preview"),
            x = await api("render", currentCase(id));
          if (target !== $("preview")) return;
          $("preview").innerHTML =
            diffBox(x.oracle.sql, x.gauss.sql) +
            "<details><summary>绑定参数</summary><pre>" +
            h(j(x)) +
            "</pre></details>";
        }
        break;
      case "infer": {
        let target = $("preview"),
          x = await api("infer", currentCase(id));
        if (target !== $("preview")) return;
        for (let side of ["source", "target"])
          if (x[side].matches.length === 1)
            $(side === "source" ? "csource" : "ctarget").value =
              x[side].matches[0].id;
        $("csource").dispatchEvent(new Event("input", { bubbles: true }));
        $("preview").innerHTML = "<pre>" + h(j(x)) + "</pre>";
        break;
      }
      case "generate": {
        let target = $("candidates"),
          x = await api("generate", { ...currentCase(id), max: cap });
        if (target !== $("candidates")) return;
        candidateParams = x.candidates;
        $("candidates").innerHTML =
          x.candidates
            .map(
              (c, i) =>
                '<div class="box">' +
                h(c.note) +
                "<pre>" +
                h(j(c.params)) +
                "</pre>" +
                btn("采用参数", "candidate:" + i) +
                "</div>",
            )
            .join("") +
          "<details><summary>验证记录</summary><pre>" +
          h(j(x.trials)) +
          "</pre></details>";
        break;
      }
      case "candidate":
        $("cparams").value = j(candidateParams[Number(id)].params);
        $("cparams").dispatchEvent(new Event("input", { bubbles: true }));
        break;
      case "caseRun": {
        let c = currentCase(id);
        if (!id) throw Error("请先保存用例");
        if (!c.name.trim()) throw Error("请填写测试项名称");
        if (!c.source || !c.target || c.source === c.target)
          throw Error("请选择两个不同的数据源");
        if (
          c.confirmWrite &&
          !confirm(
            c.commit
              ? "本次将向两个测试库真实提交，确认继续？"
              : "本次写入后回滚，确认继续？",
          )
        )
          return;
        let draft = drafts.get(id);
        if (c.confirmWrite) $("write").checked = false;
        if (c.confirmRisk) $("risk").checked = false;
        const r = await api("run", c);
        if (draft && drafts.get(id) === draft && !r.error) {
          try {
            await save("cases", c);
          } catch (err) {
            note(
              "数据库已执行，但用例保存失败，切勿直接重试。" + err.message,
              true,
            );
            detail(r);
            return;
          }
        }
        runFilter = runSearch = "";
        rpg = 0;
        runIds.clear();
        if (page !== "cases" || selectedId !== id || $("dialog").open) {
          note("执行已结束，请到结果与报告查看。");
          return;
        }
        await refresh();
        if (page === "cases" && selectedId === id && !$("dialog").open)
          detail(r);
        break;
      }

      case "linkApi": {
        let c = by("cases", id),
          a = c.endpoints[Number(extra)];
        close();
        apiEdit("", {
          caseId: id,
          path:
            a.path +
            (a.method === "GET" && Object.keys(a.params || {}).length
              ? "?" + new URLSearchParams(a.params).toString()
              : ""),
          method: a.method,
          body: a.method === "GET" ? "" : j(a.params),
        });
        break;
      }
      case "apiSave":
        await save("apis", {
          ...by("apis", id),
          id,
          method: v("amethod"),
          path: v("apath"),
          caseId: v("acase"),
          oracleBase: v("aoracle"),
          gaussBase: v("agauss"),
          headers: JSON.parse(v("ahead")),
          body: v("abody"),
          ignore: v("aignore"),
        });
        close();
        break;
      case "apiRun": {
        if (!chk("aconfirm")) throw Error("请确认可能产生业务写入");
        const stored = by("apis", id);
        if (
          [
            ["amethod", "method"],
            ["apath", "path"],
            ["aoracle", "oracleBase"],
            ["agauss", "gaussBase"],
            ["abody", "body"],
            ["aignore", "ignore"],
          ].some(([input, field]) => v(input) !== (stored[field] || "")) ||
          j(JSON.parse(v("ahead"))) !== j(stored.headers || {})
        )
          throw Error("请求已修改，请先保存再执行，避免调用旧地址或旧参数");
        let r = await api("apiRun", { id, side: extra, confirm: true });
        await refresh();
        close();
        detail(r);
        break;
      }
      case "export": {
        let blob = await api("report/" + id, { ids: chosenRuns() }, true);
        let a = document.createElement("a");
        a.href = URL.createObjectURL(blob);
        a.download = "migration-report." + id;
        a.click();
        setTimeout(() => URL.revokeObjectURL(a.href), 1000);
        break;
      }
    }
  });
}
const runningActions = new Set();
document.addEventListener("click", async (e) => {
  const b = e.target.closest("[data-action]");
  if (!b) return;
  const key = b.dataset.action;
  if (runningActions.has(key)) return;
  runningActions.add(key);
  b.disabled = true;
  try {
    await action(key);
  } finally {
    runningActions.delete(key);
    b.disabled = false;
  }
});
$("close-dialog").onclick = close;
$("refresh").onclick = () => work(refresh);
