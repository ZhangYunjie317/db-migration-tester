package com.dbmigration.tester.mcp;

import static com.dbmigration.tester.util.JsonUtil.jo;
import static com.dbmigration.tester.util.JsonUtil.require;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.util.AbstractMap;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * MCP Smart-Compact 工具目录、协议版本协商、Resources / Prompts 与 128k Token 量化统计支撑类：
 * - 21 个核心现代工具收口暴露 + 5 个历史旧入口通过 {@link #LEGACY_TOOL_ALIASES} 零破坏保留
 * - 绝不使用黑盒短标签：每工具保留 12~28 字清晰契约描述，高踩坑参数保留极短微提示与合法子结构
 * - {@code query_test_data.args/targetArgs} 严格使用 {@code items.anyOf} 标准标量联合 Schema（无空 items / 无数组型 type）
 * - {@code annotations} 无论 compact 与否均显式完整输出，绝不触发规范默认 {@code destructiveHint: true}
 */
public final class McpCatalogSupport {

  public static final String DEFAULT_PROTOCOL_VERSION = "2025-03-26";

  public static final List<String> SUPPORTED_PROTOCOL_VERSIONS =
      Collections.unmodifiableList(
          Arrays.asList("2024-11-05", "2025-03-26", "2025-06-18", "2025-11-25"));

  public static final String INSTRUCTIONS_SUFFIX =
      "遵循nextHint；参数原位写回caseId(draftId同号)；不重复失败调用，不绕过MCP调REST。";

  public static final String DEFAULT_GUIDE =
      "128k高效工作流："
          + "1)扫改: list_services→list_git_commits→scan_sql_changes(waitSeconds=10,autoImport=true)→manage_task(waitSeconds)；"
          + "2)排障: analyze_failed_cases(view=clusters)聚因→get_case_detail(sqlView=diff,metaMode=referenced)一步诊断→render_and_explain_sql查渲染/计划/兼容参数；"
          + "3)取参执行: 无参直调run_select_tests，静态常量用values._constants；generate_test_parameters(≤20,onlyNonPass=true)或query_test_data探数，"
          + "已知参数调validate_test_parameters(runImmediately=true,items≤20)，>20条用start_batch_task；"
          + "4)改写与DML: compare_ad_hoc_sql(saveMode=onPass,recordRunOnPass=true)一轮验改回写记账，run_dml_rollback(0提交,强校验WHERE)实测DML，正式写库调create_dml_task转网页审核。";

  public static final List<String> ALLOWED_REPORT_FORMATS =
      Collections.unmodifiableList(Arrays.asList("xlsx", "html", "pdf", "json"));

  public static final Map<String, String> LEGACY_TOOL_ALIASES;
  public static final Map<String, String> DEFAULT_TOOL_DESCRIPTIONS;
  public static final List<String> CORE_TOOL_NAMES;

  private static final int DEFAULT_PAGE_LIMIT = 20;
  private static final int MAX_PAGE_LIMIT = 50;
  private static final int DEFAULT_GIT_COMMIT_LIMIT = 10;
  private static final int MAX_GIT_COMMIT_LIMIT = 50;
  private static final int DEFAULT_SCAN_WAIT_SECONDS = 5;
  private static final int MAX_SCAN_WAIT_SECONDS = 25;
  private static final int CONTEXT_WINDOW_128K = 128000;

  private static final Pattern PROTOCOL_DATE_PATTERN = Pattern.compile("^\\d{4}-\\d{2}-\\d{2}$");

  private static final String WORKFLOW_GUIDE_MD =
      "# DB Migration Tester MCP 128k 排障速查\n\n"
          + "## 1. 参数类型与静态常量 (`values` / `params` / `args`)\n"
          + "- 日期: `{\"$type\":\"date\",\"value\":\"2026-01-15\"}`\n"
          + "- 时间戳: `{\"$type\":\"timestamp\",\"value\":\"2026-01-15 10:30:00\"}`\n"
          + "- 高精度数值: `{\"$type\":\"decimal\",\"value\":\"123456789012345678.90\"}`\n"
          + "- 长整型/整型: `{\"$type\":\"long\",\"value\":\"9007199254740993\"}` / `int`\n"
          + "- 字节流(Base64): `{\"$type\":\"bytes\",\"value\":\"AQID\"}`\n"
          + "- MyBatis 静态常量 (`@pkg.Cls@FIELD`): 传 `values._constants: {\"pkg.Cls@FIELD\": \"VAL\"}`\n\n"
          + "## 2. `compareOptions` 五大归一化键\n"
          + "- `emptyStringAsNull` (boolean): Oracle 空串 `''` 与 GaussDB `NULL` 等价\n"
          + "- `ignoreMidnightTime` (boolean): `YYYY-MM-DD` 与 `YYYY-MM-DD 00:00:00` 等价\n"
          + "- `numericTolerance` (string): 浮点/数值容差，如 `\"0.001\"`\n"
          + "- `ignoreColumns` (string[]): 忽略指定列名（大小写不敏感）\n"
          + "- `strictColumnNames` (boolean): 单列匿名表达式是否强制校验列名一致\n\n"
          + "## 3. 推荐 128k 排障闭环\n"
          + "1. 扫改: `list_services` → `list_git_commits` → `scan_sql_changes(waitSeconds=10, autoImport=true)` → `manage_task(action='wait', waitSeconds=15)`。\n"
          + "2. 聚因: `analyze_failed_cases(view='clusters')` 按根因聚类，定位高频同类错误。\n"
          + "3. 诊断: `get_case_detail(caseId=..., sqlView='diff', metaMode='referenced')` 一步获取差异补丁、关联列元数据与最近失败渲染 SQL。\n"
          + "4. 深入分析: `render_and_explain_sql(caseId=..., explain=true, includeCompatParams=true)` 查 MyBatis 渲染、只读执行计划与双库兼容参数。\n"
          + "5. 改写 SELECT: `compare_ad_hoc_sql(caseId=..., newScript=..., saveMode='onPass', recordRunOnPass=true)` 一轮完成验证、回写与记账。\n"
          + "6. 实测 DML: `run_dml_rollback(caseId=..., newScript=..., oldVerify=..., newVerify=..., saveOnPass=true)` 强制 0 提交回滚核验；正式写库调 `create_dml_task` 转网页人工审核。\n"
          + "7. 大批量 (>20 条): 使用 `start_batch_task` + `manage_task(action='wait', waitSeconds=15)`。\n";

  static {
    Map<String, String> aliases = new LinkedHashMap<String, String>();
    aliases.put("manage_scan_task", "manage_task");
    aliases.put("get_scan_results", "manage_task");
    aliases.put("import_scan_cases", "manage_task");
    aliases.put("sample_test_data", "generate_test_parameters");
    aliases.put("update_test_cases", "validate_test_parameters");
    LEGACY_TOOL_ALIASES = Collections.unmodifiableMap(aliases);

    Map<String, String> desc = new LinkedHashMap<String, String>();
    // 21 Core Modern Tools (12~28 chars clear contract descriptions)
    desc.put("list_services", "分页查服务名、仓库路径与双库数据源ID");
    desc.put("list_git_commits", "查服务最近Git提交(含parent,可选分支)");
    desc.put("scan_sql_changes", "扫Git提交SQL变更,可等待并自动导入");
    desc.put("manage_task", "统一管扫描与批任务(查/等/日志/停/续/导)");
    desc.put("start_batch_task", "启动>20条用例异步批量执行或取参任务");
    desc.put("list_batches", "分页查执行批次ID、名称、备注与时间");
    desc.put("get_pending_cases", "分页查待补参或全部用例(支持compact)");
    desc.put("get_case_detail", "查用例诊断包(默认diff与关联表元数据)");
    desc.put("get_table_metadata", "查双端或单端表结构差异(支持仅不兼容)");
    desc.put("generate_test_parameters", "并发采样并验证用例参数(≤20,支持dryRun)");
    desc.put("validate_test_parameters", "双库验参保存或即测(支持items≤20/草稿)");
    desc.put("run_select_tests", "并发执行就绪SELECT(≤20,支持归一化选项)");
    desc.put("compare_ad_hoc_sql", "双库沙箱比对改写SELECT(支持通过回写记账)");
    desc.put("render_and_explain_sql", "只读诊断:MyBatis渲染、EXPLAIN与兼容参数");
    desc.put("run_dml_rollback", "双库0提交回滚实测DML(支持临时改写/回写)");
    desc.put("create_dml_task", "登记DML写入申请并转交网页人工审核");
    desc.put("mark_case_status", "批量标记用例状态与依据(最多100条)");
    desc.put("get_test_results", "分页查执行历史摘要(支持仅失败/汇总)");
    desc.put("analyze_failed_cases", "失败与差异根因聚类分析(默认按用例最新)");
    desc.put("query_test_data", "只读查源库或目标库数据(SELECT/WITH)");
    desc.put("export_test_report", "导出测试报告(支持xlsx/html/pdf/json)");

    CORE_TOOL_NAMES = Collections.unmodifiableList(Arrays.asList(desc.keySet().toArray(new String[0])));

    // 5 Legacy Tools (retained for zero-breaking calls & full catalog view)
    desc.put("manage_scan_task", "[旧入口]管扫描任务(推荐manage_task)");
    desc.put("get_scan_results", "[旧入口]分页查扫描候选SQL(推荐manage_task action=scan_results)");
    desc.put("import_scan_cases", "[旧入口]导入扫描结果(推荐manage_task action=import_cases)");
    desc.put("sample_test_data", "[旧入口]只读采样候选参数(推荐generate_test_parameters dryRun=true)");
    desc.put("update_test_cases", "[旧入口]原位保存草稿(推荐validate_test_parameters validate=false)");

    DEFAULT_TOOL_DESCRIPTIONS = Collections.unmodifiableMap(desc);
  }

  private McpCatalogSupport() {}

  /**
   * 协商 MCP 协议版本：命中支持列表原样返回，否则向下取不高于请求版本的最高支持版本，兜底 {@code "2025-03-26"}。
   */
  public static String negotiateProtocolVersion(String requested) {
    if (requested == null || requested.trim().isEmpty()) {
      return DEFAULT_PROTOCOL_VERSION;
    }
    String req = requested.trim();
    if (SUPPORTED_PROTOCOL_VERSIONS.contains(req)) {
      return req;
    }
    if (PROTOCOL_DATE_PATTERN.matcher(req).matches()) {
      String best = null;
      for (String supported : SUPPORTED_PROTOCOL_VERSIONS) {
        if (supported.compareTo(req) <= 0) {
          best = supported;
        }
      }
      if (best != null) {
        return best;
      }
    }
    return DEFAULT_PROTOCOL_VERSION;
  }

  public static boolean isToolEffectivelyDisabled(String toolName, Set<String> disabledTools) {
    if (disabledTools == null || disabledTools.isEmpty() || toolName == null) {
      return false;
    }
    if (disabledTools.contains(toolName)) {
      return true;
    }
    String aliasTarget = LEGACY_TOOL_ALIASES.get(toolName);
    return aliasTarget != null && disabledTools.contains(aliasTarget);
  }

  /**
   * 构造暴露给 MCP {@code tools/list} 的工具目录数组：
   * - {@code compact=true} 仅暴露 21 个核心工具（扣除 {@code disabledTools}），隐藏 5 个旧入口；
   * - {@code compact=false} 暴露全部工具（扣除 {@code disabledTools} 及其受核心禁用传播影响的旧入口）并附完整参数描述。
   */
  public static JsonArray buildToolsCatalog(
      Map<String, String> customRules, Set<String> disabledTools, boolean compact) {
    JsonArray list = new JsonArray();
    Set<String> disabled =
        disabledTools == null ? Collections.<String>emptySet() : disabledTools;

    if (!isToolEffectivelyDisabled("list_services", disabled)) {
      list.add(
          toolDef(
              "list_services",
              resolveDesc(customRules, "list_services"),
              propsOf(
                  prop("keyword", "string", "按服务或项目名过滤", compact),
                  propInt("limit", "返回条数(默认20,最大50)", DEFAULT_PAGE_LIMIT, MAX_PAGE_LIMIT, compact),
                  propOffset("offset", "分页偏移量(默认0)", compact)),
              Collections.<String>emptyList(),
              true,
              false,
              true));
    }

    if (!disabled.contains("list_git_commits")) {
      list.add(
          toolDef(
              "list_git_commits",
              resolveDesc(customRules, "list_git_commits"),
              propsOf(
                  prop("service", "string", "微服务名", compact),
                  prop("ref", "string", "分支或Tag(可选)", compact),
                  propInt(
                      "limit",
                      "返回提交数(默认10,最大50)",
                      DEFAULT_GIT_COMMIT_LIMIT,
                      MAX_GIT_COMMIT_LIMIT,
                      compact),
                  propOffset("offset", "提交列表偏移量(默认0)", compact),
                  propBool("includeBranches", "是否附带分支/Tag列表(默认false)", compact)),
              Collections.singletonList("service"),
              true,
              false,
              true));
    }

    if (!disabled.contains("scan_sql_changes")) {
      list.add(
          toolDef(
              "scan_sql_changes",
              resolveDesc(customRules, "scan_sql_changes"),
              propsOf(
                  prop("service", "string", "微服务名", compact),
                  prop("before", "string", "变更前版本(SHA/分支/Tag/HEAD~1)", compact),
                  prop("after", "string", "变更后版本(SHA/分支/Tag/HEAD~1)", compact),
                  propBool("deep", "是否深度分析Java调用链", compact),
                  propInt(
                      "waitSeconds",
                      "事件驱动等待秒数(0-25,默认5)",
                      DEFAULT_SCAN_WAIT_SECONDS,
                      0,
                      MAX_SCAN_WAIT_SECONDS,
                      compact),
                  propBool("autoImport", "完成后自动导入候选SQL(≤50)", compact)),
              Arrays.asList("service", "before", "after"),
              false,
              false,
              false));
    }

    if (!disabled.contains("manage_task")) {
      list.add(
          toolDef(
              "manage_task",
              resolveDesc(customRules, "manage_task"),
              propsOf(
                  prop("taskId", "string", "任务ID(兼容scanId;action=list可省)", compact),
                  propEnumKeepDesc(
                      "action",
                      "任务操作(scan_results/import_cases替旧入口)",
                      Arrays.asList(
                          "status",
                          "wait",
                          "logs",
                          "stop",
                          "resume",
                          "list",
                          "scan_results",
                          "import_cases")),
                  propInt("waitSeconds", "等待完成秒数(0-25)", 0, 0, MAX_SCAN_WAIT_SECONDS, compact),
                  propOffset("logCursor", "增量日志游标(action=logs)", compact),
                  prop("type", "string", "类型过滤(action=list:scan/exec/param)", compact),
                  prop("keyword", "string", "关键字(action=scan_results)", compact),
                  propStrArray("ids", "导入结果ID列表(action=import_cases)", compact),
                  propBool("autoImport", "扫描完成后自动导入≤50条", compact),
                  propInt("limit", "返回或导入上限(≤50)", DEFAULT_PAGE_LIMIT, MAX_PAGE_LIMIT, compact),
                  propOffset("offset", "翻页或分批导入偏移量", compact)),
              Collections.singletonList("action"),
              false,
              false,
              false));
    }

    if (!disabled.contains("start_batch_task")) {
      list.add(
          toolDef(
              "start_batch_task",
              resolveDesc(customRules, "start_batch_task"),
              propsOf(
                  propEnumKeepDesc("type", "exec(执行)|param(取参)", Arrays.asList("exec", "param")),
                  propStrArray("caseIds", "用例ID列表(支持>20,最多500)", compact),
                  prop("batchName", "string", "可选批次名称", compact),
                  prop("note", "string", "可选批次备注", compact),
                  propBool("autoSample", "exec时对缺参用例自动采样", compact),
                  propCompareOptions(compact)),
              Arrays.asList("type", "caseIds"),
              false,
              false,
              false));
    }

    if (!disabled.contains("list_batches")) {
      list.add(
          toolDef(
              "list_batches",
              resolveDesc(customRules, "list_batches"),
              propsOf(
                  prop("keyword", "string", "按批次名或备注过滤", compact),
                  propInt("limit", "返回条数(默认20,最大50)", DEFAULT_PAGE_LIMIT, MAX_PAGE_LIMIT, compact),
                  propOffset("offset", "分页偏移量(默认0)", compact)),
              Collections.<String>emptyList(),
              true,
              false,
              true));
    }

    if (!disabled.contains("get_pending_cases")) {
      list.add(
          toolDef(
              "get_pending_cases",
              resolveDesc(customRules, "get_pending_cases"),
              propsOf(
                  prop("service", "string", "微服务名片段", compact),
                  propEnum(
                      "scope",
                      "pending|ai|all|ready|excluded",
                      Arrays.asList("pending", "ai", "all", "ready", "excluded"),
                      compact),
                  prop("status", "string", "状态关键字", compact),
                  prop("keyword", "string", "名称或路径关键字", compact),
                  propEnum(
                      "kind",
                      "SQL类型过滤",
                      Arrays.asList("SELECT", "DML", "INSERT", "UPDATE", "DELETE", "MERGE"),
                      compact),
                  propBool("hasParams", "是否已配置参数过滤", compact),
                  propEnum(
                      "format",
                      "compact列式(省60%Token)|objects对象数组",
                      Arrays.asList("compact", "objects"),
                      compact),
                  propInt("limit", "返回条数(默认20,最大50)", DEFAULT_PAGE_LIMIT, MAX_PAGE_LIMIT, compact),
                  propOffset("offset", "分页偏移量(默认0)", compact)),
              Collections.<String>emptyList(),
              true,
              false,
              true));
    }

    if (!disabled.contains("get_case_detail")) {
      list.add(
          toolDef(
              "get_case_detail",
              resolveDesc(customRules, "get_case_detail"),
              propsOf(
                  prop("caseId", "string", "用例ID(或用service+keyword定位)", compact),
                  prop("service", "string", "微服务名(配合keyword定位)", compact),
                  prop("keyword", "string", "用例名或路径关键字", compact),
                  propEnumKeepDesc(
                      "sqlView",
                      "默认diff",
                      Arrays.asList("diff", "full", "old", "new", "none")),
                  propEnumKeepDesc(
                      "metaMode",
                      "默认referenced",
                      Arrays.asList("referenced", "diff", "none")),
                  propBoolDefaultTrue("includeMeta", "附带关联表元数据(默认true,false跳过)", compact),
                  propBool("refreshMeta", "穿透缓存刷新元数据", compact),
                  propBool("includeAttempts", "是否返回历史采样尝试(默认false)", compact),
                  propBool("includeReviewHistory", "是否返回审核历史(默认false)", compact),
                  propInt("maxSqlChars", "单侧SQL最大字符数", 3000, 300, 8000, compact)),
              Collections.<String>emptyList(),
              true,
              false,
              true));
    }

    if (!disabled.contains("get_table_metadata")) {
      list.add(
          toolDef(
              "get_table_metadata",
              resolveDesc(customRules, "get_table_metadata"),
              propsOf(
                  prop("caseId", "string", "用例ID(可查同源额外表)", compact),
                  prop("service", "string", "微服务名(自动解析双库ID)", compact),
                  prop("sourceId", "string", "源数据源ID(支持单库)", compact),
                  prop("targetId", "string", "目标数据源ID(支持单库)", compact),
                  prop("table", "string", "单表名(支持SCHEMA.TABLE)", compact),
                  propStrArray("tables", "多表名列表(≤5)", compact),
                  propEnum(
                      "mode",
                      "diff|referenced|full",
                      Arrays.asList("diff", "referenced", "full"),
                      compact),
                  propBoolDefaultTrue("onlyIncompatible", "仅展示不兼容/缩窄差异(默认true)", compact),
                  propBool("includeComments", "是否包含列注释", compact),
                  propBool("refresh", "强制穿透缓存刷新", compact)),
              Collections.<String>emptyList(),
              true,
              false,
              true));
    }

    if (!disabled.contains("generate_test_parameters")) {
      list.add(
          toolDef(
              "generate_test_parameters",
              resolveDesc(customRules, "generate_test_parameters"),
              propsOf(
                  prop("caseId", "string", "单个用例ID", compact),
                  propStrArray("caseIds", "批量用例ID列表(≤20)", compact),
                  propBool("dryRun", "为true仅只读采样不落盘", compact),
                  propBool("onlyNonPass", "批量时仅返回未就绪/失败项", compact)),
              Collections.<String>emptyList(),
              false,
              false,
              true));
    }

    if (!disabled.contains("validate_test_parameters")) {
      list.add(
          toolDef(
              "validate_test_parameters",
              resolveDesc(customRules, "validate_test_parameters"),
              propsOf(
                  prop("caseId", "string", "用例ID", compact),
                  propObjKeepDesc("values", "键值对象(支持{$type:'date|timestamp|decimal',value:'...'})"),
                  propBoolDefaultTrue("validate", "双库验证,false仅存草稿(默认true)", compact),
                  propBool("allowEmpty", "接受双空结果并保存(默认false)", compact),
                  propBoolDefaultTrue("saveDraft", "通过自动原位保存(默认true)", compact),
                  propBool("runImmediately", "通过顺手执行SELECT(默认false)", compact),
                  prop("expectedVersion", "string", "乐观锁版本号(updatedAt)", compact),
                  propCompareOptions(compact),
                  propObjArrayKeepDesc(
                      "items", "批量[{caseId,values,validate?,saveDraft?,runImmediately?}](≤20)"),
                  propBool("onlyNonPass", "批量时仅返回未通过项", compact)),
              Collections.<String>emptyList(),
              false,
              false,
              false));
    }

    if (!disabled.contains("run_select_tests")) {
      list.add(
          toolDef(
              "run_select_tests",
              resolveDesc(customRules, "run_select_tests"),
              propsOf(
                  prop("caseId", "string", "已就绪SELECT用例ID", compact),
                  propStrArray("caseIds", "批量SELECT用例ID列表(≤20)", compact),
                  prop("keys", "string", "行对齐主键列名(逗号分隔)", compact),
                  propBool("onlyNonPass", "批量时仅返回非通过项", compact),
                  propCompareOptions(compact)),
              Collections.<String>emptyList(),
              false,
              false,
              false));
    }

    if (!disabled.contains("compare_ad_hoc_sql")) {
      list.add(
          toolDef(
              "compare_ad_hoc_sql",
              resolveDesc(customRules, "compare_ad_hoc_sql"),
              propsOf(
                  prop("caseId", "string", "可选,复用源/目标/oldScript/params", compact),
                  prop("service", "string", "微服务名(自动解析双库ID)", compact),
                  prop("sourceId", "string", "源数据源ID", compact),
                  prop("targetId", "string", "目标数据源ID", compact),
                  prop("oldScript", "string", "源端SELECT脚本", compact),
                  prop("newScript", "string", "目标端改写SELECT脚本", compact),
                  propObjKeepDesc("params", "键值对象(兼容values;支持$type)"),
                  prop("keys", "string", "行对齐主键列名", compact),
                  propCompareOptions(compact),
                  propEnumKeepDesc(
                      "saveMode",
                      "onPass通过自动回写",
                      Arrays.asList("none", "onPass", "force")),
                  propBool("recordRunOnPass", "通过时直接落库runs免重跑", compact),
                  prop("expectedVersion", "string", "乐观锁版本号(updatedAt)", compact),
                  propBool("includeRenderedSql", "成功时也返回渲染后SQL", compact)),
              Collections.<String>emptyList(),
              false,
              false,
              false));
    }

    if (!disabled.contains("render_and_explain_sql")) {
      list.add(
          toolDef(
              "render_and_explain_sql",
              resolveDesc(customRules, "render_and_explain_sql"),
              propsOf(
                  prop("caseId", "string", "用例ID(可选)", compact),
                  prop("service", "string", "微服务名(自动解析双库ID)", compact),
                  prop("sourceId", "string", "源数据源ID", compact),
                  prop("targetId", "string", "目标数据源ID", compact),
                  prop("oldScript", "string", "源端SQL/MyBatis脚本", compact),
                  prop("newScript", "string", "目标端SQL/MyBatis脚本", compact),
                  prop("sql", "string", "单脚本快捷入参", compact),
                  propObjKeepDesc("params", "键值对象(兼容values;支持$type)"),
                  propBool("explain", "只读EXPLAIN(严禁ANALYZE)", compact),
                  propEnum(
                      "side", "both|source|target", Arrays.asList("both", "source", "target"), compact),
                  propBool("includeCompatParams", "探查Oracle NLS与Gauss兼容参数", compact)),
              Collections.<String>emptyList(),
              true,
              false,
              true));
    }

    if (!disabled.contains("run_dml_rollback")) {
      list.add(
          toolDef(
              "run_dml_rollback",
              resolveDesc(customRules, "run_dml_rollback"),
              propsOf(
                  prop("caseId", "string", "DML用例ID", compact),
                  propStrArray("caseIds", "批量DML用例ID列表(≤10)", compact),
                  propObjKeepDesc("values", "临时覆盖参数(支持$type)"),
                  prop("oldScript", "string", "临时覆盖源端DML脚本", compact),
                  prop("newScript", "string", "临时覆盖目标端DML脚本", compact),
                  prop("oldVerify", "string", "自定义源端核验SELECT", compact),
                  prop("newVerify", "string", "自定义目标端核验SELECT", compact),
                  prop("keys", "string", "受影响行对齐键(留空自动推主键)", compact),
                  propBool("saveOnPass", "回滚通过自动回写newScript/核验SQL", compact),
                  prop("expectedVersion", "string", "乐观锁版本号(updatedAt)", compact),
                  propBool("onlyNonPass", "批量时仅返回非通过项", compact),
                  propCompareOptions(compact)),
              Collections.<String>emptyList(),
              false,
              false,
              false));
    }

    if (!disabled.contains("create_dml_task")) {
      list.add(
          toolDef(
              "create_dml_task",
              resolveDesc(customRules, "create_dml_task"),
              propsOf(
                  prop("caseId", "string", "增删改用例ID", compact),
                  propObjKeepDesc("values", "可选参数草稿(支持$type)")),
              Collections.singletonList("caseId"),
              false,
              false,
              true));
    }

    if (!disabled.contains("mark_case_status")) {
      list.add(
          toolDef(
              "mark_case_status",
              resolveDesc(customRules, "mark_case_status"),
              propsOf(
                  prop("caseId", "string", "单个用例ID", compact),
                  propStrArray("caseIds", "批量用例ID列表(≤100)", compact),
                  propEnum(
                      "decision",
                      "处理状态",
                      Arrays.asList("待 DevAgent 检查", "已忽略", "原 SQL 异常", "业务未使用", "恢复"),
                      compact),
                  prop("note", "string", "处理依据", compact)),
              Arrays.asList("decision", "note"),
              false,
              false,
              false));
    }

    if (!disabled.contains("get_test_results")) {
      list.add(
          toolDef(
              "get_test_results",
              resolveDesc(customRules, "get_test_results"),
              propsOf(
                  prop("caseId", "string", "按用例ID过滤", compact),
                  prop("batchId", "string", "按批次ID过滤", compact),
                  prop("service", "string", "按微服务名过滤", compact),
                  prop("status", "string", "按执行状态过滤", compact),
                  propBool("onlyFailed", "仅返回未通过记录", compact),
                  propBool("summaryOnly", "仅返回状态计数汇总", compact),
                  propInt("limit", "返回条数(默认20,最大50)", DEFAULT_PAGE_LIMIT, MAX_PAGE_LIMIT, compact),
                  propOffset("offset", "分页偏移量(默认0)", compact)),
              Collections.<String>emptyList(),
              true,
              false,
              true));
    }

    if (!disabled.contains("analyze_failed_cases")) {
      list.add(
          toolDef(
              "analyze_failed_cases",
              resolveDesc(customRules, "analyze_failed_cases"),
              propsOf(
                  prop("caseId", "string", "按用例ID过滤", compact),
                  prop("service", "string", "按微服务名过滤", compact),
                  prop("batchId", "string", "按批次ID过滤", compact),
                  propBoolDefaultTrue("latestPerCase", "每用例仅看最新执行(默认true)", compact),
                  propEnumKeepDesc(
                      "view", "默认clusters聚因", Arrays.asList("clusters", "items")),
                  prop("category", "string", "按归类过滤", compact),
                  prop("errorCode", "string", "按错误码过滤(如ORA-00942)", compact),
                  prop("failedSide", "string", "按失败侧过滤(Oracle/GaussDB)", compact),
                  prop("table", "string", "按涉及表名过滤", compact),
                  prop("keyword", "string", "按报错/用例名关键字过滤", compact),
                  propBool("summaryOnly", "仅返回分类与聚类统计", compact),
                  propInt("limit", "返回簇或明细条数(默认20,最大50)", DEFAULT_PAGE_LIMIT, MAX_PAGE_LIMIT, compact),
                  propOffset("offset", "分页偏移量(默认0)", compact)),
              Collections.<String>emptyList(),
              true,
              false,
              true));
    }

    if (!disabled.contains("query_test_data")) {
      list.add(
          toolDef(
              "query_test_data",
              resolveDesc(customRules, "query_test_data"),
              propsOf(
                  prop("caseId", "string", "用例ID(与service/sourceId任选一)", compact),
                  prop("service", "string", "微服务名(自动解析双库ID)", compact),
                  prop("sourceId", "string", "源数据源ID", compact),
                  prop("targetId", "string", "目标数据源ID(side=both可选)", compact),
                  propEnum(
                      "side", "source|target|both", Arrays.asList("source", "target", "both"), compact),
                  prop("sql", "string", "只读SELECT或WITH...SELECT语句", compact),
                  propAnyOfScalarArray("args", "?位置标量参数"),
                  prop("targetSql", "string", "目标库SQL(side=both可选)", compact),
                  propAnyOfScalarArray("targetArgs", "目标库?位置参数"),
                  propEnum(
                      "format",
                      "compact二维数组|objects对象数组",
                      Arrays.asList("compact", "objects"),
                      compact),
                  propInt("limit", "最多返回行数(默认20,最大200)", McpProbe.DEFAULT_LIMIT, McpProbe.MAX_LIMIT, compact),
                  propInt(
                      "maxCellChars",
                      "单格最大字符数(64-4096,默认512)",
                      McpProbe.DEFAULT_MAX_CELL_CHARS,
                      McpProbe.MIN_CELL_CHARS,
                      McpProbe.MAX_CELL_CHARS,
                      compact)),
              Collections.singletonList("sql"),
              true,
              false,
              true));
    }

    if (!disabled.contains("export_test_report")) {
      list.add(
          toolDef(
              "export_test_report",
              resolveDesc(customRules, "export_test_report"),
              propsOf(
                  propStrArray("ids", "要导出的执行记录ID列表", compact),
                  propEnum("format", "报告导出格式", ALLOWED_REPORT_FORMATS, compact)),
              Arrays.asList("ids", "format"),
              false,
              false,
              false));
    }

    // Legacy tools are hidden in Smart-Compact mode but exposed in full mode (unless disabled directly or via core target)
    if (!compact) {
      if (!isToolEffectivelyDisabled("manage_scan_task", disabled)) {
        list.add(
            toolDef(
                "manage_scan_task",
                resolveDesc(customRules, "manage_scan_task"),
                propsOf(
                    prop("taskId", "string", "扫描任务ID", false),
                    propEnum(
                        "action",
                        "操作：查状态/停止/续扫",
                        Arrays.asList("status", "stop", "resume"),
                        false)),
                Arrays.asList("taskId", "action"),
                false,
                false,
                true));
      }
      if (!isToolEffectivelyDisabled("get_scan_results", disabled)) {
        list.add(
            toolDef(
                "get_scan_results",
                resolveDesc(customRules, "get_scan_results"),
                propsOf(
                    prop("taskId", "string", "扫描任务ID", false),
                    prop("keyword", "string", "按名称或路径过滤", false),
                    propInt("limit", "返回条数(默认20,最大50)", DEFAULT_PAGE_LIMIT, MAX_PAGE_LIMIT, false),
                    propOffset("offset", "分页偏移量(默认0)", false)),
                Collections.singletonList("taskId"),
                true,
                false,
                true));
      }
      if (!isToolEffectivelyDisabled("import_scan_cases", disabled)) {
        list.add(
            toolDef(
                "import_scan_cases",
                resolveDesc(customRules, "import_scan_cases"),
                propsOf(
                    prop("scanId", "string", "扫描任务ID", false),
                    propStrArray("ids", "要导入的结果ID列表", false),
                    propInt("limit", "未传ids时的导入上限", DEFAULT_PAGE_LIMIT, MAX_PAGE_LIMIT, false),
                    propOffset("offset", "分批导入偏移量", false)),
                Collections.singletonList("scanId"),
                false,
                false,
                true));
      }
      if (!isToolEffectivelyDisabled("sample_test_data", disabled)) {
        list.add(
            toolDef(
                "sample_test_data",
                resolveDesc(customRules, "sample_test_data"),
                propsOf(prop("caseId", "string", "已保存查询用例ID", false)),
                Collections.singletonList("caseId"),
                true,
                false,
                true));
      }
      if (!isToolEffectivelyDisabled("update_test_cases", disabled)) {
        list.add(
            toolDef(
                "update_test_cases",
                resolveDesc(customRules, "update_test_cases"),
                propsOf(
                    prop("caseId", "string", "用例ID", false),
                    propObjKeepDesc("values", "参数键值对JSON对象"),
                    propBool("validate", "保存同时双库只读验证", false),
                    prop("expectedVersion", "string", "乐观锁版本号(updatedAt)", false)),
                Arrays.asList("caseId", "values"),
                false,
                false,
                true));
      }
    }

    return list;
  }

  /**
   * 构造与前端 {@code McpPage.jsx} 完全匹配的有效目录预览：
   * {@code toolName -> {description, visible, disabled, legacy, compactChars, fullChars, inputSchema, annotations}}。
   */
  public static JsonObject buildEffectiveCatalogPreview(
      Map<String, String> customRules, Set<String> disabledTools, boolean compact) {
    Set<String> disabled =
        disabledTools == null ? Collections.<String>emptySet() : disabledTools;
    Map<String, JsonObject> compactMap =
        indexToolsByName(buildToolsCatalog(customRules, Collections.<String>emptySet(), true));
    Map<String, JsonObject> fullMap =
        indexToolsByName(buildToolsCatalog(customRules, Collections.<String>emptySet(), false));

    JsonObject preview = new JsonObject();
    for (String toolName : DEFAULT_TOOL_DESCRIPTIONS.keySet()) {
      JsonObject compactTool = compactMap.get(toolName);
      JsonObject fullTool = fullMap.get(toolName);
      boolean isDirectlyDisabled = disabled.contains(toolName);
      boolean isInheritedDisabled =
          !isDirectlyDisabled && isToolEffectivelyDisabled(toolName, disabled);
      boolean isDisabled = isDirectlyDisabled || isInheritedDisabled;
      boolean isLegacy = LEGACY_TOOL_ALIASES.containsKey(toolName);
      boolean isVisible = !isDisabled && (!compact || !isLegacy);

      JsonObject effectiveTool = (compact && compactTool != null) ? compactTool : fullTool;
      int compactChars =
          compactTool != null ? McpBudgetGuard.G_MCP.toJson(compactTool).length() : 0;
      int fullChars = fullTool != null ? McpBudgetGuard.G_MCP.toJson(fullTool).length() : 0;

      JsonObject entry = new JsonObject();
      entry.addProperty(
          "description",
          effectiveTool != null && effectiveTool.has("description")
              ? effectiveTool.get("description").getAsString()
              : resolveDesc(customRules, toolName));
      entry.addProperty("visible", isVisible);
      entry.addProperty("disabled", isDisabled);
      if (isInheritedDisabled) {
        entry.addProperty("disabledByCoreTool", LEGACY_TOOL_ALIASES.get(toolName));
      }
      entry.addProperty("legacy", isLegacy);
      entry.addProperty("compactChars", compactChars);
      entry.addProperty("fullChars", fullChars);
      if (effectiveTool != null && effectiveTool.has("inputSchema")) {
        entry.add("inputSchema", effectiveTool.get("inputSchema").deepCopy());
      }
      if (effectiveTool != null && effectiveTool.has("annotations")) {
        entry.add("annotations", effectiveTool.get("annotations").deepCopy());
      }
      preview.add(toolName, entry);
    }
    return preview;
  }

  /**
   * 使用 {@link McpBudgetGuard#estimateTokens(String)} 精准量化工具目录及常驻指令的字符与 Token 占用。
   */
  public static JsonObject computeCatalogStats(
      Map<String, String> customRules, Set<String> disabledTools, boolean compact, String guide) {
    JsonArray tools = buildToolsCatalog(customRules, disabledTools, compact);
    JsonObject wrapper = jo("tools", tools);
    String catalogJson = McpBudgetGuard.G_MCP.toJson(wrapper);
    int catalogChars = catalogJson.length();
    int approxTokens = McpBudgetGuard.estimateTokens(catalogJson);

    String safeGuide = guide == null ? "" : guide;
    int guideChars = safeGuide.length();
    int guideTokens = McpBudgetGuard.estimateTokens(safeGuide);
    int suffixChars = INSTRUCTIONS_SUFFIX.length();
    int suffixTokens = McpBudgetGuard.estimateTokens(INSTRUCTIONS_SUFFIX);

    int totalResidentChars = catalogChars + guideChars + suffixChars;
    int totalResidentTokens = approxTokens + guideTokens + suffixTokens;
    double pct128k =
        Math.round((totalResidentTokens * 10000.0d) / (double) CONTEXT_WINDOW_128K) / 100.0d;

    int explicitDisabledCount = 0;
    if (disabledTools != null) {
      for (String name : disabledTools) {
        if (DEFAULT_TOOL_DESCRIPTIONS.containsKey(name)) {
          explicitDisabledCount++;
        }
      }
    }

    int effectiveDisabledCount = 0;
    Iterable<String> activeToolUniverse =
        compact ? CORE_TOOL_NAMES : DEFAULT_TOOL_DESCRIPTIONS.keySet();
    for (String name : activeToolUniverse) {
      if (isToolEffectivelyDisabled(name, disabledTools)) {
        effectiveDisabledCount++;
      }
    }

    JsonObject out = new JsonObject();
    out.addProperty("exposedTools", tools.size());
    out.addProperty("totalTools", DEFAULT_TOOL_DESCRIPTIONS.size());
    out.addProperty("coreTools", CORE_TOOL_NAMES.size());
    out.addProperty("disabledCount", effectiveDisabledCount);
    out.addProperty("effectiveDisabledCount", effectiveDisabledCount);
    out.addProperty("explicitDisabledCount", explicitDisabledCount);
    out.addProperty("compact", compact);
    out.addProperty("catalogChars", catalogChars);
    out.addProperty("approxTokens", approxTokens);
    out.addProperty("guideChars", guideChars);
    out.addProperty("guideTokens", guideTokens);
    out.addProperty("instructionsSuffixChars", suffixChars);
    out.addProperty("instructionsSuffixTokens", suffixTokens);
    out.addProperty("totalResidentChars", totalResidentChars);
    out.addProperty("totalResidentTokens", totalResidentTokens);
    out.addProperty("pct128k", pct128k);
    return out;
  }

  // ---- MCP Resources & Prompts ----

  public static JsonObject buildResourcesList() {
    return buildResourcesList(Collections.<String>emptySet());
  }

  public static JsonObject buildResourcesList(Set<String> disabledTools) {
    JsonArray resources = new JsonArray();
    resources.add(
        jo(
            "uri", "dmt://guide/workflow",
            "name", "128k 迁移验证与排障速查指南",
            "description", "含 $type 参数语法、_constants、compareOptions 5 键、DML 回滚与排障闭环",
            "mimeType", "text/markdown"));
    if (!isToolEffectivelyDisabled("list_services", disabledTools)) {
      resources.add(
          jo(
              "uri", "dmt://services",
              "name", "微服务与双库数据源清单",
              "description", "实时返回所有微服务仓库路径与源/目标数据源 ID",
              "mimeType", "application/json"));
    }
    return jo("resources", resources);
  }

  public static JsonObject buildResourceTemplatesList() {
    return buildResourceTemplatesList(Collections.<String>emptySet());
  }

  public static JsonObject buildResourceTemplatesList(Set<String> disabledTools) {
    JsonArray templates = new JsonArray();
    if (!isToolEffectivelyDisabled("get_case_detail", disabledTools)) {
      templates.add(
          jo(
              "uriTemplate", "dmt://cases/{caseId}",
              "name", "单条 SQL 用例精简详情",
              "description", "按需读取指定 caseId 的双端差异、参数与最近运行摘要",
              "mimeType", "application/json"));
    }
    return jo("resourceTemplates", templates);
  }

  public static String buildWorkflowGuideResourceText() {
    return WORKFLOW_GUIDE_MD;
  }

  public static JsonObject buildPromptsList() {
    JsonArray prompts = new JsonArray();
    prompts.add(
        jo(
            "name",
            "triage-failed-cases",
            "description",
            "批量失败/差异用例根因聚类归因标准流程",
            "arguments",
            Arrays.asList(
                jo("name", "service", "description", "可选微服务名过滤", "required", false),
                jo("name", "batchId", "description", "可选执行批次 ID", "required", false))));
    prompts.add(
        jo(
            "name",
            "fix-sql-case",
            "description",
            "单条 SQL 差异或报错的 2 轮闭环修复流程",
            "arguments",
            Collections.singletonList(
                jo("name", "caseId", "description", "待修复用例 ID", "required", true))));
    prompts.add(
        jo(
            "name",
            "scan-and-verify-commit",
            "description",
            "从 Git 提交扫描到自动取参、双库验证与报告闭环",
            "arguments",
            Arrays.asList(
                jo("name", "service", "description", "微服务名", "required", true),
                jo("name", "before", "description", "变更前提交或分支", "required", false),
                jo("name", "after", "description", "变更后提交或分支", "required", false))));
    return jo("prompts", prompts);
  }

  public static JsonObject buildPromptResult(String name, JsonObject args) {
    JsonObject safeArgs = args == null ? new JsonObject() : args;
    if ("triage-failed-cases".equals(name)) {
      String service = optStr(safeArgs, "service");
      String batchId = optStr(safeArgs, "batchId");
      StringBuilder sb = new StringBuilder();
      sb.append("请按 128k 根因聚类流程排查失败与差异用例：\n");
      sb.append("1. 调用 `analyze_failed_cases`（默认 `latestPerCase=true, view='clusters'`");
      if (!service.isEmpty()) {
        sb.append(", service='").append(service).append("'");
      }
      if (!batchId.isEmpty()) {
        sb.append(", batchId='").append(batchId).append("'");
      }
      sb.append("），按影响数量降序查看 Top 根因簇。\n");
      sb.append(
          "2. 针对每个代表性根因簇，取 `sampleCaseIds[0]` 调用 `get_case_detail(caseId=..., sqlView='diff', metaMode='referenced')` 定位字段、类型或方言差异。\n");
      sb.append(
          "3. 若需核验 GaussDB 兼容模式或执行计划，调用 `render_and_explain_sql(caseId=..., explain=true, includeCompatParams=true)`。\n");
      sb.append(
          "4. 总结每类根因修复建议；对空串/NULL、午夜时间等归一化差异使用 `compareOptions` 复核后给出明确结论。");
      return wrapPromptMessage("批量失败聚类归因流程", sb.toString());
    }
    if ("fix-sql-case".equals(name)) {
      String caseId = optStr(safeArgs, "caseId");
      require(!caseId.isEmpty(), "Prompt fix-sql-case 缺少参数 caseId");
      String text =
          "请用 2 轮闭环修复用例 `"
              + caseId
              + "`：\n"
              + "1. 调用 `get_case_detail(caseId='"
              + caseId
              + "', sqlView='diff', metaMode='referenced')`，一次性读取差异补丁、关联列结构差异与最近失败渲染 SQL。\n"
              + "2. 如涉及执行报错/函数不兼容/隐式类型转换，辅以 `render_and_explain_sql(caseId='"
              + caseId
              + "', explain=true, includeCompatParams=true)`。\n"
              + "3. SELECT 用例调 `compare_ad_hoc_sql(caseId='"
              + caseId
              + "', newScript=..., saveMode='onPass', recordRunOnPass=true)` 一轮完成验证、自动回写并记账。\n"
              + "4. DML 用例调 `run_dml_rollback(caseId='"
              + caseId
              + "', newScript=..., saveOnPass=true)` 进行 0 提交回滚实测；验证通过后如需正式入库，调 `create_dml_task` 转交网页审核。";
      return wrapPromptMessage("单条 SQL 用例闭环修复", text);
    }
    if ("scan-and-verify-commit".equals(name)) {
      String service = optStr(safeArgs, "service");
      String before = optStr(safeArgs, "before");
      String after = optStr(safeArgs, "after");
      require(!service.isEmpty(), "Prompt scan-and-verify-commit 缺少参数 service");
      StringBuilder sb = new StringBuilder();
      sb.append("请对微服务 `").append(service).append("` 执行 Git SQL 变更扫描与双库验证：\n");
      if (before.isEmpty() || after.isEmpty()) {
        sb.append("1. 先调用 `list_git_commits(service='")
            .append(service)
            .append("', limit=10)` 确定变更前后提交 SHA。\n");
      } else {
        sb.append("1. 目标提交区间：`before='")
            .append(before)
            .append("'`, `after='")
            .append(after)
            .append("'`。\n");
      }
      sb.append("2. 调用 `scan_sql_changes(service='")
          .append(service)
          .append(
              "', before=..., after=..., waitSeconds=15, autoImport=true)`；若未完成用 `manage_task(taskId=..., action='wait', waitSeconds=15, autoImport=true)`。\n");
      sb.append(
          "3. 导入用例 ≤20 条调 `generate_test_parameters(caseIds=..., onlyNonPass=true)` 与 `run_select_tests(caseIds=..., onlyNonPass=true)`；>20 条用 `start_batch_task` 异步执行。\n");
      sb.append("4. 用 `analyze_failed_cases(service='")
          .append(service)
          .append("', view='clusters')` 汇总差异/失败并输出修复方案。");
      return wrapPromptMessage("Git 变更扫描与双库验证", sb.toString());
    }
    throw new IllegalArgumentException("Prompt not found: " + name);
  }

  private static JsonObject wrapPromptMessage(String description, String text) {
    JsonArray messages = new JsonArray();
    messages.add(jo("role", "user", "content", jo("type", "text", "text", text)));
    return jo("description", description, "messages", messages);
  }

  // ---- Internal Schema Builders (Smart-Compact) ----

  private static String resolveDesc(Map<String, String> customRules, String name) {
    if (customRules != null) {
      String custom = customRules.get(name);
      if (custom != null && !custom.trim().isEmpty()) {
        return custom.trim();
      }
    }
    String def = DEFAULT_TOOL_DESCRIPTIONS.get(name);
    return def == null ? name : def;
  }

  private static Map<String, JsonObject> indexToolsByName(JsonArray tools) {
    Map<String, JsonObject> map = new LinkedHashMap<String, JsonObject>();
    for (JsonElement el : tools) {
      if (el != null && el.isJsonObject()) {
        JsonObject t = el.getAsJsonObject();
        if (t.has("name") && t.get("name").isJsonPrimitive()) {
          map.put(t.get("name").getAsString(), t);
        }
      }
    }
    return map;
  }

  private static JsonObject toolDef(
      String name,
      String description,
      JsonObject properties,
      List<String> required,
      boolean readOnlyHint,
      boolean destructiveHint,
      boolean idempotentHint) {
    JsonObject annotations =
        jo(
            "readOnlyHint", readOnlyHint,
            "destructiveHint", destructiveHint,
            "idempotentHint", idempotentHint,
            "openWorldHint", false);

    JsonObject schema = new JsonObject();
    schema.addProperty("type", "object");
    schema.add("properties", properties);
    if (required != null && !required.isEmpty()) {
      JsonArray req = new JsonArray();
      for (String r : required) {
        req.add(r);
      }
      schema.add("required", req);
    }

    JsonObject tool = new JsonObject();
    tool.addProperty("name", name);
    tool.addProperty("description", description);
    tool.add("annotations", annotations);
    tool.add("inputSchema", schema);
    return tool;
  }

  @SafeVarargs
  private static JsonObject propsOf(Map.Entry<String, JsonObject>... entries) {
    JsonObject o = new JsonObject();
    for (Map.Entry<String, JsonObject> e : entries) {
      o.add(e.getKey(), e.getValue());
    }
    return o;
  }

  private static Map.Entry<String, JsonObject> prop(
      String name, String type, String desc, boolean compact) {
    JsonObject o = jo("type", type);
    if (!compact && desc != null && !desc.isEmpty()) {
      o.addProperty("description", desc);
    }
    return new AbstractMap.SimpleImmutableEntry<String, JsonObject>(name, o);
  }

  private static Map.Entry<String, JsonObject> propBool(
      String name, String desc, boolean compact) {
    JsonObject o = jo("type", "boolean");
    if (!compact && desc != null && !desc.isEmpty()) {
      o.addProperty("description", desc);
    }
    return new AbstractMap.SimpleImmutableEntry<String, JsonObject>(name, o);
  }

  private static Map.Entry<String, JsonObject> propBoolDefaultTrue(
      String name, String desc, boolean compact) {
    JsonObject o = jo("type", "boolean", "default", true);
    if (!compact && desc != null && !desc.isEmpty()) {
      o.addProperty("description", desc);
    }
    return new AbstractMap.SimpleImmutableEntry<String, JsonObject>(name, o);
  }

  private static Map.Entry<String, JsonObject> propInt(
      String name, String desc, int defaultVal, int maxVal, boolean compact) {
    return propInt(name, desc, defaultVal, 1, maxVal, compact);
  }

  private static Map.Entry<String, JsonObject> propInt(
      String name, String desc, int defaultVal, int minVal, int maxVal, boolean compact) {
    JsonObject o = new JsonObject();
    o.addProperty("type", "integer");
    if (!compact) {
      if (desc != null && !desc.isEmpty()) {
        o.addProperty("description", desc);
      }
      o.addProperty("default", defaultVal);
      o.addProperty("minimum", minVal);
    }
    o.addProperty("maximum", maxVal);
    return new AbstractMap.SimpleImmutableEntry<String, JsonObject>(name, o);
  }

  private static Map.Entry<String, JsonObject> propOffset(
      String name, String desc, boolean compact) {
    JsonObject o = new JsonObject();
    o.addProperty("type", "integer");
    if (!compact) {
      if (desc != null && !desc.isEmpty()) {
        o.addProperty("description", desc);
      }
      o.addProperty("default", 0);
      o.addProperty("minimum", 0);
      o.addProperty("maximum", 100000);
    }
    return new AbstractMap.SimpleImmutableEntry<String, JsonObject>(name, o);
  }

  private static Map.Entry<String, JsonObject> propEnum(
      String name, String desc, List<String> values, boolean compact) {
    JsonObject o = jo("type", "string", "enum", values);
    if (!compact && desc != null && !desc.isEmpty()) {
      o.addProperty("description", desc);
    }
    return new AbstractMap.SimpleImmutableEntry<String, JsonObject>(name, o);
  }

  private static Map.Entry<String, JsonObject> propEnumKeepDesc(
      String name, String desc, List<String> values) {
    JsonObject o = jo("type", "string", "enum", values);
    if (desc != null && !desc.isEmpty()) {
      o.addProperty("description", desc);
    }
    return new AbstractMap.SimpleImmutableEntry<String, JsonObject>(name, o);
  }

  private static Map.Entry<String, JsonObject> propStrArray(
      String name, String desc, boolean compact) {
    JsonObject o = jo("type", "array", "items", jo("type", "string"));
    if (!compact && desc != null && !desc.isEmpty()) {
      o.addProperty("description", desc);
    }
    return new AbstractMap.SimpleImmutableEntry<String, JsonObject>(name, o);
  }

  private static Map.Entry<String, JsonObject> propObjArrayKeepDesc(String name, String desc) {
    JsonObject o = jo("type", "array", "items", jo("type", "object"));
    if (desc != null && !desc.isEmpty()) {
      o.addProperty("description", desc);
    }
    return new AbstractMap.SimpleImmutableEntry<String, JsonObject>(name, o);
  }

  private static Map.Entry<String, JsonObject> propAnyOfScalarArray(String name, String desc) {
    JsonArray anyOf = new JsonArray();
    anyOf.add(jo("type", "string"));
    anyOf.add(jo("type", "number"));
    anyOf.add(jo("type", "boolean"));
    anyOf.add(jo("type", "null"));
    anyOf.add(jo("type", "object"));
    JsonObject o = jo("type", "array", "items", jo("anyOf", anyOf));
    if (desc != null && !desc.isEmpty()) {
      o.addProperty("description", desc);
    }
    return new AbstractMap.SimpleImmutableEntry<String, JsonObject>(name, o);
  }

  private static Map.Entry<String, JsonObject> propObjKeepDesc(String name, String desc) {
    JsonObject o = jo("type", "object");
    if (desc != null && !desc.isEmpty()) {
      o.addProperty("description", desc);
    }
    return new AbstractMap.SimpleImmutableEntry<String, JsonObject>(name, o);
  }

  private static Map.Entry<String, JsonObject> propCompareOptions(boolean compact) {
    JsonObject o = new JsonObject();
    o.addProperty("type", "object");
    if (compact) {
      o.addProperty(
          "description",
          "emptyStringAsNull|ignoreMidnightTime|numericTolerance|ignoreColumns|strictColumnNames");
    } else {
      o.addProperty("description", "双端结果比对归一化选项");
      o.add(
          "properties",
          propsOf(
              propBool("emptyStringAsNull", "Oracle空串与GaussDB NULL等价", false),
              propBool("ignoreMidnightTime", "忽略日期午夜00:00:00差异", false),
              prop("numericTolerance", "string", "数值容差如0.001", false),
              propStrArray("ignoreColumns", "忽略的列名列表", false),
              propBool("strictColumnNames", "单列匿名表达式是否严格比对列名", false)));
    }
    return new AbstractMap.SimpleImmutableEntry<String, JsonObject>("compareOptions", o);
  }

  private static String optStr(JsonObject obj, String key) {
    if (obj == null || !obj.has(key)) {
      return "";
    }
    JsonElement el = obj.get(key);
    if (el == null || el.isJsonNull() || !el.isJsonPrimitive()) {
      return "";
    }
    return el.getAsString().trim();
  }
}
