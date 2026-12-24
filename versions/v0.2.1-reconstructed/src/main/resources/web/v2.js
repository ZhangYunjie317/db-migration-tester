"use strict";
let tasks = [],
  selectedId = "",
  cap = 3,
  selected = new Set(),
  runIds = new Set(),
  caseFilter = "",
  caseSearch = "",
  caseService = "",
  runFilter = "",
  runSearch = "",
  cur = 0,
  rpg = 0,
  currentResult = null,
  aligned = null,
  mcp = null;
const sortJobs = () => tasks.sort((a, b) => b.epoch - a.epoch),
  active = (x) => ["运行中", "排队中", "取消中"].includes(x.state),
  recent = () => S.runs.slice().reverse(),
  last = (x) => {
    for (let i = S.runs.length - 1; i >= 0; i--) {
      const r = S.runs[i];
      if (r.caseId === x.id && !r.retryOf) return r;
    }
  };
const drafts = new Map(),
  scanLists = new Map(),
  scanSettings = new Map();
let scanDeep = false;
function showCommits(id) {
  const cfg = scanSettings.get(id),
    list = scanLists.get(id);
  const checked = document.querySelector('.scan-check[value="' + id + '"]');
  if (!checked || !cfg) return;
  checked.checked = cfg.checked;
  if (list) {
    const choices = list.map((c) => ({
      id: c.id,
      name:
        c.id.slice(0, 8) + " " + c.message + (c.parents > 1 ? "（合并）" : ""),
    }));
    if (cfg.before && !choices.some((c) => c.id === cfg.before))
      choices.push({
        id: cfg.before,
        name: cfg.before.slice(0, 8) + " · 父提交",
      });
    $("commit-" + id).innerHTML =
      select("before-" + id, "改造前 Commit", opts(choices, cfg.before)) +
      select("after-" + id, "改造后 Commit", opts(choices, cfg.after)) +
      '<div class="row"><span class="muted">当前分支历史，默认与第一父提交比较，可另选起点。</span>' +
      btn("手填提交 ID", "manualCommit:" + id) +
      "</div>";
  } else {
    $("before-" + id).value = cfg.before;
    $("after-" + id).value = cfg.after;
  }
}
function restoreScan() {
  for (const r of S.repos) showCommits(r.id);
  $("deep").checked = scanDeep;
}
document.addEventListener("input", (e) => {
  const t = e.target;
  if (t.id === "root") projectRoot = t.value;
  if (t.id === "deep") scanDeep = t.checked;
  if (t.classList.contains("scan-check") || /^(before|after)-/.test(t.id)) {
    const id = t.classList.contains("scan-check")
      ? t.value
      : t.id.slice(t.id.indexOf("-") + 1);
    const cfg = {
      before: v("before-" + id),
      after: v("after-" + id),
      checked: document.querySelector('.scan-check[value="' + id + '"]')
        .checked,
    };
    if (t.tagName === "SELECT" && t.id.startsWith("after-")) {
      cfg.before =
        scanLists.get(id)?.find((x) => x.id === cfg.after)?.parent || "";
      const before = $("before-" + id);
      if (
        cfg.before &&
        ![...before.options].some((o) => o.value === cfg.before)
      )
        before.add(
          new Option(cfg.before.slice(0, 8) + " · 父提交", cfg.before),
        );
      before.value = cfg.before;
    }
    scanSettings.set(id, cfg);
  }
  if (!selectedId || !t.closest("#editor") || !fields.includes(t.id)) return;
  const values = Object.fromEntries(
    fields.map((id) => [id, $("editor").querySelector("#" + id).value]),
  );
  drafts.set(selectedId, values);
  $("draftNotice").hidden = false;
  $("preview").innerHTML = "";
  if (t.id !== "cparams") $("candidates").innerHTML = "";
});
const fields = [
  "cname",
  "csource",
  "ctarget",
  "cold",
  "cnew",
  "cparams",
  "cverify1",
  "cverify2",
];
function restoreDraft() {
  const draft = drafts.get(selectedId),
    editor = document.getElementById("editor");
  if (!draft || !editor) return;
  for (const k of fields) editor.querySelector("#" + k).value = draft[k];
  editor.querySelector("#draftNotice").hidden = false;
}
window.addEventListener("beforeunload", (e) => {
  if (drafts.size) {
    e.preventDefault();
    e.returnValue = "";
  }
});
document.addEventListener("keydown", (e) => {
  if (e.key === "Enter" && ["caseSearch", "runSearch"].includes(e.target.id))
    action(e.target.id === "caseSearch" ? "filter" : "rf");
});

function dashboard() {
  return (
    '<div class="grid">' +
    [
      ["已接入微服务", S.repos.length, "repos"],
      ["SQL 用例", S.cases.length, "cases"],
      ["待补充参数", S.cases.filter((x) => x.pending).length, "cases"],
      ["运行中的任务", tasks.filter(active).length, "jobs"],
    ]
      .map(
        ([l, n, p]) =>
          '<button class="card metric" data-action="go:' +
          p +
          '"><span>' +
          l +
          '</span><div class="stat">' +
          n +
          "</div></button>",
      )
      .join("") +
    "</div>" +
    card(
      "迁移测试流程",
      '<div class="row steps">' +
        [
          ["drivers", "上传驱动"],
          ["sources", "连接数据源"],
          ["repos", "添加微服务"],
          ["scan", "扫描变更"],
          ["cases", "生成用例并测试"],
          ["runs", "查看结果"],
        ]
          .map(([p, t]) => btn(t, "go:" + p))
          .join("<i>›</i>") +
        "</div>",
    ) +
    (tasks.length ? jobList(true) : "") +
    card(
      "最近执行",
      S.runs.length
        ? runTable(recent().slice(0, 8))
        : '<p class="muted">还没有测试记录。完成数据源配置后，可从 Git 扫描变更或手动添加用例。</p>',
    )
  );
}
function jobList(short = false) {
  return (
    tasks
      .filter((x) => page !== "scan" || x.type === "扫描")
      .slice(0, short ? 3 : 100)
      .map((x) =>
        card(
          x.name,
          '<div class="toolbar">' +
            badge(x.state) +
            "<span>" +
            x.count +
            " / " +
            (x.total || "—") +
            " " +
            (x.type === "扫描" ? "个文件" : "条用例") +
            "　" +
            (x.type === "扫描" ? "识别" : "处理") +
            " " +
            x.found +
            ' 项</span><span class="muted">最近进度 ' +
            h(x.updated) +
            (active(x)
              ? " · 已用 " +
                Math.max(0, Math.floor((Date.now() - x.epoch) / 1000)) +
                " 秒"
              : "") +
            '</span></div><progress max="' +
            (x.total || 1) +
            '" ' +
            (x.total || !active(x)
              ? 'value="' + (x.total ? x.count : 1) + '"'
              : "") +
            '></progress><p class="muted">' +
            h([x.error, x.current].filter(Boolean).join(" · ")) +
            (x.type === "执行" && x.passed !== undefined
              ? " 通过 " +
                (x.passed || 0) +
                " · 待核查 " +
                (x.review || 0) +
                " · 失败 " +
                (x.failed || 0) +
                " · 跳过 " +
                (x.skipped || 0)
              : x.type === "参数"
                ? " 待补充 " + (x.pending || 0)
                : "") +
            '</p><div class="row">' +
            btn("查看日志", "logs:" + x.id) +
            (active(x)
              ? btn("取消任务", "stop:" + x.id, "danger")
              : x.state !== "完成" && x.type !== "执行"
                ? btn("继续任务", "resume:" + x.id)
                : "") +
            (x.type === "扫描"
              ? btn("查看扫描结果", "results:" + x.id, "primary")
              : x.type === "执行"
                ? btn("查看批次", "showBatch:" + x.id)
                : btn("查看用例", "go:cases")) +
            "</div>",
        ),
      )
      .join("") || (short ? "" : card("任务中心", "当前没有任务。"))
  );
}
let polling = false;
async function poll() {
  if (polling) return;
  polling = true;
  try {
    const prev = tasks;
    tasks = await api("tasks");
    sortJobs();
    if ($("job-panel")) $("job-panel").innerHTML = jobList(page === "scan");
    if (page === "home" && tasks.length) {
      if (
        tasks.some(
          (t) => !active(t) && !prev.some((x) => x.id === t.id && !active(x)),
        )
      )
        S = await api("state");
      if (page === "home") $("content").innerHTML = dashboard();
    }
  } catch (e) {
    note(
      e.message.includes("无效会话")
        ? "服务已重启，请刷新浏览器重新连接。"
        : "无法连接服务，请检查 JAR 是否运行。",
      true,
    );
  } finally {
    polling = false;
  }
}
setInterval(() => {
  if (["home", "jobs", "scan"].includes(page)) poll();
}, 1800);
async function launch(q) {
  let x = await api("start", q);
  close();
  tasks.unshift(x);
  go("jobs");
  note("任务已提交，可以切换页面。");
}
function caseMeta(c) {
  if (!c.id) return "";
  return (
    '<div class="row">' +
    badge(c.status || "待确认") +
    btn("查看 SQL 差异", "code:" + c.id) +
    btn("删除用例", "delete:cases:" + c.id) +
    (last(c) ? btn("最近结果", "runDetail:" + last(c).id) : "") +
    '</div><p class="muted">' +
    h(c.path || c.name) +
    " · " +
    h(c.origin || c.warning || "") +
    "</p>" +
    (c.trials
      ? "<details><summary>参数验证记录</summary><pre>" +
        h(j(c.trials)) +
        "</pre></details>"
      : "")
  );
}
function caseEdit(id) {
  close();
  if (!id) {
    modal(caseForm(""));
    return;
  }
  page = "cases";
  caseFilter = caseSearch = caseService = "";
  selectedId = id;
  cur = Math.max(
    0,
    Math.floor(caseGroups().findIndex((g) => g.some((c) => c.id === id)) / 25),
  );
  render();
}
function caseRows() {
  return S.cases.filter(
    (x) =>
      (!caseSearch ||
        (x.name + " " + x.path)
          .toLowerCase()
          .includes(caseSearch.toLowerCase())) &&
      (!caseService || x.service === caseService) &&
      (!caseFilter ||
        (caseFilter === "ready" && x.status === "参数已就绪") ||
        (caseFilter === "fail" &&
          /失败|待确认|差异|跳过|需确认|部分验证|单边/.test(last(x)?.status)) ||
        (caseFilter === "pending" && x.pending) ||
        (caseFilter === "delta" && /差异/.test(last(x)?.difference)) ||
        (caseFilter === "read" &&
          /^\s*(<script>)?\s*select\b/i.test(x.oldScript))),
  );
}
function pagesBar(key, n, pg) {
  return (
    '<div class="row pager">' +
    btn("上一页", "pg:" + key + ":-1") +
    "<span>" +
    (pg + 1) +
    " / " +
    Math.max(1, Math.ceil(n / 25)) +
    "</span>" +
    btn("下一页", "pg:" + key + ":1") +
    "</div>"
  );
}
function caseGroups() {
  const g = new Map();
  for (let c of caseRows()) {
    const k = (c.group || c.id) + "|" + (c.after || "");
    if (!g.has(k)) g.set(k, []);
    g.get(k).push(c);
  }
  return Array.from(g.values());
}
function check(id, set, cls) {
  return (
    '<input type="checkbox" aria-label="选择记录" class="' +
    cls +
    '" value="' +
    h(id) +
    '" ' +
    (set.has(id) ? "checked" : "") +
    ">"
  );
}
function casePage() {
  let groups = caseGroups();
  cur = Math.min(cur, Math.max(0, Math.ceil(groups.length / 25) - 1));
  const visible = groups.slice(cur * 25, cur * 25 + 25).flat();
  if (!visible.some((c) => c.id === selectedId))
    selectedId = visible[0]?.id || "";
  const valid = new Set(caseRows().map((c) => c.id));
  for (const key of selected) if (!valid.has(key)) selected.delete(key);
  let rows = groups
    .slice(cur * 25, cur * 25 + 25)
    .map(
      (g) =>
        '<details class="group" open><summary>' +
        h(g[0].name) +
        " <small>" +
        h(g[0].service || "手动") +
        " · " +
        g.length +
        " 条" +
        (g[0].after ? " · " + g[0].after.slice(0, 7) : "") +
        "</small></summary>" +
        g
          .map(
            (x, i) =>
              '<div class="row leaf ' +
              (x.id === selectedId ? "active" : "") +
              '">' +
              check(x.id, selected, "pick") +
              btn("用例 " + (i + 1), "choose:" + x.id) +
              badge(last(x)?.status || x.status || "待确认") +
              (last(x)?.retryId ? "<small>另有复测</small>" : "") +
              "</div>",
          )
          .join("") +
        "</details>",
    )
    .join("");
  return (
    '<div class="card"><div class="toolbar"><input id="caseSearch" placeholder="查找 SQL ID 或文件" value="' +
    h(caseSearch) +
    '"><select id="caseService">' +
    opts(
      [...new Set(S.cases.map((x) => x.service).filter(Boolean))].map((x) => ({
        id: x,
        name: x,
      })),
      caseService,
    ).replace("请选择", "全部微服务") +
    '</select><select id="caseFilter">' +
    opts(
      ["ready", "fail", "pending", "read", "delta"].map((id, i) => ({
        id,
        name: [
          "参数已就绪",
          "失败或待确认",
          "AI 待处理",
          "仅查询",
          "有数据差异",
        ][i],
      })),
      caseFilter,
    ).replace("请选择", "全部状态") +
    "</select>" +
    btn("筛选", "filter") +
    btn("新增手工用例", "caseEdit:") +
    '</div><div class="toolbar">' +
    btn("全选筛选结果", "pickAll") +
    btn("全选本页", "pickPage") +
    btn("反选", "invert") +
    btn("清空", "unpick") +
    '<span id="picked">已选 ' +
    selected.size +
    ' 条</span><label>每条上限</label><input type="number" min="1" max="10" value="' +
    cap +
    '" id="cap">' +
    btn("批量生成参数", "params", "primary") +
    btn("批量执行", "batch", "primary") +
    '</div></div><div class="workbench"><section class="card collection">' +
    (rows || "暂无匹配的用例") +
    pagesBar("case", groups.length, cur) +
    '</section><section id="editor" class="card">' +
    (selectedId ? caseForm(selectedId) : "先从变更分析导入，或新增手工用例。") +
    "</section></div>"
  );
}
function presets() {
  let choices = [
    { id: "global", name: "全局" },
    ...[...new Set(S.repos.map((x) => x.project).filter(Boolean))].map((p) => ({
      id: "project:" + p,
      name: "项目 · " + p,
    })),
    ...S.repos.map((r) => ({ id: "repo:" + r.id, name: "微服务 · " + r.name })),
  ];
  return (
    card(
      "常用参数",
      '<p class="muted">同名参数按人工填写、微服务、项目、全局的顺序取值。仅填写测试数据，请勿放入密码或令牌。</p>' +
        select("scope", "配置范围", opts(choices, "")) +
        area("defaults", "参数 JSON", "{}") +
        btn("保存配置", "presetSave", "primary"),
    ) +
    card(
      "已配置范围",
      table(
        ["范围", "参数名", ""],
        S.presets.map((o) => [
          h(choices.find((c) => c.id === o.scope)?.name || o.scope),
          h(Object.keys(o.params).join("、")),
          btn("删除", "delete:presets:" + o.id),
        ]),
      ),
    )
  );
}
function runRows() {
  return recent().filter(
    (r) =>
      (!runFilter || r.batch === runFilter) &&
      (!runSearch ||
        [r.name, r.service, r.status, r.difference, r.time]
          .join(" ")
          .toLowerCase()
          .includes(runSearch.toLowerCase())),
  );
}
function chosenRuns() {
  const ids = runRows()
    .filter((x) => runIds.has(x.id))
    .map((x) => x.id);
  if (!ids.length) throw Error("请先勾选要导出的记录");
  return ids;
}
function reports() {
  let rows = runRows();
  rpg = Math.max(0, Math.min(rpg, Math.ceil(rows.length / 25) - 1));
  return card(
    "执行记录",
    '<div class="toolbar"><select id="runBatch">' +
      opts(S.batches.slice().reverse(), runFilter).replace(
        "请选择",
        "所有批次",
      ) +
      "</select>" +
      btn("修改名称和备注", "rename") +
      '<input placeholder="时间、SQL、微服务或状态" value="' +
      h(runSearch) +
      '" id="runSearch">' +
      btn("筛选", "rf") +
      '</div><p class="muted">' +
      h(
        by("batches", runFilter).note ||
          "导出仅包含勾选记录。明细可能包含业务数据，请按行内要求保管。",
      ) +
      '</p><div class="toolbar">' +
      btn("全选筛选结果", "allRuns") +
      btn("选本页", "pageRuns") +
      btn("取消选择", "noRuns") +
      '<span id="runCount">已选 ' +
      rows.filter((r) => runIds.has(r.id)).length +
      " 条</span>" +
      ["xlsx", "html", "pdf", "json"]
        .map((f) => btn(f.toUpperCase(), "export:" + f))
        .join("") +
      "</div>" +
      table(
        [
          "选择",
          "时间 / 用例",
          "源库",
          "目标库",
          "执行结果",
          "数据对比 / 错误摘要",
          "操作",
        ],
        rows
          .slice(25 * rpg, 25 * rpg + 25)
          .map((x) => [
            check(x.id, runIds, "mark"),
            "<small>" +
              h(x.time) +
              " · " +
              h(x.service) +
              "</small>" +
              h(x.name) +
              (x.variant ? "<small>用例 " + h(x.variant) + "</small>" : ""),
            h(x.oracleCount ?? x.oracleAffected ?? "—"),
            h(x.gaussCount ?? x.gaussAffected ?? "—"),
            badge(x.status) + (x.retryId ? "<small>另有复测</small>" : ""),
            h(x.brief || x.difference || "—"),
            btn("详情", "runDetail:" + x.id) +
              (by("cases", x.caseId).id
                ? btn("重测", "caseEdit:" + x.caseId)
                : ""),
          ]),
      ) +
      pagesBar("run", rows.length, rpg),
  );
}
function diffBox(left = "", right = "") {
  let a = left || "",
    b = right || "";
  return (
    '<div class="codeview"><div class="toolbar">' +
    btn("左右分栏", "layout:split") +
    btn("上下对比", "layout:stack") +
    '<label><input type="checkbox" class="diffWS"> 忽略空白</label><label><input type="checkbox" class="diffOnly"> 只看差异</label>' +
    btn("上一处", "jump:-1") +
    btn("下一处", "jump:1") +
    '</div><div class="pair" data-left="' +
    h(a) +
    '" data-right="' +
    h(b) +
    '">' +
    paint(a, b) +
    "</div></div>"
  );
}
function paint(a, b, only = false, ws = false) {
  if (ws) {
    a = a.replace(/\s+/g, " ").trim();
    b = b.replace(/\s+/g, " ").trim();
  }
  let d =
    a.length + b.length > 100000
      ? null
      : Diff.diffWordsWithSpace(a, b, { maxEditLength: 3000 });
  if (!d)
    d = [
      { removed: true, value: a },
      { added: true, value: b },
    ];
  return ["原始 SQL", "迁移后 SQL"]
    .map(
      (label, i) =>
        '<section><div class="row">' +
        label +
        btn("复制", "copyDiff:" + i) +
        "</div><pre>" +
        d
          .filter(
            (t) =>
              !(i ? t.removed : t.added) && (!only || t.added || t.removed),
          )
          .map((t) =>
            t.added || t.removed
              ? '<mark class="' +
                (i ? "plus" : "minus") +
                '">' +
                h(t.value) +
                "</mark>"
              : h(t.value),
          )
          .join(only ? "\n" : "") +
        "</pre></section>",
    )
    .join("");
}
function displayCode(x) {
  modal(
    "<h2>" +
      h(x.name) +
      "</h2>" +
      diffBox(x.oldRaw || x.oldScript, x.newRaw || x.newScript) +
      (x.oldRaw
        ? "<details><summary>展开公共 SQL 片段后</summary>" +
          diffBox(x.oldScript, x.newScript) +
          "</details>"
        : "") +
      "<p>" +
      h(x.warning) +
      "</p>",
  );
}
function compareTable() {
  let a = currentResult.oracle,
    b = currentResult.gauss;
  let raw = (x) =>
    table(
      x.columns.map((c) => c.name),
      x.rows.map((r) => r.map((v) => h(v ?? "NULL"))),
    );
  if ($("onlyRows")) $("onlyRows").disabled = !aligned?.pairs;
  if (!aligned?.pairs)
    return (
      '<p class="subtle">' +
      h(aligned?.message) +
      '</p><div class="split">' +
      raw(a) +
      raw(b) +
      "</div>"
    );
  let only = $("onlyRows")?.checked;
  if (only && aligned.diffs === 0)
    return (
      '<p class="subtle">按 ' +
      h(aligned.keys) +
      " 对齐后，已读取的行没有字段差异。</p>"
    );
  return (
    '<p class="muted">按 ' +
    h(aligned.keys) +
    " 对齐 · " +
    aligned.diffs +
    " 行差异，仅辅助展示</p>" +
    table(
      ["侧别", ...a.columns.map((c) => c.name)],
      aligned.pairs
        .filter((p) => !only || p.a < 0 || p.b < 0 || p.fields.length)
        .flatMap((p) =>
          [a, b].map((q, n) => {
            let index = n ? p.b : p.a;
            return [
              n ? "GaussDB" : "Oracle",
              ...a.columns.map((_, i) => {
                let value = index < 0 ? "缺失" : h(q.rows[index][i] ?? "NULL");
                return p.fields.includes(i) || p.a < 0 || p.b < 0
                  ? '<mark class="' +
                      (n ? "plus" : "minus") +
                      '">' +
                      value +
                      "</mark>"
                  : value;
              }),
            ];
          }),
        ),
    )
  );
}
function detail(x) {
  currentResult = x;
  aligned = x.alignment;
  let err =
    x.brief || (x.error || "").split(/\n|; SQL statement/)[0].slice(0, 160);
  modal(
    "<h2>" +
      h(x.name) +
      '</h2><div class="row">' +
      badge(x.status) +
      " " +
      h(x.difference || "") +
      "</div>" +
      (err ? '<p class="issue">' + h(err) + "</p>" : "") +
      (x.retryStatus
        ? "<p>原记录保留 · " +
          h(x.retryStatus) +
          " " +
          (x.retryId ? btn("查看替代参数复测", "runDetail:" + x.retryId) : "") +
          "</p>"
        : "") +
      (x.retryOf ? btn("原始差异", "runDetail:" + x.retryOf) : "") +
      (x.params
        ? "<details><summary>本次绑定参数</summary><pre>" +
          h(j(x.params)) +
          "</pre></details>"
        : "") +
      (x.mode && x.type !== "SELECT" ? "<p>" + h(x.mode) + "</p>" : "") +
      (x.old
        ? "<details><summary>查看执行 SQL 差异</summary>" +
          diffBox(x.old.sql, x.new.sql) +
          "</details>"
        : "") +
      (x.oracleAffected !== undefined
        ? table(
            ["指标", "Oracle", "GaussDB"],
            [
              ["影响行数", h(x.oracleAffected), h(x.gaussAffected)],
              [
                "事务提交",
                x.oracleCommitted ? "是" : "否",
                x.gaussCommitted ? "是" : "否",
              ],
            ],
          )
        : "") +
      (x.oracle?.columns && x.gauss?.columns
        ? '<div class="row"><h3>' +
          x.oracle.count +
          " / " +
          x.gauss.count +
          " 行 · " +
          x.oracle.ms +
          " / " +
          x.gauss.ms +
          ' ms</h3><input id="keys" placeholder="指定键，逗号分隔" value="' +
          h(aligned?.keys) +
          '">' +
          btn("重新对齐", "align") +
          '<label><input type="checkbox" id="onlyRows"> 仅看差异行</label></div><div id="comparison"></div>'
        : "") +
      "<details><summary>完整技术记录</summary><pre>" +
      h(j(x)) +
      "</pre></details>",
  );
  if ($("comparison")) $("comparison").innerHTML = compareTable();
}

async function loadMcp() {
  mcp = await api("mcp/settings");
  if (!$("mcp-body")) return;
  let url = location.origin + "/mcp";
  $("mcp-body").innerHTML =
    "<h2>本机 MCP 服务</h2>" +
    badge(mcp.enabled ? "已开启" : "已关闭") +
    "<p>" +
    h(url) +
    '</p><p class="muted">仅限本机 HTTP MCP 客户端。令牌与主机访问权限同样重要。修改描述后请重连客户端。增删改只能发起申请。</p><div class="toolbar">' +
    btn(mcp.enabled ? "关闭服务" : "启用服务", "mcpToggle", "primary") +
    btn("复制配置 JSON", "mcpCopy") +
    btn("更换令牌", "rotate") +
    btn("恢复默认描述", "resetRules") +
    "</div>" +
    area("guide", "AI 分析指引", mcp.guide) +
    Object.keys(mcp.rules)
      .map(
        (k) =>
          "<details><summary>" +
          h(k) +
          "</summary>" +
          area("tool-" + k, "调用说明", mcp.rules[k]) +
          "</details>",
      )
      .join("") +
    btn("保存工具规则", "mcpSave", "primary") +
    "<details><summary>最近调用</summary>" +
    table(
      ["时间", "工具", "状态"],
      mcp.audit
        .slice()
        .reverse()
        .map((x) => [h(x.time), h(x.tool), x.ok ? "成功" : "失败"]),
    ) +
    "</details>";
}
function editMcp(o) {
  return api("mcp/settings", o).then(loadMcp);
}
function selectedCases() {
  let ids = caseRows()
    .filter((c) => selected.has(c.id))
    .map((c) => c.id);
  if (!ids.length) throw Error("请勾选用例");
  const unsaved = ids.find((id) => drafts.has(id));
  if (unsaved)
    throw Error(
      by("cases", unsaved).name +
        " 有未保存修改，请先保存或放弃修改后再批量操作",
    );
  return ids;
}
function updateCount() {
  if ($("picked"))
    $("picked").textContent =
      "已选 " + caseRows().filter((x) => selected.has(x.id)).length + " 条";
  if ($("runCount"))
    $("runCount").textContent =
      "已选 " + runRows().filter((r) => runIds.has(r.id)).length + " 条";
}
function checks(list, set, clear = false) {
  if (clear) set.clear();
  for (let x of list) set.add(x.id);
  document
    .querySelectorAll(set === selected ? ".pick" : ".mark")
    .forEach((ch) => (ch.checked = set.has(ch.value)));
  updateCount();
}
const v2Ops = {
  manualCommit: (id) => {
    scanLists.delete(id);
    $("commit-" + id).innerHTML =
      field("before-" + id, "改造前 Commit") +
      field("after-" + id, "改造后 Commit");
    showCommits(id);
  },
  discard: (id) => {
    if (confirm("确定放弃当前用例未保存的修改？")) {
      drafts.delete(id);
      v2Ops.choose(id);
    }
  },
  logs: async (id) => {
    let x = await api("logs", { id });
    modal(
      "<h2>" +
        h(x.task.name) +
        "</h2><pre>" +
        h([x.task.error, ...x.log].join("\n")) +
        "</pre>",
    );
  },
  jdbc: () => {
    let host = v("odbhost").trim(),
      port = Number(v("odbport")),
      db = v("odbname").trim();
    if (!host || !db || !Number.isInteger(port) || port < 1 || port > 65535)
      throw Error("请检查主机、端口及服务名");
    $("surl").value =
      "jdbc:oracle:thin:@" +
      (v("odbmode") === "sid"
        ? host + ":" + port + ":" + db
        : "//" + host + ":" + port + "/" + db);
  },
  stop: async (id) => {
    await api("stop", { id });
    await poll();
    note("已请求取消。当前文件或数据库操作结束后停止。");
  },
  resume: async (id) => {
    await api("resume", { id });
    await poll();
  },
  results: async (id) => {
    let x = await api("results", { id });
    scanResult = x.cases;
    scanChanges = x.changes;
    page = "scan";
    render();
    document.querySelector(".case-check")?.scrollIntoView({ block: "center" });
  },
  toggleScan: () => {
    let all = [...document.querySelectorAll(".case-check")],
      on = all.some((i) => !i.checked);
    all.forEach((i) => (i.checked = on));
  },
  choose: (id) => {
    selectedId = id;
    $("editor").innerHTML = caseForm(id);
    restoreDraft();
    document
      .querySelectorAll(".leaf")
      .forEach((el) =>
        el.classList.toggle("active", el.querySelector("input").value === id),
      );
  },
  filter: () => {
    caseSearch = v("caseSearch").trim();
    caseService = v("caseService");
    caseFilter = v("caseFilter");
    cur = 0;
    selected.clear();
    render();
  },
  pickAll: () => checks(caseRows(), selected),
  pickPage: () =>
    checks(
      caseGroups()
        .slice(cur * 25, cur * 25 + 25)
        .flat(),
      selected,
    ),
  unpick: () => checks([], selected, true),
  invert: () =>
    checks(
      caseRows().filter((c) => !selected.has(c.id)),
      selected,
      true,
    ),
  pg: (id, n) => {
    if (id === "case") cur = Math.max(0, cur + Number(n));
    else rpg = Math.max(0, rpg + Number(n));
    render();
    window.scrollTo(0, 0);
  },
  params: () => launch({ type: "参数", ids: selectedCases(), max: cap }),
  batch: () => {
    let ids = selectedCases(),
      writes = ids.filter(
        (id) => !/^\s*(<script>)?\s*select\b/i.test(by("cases", id).oldScript),
      );
    modal(
      "<h2>执行 " +
        ids.length +
        " 个用例</h2><p>其中 " +
        writes.length +
        ' 条为写入或操作类型待确认。未就绪用例会跳过。</p><div class="subtle">两库独立提交。高风险写入仍须逐条确认。回滚无法撤销外部副作用。</div>' +
        select(
          "batchMode",
          "本次执行方式",
          '<option value="read">仅查询</option><option value="rollback">查询 + 写入后回滚</option><option value="commit">查询 + 真实提交</option>',
        ) +
        btn("确认执行", "doBatch", "primary"),
    );
  },
  doBatch: () => {
    let mode = v("batchMode");
    if (mode === "commit" && !confirm("确定向两个测试库提交真实变更？")) return;
    return launch({
      type: "执行",
      ids: selectedCases(),
      commit: mode === "commit",
      confirmWrite: mode !== "read",
    });
  },
  code: (id) => displayCode(by("cases", id)),
  previewScan: (id) => displayCode(scanResult[+id]),
  runDetail: async (id) => detail(await api("record", { id })),
  align: async () => {
    const previous = currentResult;
    const next = await api("align", { id: previous.id, keys: v("keys") });
    if (previous !== currentResult || !$("comparison")) return;
    aligned = next;
    $("comparison").innerHTML = compareTable();
  },
  rf: () => {
    runSearch = v("runSearch");
    runFilter = v("runBatch");
    runIds.clear();
    rpg = 0;
    render();
  },
  showBatch: (id) => {
    runFilter = id;
    runSearch = "";
    rpg = 0;
    runIds.clear();
    go("runs");
  },
  rename: () => {
    let b = by("batches", v("runBatch"));
    if (!b.id) throw Error("先选择批次");
    modal(
      field("bName", "批次名称", b.name) +
        area("bNote", "备注", b.note) +
        btn("保存", "editBatch:" + b.id, "primary"),
    );
  },
  editBatch: async (id) => {
    S = await api("batchName", { id, name: v("bName"), note: v("bNote") });
    close();
    render();
  },
  allRuns: () => checks(runRows(), runIds),
  pageRuns: () => checks(runRows().slice(25 * rpg, 25 * rpg + 25), runIds),
  noRuns: () => checks([], runIds, true),
  presetSave: async () => {
    let scope = v("scope");
    if (!scope) throw Error("选择范围");
    let params = parseExact(v("defaults"));
    if (!params || Array.isArray(params) || typeof params !== "object")
      throw Error("请输入 JSON 对象");
    await save("presets", {
      id: S.presets.find((p) => p.scope === scope)?.id || "",
      scope,
      params,
    });
  },
  mcpToggle: () => editMcp({ enabled: !mcp.enabled }),
  rotate: () =>
    confirm("令牌更换后旧客户端需重新配置。确定？") &&
    editMcp({ rotate: true }),
  resetRules: () => editMcp({ reset: true }),
  mcpSave: () =>
    editMcp({
      guide: v("guide"),
      rules: Object.fromEntries(
        Object.keys(mcp.rules).map((k) => [k, v("tool-" + k)]),
      ),
    }),
  mcpCopy: async () => {
    await navigator.clipboard.writeText(
      j({
        mcpServers: {
          "migration-tester": {
            type: "http",
            url: location.origin + "/mcp",
            headers: { Authorization: "Bearer " + mcp.token },
          },
        },
      }),
    );
    note("已复制含访问令牌的本机配置，请勿外传。");
  },
};
document.addEventListener("change", (e) => {
  let t = e.target;
  if (t.classList.contains("pick") || t.classList.contains("mark")) {
    let set = t.classList.contains("pick") ? selected : runIds;
    if (t.checked) set.add(t.value);
    else set.delete(t.value);
    updateCount();
  }
  if (t.id === "scope")
    $("defaults").value = j(
      S.presets.find((x) => x.scope === t.value)?.params || {},
    );
  if (t.id === "cap") {
    cap = Math.min(10, Math.max(1, parseInt(t.value) || 3));
    t.value = cap;
  }
  if (t.id === "onlyRows") $("comparison").innerHTML = compareTable();
  if (t.id === "runBatch") v2Ops.rf();
  if (["caseService", "caseFilter"].includes(t.id)) v2Ops.filter();
  if (t.classList.contains("diffOnly") || t.classList.contains("diffWS")) {
    let box = t.closest(".codeview"),
      pair = box.querySelector(".pair");
    pair.innerHTML = paint(
      pair.dataset.left,
      pair.dataset.right,
      box.querySelector(".diffOnly").checked,
      box.querySelector(".diffWS").checked,
    );
  }
});
document.addEventListener("click", (e) => {
  let t = e.target.closest("[data-action]"),
    box = t?.closest(".codeview");
  if (!box) return;
  let [op, val] = t.dataset.action.split(":"),
    pair = box.querySelector(".pair");
  if (op === "layout") pair.classList.toggle("stacked", val === "stack");
  if (op === "copyDiff")
    navigator.clipboard.writeText(
      val === "0" ? pair.dataset.left : pair.dataset.right,
    );
  if (op === "jump") {
    let marks = pair.querySelectorAll("mark");
    if (marks.length) {
      let ix =
        (((Number(pair.dataset.index ?? -1) + Number(val)) % marks.length) +
          marks.length) %
        marks.length;
      pair.dataset.index = ix;
      marks[ix].scrollIntoView({ block: "center" });
      marks[ix].animate(
        [{ outline: "3px solid #ffac22" }, { outline: "none" }],
        950,
      );
    }
  }
});
document.addEventListener(
  "scroll",
  (e) => {
    let t = e.target;
    if (t.tagName === "PRE" && t.closest(".pair:not(.stacked)"))
      for (let el of t.closest(".pair").querySelectorAll("pre"))
        if (el !== t && Math.abs(t.scrollTop - el.scrollTop) > 2)
          el.scrollTop = t.scrollTop;
  },
  true,
);
work(refresh);
