import React, { useState } from 'react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { act, render, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';

const { mockApi } = vi.hoisted(() => ({
  mockApi: vi.fn(),
}));

vi.mock('../src/api/client', async () => {
  const actual = await vi.importActual('../src/api/client');
  return {
    ...actual,
    api: mockApi,
  };
});

import { ConfirmProvider } from '../src/components/ui';
import {
  closeMcpSession,
  fetchMcpAudit,
  probeMcpEndpoint,
} from '../src/api/client';
import { formatCell, parseExact } from '../src/utils/jsonExact';
import McpPage, { estimateTokens, getNextBudgetStep } from '../src/pages/McpPage';
import {
  formatMcpProbeHttpError,
  getSoftFailHint,
  mergeLightweightMcp,
} from '../src/components/mcp/mcpUtils';
import ResourceMonitorDrawer from '../src/components/ResourceMonitorDrawer';

const noopRunAction = async (_key, fn) => fn();

function renderWithConfirm(ui) {
  return render(<ConfirmProvider>{ui}</ConfirmProvider>);
}

function formatLocalTimestamp(date) {
  const pad = (n) => String(n).padStart(2, '0');
  return `${date.getFullYear()}-${pad(date.getMonth() + 1)}-${pad(date.getDate())} ${pad(
    date.getHours(),
  )}:${pad(date.getMinutes())}:${pad(date.getSeconds())}`;
}

function createSampleMcp(overrides = {}) {
  const defaultGuide = '优先使用 analyze_failed_cases 聚类排障，单次查询受 128k 预算护栏保护。';
  const defaultRules = {
    list_services: '列出所有已配置微服务、数据源绑定状态与待补参计数（完整描述）。',
    scan_sql_changes: '扫描指定微服务 Git 提交之间的 MyBatis SQL 变更（完整描述）。',
    get_pending_cases: '分页检索待补充参数的 SQL 用例，支持 compact 紧凑摘要（完整描述）。',
    get_table_metadata: '读取 Oracle 与 GaussDB 双端表结构元数据与类型兼容差异（完整描述）。',
    run_select_tests: '并发执行多条 SELECT SQL 双库比对，返回精确差异样本（完整描述）。',
    run_dml_rollback: '双库 DML 强制回滚实测，绝不提交任何真实数据变更（完整描述）。',
    sample_test_data: '旧版采样入口（Smart-Compact 默认隐藏但仍兼容调用）。',
  };

  const toolSchemas = [
    {
      name: 'list_services',
      annotations: { readOnlyHint: true },
      inputSchema: {
        type: 'object',
        properties: {
          keyword: { type: 'string', description: '按服务名模糊过滤' },
        },
      },
    },
    {
      name: 'scan_sql_changes',
      annotations: { readOnlyHint: false },
      inputSchema: {
        type: 'object',
        required: ['service'],
        properties: {
          service: { type: 'string', description: '微服务名' },
          deep: { type: 'boolean', description: '是否深度解析 include 片段' },
        },
      },
    },
    {
      name: 'get_pending_cases',
      annotations: { readOnlyHint: true },
      inputSchema: {
        type: 'object',
        properties: {
          service: { type: 'string', description: '微服务名' },
          format: { type: 'string', enum: ['compact', 'full'], description: '输出格式' },
        },
      },
    },
    {
      name: 'get_table_metadata',
      annotations: { readOnlyHint: true },
      inputSchema: {
        type: 'object',
        required: ['table'],
        properties: {
          table: { type: 'string', description: '表名' },
          mode: { type: 'string', enum: ['diff', 'full'], description: '输出模式' },
        },
      },
    },
    {
      name: 'run_select_tests',
      annotations: { readOnlyHint: false },
      inputSchema: {
        type: 'object',
        required: ['ids'],
        properties: {
          ids: { type: 'array', items: { type: 'string' }, description: '完整：待执行的用例 ID 列表' },
          format: { type: 'string', enum: ['compact', 'full'], description: '完整：结果格式' },
          maxRows: { type: 'integer', minimum: 1, maximum: 500, description: '完整：单用例最大返回行数' },
          timeoutSec: { type: 'integer', minimum: 5, maximum: 300, description: '完整：单查询超时秒数' },
        },
      },
    },
    {
      name: 'run_dml_rollback',
      annotations: { readOnlyHint: false },
      inputSchema: {
        type: 'object',
        required: ['id'],
        properties: {
          id: { type: 'string', description: 'DML 用例 ID' },
        },
      },
    },
    {
      name: 'sample_test_data',
      annotations: { readOnlyHint: true },
      inputSchema: {
        type: 'object',
        properties: {
          service: { type: 'string', description: '服务名' },
        },
      },
    },
  ];

  const effectiveCatalogPreview = {
    list_services: {
      description: '精简：列微服务与绑库状态',
      compactChars: 96,
      fullChars: 240,
      legacy: false,
      inputSchema: {
        type: 'object',
        properties: {
          keyword: { type: 'string', description: '过滤关键词' },
        },
      },
    },
    scan_sql_changes: {
      description: '精简：扫描 Git SQL 变更',
      compactChars: 112,
      fullChars: 280,
      legacy: false,
      inputSchema: {
        type: 'object',
        required: ['service'],
        properties: {
          service: { type: 'string', description: '微服务名' },
        },
      },
    },
    get_pending_cases: {
      description: '精简：查待补参用例',
      compactChars: 108,
      fullChars: 260,
      legacy: false,
      inputSchema: {
        type: 'object',
        properties: {
          service: { type: 'string', description: '微服务名' },
        },
      },
    },
    get_table_metadata: {
      description: '精简：比对双库表结构差异',
      compactChars: 120,
      fullChars: 310,
      legacy: false,
      inputSchema: {
        type: 'object',
        required: ['table'],
        properties: {
          table: { type: 'string', description: '表名' },
        },
      },
    },
    run_select_tests: {
      description: '精简：批量 SELECT 双库比对',
      compactChars: 140,
      fullChars: 420,
      legacy: false,
      inputSchema: {
        type: 'object',
        required: ['ids'],
        properties: {
          ids: { type: 'array', items: { type: 'string' }, description: '精简：用例 ID 列表' },
          format: { type: 'string', enum: ['compact', 'full'], description: '精简：compact 优先' },
        },
      },
    },
    run_dml_rollback: {
      description: '精简：DML 回滚实测（0 提交）',
      compactChars: 105,
      fullChars: 250,
      legacy: false,
      inputSchema: {
        type: 'object',
        required: ['id'],
        properties: {
          id: { type: 'string', description: 'DML 用例 ID' },
        },
      },
    },
    sample_test_data: {
      description: '精简：旧版采样入口',
      compactChars: 80,
      fullChars: 200,
      legacy: true,
      inputSchema: {
        type: 'object',
        properties: {
          service: { type: 'string', description: '服务名' },
        },
      },
    },
  };

  return {
    enabled: true,
    compactCatalog: true,
    defaultCompactCatalog: true,
    maxResponseChars: 12000,
    defaultMaxResponseChars: 12000,
    minResponseChars: 2000,
    maxResponseCharsLimit: 60000,
    metaCacheTtlSeconds: 300,
    auditRetentionCount: 1000,
    disabledTools: [],
    hiddenTools: ['sample_test_data'],
    guide: defaultGuide,
    defaultGuide,
    instructionsSuffix:
      '[Server-Appended Guardrail] 严禁直接提交 DML；截断时请按 resumeHint 续读。',
    rules: { ...defaultRules },
    defaultRules: { ...defaultRules },
    toolSchemas,
    effectiveCatalogPreview,
    catalogStats: {
      exposedTools: 6,
      totalTools: 7,
      approxTokens: 820,
    },
    catalogStatsCompact: {
      exposedTools: 6,
      totalTools: 7,
      approxTokens: 820,
    },
    catalogStatsFull: {
      exposedTools: 7,
      totalTools: 7,
      approxTokens: 1640,
    },
    metadataCache: {
      size: 6,
      hits: 18,
      misses: 6,
      hitRate: 0.75,
      ttlSeconds: 300,
    },
    audit: [],
    auditByTool: [],
    ...overrides,
  };
}

function StatefulMcpHost({
  initialMcp,
  onEditSpy,
  onRefreshMcp,
  onFetchMcpAudit,
  onDirtyChange,
  setNotice,
}) {
  const [mcp, setMcp] = useState(initialMcp);

  const handleEditMcp = async (patch) => {
    onEditSpy?.(patch);
    let next;
    setMcp((prev) => {
      const updated = { ...prev };
      if (typeof patch.enabled === 'boolean') updated.enabled = patch.enabled;
      if (typeof patch.guide === 'string') updated.guide = patch.guide;
      if (typeof patch.maxResponseChars === 'number') {
        updated.maxResponseChars = patch.maxResponseChars;
      }
      if (typeof patch.compactCatalog === 'boolean') {
        updated.compactCatalog = patch.compactCatalog;
      }
      if (Array.isArray(patch.disabledTools)) {
        updated.disabledTools = [...patch.disabledTools];
      }
      if (typeof patch.metaCacheTtlSeconds === 'number') {
        updated.metaCacheTtlSeconds = patch.metaCacheTtlSeconds;
        if (updated.metadataCache) {
          updated.metadataCache = {
            ...updated.metadataCache,
            ttlSeconds: patch.metaCacheTtlSeconds,
          };
        }
      }
      if (typeof patch.auditRetentionCount === 'number') {
        updated.auditRetentionCount = patch.auditRetentionCount;
      }
      if (patch.rules && typeof patch.rules === 'object') {
        updated.rules = { ...prev.rules, ...patch.rules };
      }
      if (patch.resetGuide) updated.guide = prev.defaultGuide || '';
      if (patch.resetRules) updated.rules = { ...(prev.defaultRules || {}) };
      if (patch.resetPolicy) {
        updated.compactCatalog = prev.defaultCompactCatalog ?? true;
        updated.maxResponseChars = prev.defaultMaxResponseChars ?? 12000;
        updated.metaCacheTtlSeconds = 300;
        updated.auditRetentionCount = 1000;
        updated.disabledTools = [];
      }
      if (patch.clearMetadataCache) {
        updated.metadataCache = {
          size: 0,
          hits: 0,
          misses: 0,
          hitRate: 0,
          ttlSeconds: updated.metaCacheTtlSeconds,
        };
      }
      if (patch.clearAudit) {
        updated.audit = [];
        updated.auditByTool = [];
        updated.auditSummary = {
          total: 0,
          okCount: 0,
          softFailCount: 0,
          errorCount: 0,
          truncatedCount: 0,
          fallbackCount: 0,
          avgMs: 0,
          maxMs: 0,
          totalTokens: 0,
          totalResponseChars: 0,
          cacheHits: 0,
        };
      }
      next = updated;
      return updated;
    });
    return next;
  };

  return (
    <ConfirmProvider>
      <McpPage
        mcp={mcp}
        busyKey=""
        runAction={noopRunAction}
        setNotice={setNotice}
        onEditMcp={handleEditMcp}
        onRefreshMcp={onRefreshMcp}
        onFetchMcpAudit={onFetchMcpAudit}
        onDirtyChange={onDirtyChange}
      />
    </ConfirmProvider>
  );
}

const originalFetch = globalThis.fetch;

beforeEach(() => {
  localStorage.removeItem('mcp.tab');
  localStorage.removeItem('mcp.sections');
  mockApi.mockReset();
  globalThis.fetch = originalFetch;
});

afterEach(() => {
  globalThis.fetch = originalFetch;
  vi.restoreAllMocks();
});

describe('McpPage 纯函数：BPE Token 估算与阶梯预算升级', () => {
  it('estimateTokens 精确对齐后端 BPE 权重（CJK 0.75 / JSON 标点 0.55 / ASCII 0.28）', () => {
    expect(estimateTokens('')).toBe(0);
    expect(estimateTokens(null)).toBe(0);
    expect(estimateTokens(undefined)).toBe(0);

    // 22 ASCII chars -> ceil(22 * 0.28) = ceil(6.16) = 7
    const asciiSql = 'SELECT id FROM t_order';
    expect(estimateTokens(asciiSql)).toBe(7);

    // 8 CJK chars -> ceil(8 * 0.75) = 6
    const pureCjk = '双库迁移比对测试';
    expect(estimateTokens(pureCjk)).toBe(6);

    // JSON punctuation ({}[]":,) * 0.55 + ASCII * 0.28
    // {"a":[1,2]} -> 8 punct (4.4) + 3 ascii (0.84) = 5.24 -> 6
    expect(estimateTokens('{"a":[1,2]}')).toBe(6);

    // Mixed Chinese + English + JSON payload
    // {"tool":"run_select_tests","msg":"双库比对成功"}
    // Let's verify exact weighted sum
    const mixed = '{"tool":"run_select_tests","msg":"双库比对成功"}';
    let expectedSum = 0;
    for (let i = 0; i < mixed.length; i += 1) {
      const code = mixed.charCodeAt(i);
      if (code >= 0x2e80) expectedSum += 0.75;
      else if ('{}[]":,'.includes(mixed[i])) expectedSum += 0.55;
      else expectedSum += 0.28;
    }
    expect(estimateTokens(mixed)).toBe(Math.ceil(expectedSum));

    // Equal-length CJK string costs significantly more tokens than pure ASCII
    const tenAscii = 'abcdefghij';
    const tenCjk = '一二三四五六七八九十';
    expect(estimateTokens(tenCjk)).toBeGreaterThan(estimateTokens(tenAscii) * 2);
  });

  it('getNextBudgetStep 严格按 12k -> 24k -> 36k -> 48k -> 60k 阶梯升级并遵守上限', () => {
    expect(getNextBudgetStep(8000)).toBe(24000);
    expect(getNextBudgetStep(12000)).toBe(24000);
    expect(getNextBudgetStep(24000)).toBe(36000);
    expect(getNextBudgetStep(36000)).toBe(48000);
    expect(getNextBudgetStep(48000)).toBe(60000);
    expect(getNextBudgetStep(60000)).toBeNull();

    // Respects custom maxLimit
    expect(getNextBudgetStep(12000, 30000)).toBe(24000);
    expect(getNextBudgetStep(24000, 30000)).toBe(30000);
    expect(getNextBudgetStep(30000, 30000)).toBeNull();
  });
});

describe('McpPage Tab 1：BPE 预算调优、缓存 TTL / 审计保留与 onDirtyChange 状态回调', () => {
  it('支持阶梯式预算升级（12k → 24k → 36k）、TTL（30~3600）与审计保留（100~10000）校验保存、instructionsSuffix 只读展示与 onDirtyChange 回调', async () => {
    const user = userEvent.setup();
    const onEditSpy = vi.fn();
    const onDirtyChange = vi.fn();
    const setNotice = vi.fn();

    const initialMcp = createSampleMcp({
      auditSummary: {
        total: 5,
        okCount: 4,
        softFailCount: 0,
        errorCount: 1,
        truncatedCount: 2,
        fallbackCount: 0,
        avgMs: 120,
        maxMs: 420,
        totalTokens: 6400,
      },
    });

    render(
      <StatefulMcpHost
        initialMcp={initialMcp}
        onEditSpy={onEditSpy}
        onDirtyChange={onDirtyChange}
        setNotice={setNotice}
      />,
    );

    await user.click(screen.getByRole('tab', { name: /运行策略与 AI 指引/ }));
    await user.click(screen.getByText('AI 分析指引'));
    await user.click(screen.getByText('元数据缓存与审计记录'));
    // Initial dirty state callback
    expect(onDirtyChange).toHaveBeenLastCalledWith(false);

    // 1. instructionsSuffix read-only display & 128k resident bar
    expect(
      screen.getByText(/服务端自动追加指令后缀（initialize\.instructions 只读拼接）/),
    ).toBeInTheDocument();
    const suffixPre = screen.getByText(/\[Server-Appended Guardrail\]/);
    expect(suffixPre.tagName).toBe('PRE');
    expect(screen.getByText(/自动后缀 ~/)).toBeInTheDocument();

    // 2. Tiered budget upgrade banner: 12k -> 24k -> 36k
    const budgetInput = document.getElementById('mcp-budget');
    expect(budgetInput).toHaveValue('12000');

    await user.click(screen.getByRole('button', { name: '设为 24k' }));
    expect(budgetInput).toHaveValue('24000');
    expect(onDirtyChange).toHaveBeenLastCalledWith(true);

    await user.click(screen.getByRole('button', { name: '设为 36k' }));
    expect(budgetInput).toHaveValue('36000');
    expect(screen.getByRole('button', { name: '设为 48k' })).toBeInTheDocument();

    // 3. metaCacheTtlSeconds (30~3600) range clamping + preset selection
    const ttlInput = document.getElementById('mcp-meta-cache-ttl');
    await user.clear(ttlInput);
    await user.type(ttlInput, '10');
    await user.tab();
    expect(ttlInput).toHaveValue('30');

    await user.clear(ttlInput);
    await user.type(ttlInput, '9999');
    await user.tab();
    expect(ttlInput).toHaveValue('3600');

    await user.click(screen.getByRole('button', { name: '15m' }));
    expect(ttlInput).toHaveValue('900');

    // 4. auditRetentionCount (100~10000) range clamping + preset selection
    const retentionInput = document.getElementById('mcp-audit-retention');
    await user.clear(retentionInput);
    await user.type(retentionInput, '50');
    await user.tab();
    expect(retentionInput).toHaveValue('100');

    await user.clear(retentionInput);
    await user.type(retentionInput, '25000');
    await user.tab();
    expect(retentionInput).toHaveValue('10000');

    await user.click(screen.getByRole('button', { name: '3,000' }));
    expect(retentionInput).toHaveValue('3000');

    // Sticky dirty bar lists all modified categories
    expect(
      screen.getByText('响应字符预算 · 元数据缓存 TTL · 审计保留条数'),
    ).toBeInTheDocument();

    // 5. Discard resets all draft fields and fires onDirtyChange(false)
    await user.click(screen.getByRole('button', { name: '放弃修改' }));
    expect(budgetInput).toHaveValue('12000');
    expect(ttlInput).toHaveValue('300');
    expect(retentionInput).toHaveValue('1000');
    await waitFor(() => {
      expect(onDirtyChange).toHaveBeenLastCalledWith(false);
    });
    expect(screen.queryByRole('button', { name: /保存并生效/ })).not.toBeInTheDocument();

    // 6. Re-edit and save -> persists via onEditMcp and clears dirty state
    await user.click(screen.getByRole('button', { name: '设为 24k' }));
    await user.click(screen.getByRole('button', { name: '设为 36k' }));
    await user.click(screen.getByRole('button', { name: '15m' }));
    await user.click(screen.getByRole('button', { name: '3,000' }));
    expect(onDirtyChange).toHaveBeenLastCalledWith(true);

    await user.click(screen.getByRole('button', { name: /保存并生效/ }));
    await waitFor(() => {
      expect(onEditSpy).toHaveBeenCalledWith(
        expect.objectContaining({
          maxResponseChars: 36000,
          metaCacheTtlSeconds: 900,
          auditRetentionCount: 3000,
        }),
      );
      expect(onDirtyChange).toHaveBeenLastCalledWith(false);
    });
    expect(setNotice).toHaveBeenCalledWith(
      'MCP 运行策略与工具规则已保存并实时生效',
      'success',
    );
  });

  it('覆盖 Modal 5（AI 指引对照默认 Diff）、Modal 6（能力与安全说明）与 Modal 3（按范围恢复默认策略）', async () => {
    const user = userEvent.setup();
    const onEditSpy = vi.fn();
    const setNotice = vi.fn();
    const initialMcp = createSampleMcp({
      maxResponseChars: 24000,
      metaCacheTtlSeconds: 900,
    });

    render(
      <StatefulMcpHost
        initialMcp={initialMcp}
        onEditSpy={onEditSpy}
        setNotice={setNotice}
      />,
    );

    // Modal 6: Capabilities & Safety Guardrails
    await user.click(screen.getByRole('button', { name: /能力与安全说明/ }));
    const infoDialog = screen.getByRole('dialog');
    expect(
      within(infoDialog).getByText('MCP 能力全景与安全护栏说明'),
    ).toBeInTheDocument();
    expect(
      within(infoDialog).getByText(/DML 回滚实测 · 0 提交红线/),
    ).toBeInTheDocument();
    await user.click(within(infoDialog).getByRole('button', { name: '知道了' }));

    await user.click(screen.getByRole('tab', { name: /运行策略与 AI 指引/ }));
    await user.click(screen.getByText('AI 分析指引'));
    // Modal 5: AI Guide Diff vs System Default
    await user.click(screen.getByRole('button', { name: /对照默认 Diff/ }));
    const diffDialog = screen.getByRole('dialog');
    expect(
      within(diffDialog).getByText('AI 分析指引 · 与系统默认对照'),
    ).toBeInTheDocument();
    const diffEditor = document.getElementById('mcp-guide-diff-editor');
    await user.type(diffEditor, '\n额外自定义排障准则');
    await user.click(
      within(diffDialog).getByRole('button', { name: '应用到草稿' }),
    );
    expect(document.getElementById('guide').value).toContain('额外自定义排障准则');

    // Modal 3: Granular Reset including resetPolicy
    await user.click(screen.getByRole('button', { name: /恢复默认配置/ }));
    const resetDialog = screen.getByRole('dialog');
    await user.click(document.getElementById('reset-policy'));
    await user.click(
      within(resetDialog).getByRole('button', { name: /确认恢复选中项/ }),
    );
    await waitFor(() => {
      expect(onEditSpy).toHaveBeenCalledWith(
        expect.objectContaining({
          resetGuide: true,
          resetPolicy: true,
        }),
      );
    });
    expect(document.getElementById('mcp-budget')).toHaveValue('12000');
    expect(document.getElementById('mcp-meta-cache-ttl')).toHaveValue('300');
  });
});

describe('McpPage Tab 2 & 工具编辑区：工具目录、禁用开关、AI 实际所见预览与服务启停', () => {
  it('支持单个工具启停、分组筛选与批量启停、Smart-Compact 视图切换及自定义描述实时更新草稿 Token', async () => {
    const user = userEvent.setup();
    const onEditSpy = vi.fn();
    const setNotice = vi.fn();

    render(
      <StatefulMcpHost
        initialMcp={createSampleMcp()}
        onEditSpy={onEditSpy}
        setNotice={setNotice}
      />,
    );

    await user.click(screen.getByRole('tab', { name: /工具目录与说明/ }));

    // 1. Smart-Compact default view shows AI-effective compact description
    expect(screen.getByText('精简：批量 SELECT 双库比对')).toBeInTheDocument();
    // Switch Tab 2 banner view to 「完整 Schema」
    const viewSwitch = screen.getByRole('radiogroup', { name: '目录契约视图切换' });
    await user.click(within(viewSwitch).getByRole('radio', { name: '完整 Schema' }));
    expect(screen.getByText(/并发执行多条 SELECT SQL 双库比对/)).toBeInTheDocument();

    // Switch back to 「AI 实际所见」
    await user.click(within(viewSwitch).getByRole('radio', { name: 'AI 实际所见' }));
    expect(screen.getByText('精简：批量 SELECT 双库比对')).toBeInTheDocument();

    // 2. Toggle single tool disabled -> updates disabledTools draft, badges & exposed count
    const scanSwitch = document.getElementById('mcp-tool-enable-scan_sql_changes');
    expect(scanSwitch).toHaveAttribute('data-state', 'checked');
    await user.click(scanSwitch);
    expect(scanSwitch).toHaveAttribute('data-state', 'unchecked');
    expect(onEditSpy).toHaveBeenCalledWith({disabledTools:['scan_sql_changes']});

    // Filter to 「已禁用 (1)」 verifies only scan_sql_changes is listed
    const toolFilterGroup = screen.getByRole('radiogroup', { name: '工具筛选' });
    await user.click(within(toolFilterGroup).getByRole('radio', { name: /已禁用 \(1\)/ }));
    expect(screen.getByText('scan_sql_changes')).toBeInTheDocument();
    expect(screen.queryByText('run_select_tests')).not.toBeInTheDocument();
    await user.click(within(toolFilterGroup).getByRole('radio', { name: /全部 \(7\)/ }));

    // 3. Group filter & batch disable/enable within 「用例与参数治理」
    await user.selectOptions(screen.getByLabelText('按功能分组筛选'),screen.getByRole('option',{name:/用例与参数治理/}));
    expect(screen.getByText('get_pending_cases')).toBeInTheDocument();
    expect(screen.getByText('get_table_metadata')).toBeInTheDocument();
    expect(screen.queryByText('run_select_tests')).not.toBeInTheDocument();

    expect(screen.getByText('启用 2/2')).toBeInTheDocument();
    await user.click(screen.getByRole('button', { name: '全禁用' }));
    expect(screen.getByText('启用 0/2')).toBeInTheDocument();
    expect(screen.getByRole('button', { name: '全禁用' })).toBeDisabled();
    expect(document.getElementById('mcp-tool-enable-get_pending_cases')).toHaveAttribute(
      'data-state',
      'unchecked',
    );
    expect(document.getElementById('mcp-tool-enable-get_table_metadata')).toHaveAttribute(
      'data-state',
      'unchecked',
    );

    await user.click(screen.getByRole('button', { name: '全启用' }));
    expect(screen.getByText('启用 2/2')).toBeInTheDocument();
    expect(screen.getByRole('button', { name: '全启用' })).toBeDisabled();

    // Return to all groups
    await user.selectOptions(screen.getByLabelText('按功能分组筛选'),'all');

    // 4. 工具编辑区: Smart-Compact 「AI 实际所见 / 完整 Schema」 param preview + custom description live Token update
    const getRunSelectRowTokens = () => {
      const row = screen.getByText('run_select_tests').closest('.mcp-item');
      const m = row.textContent.match(/~(\d+)\s*Tok/);
      return m ? Number(m[1]) : 0;
    };
    const tokensBefore = getRunSelectRowTokens();
    expect(tokensBefore).toBeGreaterThan(0);

    await user.click(screen.getByText('run_select_tests'));
    const toolDialog = screen.getByRole('region',{name:'工具说明'});
    expect(
      within(toolDialog).getByText('入参 Schema 速览（AI 实际所见 · Smart-Compact）'),
    ).toBeInTheDocument();
    expect(within(toolDialog).getByText('2 个参数')).toBeInTheDocument();
    expect(within(toolDialog).queryByText('maxRows')).not.toBeInTheDocument();

    // Toggle modal schema view to 「完整 Schema」
    await user.click(within(viewSwitch).getByRole('radio',{name:'完整 Schema'}));
    expect(
      within(toolDialog).getByText('入参 Schema 速览（完整 Schema）'),
    ).toBeInTheDocument();
    expect(within(toolDialog).getByText('4 个参数')).toBeInTheDocument();
    expect(within(toolDialog).getByText('maxRows')).toBeInTheDocument();
    expect(within(toolDialog).getByText('timeoutSec')).toBeInTheDocument();

    // Customize description -> live Token readout increases in modal and in Tab 2 row / KPI card
    const descBox = document.getElementById('mcp-modal-tool-desc');
    const extraChinesePrompt =
      ' 必须优先开启 format=compact 并在批量执行前核对参数映射与双库字符集精度差异避免超预算。';
    await user.type(descBox, extraChinesePrompt);
    const expectedDescTokens = estimateTokens(descBox.value);
    expect(
      within(toolDialog).getByText(new RegExp(`~${expectedDescTokens} Tokens`)),
    ).toBeInTheDocument();

    const tokensAfter = getRunSelectRowTokens();
    expect(tokensAfter).toBeGreaterThan(tokensBefore);
    expect(screen.getByText(/草稿 ~\d+/)).toBeInTheDocument();

    // The switch is already persisted. Saving the description must not replay it.
    await user.click(screen.getByRole('button', { name: /保存并生效/ }));
    await waitFor(() => {
      expect(onEditSpy).toHaveBeenCalledWith(
        expect.objectContaining({
          rules: expect.objectContaining({
            run_select_tests: expect.stringContaining('format=compact'),
          }),
        }),
      );
    });
  });

  it('服务停用时检测近 5 分钟活跃调用并弹出风险确认框，启停状态正确切换', async () => {
    const user = userEvent.setup();
    const onEditSpy = vi.fn();
    const setNotice = vi.fn();

    const now = Date.now();
    const recent1 = formatLocalTimestamp(new Date(now - 60 * 1000));
    const recent2 = formatLocalTimestamp(new Date(now - 2 * 60 * 1000));
    const oldCall = formatLocalTimestamp(new Date(now - 25 * 60 * 1000));

    render(
      <StatefulMcpHost
        initialMcp={createSampleMcp({
          enabled: true,
          audit: [
            { seq: 1, time: oldCall, tool: 'list_services', ok: true, ms: 18 },
            { seq: 2, time: recent2, tool: 'run_select_tests', ok: true, ms: 95 },
            { seq: 3, time: recent1, tool: 'get_table_metadata', ok: true, ms: 44 },
          ],
        })}
        onEditSpy={onEditSpy}
        setNotice={setNotice}
      />,
    );

    // Click stop -> confirm dialog warns about 2 active calls within 5 minutes
    await user.click(screen.getByRole('button', { name: /停用服务/ }));
    const alertDialog = screen.getByRole('alertdialog');
    expect(
      within(alertDialog).getByText('确认停用 MCP 服务？'),
    ).toBeInTheDocument();
    expect(
      within(alertDialog).getByText(/检测到最近 5 分钟内有 2 次 AI 客户端调用/),
    ).toBeInTheDocument();

    // Cancel does NOT invoke onEditMcp
    await user.click(within(alertDialog).getByRole('button', { name: '取消' }));
    expect(onEditSpy).not.toHaveBeenCalled();

    // Confirm stop -> calls onEditMcp({ enabled: false })
    await user.click(screen.getByRole('button', { name: /停用服务/ }));
    const confirmDialog = screen.getByRole('alertdialog');
    await user.click(
      within(confirmDialog).getByRole('button', { name: '确认停用服务' }),
    );
    await waitFor(() => {
      expect(onEditSpy).toHaveBeenCalledWith({ enabled: false });
      expect(screen.getByText('服务已停用')).toBeInTheDocument();
    });

    // Re-enable -> directly calls onEditMcp({ enabled: true }) without dialog
    onEditSpy.mockClear();
    await user.click(screen.getByRole('button', { name: /启用服务/ }));
    await waitFor(() => {
      expect(onEditSpy).toHaveBeenCalledWith({ enabled: true });
      expect(screen.getByText('服务运行中')).toBeInTheDocument();
    });
  });

  it('无近 5 分钟活跃调用时，停用服务确认框不展示活跃调用告警', async () => {
    const user = userEvent.setup();
    const oldCall = formatLocalTimestamp(new Date(Date.now() - 30 * 60 * 1000));

    render(
      <StatefulMcpHost
        initialMcp={createSampleMcp({
          enabled: true,
          audit: [{ seq: 1, time: oldCall, tool: 'list_services', ok: true, ms: 12 }],
        })}
      />,
    );

    await user.click(screen.getByRole('button', { name: /停用服务/ }));
    const alertDialog = screen.getByRole('alertdialog');
    expect(
      within(alertDialog).getByText('确认停用 MCP 服务？'),
    ).toBeInTheDocument();
    expect(
      within(alertDialog).queryByText(/检测到最近 5 分钟内/),
    ).not.toBeInTheDocument();
  });

  it('工具编辑区 支持弹窗内切换启用状态、恢复单工具默认说明与「保存说明」', async () => {
    const user = userEvent.setup();
    const onEditSpy = vi.fn();
    const setNotice = vi.fn();

    render(
      <StatefulMcpHost
        initialMcp={createSampleMcp()}
        onEditSpy={onEditSpy}
        setNotice={setNotice}
      />,
    );

    await user.click(screen.getByRole('tab', { name: /工具目录与说明/ }));
    await user.click(screen.getByText('list_services'));
    const toolDialog = screen.getByRole('region',{name:'工具说明'});

    // Toggle tool disabled inside 工具编辑区
    const modalSwitch = document.getElementById('mcp-tool-enable-list_services');
    expect(modalSwitch).toHaveAttribute('data-state', 'checked');
    await user.click(modalSwitch);
    expect(modalSwitch).toHaveAttribute('data-state', 'unchecked');
    expect(within(toolDialog).getByText('已禁用（调用拦截）')).toBeInTheDocument();
    await user.click(modalSwitch);
    expect(within(toolDialog).getByText('当前对 AI 暴露')).toBeInTheDocument();

    // Edit description -> shows 「恢复此项默认」 button -> click restores default -> edit again and save immediately
    const descBox = document.getElementById('mcp-modal-tool-desc');
    const origDefault = descBox.value;
    await user.clear(descBox);
    await user.type(descBox, '临时自定义服务检索说明');
    const restoreBtn = within(toolDialog).getByRole('button', { name: '恢复此项默认' });
    await user.click(restoreBtn);
    expect(descBox).toHaveValue(origDefault);

    await user.clear(descBox);
    await user.type(descBox, '立即保存的自定义 list_services 说明');
    await user.click(within(toolDialog).getByRole('button', { name: /保存说明/ }));

    await waitFor(() => {
      expect(onEditSpy).toHaveBeenCalledWith({
        rules: { list_services: '立即保存的自定义 list_services 说明' },
      });
    });
    expect(setNotice).toHaveBeenCalledWith(
      '已保存 list_services 调用说明并立即生效；已连接的 AI 客户端请刷新工具列表或重连以同步最新目录',
      'success',
    );
  });
});

describe('McpPage Tab 3 & Modal 7：128k 聚合诊断看板、审计多维筛选排序与运维确认', () => {
  it('渲染 auditByTool 聚合诊断看板（软失败/兜底降级/高频重试告警/联动筛选）、onFetchMcpAudit 多维筛选排序与手动刷新传 includeSchemas: false', async () => {
    const user = userEvent.setup();
    const onRefreshMcp = vi.fn().mockResolvedValue(undefined);
    const setNotice = vi.fn();

    const sampleAuditByTool = [
      {
        tool: 'run_select_tests',
        calls: 12,
        okCount: 8,
        softFailCount: 3,
        errorCount: 1,
        truncatedCount: 4,
        fallbackCount: 1,
        totalTokens: 18400,
        avgMs: 860,
        maxMs: 2450,
        cacheHits: 0,
        retryAlert: true,
      },
      {
        tool: 'get_table_metadata',
        calls: 6,
        okCount: 6,
        softFailCount: 0,
        errorCount: 0,
        truncatedCount: 0,
        fallbackCount: 0,
        totalTokens: 2100,
        avgMs: 42,
        maxMs: 110,
        cacheHits: 5,
        retryAlert: false,
      },
    ];

    const sampleServerItems = [
      {
        seq: 103,
        time: '2026-12-26 14:20:03',
        tool: 'run_select_tests',
        status: 'soft_fail',
        ok: false,
        ms: 2450,
        responseChars: 11920,
        rawChars: 38200,
        budgetChars: 12000,
        approxTokens: 5120,
        truncated: true,
        omittedItems: 12,
        fallbackUsed: true,
        errorCode: 'ORA-00942',
        errorCategory: 'SQL_SYNTAX_OR_OBJECT',
        error: 'ORA-00942: table or view does not exist',
        argsSummary: 'ids=[c-1,c-2], format=compact',
        clientIp: '10.20.1.9',
        protocolVersion: '2025-03-26',
      },
      {
        seq: 102,
        time: '2026-12-26 14:19:40',
        tool: 'get_table_metadata',
        status: 'ok',
        ok: true,
        ms: 35,
        responseChars: 1280,
        approxTokens: 480,
        truncated: false,
        cacheHit: true,
        argsSummary: 'table=T_ORDER, mode=diff',
        clientIp: '10.20.1.9',
      },
      {
        seq: 101,
        time: '2026-12-26 14:18:10',
        tool: 'run_select_tests',
        status: 'error',
        ok: false,
        ms: 310,
        responseChars: 420,
        approxTokens: 190,
        truncated: false,
        errorCode: 'MCP_TOOL_DISABLED',
        error: 'Tool disabled by policy',
      },
    ];

    const summary = {
      total: 18,
      okCount: 14,
      softFailCount: 3,
      errorCount: 1,
      truncatedCount: 4,
      fallbackCount: 1,
      totalTokens: 20500,
      avgMs: 580,
      maxMs: 2450,
      cacheHits: 5,
    };

    const onFetchMcpAudit = vi.fn().mockImplementation(async (params) => {
      const filtered = sampleServerItems.filter((item) => {
        if (params.tool && item.tool !== params.tool) return false;
        if (params.status && item.status !== params.status) return false;
        if (params.truncatedOnly && !item.truncated) return false;
        if (params.minMs && item.ms < params.minMs) return false;
        if (params.keyword) {
          const hay = `${item.tool} ${item.errorCode || ''} ${item.error || ''} ${item.argsSummary || ''}`.toLowerCase();
          if (!hay.includes(params.keyword.toLowerCase())) return false;
        }
        return true;
      });
      return {
        items: filtered,
        total: filtered.length,
        summary,
        byTool: sampleAuditByTool,
      };
    });

    render(
      <StatefulMcpHost
        initialMcp={createSampleMcp({
          auditByTool: sampleAuditByTool,
          auditSummary: summary,
        })}
        onRefreshMcp={onRefreshMcp}
        onFetchMcpAudit={onFetchMcpAudit}
        setNotice={setNotice}
      />,
    );

    await user.click(screen.getByRole('tab', { name: /调用审计与诊断/ }));

    // Initial server audit fetch on Tab 3 activation
    await waitFor(() => {
      expect(onFetchMcpAudit).toHaveBeenCalledWith({
        sortBy: 'seq',
        sortDir: 'desc',
        limit: 20,
        offset: 0,
      });
    });

    // 1. Aggregate diagnostic board renders retryAlert, amber soft_fail badge & fallbackUsed alert
    await user.click(screen.getByRole('radio',{name:'按工具汇总'}));
    expect(screen.getByText('高频重试告警')).toBeInTheDocument();
    const aggSoftFailBadge = screen.getByText('软失败 3');
    expect(aggSoftFailBadge.className).toContain('bg-[#fff7e0]');
    expect(aggSoftFailBadge.className).toContain('text-[#9a5b00]');
    expect(screen.getByText('兜底降级 1')).toBeInTheDocument();
    expect(screen.getByText('83%')).toBeInTheDocument(); // 5/6 cache hit rate for get_table_metadata

    // 2. Detail table renders amber soft_fail badge, fallbackUsed, omittedItems & slow call ms
    await user.click(screen.getByRole('radio',{name:'调用明细'}));
    const detailSoftBadge = screen.getByText('软失败');
    expect(detailSoftBadge.className).toContain('bg-[#fff7e0]');
    expect(detailSoftBadge.className).toContain('text-[#9a5b00]');
    expect(screen.getByText('兜底降级')).toBeInTheDocument();
    expect(screen.getByText('略 12 项')).toBeInTheDocument();
    expect(screen.getByText('ORA-00942')).toBeInTheDocument();

    // 3. Click tool row in aggregate board -> linked filter
    await user.click(screen.getByRole('radio',{name:'按工具汇总'}));
    const aggRow = screen.getByText('高频重试告警').closest('tr');
    await user.click(aggRow);
    await waitFor(() => {
      expect(onFetchMcpAudit).toHaveBeenLastCalledWith(
        expect.objectContaining({ tool: 'run_select_tests' }),
      );
    });
    const clearToolFilterBtn = screen.getByRole('button', {
      name: /已按 run_select_tests 筛选/,
    });
    expect(clearToolFilterBtn).toBeInTheDocument();
    await user.click(clearToolFilterBtn);
    await waitFor(() => {
      expect(onFetchMcpAudit).toHaveBeenLastCalledWith(
        expect.not.objectContaining({ tool: expect.anything() }),
      );
    });

    // 4. Multi-dimensional filters: ok / soft_fail / error / truncated / slow (>=2s)
    const statusFilterGroup = screen.getByRole('radiogroup', { name: '审计状态筛选' });

    await user.click(within(statusFilterGroup).getByRole('radio', { name: /业务软失败/ }));
    await waitFor(() => {
      expect(onFetchMcpAudit).toHaveBeenLastCalledWith(
        expect.objectContaining({ status: 'soft_fail' }),
      );
    });

    await user.click(within(statusFilterGroup).getByRole('radio', { name: /异常/ }));
    await waitFor(() => {
      expect(onFetchMcpAudit).toHaveBeenLastCalledWith(
        expect.objectContaining({ status: 'error' }),
      );
    });

    await user.click(within(statusFilterGroup).getByRole('radio', { name: /仅截断/ }));
    await waitFor(() => {
      expect(onFetchMcpAudit).toHaveBeenLastCalledWith(
        expect.objectContaining({ truncatedOnly: true }),
      );
    });

    await user.click(within(statusFilterGroup).getByRole('radio', { name: /慢调用 ≥2s/ }));
    await waitFor(() => {
      expect(onFetchMcpAudit).toHaveBeenLastCalledWith(
        expect.objectContaining({ minMs: 2000 }),
      );
    });

    await user.click(within(statusFilterGroup).getByRole('radio', { name: /全部/ }));

    // 5. Debounced keyword search
    const searchBox = document.getElementById('mcp-audit-search');
    await user.type(searchBox, 'ORA-00942');
    await waitFor(() => {
      expect(onFetchMcpAudit).toHaveBeenLastCalledWith(
        expect.objectContaining({ keyword: 'ORA-00942' }),
      );
    });
    await user.click(screen.getByRole('button', { name: '清空输入' }));
    await waitFor(() => {
      expect(onFetchMcpAudit).toHaveBeenLastCalledWith(
        expect.not.objectContaining({ keyword: expect.anything() }),
      );
    });

    // 6. Column header sorting: ms (desc -> asc), responseChars, approxTokens
    await user.click(screen.getByRole('button', { name: '耗时' }));
    await waitFor(() => {
      expect(onFetchMcpAudit).toHaveBeenLastCalledWith(
        expect.objectContaining({ sortBy: 'ms', sortDir: 'desc' }),
      );
    });
    await user.click(screen.getByRole('button', { name: '耗时' }));
    await waitFor(() => {
      expect(onFetchMcpAudit).toHaveBeenLastCalledWith(
        expect.objectContaining({ sortBy: 'ms', sortDir: 'asc' }),
      );
    });
    await user.click(screen.getByRole('button', { name: '响应字符' }));
    await waitFor(() => {
      expect(onFetchMcpAudit).toHaveBeenLastCalledWith(
        expect.objectContaining({ sortBy: 'responseChars', sortDir: 'desc' }),
      );
    });
    await user.click(screen.getByRole('button', { name: 'Token' }));
    await waitFor(() => {
      expect(onFetchMcpAudit).toHaveBeenLastCalledWith(
        expect.objectContaining({ sortBy: 'approxTokens', sortDir: 'desc' }),
      );
    });

    // 7. Manual refresh sends { includeSchemas: false, includeAudit: false }
    onRefreshMcp.mockClear();
    onFetchMcpAudit.mockClear();
    await user.click(screen.getByRole('button', { name: /^刷新$/ }));
    await waitFor(() => {
      expect(onRefreshMcp).toHaveBeenCalledWith({
        includeSchemas: false,
        includeAudit: false,
      });
      expect(onFetchMcpAudit).toHaveBeenCalledTimes(1);
    });

    // 8. Open Modal 7 for soft_fail + fallbackUsed row
    await user.click(screen.getAllByRole('button',{name:/^详情/})[0]);
    const diagBtn = screen.getAllByRole('button', { name: /诊断详情/ })[0];
    await user.click(diagBtn);
    const detailDialog = screen.getByRole('dialog');
    expect(within(detailDialog).getByText('业务软失败')).toBeInTheDocument();
    expect(
      within(detailDialog).getByText(/Tier 4 紧凑骨架兜底降级/),
    ).toBeInTheDocument();
    expect(within(detailDialog).getByText('ORA-00942')).toBeInTheDocument();
    expect(
      within(detailDialog).getByRole('button', { name: /一键调大预算至 24,000/ }),
    ).toBeInTheDocument();
    await user.click(within(detailDialog).getByRole('button', { name: '关闭' }));
  });

  it('未传 onFetchMcpAudit 时自动请求 GET /api/mcp/audit，且清空审计与清空元数据缓存弹出确认框', async () => {
    const user = userEvent.setup();
    const onEditSpy = vi.fn();
    const setNotice = vi.fn();

    const fetchMock = vi.fn().mockImplementation(async () => ({
      ok: true,
      status: 200,
      text: async () =>
        JSON.stringify({
          items: [
            {
              seq: 1,
              time: '2026-12-26 14:30:00',
              tool: 'query_test_data',
              status: 'ok',
              ok: true,
              ms: 2300,
              responseChars: 4200,
              approxTokens: 1800,
            },
          ],
          total: 1,
          summary: {
            total: 1,
            okCount: 1,
            softFailCount: 0,
            errorCount: 0,
            truncatedCount: 0,
            fallbackCount: 0,
            avgMs: 2300,
            maxMs: 2300,
            totalTokens: 1800,
          },
          byTool: [],
        }),
    }));
    globalThis.fetch = fetchMock;

    render(
      <StatefulMcpHost
        initialMcp={createSampleMcp()}
        onEditSpy={onEditSpy}
        setNotice={setNotice}
      />,
    );

    // 1. Clear metadata cache confirmation dialog
    await user.click(screen.getByRole('tab', { name: /运行策略与 AI 指引/ }));
    await user.click(screen.getByText('元数据缓存与审计记录'));
    await user.click(screen.getByRole('button', { name: '清空缓存' }));
    const cacheConfirm = screen.getByRole('alertdialog');
    expect(
      within(cacheConfirm).getByText('确认清空表元数据缓存？'),
    ).toBeInTheDocument();
    await user.click(within(cacheConfirm).getByRole('button', { name: '取消' }));
    expect(onEditSpy).not.toHaveBeenCalled();

    await user.click(screen.getByRole('button', { name: '清空缓存' }));
    const cacheConfirm2 = screen.getByRole('alertdialog');
    await user.click(
      within(cacheConfirm2).getByRole('button', { name: '确认清空缓存' }),
    );
    await waitFor(() => {
      expect(onEditSpy).toHaveBeenCalledWith({ clearMetadataCache: true });
    });

    // 2. Tab 3 triggers real GET /api/mcp/audit with query params
    await user.click(screen.getByRole('tab', { name: /调用审计与诊断/ }));
    await waitFor(() => {
      expect(fetchMock).toHaveBeenCalledWith(
        expect.stringMatching(/^\/api\/mcp\/audit\?sortBy=seq&sortDir=desc&limit=20&offset=0$/),
        expect.objectContaining({ method: 'GET' }),
      );
    });

    // Trigger slow filter + keyword to verify query string serialization
    const statusGroup = screen.getByRole('radiogroup', { name: '审计状态筛选' });
    await user.click(within(statusGroup).getByRole('radio', { name: /慢调用 ≥2s/ }));
    await user.type(document.getElementById('mcp-audit-search'), 'timeout');
    await waitFor(() => {
      const lastUrl = fetchMock.mock.calls[fetchMock.mock.calls.length - 1][0];
      expect(lastUrl).toContain('/api/mcp/audit?');
      expect(lastUrl).toContain('minMs=2000');
      expect(lastUrl).toContain('keyword=timeout');
    });

    // 3. Clear audit confirmation dialog
    onEditSpy.mockClear();
    await user.click(screen.getByRole('button', { name: /清空审计/ }));
    const auditConfirm = screen.getByRole('alertdialog');
    expect(
      within(auditConfirm).getByText('确认清空 MCP 调用审计记录？'),
    ).toBeInTheDocument();
    await user.click(within(auditConfirm).getByRole('button', { name: '取消' }));
    expect(onEditSpy).not.toHaveBeenCalled();

    await user.click(screen.getByRole('button', { name: /清空审计/ }));
    const auditConfirm2 = screen.getByRole('alertdialog');
    await user.click(
      within(auditConfirm2).getByRole('button', { name: '确认清空审计' }),
    );
    await waitFor(() => {
      expect(onEditSpy).toHaveBeenCalledWith({ clearAudit: true });
    });
  });
});

describe('McpPage Modal 1：IDEA 插件接入与标准 4 步 Streamable HTTP 探针', () => {
  it('默认选中 JetBrains IDEA 插件卡片、支持 PowerShell 5.1 / curl 切换、展示 localhost 内网提醒并完成 4 步握手探活', async () => {
    const user = userEvent.setup();

    const makeHeaders = (map) => ({
      get: (key) => {
        const lower = String(key).toLowerCase();
        const found = Object.entries(map).find(([k]) => k.toLowerCase() === lower);
        return found ? found[1] : null;
      },
    });

    const fetchMock = vi
      .fn()
      // Step 1: initialize
      .mockResolvedValueOnce({
        ok: true,
        status: 200,
        headers: makeHeaders({
          'Content-Type': 'application/json; charset=utf-8',
          'MCP-Protocol-Version': '2025-03-26',
          'Mcp-Session-Id': 'sess-idea-12345678',
        }),
        json: async () => ({
          jsonrpc: '2.0',
          id: 1,
          result: {
            protocolVersion: '2025-03-26',
            serverInfo: { name: 'db-migration-tester', version: '0.9.0' },
          },
        }),
      })
      // Step 2: notifications/initialized -> HTTP 202
      .mockResolvedValueOnce({
        ok: true,
        status: 202,
        headers: makeHeaders({}),
      })
      // Step 3: tools/list
      .mockResolvedValueOnce({
        ok: true,
        status: 200,
        headers: makeHeaders({
          'Content-Type': 'application/json',
          'MCP-Protocol-Version': '2025-03-26',
        }),
        json: async () => ({
          jsonrpc: '2.0',
          id: 2,
          result: {
            tools: [
              { name: 'list_services' },
              { name: 'run_select_tests' },
              { name: 'analyze_failed_cases' },
            ],
          },
        }),
      })
      // Step 4: ping
      .mockResolvedValueOnce({
        ok: true,
        status: 200,
        headers: makeHeaders({ 'Content-Type': 'application/json' }),
        json: async () => ({
          jsonrpc: '2.0',
          id: 3,
          result: {},
        }),
      })
      // Step 5: best-effort DELETE /mcp session cleanup
      .mockResolvedValueOnce({
        ok: true,
        status: 204,
        headers: makeHeaders({}),
      });
    globalThis.fetch = fetchMock;

    render(<StatefulMcpHost initialMcp={createSampleMcp()} />);

    await user.click(screen.getByRole('button', { name: /接入配置与自检/ }));
    const dialog = screen.getByRole('region', { name: /客户端接入配置/ });

    // 1. Default selected JetBrains IDEA plugin card + IDEA instructions + streamable-http JSON
    const clientGroup = within(dialog).getByRole('radiogroup', { name: '客户端类型' });
    const ideaRadio = within(clientGroup).getByRole('radio', {
      name: 'JetBrains IDEA 插件（推荐）',
    });
    expect(ideaRadio).toHaveAttribute('aria-checked', 'true');
    expect(
      within(dialog).getByText(/JetBrains IDEA（Streamable HTTP）接入步骤/),
    ).toBeInTheDocument();
    expect(within(dialog).getByText(/"type": "streamable-http"/)).toBeInTheDocument();

    // 2. localhost intranet sharing warning (jsdom hostname defaults to localhost)
    expect(within(dialog).getByText(/内网共享提醒/)).toBeInTheDocument();
    expect(
      within(dialog).getByText(/分享给同事的 IDEA 插件时请将地址替换为本机内网 IP/),
    ).toBeInTheDocument();

    // 3. Switch to CLI tab -> default PowerShell 5.1, toggle to curl
    await user.click(within(clientGroup).getByRole('radio', { name: '命令行探测' }));
    const cliGroup = within(dialog).getByRole('radiogroup', { name: '命令行语法' });
    expect(
      within(cliGroup).getByRole('radio', { name: 'Windows PowerShell 5.1' }),
    ).toHaveAttribute('aria-checked', 'true');
    const snippetPre = dialog.querySelector('pre');
    expect(snippetPre).not.toBeNull();
    expect(snippetPre.textContent).toContain('Invoke-WebRequest');
    expect(snippetPre.textContent).toContain('Invoke-RestMethod');

    await user.click(within(cliGroup).getByRole('radio', { name: 'Linux / macOS curl' }));
    expect(snippetPre.textContent).toContain('curl -sS -i -X POST');
    expect(snippetPre.textContent).not.toContain('Invoke-RestMethod');

    // 4. Execute standard 4-step Streamable HTTP probe
    await user.click(within(dialog).getByRole('button', { name: /立即探测 \/mcp/ }));

    await waitFor(() => {
      expect(within(dialog).getByText(/握手成功/)).toBeInTheDocument();
    });

    // Verify all 4 probe POSTs + best-effort DELETE session cleanup
    expect(fetchMock).toHaveBeenCalledTimes(5);
    const req1 = JSON.parse(fetchMock.mock.calls[0][1].body);
    const req2 = JSON.parse(fetchMock.mock.calls[1][1].body);
    const req3 = JSON.parse(fetchMock.mock.calls[2][1].body);
    const req4 = JSON.parse(fetchMock.mock.calls[3][1].body);
    expect(req1.method).toBe('initialize');
    expect(req2.method).toBe('notifications/initialized');
    expect(req3.method).toBe('tools/list');
    expect(req4.method).toBe('ping');
    expect(fetchMock.mock.calls[4][1].method).toBe('DELETE');
    expect(fetchMock.mock.calls[4][1].headers['Mcp-Session-Id']).toBe('sess-idea-12345678');

    expect(fetchMock.mock.calls[1][1].headers['MCP-Protocol-Version']).toBe('2025-03-26');
    expect(fetchMock.mock.calls[1][1].headers['Mcp-Session-Id']).toBe('sess-idea-12345678');
    expect(fetchMock.mock.calls[2][1].headers['Mcp-Session-Id']).toBe('sess-idea-12345678');
    expect(fetchMock.mock.calls[3][1].headers['Mcp-Session-Id']).toBe('sess-idea-12345678');

    // Verify all 4 step cards & summary readout
    expect(within(dialog).getByText(/① initialize/)).toBeInTheDocument();
    expect(within(dialog).getByText(/Session sess-ide/)).toBeInTheDocument();
    expect(within(dialog).getByText(/② notifications\/initialized/)).toBeInTheDocument();
    expect(within(dialog).getByText(/HTTP 202 Accepted/)).toBeInTheDocument();
    expect(within(dialog).getByText(/③ tools\/list/)).toBeInTheDocument();
    expect(within(dialog).getByText(/3 项工具/)).toBeInTheDocument();
    expect(within(dialog).getByText(/④ ping/)).toBeInTheDocument();
    expect(within(dialog).getByText(/RTT \d+ ms/)).toBeInTheDocument();
    expect(within(dialog).getByText(/v0\.9\.0/)).toBeInTheDocument();
  });

  it('4 步探针覆盖 404 停用分支、网络异常分支与停用横幅一键启用', async () => {
    const user = userEvent.setup();
    const onEditSpy = vi.fn();

    const fetchMock = vi
      .fn()
      // 1st probe: HTTP 404 Disabled
      .mockResolvedValueOnce({
        ok: false,
        status: 404,
        text: async () => 'Disabled',
      })
      // 2nd probe: network exception
      .mockRejectedValueOnce(new TypeError('Failed to fetch'));
    globalThis.fetch = fetchMock;

    render(
      <StatefulMcpHost
        initialMcp={createSampleMcp({ enabled: false })}
        onEditSpy={onEditSpy}
      />,
    );

    await user.click(screen.getByRole('button', { name: /接入配置与自检/ }));
    const dialog = screen.getByRole('region', { name: /客户端接入配置/ });

    // Disabled notice banner in Modal 1
    expect(within(dialog).getByText(/404 Disabled/)).toBeInTheDocument();

    // Branch A: 404 Disabled
    await user.click(within(dialog).getByRole('button', { name: /立即探测 \/mcp/ }));
    await waitFor(() => {
      expect(within(dialog).getByText(/探测失败/)).toBeInTheDocument();
      expect(
        within(dialog).getByText(
          /MCP 服务当前已停用（HTTP 404 Disabled），请先启用服务后再探测/,
        ),
      ).toBeInTheDocument();
    });
    expect(within(dialog).getByText('HTTP 404')).toBeInTheDocument();
    expect(fetchMock).toHaveBeenCalledTimes(1);

    // Branch B: Network exception
    await user.click(within(dialog).getByRole('button', { name: /立即探测 \/mcp/ }));
    await waitFor(() => {
      expect(within(dialog).getByText(/Failed to fetch/)).toBeInTheDocument();
    });
    expect(within(dialog).queryByText(/握手成功/)).not.toBeInTheDocument();

    // One-click enable service inside Modal 1 banner
    await user.click(within(dialog).getByRole('button', { name: '立即启用服务' }));
    await waitFor(() => {
      expect(onEditSpy).toHaveBeenCalledWith({ enabled: true });
    });
  });
});

describe('ResourceMonitorDrawer：MCP 运行健康面板、有界线程池队列与 JDBC 并发许可', () => {
  it('完整渲染 sysInfo.mcp 健康摘要、4 个有界线程池队列深度告警与 JDBC availablePermits / maxActivePerSource', async () => {
    mockApi.mockImplementation(async (endpoint) => {
      if (endpoint === 'system/pools') {
        return {
          system: {
            heapPct: 38,
            heapUsedMb: 196,
            heapMaxMb: 512,
            javaVersion: '1.8.0_402',
            processors: 8,
            threadCount: 42,
            uptimeSec: 3725,
            dataDir: './migration-data',
            zeroRttReuseCount: 14,
            xmlCacheSize: 28,
            astCacheSize: 19,
          },
          summary: {
            poolCount: 3,
            activeConnections: 9,
            idleConnections: 3,
            totalConnections: 12,
            maxPoolSize: 52,
            threadsAwaitingConnection: 0,
            dynamicPoolCount: 2,
            configuredDatasourceCount: 3,
          },
          controlPlane: {
            name: 'H2 管控库',
            role: 'CONTROL_PLANE',
            dbType: 'H2',
            initialized: true,
            activeConnections: 1,
            idleConnections: 2,
            totalConnections: 3,
            maxPoolSize: 20,
          },
          datasources: [
            {
              datasourceId: 'ds-ora',
              name: 'Oracle-SIT-主库',
              role: 'source',
              dbType: 'Oracle',
              initialized: true,
              activeConnections: 8,
              idleConnections: 0,
              totalConnections: 8,
              maxPoolSize: 16,
              availablePermits: 0,
              maxActivePerSource: 8,
              poolName: 'JdbcPool-ds-ora',
            },
            {
              datasourceId: 'ds-gs',
              name: 'GaussDB-UAT-目标库',
              role: 'target',
              dbType: 'GaussDB',
              initialized: true,
              activeConnections: 0,
              idleConnections: 1,
              totalConnections: 1,
              maxPoolSize: 16,
              availablePermits: 1,
              maxActivePerSource: 8,
              poolName: 'JdbcPool-ds-gs',
            },
            {
              datasourceId: 'ds-bak',
              name: 'Oracle-备库',
              role: 'source',
              dbType: 'Oracle',
              initialized: false,
              activeConnections: 0,
              idleConnections: 0,
              totalConnections: 0,
              maxPoolSize: 8,
              availablePermits: 8,
              maxActivePerSource: 8,
              url: 'jdbc:oracle:thin:@//10.0.0.9:1521/ORCL',
            },
          ],
        };
      }
      if (endpoint === 'system/info') {
        return {
          caches: {
            metadataCacheEntries: 12,
            metadataCacheHits: 86,
          },
          pools: [
            {
              datasourceId: 'ds-gs',
              availablePermits: 1,
              maxActivePerSource: 8,
            },
          ],
          mcp: {
            enabled: true,
            compactCatalog: true,
            activeToolCount: 21,
            totalTools: 26,
            totalCalls: 48,
            okCount: 40,
            softFailCount: 5,
            errorCount: 3,
            truncatedCount: 4,
            fallbackCount: 1,
            metaCache: {
              size: 12,
              hits: 86,
              misses: 14,
              ttlSeconds: 300,
            },
            pools: [
              {
                name: 'mcp-rpc-batch',
                active: 2,
                poolSize: 4,
                maxPoolSize: 4,
                queueSize: 0,
                queueCapacity: 64,
              },
              {
                name: 'mcp-exec',
                active: 4,
                poolSize: 4,
                maxPoolSize: 4,
                queueSize: 52,
                queueCapacity: 64,
              },
              {
                name: 'mcp-sample',
                active: 1,
                poolSize: 2,
                maxPoolSize: 4,
                queueSize: 8,
                queueCapacity: 64,
              },
              {
                name: 'mcp-conn',
                active: 0,
                poolSize: 1,
                maxPoolSize: 4,
                queueSize: 0,
                queueCapacity: 64,
              },
            ],
          },
        };
      }
      return {};
    });

    renderWithConfirm(
      <ResourceMonitorDrawer open onClose={vi.fn()} onPoolChanged={vi.fn()} />,
    );

    const drawer = await screen.findByRole('dialog', {
      name: '系统资源与连接池实时监控',
    });

    await waitFor(() => {
      expect(within(drawer).getByText('MCP 运行健康与线程池')).toBeInTheDocument();
    });

    // 1. MCP health summary header & 6 metrics
    expect(within(drawer).getByText('运行中')).toBeInTheDocument();
    expect(within(drawer).getByText(/有效工具\s*21\s*\/\s*26/)).toBeInTheDocument();

    const checkMetric = (label, expectedVal) => {
      const card = within(drawer).getByText(label).parentElement;
      expect(within(card).getByText(String(expectedVal))).toBeInTheDocument();
    };
    checkMetric('近期调用', 48);
    checkMetric('成功', 40);
    checkMetric('软失败', 5);
    checkMetric('错误', 3);
    checkMetric('截断', 4);
    checkMetric('降级', 1);

    // Metadata cache strip rendered once inside MCP section (not duplicated in runtime strip)
    expect(within(drawer).getAllByText('MCP 表元数据缓存')).toHaveLength(1);
    expect(within(drawer).getByText(/12\s*条\s*·\s*命中\s*86\s*\/\s*未命中\s*14\s*·\s*TTL\s*300s/)).toBeInTheDocument();

    // 2. Bounded MCP thread pools & queue depth alerts
    expect(within(drawer).getByText('mcp-rpc-batch')).toBeInTheDocument();
    expect(within(drawer).getByText('mcp-exec')).toBeInTheDocument();
    expect(within(drawer).getByText('mcp-sample')).toBeInTheDocument();
    expect(within(drawer).getByText('mcp-conn')).toBeInTheDocument();

    // mcp-exec queue 52/64 (>= 75%) -> hot red card
    const execPoolCard = within(drawer).getByText('mcp-exec').closest('div.rounded-\\[7px\\]');
    expect(within(execPoolCard).getByText('队列 52/64')).toBeInTheDocument();
    expect(within(execPoolCard).getByText('线程 4/4')).toBeInTheDocument();
    expect(execPoolCard.className).toContain('bg-[#fef2f2]');

    // mcp-sample queue 8/64 (> 0, < 75%) -> amber card
    const samplePoolCard = within(drawer).getByText('mcp-sample').closest('div.rounded-\\[7px\\]');
    expect(within(samplePoolCard).getByText('队列 8/64')).toBeInTheDocument();
    expect(within(samplePoolCard).getByText('线程 2/4')).toBeInTheDocument();
    expect(samplePoolCard.className).toContain('bg-[#fffbeb]');

    // 3. JDBC per-datasource semaphore permits (availablePermits / maxActivePerSource)
    // Oracle-SIT: 0/8 -> red badge
    const oraCard = within(drawer).getByText('Oracle-SIT-主库').closest('.pool-item-card');
    const oraPermitPill = within(oraCard).getByText('许可 0/8');
    expect(oraPermitPill.className).toContain('pill-red');
    expect(within(oraCard).getByText(/并发许可 0\/8/)).toBeInTheDocument();

    // GaussDB-UAT: 1/8 -> amber badge
    const gsCard = within(drawer).getByText('GaussDB-UAT-目标库').closest('.pool-item-card');
    const gsPermitPill = within(gsCard).getByText('许可 1/8');
    expect(gsPermitPill.className).toContain('pill-amber');
    expect(within(gsCard).getByText(/并发许可 1\/8/)).toBeInTheDocument();

    // Oracle-备库 (standby uninitialized): 8/8 -> green badge
    const bakCard = within(drawer).getByText('Oracle-备库').closest('.pool-item-card');
    const bakPermitPill = within(bakCard).getByText('许可 8/8');
    expect(bakPermitPill.className).toContain('pill-green');
    expect(within(bakCard).getByText(/并发许可 8\/8/)).toBeInTheDocument();
  });

  it('MCP 停用态显示「已停用」，且 system/info 失败时抽屉仍优雅降级展示连接池', async () => {
    mockApi.mockImplementation(async (endpoint) => {
      if (endpoint === 'system/pools') {
        return {
          system: { heapPct: 15, heapUsedMb: 80, heapMaxMb: 512, javaVersion: '1.8', processors: 4, threadCount: 16, uptimeSec: 30 },
          summary: { poolCount: 1, activeConnections: 0, idleConnections: 1, totalConnections: 1, maxPoolSize: 20, threadsAwaitingConnection: 0, dynamicPoolCount: 0, configuredDatasourceCount: 0 },
          controlPlane: { name: 'H2', role: 'CONTROL_PLANE', dbType: 'H2', initialized: true, activeConnections: 0, idleConnections: 1, totalConnections: 1, maxPoolSize: 20 },
          datasources: [],
        };
      }
      if (endpoint === 'system/info') {
        return {
          mcp: {
            enabled: false,
            activeToolCount: 0,
            totalTools: 26,
            totalCalls: 0,
            okCount: 0,
            softFailCount: 0,
            errorCount: 0,
            truncatedCount: 0,
            fallbackCount: 0,
            pools: [],
          },
        };
      }
      return {};
    });

    const { unmount } = renderWithConfirm(
      <ResourceMonitorDrawer open onClose={vi.fn()} onPoolChanged={vi.fn()} />,
    );

    await waitFor(() => {
      expect(screen.getByText('MCP 运行健康与线程池')).toBeInTheDocument();
      expect(screen.getByText('已停用')).toBeInTheDocument();
    });
    unmount();

    // Now simulate system/info error -> drawer still renders without MCP panel
    mockApi.mockImplementation(async (endpoint) => {
      if (endpoint === 'system/pools') {
        return {
          system: { heapPct: 12, heapUsedMb: 60, heapMaxMb: 512, javaVersion: '1.8', processors: 4, threadCount: 12, uptimeSec: 10 },
          summary: { poolCount: 1, activeConnections: 0, idleConnections: 1, totalConnections: 1, maxPoolSize: 20, threadsAwaitingConnection: 0, dynamicPoolCount: 0, configuredDatasourceCount: 0 },
          controlPlane: { name: 'H2', role: 'CONTROL_PLANE', dbType: 'H2', initialized: true, activeConnections: 0, idleConnections: 1, totalConnections: 1, maxPoolSize: 20 },
          datasources: [],
        };
      }
      throw new Error('info endpoint unavailable');
    });

    renderWithConfirm(
      <ResourceMonitorDrawer open onClose={vi.fn()} onPoolChanged={vi.fn()} />,
    );

    await waitFor(() => {
      expect(screen.getByText('平台内置库连接池')).toBeInTheDocument();
    });
    expect(screen.queryByText('MCP 运行健康与线程池')).not.toBeInTheDocument();
  });
});

describe('McpPage 回归：parseExact JSON.rawJSON 浮点统计渲染防白屏', () => {
  it('当 mcp/settings 与 mcp/audit 经 parseExact 解析含小数指标（avgMs/hitRate/pct128k）时不抛 TypeError 且三页签均可正常渲染', async () => {
    const user = userEvent.setup();
    const base = createSampleMcp();
    const rawJson = JSON.stringify({
      ...base,
      catalogStats: { ...base.catalogStats, pct128k: 3.73 },
      catalogStatsCompact: { ...base.catalogStatsCompact, pct128k: 3.73 },
      catalogStatsFull: { ...base.catalogStatsFull, pct128k: 6.67 },
      metadataCache: {
        size: 3,
        negativeEntries: 0,
        hits: 8,
        misses: 2,
        hitRate: 0.8,
        ttlSeconds: 300,
      },
      auditSummary: {
        ...base.auditSummary,
        avgMs: 105.6,
        avgResponseChars: 1280.5,
      },
      auditByTool: [
        {
          tool: 'get_pending_cases',
          calls: 6,
          okCount: 5,
          softFailCount: 1,
          errorCount: 0,
          truncatedCount: 1,
          fallbackCount: 0,
          totalTokens: 2100,
          avgMs: 175.33,
          maxMs: 420,
          cacheHits: 2,
          retryAlert: false,
        },
      ],
    });
    // Ensure decimal literals remain in JSON and get converted by parseExact (JSON.rawJSON in modern runtimes)
    expect(rawJson).toContain('105.6');
    expect(rawJson).toContain('175.33');
    const exactMcp = parseExact(rawJson);

    const onFetchMcpAudit = vi.fn(async () =>
      parseExact(
        JSON.stringify({
          total: 1,
          items: exactMcp.audit.slice(0, 1),
          summary: {
            ...base.auditSummary,
            avgMs: 105.6,
            avgResponseChars: 0.0,
          },
          byTool: [
            {
              tool: 'get_pending_cases',
              calls: 6,
              okCount: 5,
              softFailCount: 1,
              errorCount: 0,
              truncatedCount: 1,
              fallbackCount: 0,
              totalTokens: 2100,
              avgMs: 175.33,
              maxMs: 420,
              cacheHits: 2,
              retryAlert: false,
            },
          ],
        }),
      ),
    );

    renderWithConfirm(
      <McpPage
        mcp={exactMcp}
        busyKey=""
        runAction={noopRunAction}
        setNotice={vi.fn()}
        onEditMcp={vi.fn(async () => exactMcp)}
        onRefreshMcp={vi.fn(async () => exactMcp)}
        onFetchMcpAudit={onFetchMcpAudit}
        onDirtyChange={vi.fn()}
      />,
    );

    // Tab 1 (Policy) renders cleanly with rounded avgMs (106ms) and cache hitRate (80%)
    expect(screen.getByText(/服务运行中/)).toBeInTheDocument();
    expect(screen.getByText(/均 106ms/)).toBeInTheDocument();
    await user.click(screen.getByRole('tab', { name: /运行策略与 AI 指引/ }));
    await user.click(screen.getByText('元数据缓存与审计记录'));
    expect(screen.getByText('80%')).toBeInTheDocument();

    // Tab 2 (Tools) renders cleanly
    await user.click(screen.getByRole('tab', { name: /工具目录与说明/ }));
    expect(screen.getByText('list_services')).toBeInTheDocument();

    // Tab 3 (Audit) renders cleanly with auditByTool avgMs = 175ms
    await user.click(screen.getByRole('tab', { name: /调用审计与诊断/ }));
    await waitFor(() => {
      expect(onFetchMcpAudit).toHaveBeenCalled();
    });
    await user.click(screen.getByRole('radio',{name:'按工具汇总'}));
    expect(screen.getByText('175ms')).toBeInTheDocument();
  });
});

describe('MCP 工作台与监控抽屉专项回归（P0/P1/P2 修复验证）', () => {
  it('单个开关保存失败时回滚，编辑中的说明不丢失', async () => {
    const user = userEvent.setup();
    const edit = vi.fn().mockRejectedValue(new Error('模拟失败'));
    const failed = vi.fn();
    render(<ConfirmProvider><McpPage mcp={createSampleMcp()} onEditMcp={edit}
      runAction={async (_,fn)=>fn().catch(failed)} /></ConfirmProvider>);
    const description = document.getElementById('mcp-modal-tool-desc');
    await user.clear(description);
    await user.type(description,'保留草稿');
    const control = document.getElementById('mcp-tool-enable-list_services');
    await user.click(control);
    await waitFor(()=>expect(failed).toHaveBeenCalledOnce());
    expect(control).toHaveAttribute('aria-checked','true');
    expect(description).toHaveValue('保留草稿');
    expect(edit).toHaveBeenCalledWith({disabledTools:['list_services']});
  });

  it('开关只提交状态，切换工具保留草稿，单独保存说明不提交其他更改', async () => {
    const user = userEvent.setup();
    const onEditSpy = vi.fn();
    const setNotice = vi.fn();

    render(
      <StatefulMcpHost
        initialMcp={createSampleMcp()}
        onEditSpy={onEditSpy}
        setNotice={setNotice}
      />,
    );

    expect(screen.getByRole('tab',{name:/工具目录与说明/})).toHaveAttribute('aria-selected','true');
    await user.click(screen.getByText('scan_sql_changes'));
    const desc = () => document.getElementById('mcp-modal-tool-desc');
    await user.clear(desc());
    await user.type(desc(), '草稿新说明');
    await user.click(document.getElementById('mcp-tool-enable-list_services'));
    expect(onEditSpy).toHaveBeenCalledWith({disabledTools:['list_services']});
    expect(desc()).toHaveValue('草稿新说明');
    await user.click(screen.getByText('list_services'));
    await user.click(screen.getByText('scan_sql_changes'));
    expect(desc()).toHaveValue('草稿新说明');
    await user.click(screen.getByRole('button',{name:'保存说明'}));
    expect(onEditSpy).toHaveBeenLastCalledWith({rules:{scan_sql_changes:'草稿新说明'}});
    expect(onEditSpy).toHaveBeenCalledTimes(2);
  });

  it('Modal 1 探针：Step 4 ping 失败不显示绿色握手成功（改显示琥珀色部分通过告警），且非 JSON 响应给出清晰诊断', async () => {
    const user = userEvent.setup();
    const makeHeaders = (map) => ({
      get: (key) => {
        const lower = String(key).toLowerCase();
        const found = Object.entries(map).find(([k]) => k.toLowerCase() === lower);
        return found ? found[1] : null;
      },
    });

    const fetchMock = vi
      .fn()
      // Probe 1: Steps 1-3 OK, Step 4 ping returns HTTP 503
      .mockResolvedValueOnce({
        ok: true,
        status: 200,
        headers: makeHeaders({
          'Content-Type': 'application/json',
          'MCP-Protocol-Version': '2025-03-26',
          'Mcp-Session-Id': 'sess-ping-fail',
        }),
        json: async () => ({
          jsonrpc: '2.0',
          id: 1,
          result: { protocolVersion: '2025-03-26', serverInfo: { version: '0.9.0' } },
        }),
      })
      .mockResolvedValueOnce({ ok: true, status: 202, headers: makeHeaders({}) })
      .mockResolvedValueOnce({
        ok: true,
        status: 200,
        headers: makeHeaders({ 'Content-Type': 'application/json' }),
        json: async () => ({
          jsonrpc: '2.0',
          id: 2,
          result: { tools: [{ name: 'list_services' }] },
        }),
      })
      .mockResolvedValueOnce({
        ok: false,
        status: 503,
        headers: makeHeaders({ 'Content-Type': 'application/json' }),
      })
      // Best-effort DELETE /mcp session cleanup for Probe 1
      .mockResolvedValueOnce({
        ok: true,
        status: 204,
        headers: makeHeaders({}),
      })
      // Probe 2: Step 1 returns text/html non-JSON page
      .mockResolvedValueOnce({
        ok: true,
        status: 200,
        headers: makeHeaders({ 'Content-Type': 'text/html; charset=utf-8' }),
        text: async () => '<html><body>Nginx Gateway</body></html>',
      });
    globalThis.fetch = fetchMock;

    render(<StatefulMcpHost initialMcp={createSampleMcp()} />);
    await user.click(screen.getByRole('button', { name: /接入配置与自检/ }));
    const dialog = screen.getByRole('region', { name: /客户端接入配置/ });

    // Run Probe 1 -> Step 4 ping failure must NOT render green "握手成功"
    await user.click(within(dialog).getByRole('button', { name: /立即探测 \/mcp/ }));
    await waitFor(() => {
      expect(
        within(dialog).getByText(/部分通过（ping 探活异常）/),
      ).toBeInTheDocument();
    });
    expect(within(dialog).queryByText(/握手成功/)).not.toBeInTheDocument();
    expect(within(dialog).getAllByText(/HTTP 503/).length).toBeGreaterThanOrEqual(1);

    // Run Probe 2 -> Non-JSON Content-Type produces clean diagnostic message
    await user.click(within(dialog).getByRole('button', { name: /立即探测 \/mcp/ }));
    await waitFor(() => {
      expect(within(dialog).getByText(/探测失败/)).toBeInTheDocument();
      expect(within(dialog).getByText(/返回了非 JSON 响应/)).toBeInTheDocument();
    });
  });

  it('Tab 3 审计：手动刷新失败抛出错误提示、静默轮询重叠不卡死 loading、清空审计拦截在途旧响应、页码切换单次请求与全局刷新联动', async () => {
    const user = userEvent.setup();
    const setNotice = vi.fn();

    let resolveInFlight;
    const onFetchMcpAudit = vi
      .fn()
      // 1. Initial load on Tab 3 (returns 25 items total so page 2 exists)
      .mockResolvedValueOnce({
        items: [
          {
            seq: 10,
            time: '2026-12-26 15:00:00',
            tool: 'list_services',
            status: 'ok',
            ok: true,
            ms: 20,
            responseChars: 200,
          },
        ],
        total: 25,
        summary: { total: 25, okCount: 25, softFailCount: 0, errorCount: 0, truncatedCount: 0, fallbackCount: 0, avgMs: 20, maxMs: 20, totalTokens: 100 },
        byTool: [],
      })
      // 2. Manual refresh fails
      .mockRejectedValueOnce(new Error('audit db timeout'))
      // 3. Go to page 2
      .mockResolvedValueOnce({
        items: [
          {
            seq: 2,
            time: '2026-12-26 14:50:00',
            tool: 'list_services',
            status: 'ok',
            ok: true,
            ms: 15,
            responseChars: 150,
          },
        ],
        total: 25,
        summary: { total: 25, okCount: 25, softFailCount: 0, errorCount: 0, truncatedCount: 0, fallbackCount: 0, avgMs: 20, maxMs: 20, totalTokens: 100 },
        byTool: [],
      })
      // 4. Filter change while on page 2 -> single fetch with offset=0 (no double fetch!)
      .mockResolvedValueOnce({
        items: [
          {
            seq: 11,
            time: '2026-12-26 15:05:00',
            tool: 'run_select_tests',
            status: 'ok',
            ok: true,
            ms: 40,
            responseChars: 500,
          },
        ],
        total: 1,
        summary: { total: 25, okCount: 25, softFailCount: 0, errorCount: 0, truncatedCount: 0, fallbackCount: 0, avgMs: 20, maxMs: 20, totalTokens: 100 },
        byTool: [],
      })
      // 5. Global auditRefreshToken bump -> stays in-flight while user clears audit
      .mockImplementationOnce(
        () =>
          new Promise((resolve) => {
            resolveInFlight = resolve;
          }),
      );

    function TokenHost() {
      const [token, setToken] = useState(0);
      const [mcp, setMcp] = useState(() =>
        createSampleMcp({
          auditSummary: { total: 25, okCount: 25, softFailCount: 0, errorCount: 0, truncatedCount: 0, fallbackCount: 0, avgMs: 20, maxMs: 20, totalTokens: 100 },
        }),
      );
      return (
        <ConfirmProvider>
          <button type="button" onClick={() => setToken((n) => n + 1)}>
            trigger-global-refresh
          </button>
          <McpPage
            mcp={mcp}
            busyKey=""
            runAction={noopRunAction}
            setNotice={setNotice}
            onEditMcp={async (patch) => {
              if (patch.clearAudit) {
                const next = {
                  ...mcp,
                  audit: [],
                  auditByTool: [],
                  auditSummary: { total: 0, okCount: 0, softFailCount: 0, errorCount: 0, truncatedCount: 0, fallbackCount: 0, avgMs: 0, maxMs: 0, totalTokens: 0 },
                };
                setMcp(next);
                return next;
              }
              return mcp;
            }}
            onRefreshMcp={vi.fn().mockResolvedValue(mcp)}
            onFetchMcpAudit={onFetchMcpAudit}
            onDirtyChange={vi.fn()}
            auditRefreshToken={token}
          />
        </ConfirmProvider>
      );
    }

    render(<TokenHost />);
    await user.click(screen.getByRole('tab', { name: /调用审计与诊断/ }));
    await waitFor(() => {
      expect(onFetchMcpAudit).toHaveBeenCalledTimes(1);
    });

    // Manual refresh fails -> surfaces error toast, NOT green '调用审计已刷新'
    setNotice.mockClear();
    await user.click(screen.getByRole('button', { name: /^刷新$/ }));
    await waitFor(() => {
      expect(setNotice).toHaveBeenCalledWith('audit db timeout', 'error');
    });
    expect(setNotice).not.toHaveBeenCalledWith('调用审计已刷新', 'success');

    // Go to page 2
    await user.click(screen.getByRole('button', { name: '下一页' }));
    await waitFor(() => {
      expect(onFetchMcpAudit).toHaveBeenCalledTimes(3);
      expect(onFetchMcpAudit).toHaveBeenLastCalledWith(
        expect.objectContaining({ offset: 20 }),
      );
    });

    // Change filter while on page 2 -> resets to page 0 in ONE single fetch (total calls = 4, not 5)
    const statusGroup = screen.getByRole('radiogroup', { name: '审计状态筛选' });
    await user.click(within(statusGroup).getByRole('radio', { name: /成功/ }));
    await waitFor(() => {
      expect(onFetchMcpAudit).toHaveBeenCalledTimes(4);
      expect(onFetchMcpAudit).toHaveBeenLastCalledWith(
        expect.objectContaining({ status: 'ok', offset: 0 }),
      );
    });

    // Trigger global refresh (in-flight), then clear audit BEFORE it resolves
    await user.click(screen.getByRole('button', { name: 'trigger-global-refresh' }));
    await waitFor(() => {
      expect(onFetchMcpAudit).toHaveBeenCalledTimes(5);
      expect(resolveInFlight).toBeTypeOf('function');
    });

    await user.click(screen.getByRole('button', { name: /清空审计/ }));
    const confirmDialog = screen.getByRole('alertdialog');
    await user.click(within(confirmDialog).getByRole('button', { name: '确认清空审计' }));

    await waitFor(() => {
      expect(screen.getByText('暂无 MCP 调用记录')).toBeInTheDocument();
    });

    // Resolve the stale in-flight audit response -> must NOT resurrect cleared rows!
    await act(async () => {
      resolveInFlight({
        items: [
          {
            seq: 99,
            time: '2026-12-26 15:10:00',
            tool: 'zombie_row_tool',
            status: 'ok',
            ok: true,
            ms: 10,
            responseChars: 50,
          },
        ],
        total: 1,
        summary: { total: 1, okCount: 1, softFailCount: 0, errorCount: 0, truncatedCount: 0, fallbackCount: 0, avgMs: 10, maxMs: 10, totalTokens: 20 },
        byTool: [],
      });
    });
    expect(screen.queryByText('zombie_row_tool')).not.toBeInTheDocument();
    expect(screen.getByText('暂无 MCP 调用记录')).toBeInTheDocument();
  });

  it('customStats 基于服务端已保存状态比对默认值（草稿改回默认仍可重置服务端自定义配置）及旧入口继承禁用与字符数展示', async () => {
    const user = userEvent.setup();
    const initialMcp = createSampleMcp({
      guide: '服务端已保存的自定义指引',
      maxResponseChars: 24000,
      metaCacheTtlSeconds: 600,
      defaultMetaCacheTtlSeconds: 300,
      defaultAuditRetentionCount: 1000,
      compactCatalog: false,
      rules: {
        ...createSampleMcp().rules,
        generate_test_parameters: '并发采样并验证用例参数',
      },
      defaultRules: {
        ...createSampleMcp().defaultRules,
        generate_test_parameters: '并发采样并验证用例参数',
      },
      effectiveCatalogPreview: {
        ...createSampleMcp().effectiveCatalogPreview,
        generate_test_parameters: {
          description: '精简：并发采样参数',
          compactChars: 110,
          fullChars: 260,
          legacy: false,
          inputSchema: { type: 'object', properties: { ids: { type: 'array', items: { type: 'string' } } } },
        },
        sample_test_data: {
          description: '旧版采样入口',
          compactChars: 0,
          fullChars: 200,
          legacy: true,
          inputSchema: { type: 'object', properties: { service: { type: 'string' } } },
        },
      },
    });

    render(<StatefulMcpHost initialMcp={initialMcp} />);

    await user.click(screen.getByRole('tab', { name: /运行策略与 AI 指引/ }));
    await user.click(screen.getByText('元数据缓存与审计记录'));
    // Edit draft guide & budget back to exact defaults WITHOUT saving
    const guideBox = document.getElementById('guide');
    await user.clear(guideBox);
    await user.type(guideBox, initialMcp.defaultGuide);
    await user.click(screen.getByRole('button', { name: '12k 均衡 (默认)' }));
    await user.click(screen.getByRole('button', { name: '300s (默认)' }));

    // Reset button MUST remain enabled because server-saved config is still customized!
    const resetBtn = screen.getByRole('button', { name: /恢复默认配置/ });
    expect(resetBtn).not.toBeDisabled();

    // Toggle compactCatalog false -> true in draft (live compact preview scales tokens down)
    const compactSwitch = document.getElementById('mcp-compact-catalog');
    expect(compactSwitch).toHaveAttribute('data-state', 'unchecked');
    await user.click(compactSwitch);
    expect(compactSwitch).toHaveAttribute('data-state', 'checked');

    // Switch to Tab 2: legacy tool with compactChars === 0 shows 「隐藏 · 完整 200字」
    await user.click(screen.getByRole('tab', { name: /工具目录与说明/ }));
    expect(screen.getByText(/隐藏 · 完整 200字/)).toBeInTheDocument();
    expect(screen.queryByText(/\(0\/200字\)/)).not.toBeInTheDocument();

    // Disable core tool generate_test_parameters -> sample_test_data shows inherited-disabled badge with ' · ' separator
    await user.click(
      document.getElementById('mcp-tool-enable-generate_test_parameters'),
    );
    const inheritedBadge = screen.getByText(
      /·\s*继承禁用（generate_test_parameters）/,
    );
    expect(inheritedBadge).toBeInTheDocument();
    expect(inheritedBadge.closest('button').textContent).toContain(
      'sample_test_data · 继承禁用（generate_test_parameters）',
    );
  });

  it('ResourceMonitorDrawer：释放连接池不导致 3s 自动刷新/刷新按钮死锁，静默失败显示过期告警，且 system.mcp 已内嵌时不重复请求 system/info', async () => {
    vi.useFakeTimers({ shouldAdvanceTime: true });
    const user = userEvent.setup({ advanceTimers: vi.advanceTimersByTime });

    let poolsCallCount = 0;
    let resolveManualRefresh = null;
    const makeSnapWithMcp = (ds1Init = true) => ({
      system: {
        heapPct: 32,
        heapUsedMb: 160,
        heapMaxMb: 512,
        javaVersion: '1.8',
        processors: 8,
        threadCount: 24,
        uptimeSec: 120,
        mcp: {
          enabled: true,
          activeToolCount: 21,
          totalTools: 26,
          totalCalls: 10,
          okCount: 10,
          softFailCount: 0,
          errorCount: 0,
          truncatedCount: 0,
          fallbackCount: 0,
          pools: [],
        },
      },
      summary: {
        poolCount: ds1Init ? 2 : 1,
        activeConnections: 0,
        idleConnections: ds1Init ? 2 : 1,
        totalConnections: ds1Init ? 2 : 1,
        maxPoolSize: 36,
        threadsAwaitingConnection: 0,
        dynamicPoolCount: ds1Init ? 1 : 0,
        configuredDatasourceCount: 1,
      },
      controlPlane: {
        name: 'H2',
        role: 'CONTROL_PLANE',
        dbType: 'H2',
        initialized: true,
        activeConnections: 0,
        idleConnections: 1,
        totalConnections: 1,
        maxPoolSize: 20,
      },
      datasources: [
        {
          datasourceId: 'ds-1',
          name: 'Oracle-SIT',
          role: 'source',
          dbType: 'Oracle',
          initialized: ds1Init,
          activeConnections: 0,
          idleConnections: ds1Init ? 1 : 0,
          totalConnections: ds1Init ? 1 : 0,
          maxPoolSize: 16,
          availablePermits: 8,
          maxActivePerSource: 8,
        },
      ],
    });

    mockApi.mockImplementation(async (endpoint) => {
      if (endpoint === 'system/pools') {
        poolsCallCount += 1;
        if (poolsCallCount === 1) return makeSnapWithMcp(true);
        if (poolsCallCount === 2) {
          // Manual refresh held in-flight while user clicks Evict!
          return new Promise((resolve) => {
            resolveManualRefresh = resolve;
          });
        }
        if (poolsCallCount === 3) {
          throw new Error('network down');
        }
        return makeSnapWithMcp(false);
      }
      if (endpoint === 'system/pools/evict') {
        return makeSnapWithMcp(false);
      }
      return {};
    });

    try {
      renderWithConfirm(
        <ResourceMonitorDrawer open onClose={vi.fn()} onPoolChanged={vi.fn()} />,
      );

      await waitFor(() => {
        expect(screen.getByText('Oracle-SIT')).toBeInTheDocument();
      });

      // Because snap.system.mcp is already present, system/info is NOT redundantly called!
      expect(
        mockApi.mock.calls.filter(([ep]) => ep === 'system/info'),
      ).toHaveLength(0);

      // Start a manual refresh that stays in-flight
      await user.click(screen.getByRole('button', { name: '刷新' }));
      expect(screen.getByRole('button', { name: /刷新中/ })).toBeInTheDocument();

      // While manual refresh is in-flight, evict ds-1 -> bumps reqSeqRef
      await user.click(screen.getByRole('button', { name: /释放/ }));
      await user.click(screen.getByRole('button', { name: '确认释放' }));

      await waitFor(() => {
        expect(screen.getByText('未激活 · 懒加载')).toBeInTheDocument();
      });

      // Resolve the superseded manual refresh -> spinner MUST clear and NOT freeze!
      await act(async () => {
        resolveManualRefresh(makeSnapWithMcp(true));
      });
      await waitFor(() => {
        expect(screen.getByRole('button', { name: '刷新' })).toBeInTheDocument();
      });

      // Advance 3s -> silent auto-refresh fires (NOT deadlocked!), fails with 'network down' -> shows amber stale banner!
      await act(async () => {
        await vi.advanceTimersByTimeAsync(3100);
      });
      await waitFor(() => {
        expect(screen.getByRole('status')).toHaveTextContent(
          /自动刷新失败（network down）/,
        );
      });

      // Advance another 3s -> next silent tick recovers and clears stale warning!
      await act(async () => {
        await vi.advanceTimersByTimeAsync(3100);
      });
      await waitFor(() => {
        expect(screen.queryByRole('status')).not.toBeInTheDocument();
      });
    } finally {
      vi.useRealTimers();
    }
  });

  it('Tab 3 手动刷新与 5s 自动刷新调用 onRefreshMcp 均携带 { includeSchemas: false, includeAudit: false }，避免重复 H2 审计聚合', async () => {
    vi.useFakeTimers({ shouldAdvanceTime: true });
    const user = userEvent.setup({ advanceTimers: vi.advanceTimersByTime });
    const onRefreshMcp = vi.fn().mockResolvedValue({});
    const onFetchMcpAudit = vi.fn().mockResolvedValue({
      items: [
        {
          seq: 201,
          time: '2026-12-26 16:00:00',
          tool: 'get_table_metadata',
          status: 'soft_fail',
          ok: false,
          ms: 140,
          responseChars: 680,
          errorCategory: 'METADATA_DEGRADED',
          error: '目标端表元数据降级：仅返回源端字段结构',
        },
      ],
      total: 1,
      summary: {
        total: 1,
        okCount: 0,
        softFailCount: 1,
        errorCount: 0,
        truncatedCount: 0,
        fallbackCount: 0,
        avgMs: 140,
        maxMs: 140,
        totalTokens: 290,
      },
      byTool: [],
    });

    try {
      render(
        <StatefulMcpHost
          initialMcp={createSampleMcp()}
          onRefreshMcp={onRefreshMcp}
          onFetchMcpAudit={onFetchMcpAudit}
        />,
      );

      await user.click(screen.getByRole('tab', { name: /调用审计与诊断/ }));
      await waitFor(() => {
        expect(onFetchMcpAudit).toHaveBeenCalledTimes(1);
      });

      // Soft-fail diagnostic summary & inline error details rendered clearly
      expect(
        screen.getByText(/业务软失败（如批量校验未通过、参数采样未命中、EXPLAIN 报错或单侧\/内嵌元数据降级）/),
      ).toBeInTheDocument();
      expect(screen.getByText('METADATA_DEGRADED')).toBeInTheDocument();
      expect(
        screen.getByText('目标端表元数据降级：仅返回源端字段结构'),
      ).toBeInTheDocument();

      // Quick filter button toggles soft_fail filter
      await user.click(screen.getByRole('button', { name: /筛选软失败记录/ }));
      await waitFor(() => {
        expect(onFetchMcpAudit).toHaveBeenLastCalledWith(
          expect.objectContaining({ status: 'soft_fail' }),
        );
      });

      // 1. Manual refresh -> { includeSchemas: false, includeAudit: false }
      onRefreshMcp.mockClear();
      onFetchMcpAudit.mockClear();
      await user.click(screen.getByRole('button', { name: /^刷新$/ }));
      await waitFor(() => {
        expect(onRefreshMcp).toHaveBeenCalledTimes(1);
        expect(onRefreshMcp).toHaveBeenCalledWith({
          includeSchemas: false,
          includeAudit: false,
        });
        expect(onFetchMcpAudit).toHaveBeenCalledTimes(1);
      });

      // 2. Enable 5s auto-refresh -> auditFetcher runs every 5s while onRefreshMcp throttles to every 3rd tick (15s)
      onRefreshMcp.mockClear();
      onFetchMcpAudit.mockClear();
      await user.click(document.getElementById('mcp-audit-auto'));

      // Tick 1 (5s): only onFetchMcpAudit runs
      await act(async () => {
        await vi.advanceTimersByTimeAsync(5000);
      });
      await waitFor(() => {
        expect(onFetchMcpAudit).toHaveBeenCalledTimes(1);
      });
      expect(onRefreshMcp).toHaveBeenCalledTimes(0);

      // Tick 2 (10s): only onFetchMcpAudit runs
      await act(async () => {
        await vi.advanceTimersByTimeAsync(5000);
      });
      await waitFor(() => {
        expect(onFetchMcpAudit).toHaveBeenCalledTimes(2);
      });
      expect(onRefreshMcp).toHaveBeenCalledTimes(0);

      // Tick 3 (15s): both onFetchMcpAudit and onRefreshMcp({ includeSchemas: false, includeAudit: false }) run
      await act(async () => {
        await vi.advanceTimersByTimeAsync(5000);
      });
      await waitFor(() => {
        expect(onFetchMcpAudit).toHaveBeenCalledTimes(3);
        expect(onRefreshMcp).toHaveBeenCalledTimes(1);
        expect(onRefreshMcp).toHaveBeenCalledWith({
          includeSchemas: false,
          includeAudit: false,
        });
      });

      // Ticks 4-6 (30s total): onFetchMcpAudit reaches 6, onRefreshMcp reaches 2
      await act(async () => {
        await vi.advanceTimersByTimeAsync(15000);
      });
      await waitFor(() => {
        expect(onFetchMcpAudit).toHaveBeenCalledTimes(6);
        expect(onRefreshMcp).toHaveBeenCalledTimes(2);
      });
    } finally {
      vi.useRealTimers();
    }
  });

  it('mergeLightweightMcp 在 includeAudit: false 未返回审计字段时保留 prev 兜底审计数据，且显式返回空数组时正确清空', () => {
    const prev = {
      enabled: true,
      toolSchemas: [{ name: 'list_services' }],
      defaultGuide: 'guide',
      defaultRules: { list_services: 'desc' },
      metadataCache: { size: 2, hits: 5, misses: 1, hitRate: 0.83 },
      audit: [{ seq: 1, tool: 'list_services', status: 'ok', ok: true }],
      auditSummary: { total: 1, okCount: 1, softFailCount: 0, errorCount: 0 },
      auditByTool: [{ tool: 'list_services', calls: 1 }],
    };

    // includeAudit: false -> backend omits audit / auditSummary / auditByTool
    const mergedLight = mergeLightweightMcp(prev, {
      enabled: true,
      metadataCache: { size: 4, hits: 10, misses: 2, hitRate: 0.83 },
    });
    expect(mergedLight.metadataCache.size).toBe(4);
    expect(mergedLight.toolSchemas).toEqual(prev.toolSchemas);
    expect(mergedLight.audit).toEqual(prev.audit);
    expect(mergedLight.auditSummary).toEqual(prev.auditSummary);
    expect(mergedLight.auditByTool).toEqual(prev.auditByTool);

    // clearAudit: true -> backend explicitly returns empty audit arrays/summary
    const mergedCleared = mergeLightweightMcp(prev, {
      audit: [],
      auditSummary: { total: 0, okCount: 0, softFailCount: 0, errorCount: 0 },
      auditByTool: [],
    });
    expect(mergedCleared.audit).toEqual([]);
    expect(mergedCleared.auditSummary.total).toBe(0);
    expect(mergedCleared.auditByTool).toEqual([]);

    // Soft-fail default diagnostic hint covers core diagnostic tools
    expect(getSoftFailHint({ tool: 'render_and_explain_sql' })).toContain('EXPLAIN');
    expect(getSoftFailHint({ tool: 'get_table_metadata' })).toContain('元数据');
    expect(formatMcpProbeHttpError(403, 'Forbidden Origin').error).toContain(
      'migration.mcp-allowed-origins',
    );
  });

  it('McpConnectPanel 收到 HTTP 403 时展示清晰的安全 Origin 拦截提示与配置指引', async () => {
    const user = userEvent.setup();
    const fetchMock = vi.fn().mockResolvedValueOnce({
      ok: false,
      status: 403,
      text: async () => 'Origin not allowed',
    });
    globalThis.fetch = fetchMock;

    render(<StatefulMcpHost initialMcp={createSampleMcp()} />);

    await user.click(screen.getByRole('button', { name: /接入配置与自检/ }));
    const dialog = screen.getByRole('region', { name: /客户端接入配置/ });

    await user.click(within(dialog).getByRole('button', { name: /立即探测 \/mcp/ }));

    await waitFor(() => {
      expect(within(dialog).getByText(/探测失败/)).toBeInTheDocument();
      expect(within(dialog).getByText('HTTP 403 Origin 被拒')).toBeInTheDocument();
      expect(
        within(dialog).getByText(/Origin 被服务端安全策略拒绝（HTTP 403：Origin not allowed）/),
      ).toBeInTheDocument();
      expect(
        within(dialog).getByText(/migration\.mcp-allowed-origins/),
      ).toBeInTheDocument();
      expect(
        within(dialog).getByText(/本机 \/ 内网域名访问/),
      ).toBeInTheDocument();
    });
    expect(fetchMock).toHaveBeenCalledTimes(1);
  });

  it('[P3.3] Tab 3 筛选隐藏全部记录时，停用服务仍根据 auditSummary.lastCalledAt（近 5 分钟内）弹出活跃调用警告', async () => {
    const user = userEvent.setup();
    const recentLastCall = formatLocalTimestamp(new Date(Date.now() - 90 * 1000));
    const onFetchMcpAudit = vi.fn().mockResolvedValue({
      items: [],
      total: 0,
      summary: {
        total: 6,
        okCount: 6,
        softFailCount: 0,
        errorCount: 0,
        truncatedCount: 0,
        fallbackCount: 0,
        avgMs: 45,
        maxMs: 120,
        totalTokens: 900,
        lastCalledAt: recentLastCall,
      },
      byTool: [],
    });

    render(
      <StatefulMcpHost
        initialMcp={createSampleMcp({
          enabled: true,
          audit: [],
          auditSummary: {
            total: 6,
            okCount: 6,
            softFailCount: 0,
            errorCount: 0,
            truncatedCount: 0,
            fallbackCount: 0,
            avgMs: 45,
            maxMs: 120,
            totalTokens: 900,
            lastCalledAt: recentLastCall,
          },
        })}
        onFetchMcpAudit={onFetchMcpAudit}
      />,
    );

    // Switch to Tab 3 and apply error filter so serverAudit.items is empty (hiding all rows)
    await user.click(screen.getByRole('tab', { name: /调用审计与诊断/ }));
    await waitFor(() => {
      expect(onFetchMcpAudit).toHaveBeenCalledTimes(1);
    });
    const statusFilterGroup = screen.getByRole('radiogroup', { name: '审计状态筛选' });
    await user.click(within(statusFilterGroup).getByRole('radio', { name: /异常/ }));
    await waitFor(() => {
      expect(onFetchMcpAudit).toHaveBeenLastCalledWith(
        expect.objectContaining({ status: 'error' }),
      );
      expect(screen.getByText('当前筛选条件下无匹配记录')).toBeInTheDocument();
    });

    // Click stop service -> still warns using auditSummary.lastCalledAt
    await user.click(screen.getByRole('button', { name: /停用服务/ }));
    const alertDialog = screen.getByRole('alertdialog');
    expect(
      within(alertDialog).getByText(
        `检测到最近 5 分钟内存在活跃 AI 客户端调用（最近调用时间 ${recentLastCall}），停用后所有发往 /mcp 的新请求将立即返回 404 Disabled。`,
      ),
    ).toBeInTheDocument();
  });

  it('[P3.4] 保存影响暴露目录的配置（compactCatalog/disabledTools/rules）提示客户端刷新目录，仅改预算/TTL 不追加目录刷新提示', async () => {
    const user = userEvent.setup();
    const setNotice = vi.fn();

    render(
      <StatefulMcpHost
        initialMcp={createSampleMcp()}
        setNotice={setNotice}
      />,
    );

    await user.click(screen.getByRole('tab', { name: /运行策略与 AI 指引/ }));
    // 1. Change ONLY maxResponseChars -> no catalog refresh hint
    await user.click(screen.getByRole('button', { name: '24k 宽松' }));
    await user.click(screen.getByRole('button', { name: /保存并生效/ }));
    await waitFor(() => {
      expect(setNotice).toHaveBeenLastCalledWith(
        'MCP 运行策略与工具规则已保存并实时生效',
        'success',
      );
    });

    // 2. Toggle compactCatalog -> shows client catalog refresh hint
    setNotice.mockClear();
    await user.click(document.getElementById('mcp-compact-catalog'));
    await user.click(screen.getByRole('button', { name: /保存并生效/ }));
    await waitFor(() => {
      expect(setNotice).toHaveBeenLastCalledWith(
        'MCP 运行策略与工具规则已保存并实时生效；已连接的 AI 客户端请刷新工具列表或重连以同步最新目录',
        'success',
      );
    });

    // 3. Toggle disabledTools in Tab 2 and save draft -> shows client catalog refresh hint
    setNotice.mockClear();
    await user.click(screen.getByRole('tab', { name: /工具目录与说明/ }));
    await user.click(document.getElementById('mcp-tool-enable-list_services'));
    expect(setNotice).toHaveBeenLastCalledWith(expect.stringContaining('请刷新客户端工具目录'),'success');
    await user.click(document.getElementById('mcp-tool-enable-scan_sql_changes'));
    expect(setNotice).toHaveBeenLastCalledWith(expect.stringContaining('scan_sql_changes 已禁用'),'success');
  });

  it('[P3.2] ResourceMonitorDrawer 按 Math.ceil(queueCapacity * 0.7) 精确区分红/琥珀色队列告警，且 pools 为空时不渲染线程池卡片', async () => {
    mockApi.mockImplementation(async (endpoint) => {
      if (endpoint === 'system/pools') {
        return {
          system: {
            heapPct: 28,
            heapUsedMb: 140,
            heapMaxMb: 512,
            javaVersion: '1.8',
            processors: 8,
            threadCount: 30,
            uptimeSec: 600,
            mcp: {
              enabled: true,
              activeToolCount: 21,
              totalTools: 26,
              totalCalls: 12,
              okCount: 12,
              softFailCount: 0,
              errorCount: 0,
              truncatedCount: 0,
              fallbackCount: 0,
              pools: [
                {
                  name: 'mcp-exec',
                  active: 4,
                  poolSize: 4,
                  maxPoolSize: 4,
                  queueSize: 45, // Math.ceil(64 * 0.7) === 45 -> red danger
                  queueCapacity: 64,
                },
                {
                  name: 'mcp-sample',
                  active: 2,
                  poolSize: 3,
                  maxPoolSize: 4,
                  queueSize: 44, // 44 < 45 -> amber warning
                  queueCapacity: 64,
                },
                {
                  name: 'mcp-conn',
                  active: 0,
                  poolSize: 1,
                  maxPoolSize: 4,
                  queueSize: 0,
                  queueCapacity: 64,
                },
              ],
            },
          },
          summary: {
            poolCount: 1,
            activeConnections: 0,
            idleConnections: 1,
            totalConnections: 1,
            maxPoolSize: 20,
            threadsAwaitingConnection: 0,
            dynamicPoolCount: 0,
            configuredDatasourceCount: 0,
          },
          controlPlane: {
            name: 'H2',
            role: 'CONTROL_PLANE',
            dbType: 'H2',
            initialized: true,
            activeConnections: 0,
            idleConnections: 1,
            totalConnections: 1,
            maxPoolSize: 20,
          },
          datasources: [],
        };
      }
      return {};
    });

    const { unmount } = renderWithConfirm(
      <ResourceMonitorDrawer open onClose={vi.fn()} onPoolChanged={vi.fn()} />,
    );

    const drawer = await screen.findByRole('dialog', {
      name: '系统资源与连接池实时监控',
    });

    await waitFor(() => {
      expect(within(drawer).getByText('mcp-exec')).toBeInTheDocument();
    });

    // Aggregate header danger pill
    expect(within(drawer).getByText('队列高负载 (1)')).toBeInTheDocument();

    // mcp-exec: queue 45/64 (>= ceil(64*0.7)=45) -> red danger card + 高负载 badge
    const execCard = within(drawer).getByText('mcp-exec').closest('div.rounded-\\[7px\\]');
    expect(execCard.className).toContain('bg-[#fef2f2]');
    expect(within(execCard).getByText('高负载')).toBeInTheDocument();
    expect(within(execCard).getByText('队列 45/64')).toBeInTheDocument();
    expect(within(execCard).getByText('线程 4/4')).toBeInTheDocument();

    // mcp-sample: queue 44/64 (< 45, > 0) -> amber warning card + 排队中 badge
    const sampleCard = within(drawer).getByText('mcp-sample').closest('div.rounded-\\[7px\\]');
    expect(sampleCard.className).toContain('bg-[#fffbeb]');
    expect(within(sampleCard).getByText('排队中')).toBeInTheDocument();
    expect(within(sampleCard).getByText('队列 44/64')).toBeInTheDocument();
    expect(within(sampleCard).getByText('线程 3/4')).toBeInTheDocument();

    // mcp-conn: queue 0/64 -> neutral card, no warning/danger badge
    const connCard = within(drawer).getByText('mcp-conn').closest('div.rounded-\\[7px\\]');
    expect(connCard.className).toContain('bg-[#fbfdfe]');
    expect(within(connCard).queryByText('高负载')).not.toBeInTheDocument();
    expect(within(connCard).queryByText('排队中')).not.toBeInTheDocument();

    unmount();

    // Empty pools array -> no pool cards or pressure pills rendered
    mockApi.mockResolvedValueOnce({
      system: {
        heapPct: 20,
        heapUsedMb: 100,
        heapMaxMb: 512,
        javaVersion: '1.8',
        processors: 4,
        threadCount: 16,
        uptimeSec: 120,
        mcp: {
          enabled: true,
          activeToolCount: 21,
          totalTools: 26,
          totalCalls: 0,
          okCount: 0,
          softFailCount: 0,
          errorCount: 0,
          truncatedCount: 0,
          fallbackCount: 0,
          pools: [],
        },
      },
      summary: {
        poolCount: 1,
        activeConnections: 0,
        idleConnections: 1,
        totalConnections: 1,
        maxPoolSize: 20,
        threadsAwaitingConnection: 0,
        dynamicPoolCount: 0,
        configuredDatasourceCount: 0,
      },
      controlPlane: {
        name: 'H2',
        role: 'CONTROL_PLANE',
        dbType: 'H2',
        initialized: true,
        activeConnections: 0,
        idleConnections: 1,
        totalConnections: 1,
        maxPoolSize: 20,
      },
      datasources: [],
    });

    renderWithConfirm(
      <ResourceMonitorDrawer open onClose={vi.fn()} onPoolChanged={vi.fn()} />,
    );
    await waitFor(() => {
      expect(screen.getByText('MCP 运行健康与线程池')).toBeInTheDocument();
    });
    expect(screen.queryByText('mcp-exec')).not.toBeInTheDocument();
    expect(screen.queryByText(/队列高负载/)).not.toBeInTheDocument();
    expect(screen.queryByText(/队列排队/)).not.toBeInTheDocument();
  });

  it('[P1-9 / P2-22 / P3-17] 覆盖 .mcp-page 容器查询包装、分组头防折行、审计行点击联动、空汇总 colSpan=7、弹窗复制、空态滚动定位与 Lucide 图标替换', async () => {
    const user = userEvent.setup();
    const setNotice = vi.fn();

    const writeTextMock = vi.fn().mockResolvedValue(undefined);
    const origClipboardDescriptor = Object.getOwnPropertyDescriptor(
      navigator,
      'clipboard',
    );
    Object.defineProperty(navigator, 'clipboard', {
      configurable: true,
      value: { writeText: writeTextMock },
    });

    const scrollIntoViewMock = vi.fn();
    const origScrollIntoView = HTMLElement.prototype.scrollIntoView;
    HTMLElement.prototype.scrollIntoView = scrollIntoViewMock;

    try {
      const sampleAudit = [
        {
          seq: 501,
          time: '2026-12-26 17:00:00',
          tool: 'run_select_tests',
          status: 'soft_fail',
          ok: false,
          ms: 145,
          responseChars: 115,
          approxTokens: 47,
          truncated: false,
          errorCode: 'ORA-00942',
          errorCategory: 'SQL_SYNTAX_OR_OBJECT',
          error: 'ORA-00942: table or view does not exist',
          argsSummary: 'ids=[c-1], format=compact',
        },
      ];

      const { unmount } = render(
        <StatefulMcpHost
          initialMcp={createSampleMcp({
            audit: sampleAudit,
            auditByTool: [],
            auditSummary: {
              total: 1,
              okCount: 0,
              softFailCount: 1,
              errorCount: 1,
              truncatedCount: 1,
              fallbackCount: 0,
              avgMs: 145,
              maxMs: 145,
              totalTokens: 47,
            },
          })}
          setNotice={setNotice}
        />,
      );

      // 1. [P1-9] .mcp-page wraps .sql-grid.sql-outer
      const mcpPageEl = document.querySelector('#mcp-body > .mcp-page');
      expect(mcpPageEl).not.toBeNull();
      expect(mcpPageEl.querySelector('.sql-grid.sql-outer')).not.toBeNull();

      // 2. [P3-17] Hero status strip has ' · ' between exposed count and recent calls, unified text-xs on .mcp-alert, and Lucide chevron instead of ⌄/⌃
      const connectToggleBtn = screen.getByRole('button', {
        name: /接入配置与自检/,
      });
      expect(connectToggleBtn.textContent).not.toMatch(/[⌄⌃]/);
      expect(connectToggleBtn.querySelectorAll('svg').length).toBeGreaterThanOrEqual(2);

      const failAlertBtn = screen.getByRole('button', { name: '1 次失败' });
      expect(failAlertBtn.className).toContain('text-xs');
      const heroMetaRow = failAlertBtn.parentElement;
      expect(heroMetaRow.textContent).toContain('暴露 6 项·近 1 次');

      // 3. [P2-22] Group heading action group uses flex-nowrap shrink-0
      const enableCountEl = screen.getAllByText(/^启用 \d+\/\d+$/)[0];
      const headingActionGroup = enableCountEl.parentElement;
      expect(headingActionGroup.className).toContain('flex-nowrap');
      expect(headingActionGroup.className).toContain('shrink-0');
      expect(within(headingActionGroup).getByRole('button', { name: '全启用' })).toBeInTheDocument();
      expect(within(headingActionGroup).getByRole('button', { name: '全禁用' })).toBeInTheDocument();

      // 4. Switch to Tab 3 (Audit)
      await user.click(screen.getByRole('tab', { name: /调用审计与诊断/ }));

      // 4a. [P3-17] Empty auditByTool table uses colSpan=7 matching 7 headers
      await user.click(screen.getByRole('radio', { name: '按工具汇总' }));
      const emptyCell = screen.getByText('暂无调用记录');
      const aggTable = emptyCell.closest('table');
      expect(aggTable.querySelectorAll('thead th')).toHaveLength(7);
      expect(emptyCell).toHaveAttribute('colspan', '7');

      // 4b. [P2-22] Search box placeholder concise & widened
      await user.click(screen.getByRole('radio', { name: '调用明细' }));
      const searchInput = document.getElementById('mcp-audit-search');
      expect(searchInput.getAttribute('placeholder')).toContain('ORA-00942）');
      expect(searchInput.closest('.min-w-\\[290px\\]')).not.toBeNull();

      // 4c. [P2-22 & P3-17] Inline '详情' button uses Lucide icon & stops propagation (expands inline row without opening modal)
      const detailBtn = screen.getByRole('button', { name: /^详情$/ });
      expect(detailBtn.textContent).not.toMatch(/[⌄⌃]/);
      expect(detailBtn.querySelector('svg')).not.toBeNull();
      await user.click(detailBtn);
      expect(detailBtn).toHaveAttribute('aria-expanded', 'true');
      expect(screen.queryByRole('dialog')).not.toBeInTheDocument();
      expect(screen.getByRole('button', { name: /诊断详情/ })).toBeInTheDocument();

      // 4d. [P2-22] Clicking the audit <tr> row opens McpAuditDetailModal directly
      const auditRow = detailBtn.closest('tr');
      expect(auditRow.className).toContain('cursor-pointer');
      await user.click(within(auditRow).getByText('run_select_tests'));
      const modal = screen.getByRole('dialog');
      expect(
        within(modal).getByText('调用诊断详情 · run_select_tests'),
      ).toBeInTheDocument();

      // 4e. [P2-22] KPI ~47 Tok has whitespace-nowrap & one-click copy buttons for argsSummary and error details work
      const tokSpan = within(modal).getByText('~47 Tok');
      expect(tokSpan.className).toContain('whitespace-nowrap');

      await user.click(within(modal).getByRole('button', { name: '复制参数摘要' }));
      await waitFor(() => {
        expect(writeTextMock).toHaveBeenCalledWith('ids=[c-1], format=compact');
        expect(setNotice).toHaveBeenCalledWith('已复制参数摘要', 'success');
      });

      await user.click(within(modal).getByRole('button', { name: '复制报错详情' }));
      await waitFor(() => {
        expect(writeTextMock).toHaveBeenCalledWith(
          'ORA-00942: table or view does not exist',
        );
        expect(setNotice).toHaveBeenCalledWith('已复制报错详情', 'success');
      });

      await user.click(within(modal).getByRole('button', { name: '关闭' }));
      unmount();

      // 5. [P3-17] Empty audit state clicking '查看客户端接入配置' opens connect panel & calls scrollIntoView
      render(
        <StatefulMcpHost
          initialMcp={createSampleMcp({
            audit: [],
            auditByTool: [],
            auditSummary: {
              total: 0,
              okCount: 0,
              softFailCount: 0,
              errorCount: 0,
              truncatedCount: 0,
              fallbackCount: 0,
              avgMs: 0,
              maxMs: 0,
              totalTokens: 0,
            },
          })}
          setNotice={setNotice}
        />,
      );
      await user.click(screen.getByRole('tab', { name: /调用审计与诊断/ }));
      await user.click(
        screen.getByRole('button', { name: /查看客户端接入配置/ }),
      );
      await waitFor(() => {
        expect(
          screen.getByRole('region', { name: /客户端接入配置/ }),
        ).toBeInTheDocument();
        expect(scrollIntoViewMock).toHaveBeenCalledWith({
          behavior: 'smooth',
          block: 'start',
        });
      });
    } finally {
      HTMLElement.prototype.scrollIntoView = origScrollIntoView;
      if (origClipboardDescriptor) {
        Object.defineProperty(navigator, 'clipboard', origClipboardDescriptor);
      } else {
        delete navigator.clipboard;
      }
    }
  });

  it('[P3-9] fetchMcpAudit 使用 parseExact 保留大整数精度，且 probeMcpEndpoint / closeMcpSession 封装规范透传请求头与方法', async () => {
    const fetchMock = vi
      .fn()
      .mockResolvedValueOnce({
        ok: true,
        status: 200,
        text: async () =>
          '{"total":1,"items":[{"seq":9007199254740993,"tool":"list_services"}]}',
      })
      .mockResolvedValueOnce({ ok: true, status: 200 })
      .mockResolvedValueOnce({ ok: true, status: 204 });
    globalThis.fetch = fetchMock;

    const auditData = await fetchMcpAudit({ status: 'ok', limit: 10 });
    expect(formatCell(auditData.items[0].seq)).toBe('9007199254740993');
    expect(auditData.items[0].seq).not.toBe(9007199254740992);

    await probeMcpEndpoint(
      'http://localhost:8080/mcp',
      { jsonrpc: '2.0', id: 1, method: 'ping', params: {} },
      { headers: { 'Mcp-Session-Id': 'sess-1' } },
    );
    expect(fetchMock).toHaveBeenNthCalledWith(
      2,
      'http://localhost:8080/mcp',
      expect.objectContaining({
        method: 'POST',
        headers: expect.objectContaining({
          'Content-Type': 'application/json',
          Accept: 'application/json, text/event-stream',
          'Mcp-Session-Id': 'sess-1',
        }),
      }),
    );

    await closeMcpSession('http://localhost:8080/mcp', 'sess-1');
    expect(fetchMock).toHaveBeenNthCalledWith(
      3,
      'http://localhost:8080/mcp',
      expect.objectContaining({
        method: 'DELETE',
        headers: { 'Mcp-Session-Id': 'sess-1' },
      }),
    );

    expect(await closeMcpSession('http://localhost:8080/mcp', '')).toBeNull();
  });
});
