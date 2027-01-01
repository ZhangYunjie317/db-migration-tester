import React from 'react';
import fs from 'node:fs';
import path from 'node:path';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import { render, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';

const { mockApi } = vi.hoisted(() => ({
  mockApi: vi.fn(),
}));

vi.mock('../src/api/client', () => ({
  api: mockApi,
}));

import { ConfirmProvider } from '../src/components/ui';
import ModalDialog from '../src/components/ModalDialog';
import RunsPage from '../src/pages/RunsPage';
import RunDetailModal, { tryPrettyValue } from '../src/components/RunDetailModal';

const noopRunAction = async (_key, fn) => fn();

beforeEach(() => {
  localStorage.clear();
  mockApi.mockReset();
});

describe('RunDetailModal 与 RunsPage 专项回归测试', () => {
  it('tryPrettyValue 使用 parseExact 保真 16+ 位雪花 ID 与高精度小数，非 JSON 原样返回', () => {
    const raw = '{"snowflakeId":9007199254740993123,"amount":12345.6700,"nested":[1844674407370955161]}';
    const formatted = tryPrettyValue(raw);
    expect(formatted).toContain('\n');
    expect(formatted).toContain('"snowflakeId": 9007199254740993123');
    expect(formatted).toContain('"amount": 12345.6700');
    expect(formatted).toContain('1844674407370955161');

    expect(tryPrettyValue('plain text value')).toBe('plain text value');
    expect(tryPrettyValue('{not valid json}')).toBe('{not valid json}');
    expect(tryPrettyValue(null)).toBe('');
  });

  it('CompareTable 单元格点击绑定在 <td> 上且展开弹窗保真大整数并支持复制', async () => {
    const user = userEvent.setup();
    const onToast = vi.fn();
    let copiedText = '';
    const origClipboard = navigator.clipboard;
    Object.defineProperty(navigator, 'clipboard', {
      configurable: true,
      value: {
        writeText: vi.fn(async (text) => {
          copiedText = text;
        }),
      },
    });

    try {
      const payload = '{"orderId":9007199254740993999,"fee":18.5000}';
      render(
        <ConfirmProvider>
          <ModalDialog open customChrome onClose={vi.fn()}>
            <RunDetailModal
              run={{
                id: 'r-bigint',
                name: 'OrderMapper.selectPayload',
                type: 'SELECT',
                status: '存在差异',
                oracle: {
                  columns: [{ name: 'ID' }, { name: 'PAYLOAD' }],
                  rows: [['1', payload]],
                  count: 1,
                  ms: 10,
                },
                gauss: {
                  columns: [{ name: 'ID' }, { name: 'PAYLOAD' }],
                  rows: [['1', '{"orderId":9007199254740993998,"fee":18.5000}']],
                  count: 1,
                  ms: 12,
                },
                alignment: {
                  keys: 'ID',
                  diffs: 1,
                  pairs: [{ a: 0, b: 0, fields: [1] }],
                },
              }}
              onOpenRun={vi.fn()}
              onToast={onToast}
            />
          </ModalDialog>
        </ConfirmProvider>,
      );

      const compTable = document.querySelector('#comparison table');
      const oracleTd = compTable.querySelector('tbody tr td:nth-child(3)');
      expect(oracleTd).toHaveAttribute('role', 'button');
      expect(oracleTd).toHaveAttribute('tabindex', '0');

      // 直接点击 <td>（模拟点击单元格空白处）也可打开完整值详情
      await user.click(oracleTd);
      const inspectDialog = screen.getByRole('dialog', { name: '单元格完整值详情' });
      const pre = inspectDialog.querySelector('pre');
      expect(pre.textContent).toContain('"orderId": 9007199254740993999');
      expect(pre.textContent).toContain('"fee": 18.5000');

      await user.click(within(inspectDialog).getByRole('button', { name: /复制完整值/ }));
      await waitFor(() => {
        expect(copiedText).toContain('"orderId": 9007199254740993999');
        expect(copiedText).toContain('"fee": 18.5000');
      });
      expect(onToast).toHaveBeenCalledWith('单元格完整值已复制', 'success');
    } finally {
      Object.defineProperty(navigator, 'clipboard', {
        configurable: true,
        value: origClipboard,
      });
    }
  });

  it('RunDetailModal 美化压缩单行 JSON HTTP 响应并保留非 JSON 原样，DML 回滚标识使用 Badge 渲染', () => {
    const { rerender } = render(
      <ConfirmProvider>
        <RunDetailModal
          run={{
            id: 'r-http',
            name: 'POST /v1/bill',
            type: 'HTTP',
            status: '响应差异',
            oracle: {
              code: 200,
              ms: 14,
              body: '{"txId":9007199254740993555,"status":"OK"}',
            },
            gauss: {
              code: 500,
              ms: 21,
              body: 'Internal Server Error',
            },
            comparison: { fieldDiffs: [] },
          }}
        />
      </ConfirmProvider>,
    );

    expect(screen.getByText(/"txId": 9007199254740993555/)).toBeInTheDocument();
    expect(screen.getByText('Internal Server Error')).toBeInTheDocument();

    for (const dmlType of ['UPDATE', 'DELETE', 'INSERT']) {
      rerender(
        <ConfirmProvider>
          <RunDetailModal
            run={{
              id: `r-${dmlType}`,
              name: `BillMapper.${dmlType.toLowerCase()}One`,
              type: dmlType,
              mode: '回滚',
              status: '执行通过',
              oracleAffected: 1,
              gaussAffected: 1,
              oracleCommitted: false,
              gaussCommitted: false,
            }}
          />
        </ConfirmProvider>,
      );
      const badge = screen.getByText('回滚');
      expect(badge.tagName).toBe('SPAN');
      expect(badge).toHaveClass('badge');
    }
  });

  it('RunsPage 修改用例状态弹窗采用 size="sm"、禁用全屏、使用统一 Select 与主按钮+取消按钮', async () => {
    const user = userEvent.setup();
    const onRefresh = vi.fn().mockResolvedValue(undefined);
    mockApi.mockResolvedValue({ ok: true });

    render(
      <ConfirmProvider>
        <RunsPage
          latest
          setLatest={vi.fn()}
          setFacet={vi.fn()}
          runsPageData={{
            total: 1,
            items: [
              {
                id: 'run-1',
                caseId: 'c-1',
                name: 'ChannelMapper.updateChannelName',
                service: 'channel-service',
                status: '存在差异',
                time: '2026-04-01T10:00:00',
              },
            ],
          }}
          caseOptions={[{ id: 'c-1', service: 'channel-service' }]}
          runSearch=""
          runPage={0}
          runIds={new Set()}
          setRunIds={vi.fn()}
          setRunPage={vi.fn()}
          onLoadRunsPage={vi.fn()}
          onRefresh={onRefresh}
          runAction={noopRunAction}
        />
      </ConfirmProvider>,
    );

    await user.click(screen.getByRole('button', { name: '修改状态' }));
    const dialog = screen.getByRole('dialog');
    expect(dialog.className).toContain('w-[min(480px,92vw)]');
    expect(within(dialog).queryByRole('button', { name: /全屏查看/ })).toBeNull();
    expect(dialog.querySelector('select')).toBeNull();

    const combo = within(dialog).getByRole('combobox', { name: '人工结论' });
    await user.click(combo);
    await user.click(screen.getByRole('option', { name: '已确认通过' }));

    const noteInput = within(dialog).getByPlaceholderText('处理备注');
    await user.type(noteInput, '已核对无误');

    const saveBtn = within(dialog).getByRole('button', { name: '保存结论' });
    expect(saveBtn.className).toContain('bg-[#2563eb]');
    expect(within(dialog).getByRole('button', { name: '取消' })).toBeInTheDocument();

    await user.click(saveBtn);
    await waitFor(() => {
      expect(mockApi).toHaveBeenCalledWith('cases/review', {
        ids: ['c-1'],
        decision: '已确认通过',
        note: '已核对无误',
      });
    });
    expect(onRefresh).toHaveBeenCalled();

    // 再次打开并点击取消不提交请求
    mockApi.mockClear();
    await user.click(screen.getByRole('button', { name: '修改状态' }));
    await user.click(within(screen.getByRole('dialog')).getByRole('button', { name: '取消' }));
    expect(screen.queryByRole('dialog')).toBeNull();
    expect(mockApi).not.toHaveBeenCalled();
  });

  it('RunsPage 支持 Sticky 操作列、点分名称 <wbr> 软换行、HTTP 自定义名称+服务名与导出弹窗主色样式', async () => {
    const user = userEvent.setup();
    mockApi.mockImplementation(async (endpoint) => {
      if (endpoint === 'meta') {
        return {
          apis: [
            {
              id: 'api-1',
              name: '查询账单详情',
              caseId: 'c-bill',
              method: 'POST',
              path: '/api/bill/detail',
            },
          ],
        };
      }
      if (endpoint === 'runs/query') {
        return { total: 2, items: [] };
      }
      return {};
    });

    const { container } = render(
      <ConfirmProvider>
        <RunsPage
          latest
          setLatest={vi.fn()}
          setFacet={vi.fn()}
          runsPageData={{
            total: 2,
            items: [
              {
                id: 'run-sql',
                caseId: 'c-bill',
                name: 'ChannelMapper.updateChannelName',
                service: 'bill-simulator-service',
                status: '执行通过',
                time: '2026-04-01T10:00:00',
              },
              {
                id: 'run-http',
                caseId: 'api-1',
                type: 'HTTP',
                name: 'POST /api/bill/detail',
                status: '响应一致',
                time: '2026-04-01T10:01:00',
              },
            ],
          }}
          caseOptions={[{ id: 'c-bill', service: 'bill-simulator-service' }]}
          runSearch=""
          runPage={0}
          runIds={new Set()}
          setRunIds={vi.fn()}
          setRunPage={vi.fn()}
          onLoadRunsPage={vi.fn()}
          onOpenRun={vi.fn()}
          runAction={noopRunAction}
        />
      </ConfirmProvider>,
    );

    // Sticky 操作列
    const actionTh = container.querySelector('th.report-sticky-action');
    expect(actionTh).toBeTruthy();
    expect(actionTh).toHaveClass('sticky', 'right-0');
    const actionTds = container.querySelectorAll('td.report-sticky-action');
    expect(actionTds).toHaveLength(2);
    expect(actionTds[0]).toHaveClass('sticky', 'right-0');

    // 长点分名称插入 <wbr> 且默认宽度已放宽
    const dottedTitle = screen.getByTitle('ChannelMapper.updateChannelName');
    expect(dottedTitle.textContent).toBe('ChannelMapper.updateChannelName');
    expect(dottedTitle.querySelectorAll('wbr').length).toBe(1);
    const firstHeaderCell = container.querySelector('thead th:nth-child(2)');
    expect(parseInt(firstHeaderCell.style.width, 10)).toBeGreaterThanOrEqual(220);

    // HTTP 记录自动通过 meta 匹配 API 自定义名称与微服务名，并保留方法+路径作副标题
    await waitFor(() => {
      expect(screen.getByText('查询账单详情')).toBeInTheDocument();
    });
    expect(screen.getByText('bill-simulator-service · POST /api/bill/detail')).toBeInTheDocument();

    // 导出弹窗挂 report-export-modal 类统一 Checkbox 主色调
    await user.click(screen.getByRole('button', { name: /导出报告/ }));
    const exportDialog = screen.getByRole('dialog');
    expect(exportDialog).toHaveClass('report-export-modal');
  });

  it('runs.css 支持密度变量 --td、Sticky 操作列、minmax(0,...) 与窄屏降级规则', () => {
    const css = fs.readFileSync(path.resolve(__dirname, '../src/styles/runs.css'), 'utf8');
    expect(css).toContain('padding:var(--td,10px) 8px');
    expect(css).toContain('.report-sticky-action');
    expect(css).toContain('position:sticky');
    expect(css).toContain('minmax(0,');
    expect(css).toContain('.report-export-modal [role=checkbox]');
    expect(css).toContain('var(--accent,#2563eb)');
    expect(css).toContain('@container (max-width:680px)');
    expect(css).toContain('@media (max-width:640px)');
  });
});
