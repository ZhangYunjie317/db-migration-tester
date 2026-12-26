import React from 'react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { act, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';

const { mockApi } = vi.hoisted(() => ({
  mockApi: vi.fn(),
}));

vi.mock('../src/api/client', () => ({
  api: mockApi,
  uploadDriver: vi.fn(),
}));

import { ConfirmProvider } from '../src/components/ui';
import ModalDialog from '../src/components/ModalDialog';
import HomePage from '../src/pages/HomePage';
import JobsPage from '../src/pages/JobsPage';
import JobList from '../src/components/JobList';
import DiffBox from '../src/components/DiffBox';
import TaskLogsModal from '../src/components/TaskLogsModal';
import RunDetailModal from '../src/components/RunDetailModal';
import ResourceMonitorDrawer from '../src/components/ResourceMonitorDrawer';
import { isFailOrPendingRun } from '../src/utils/sqlHelpers';

function renderWithConfirm(ui) {
  return render(<ConfirmProvider>{ui}</ConfirmProvider>);
}

const originalClipboardDescriptor = Object.getOwnPropertyDescriptor(
  navigator,
  'clipboard',
);
const originalExecCommand = document.execCommand;

function mockHttpNoClipboard(execCommandResult = true) {
  Object.defineProperty(navigator, 'clipboard', {
    value: undefined,
    configurable: true,
    writable: true,
  });
  document.execCommand = vi.fn(() => execCommandResult);
  return document.execCommand;
}

beforeEach(() => {
  mockApi.mockReset();
  document.body.style.overflow = '';
  try {
    window.localStorage?.removeItem?.('dmt:home-stepper-collapsed');
  } catch {
    // ignore in Node localStorage shim
  }
});

afterEach(() => {
  vi.useRealTimers();
  if (originalClipboardDescriptor) {
    Object.defineProperty(navigator, 'clipboard', originalClipboardDescriptor);
  } else {
    delete navigator.clipboard;
  }
  document.execCommand = originalExecCommand;
  document.body.style.overflow = '';
});

describe('首页工作台与弹窗全量优化测试', () => {
  it('HomePage 支持待补充参数直达筛选、动态箭头流程条 aria-expanded、最近执行异常筛选与整行点击', async () => {
    const user = userEvent.setup();
    const onNavigate = vi.fn();
    const onOpenPendingCases = vi.fn();
    const onOpenRun = vi.fn();
    const onOpenCase = vi.fn();

    renderWithConfirm(
      <HomePage
        state={{
          drivers: [{ id: 'd1' }],
          sources: [{ id: 's1' }, { id: 's2' }],
          repos: [{ id: 'r1' }],
          caseOptions: [{ id: 'c1', name: 'OrderMapper.select' }],
          stats: { caseCount: 10, pendingCaseCount: 3, runCount: 20 },
          recentRuns: [
            {
              id: 'run-diff',
              caseId: 'c1',
              name: 'OrderMapper.select',
              service: 'order-service',
              type: 'SELECT',
              status: '存在差异',
              time: '2026-12-25 22:45:00',
              difference: '2 行字段值不同',
            },
            {
              id: 'run-pass',
              caseId: 'c2',
              name: 'UserMapper.get',
              service: 'user-service',
              type: 'SELECT',
              status: '测试通过',
              time: '2026-12-25 22:40:00',
              difference: '一致',
            },
          ],
        }}
        tasks={[
          {
            id: 't1',
            name: '批量执行：核心用例',
            type: '执行',
            state: '运行中',
            count: 5,
            total: 10,
            found: 5,
            passed: 4,
            failed: 1,
            epoch: Date.now() - 65000,
            updated: '刚刚',
            current: '运行中',
          },
        ]}
        busyKey=""
        onNavigate={onNavigate}
        onOpenPendingCases={onOpenPendingCases}
        onOpenRun={onOpenRun}
        onOpenCase={onOpenCase}
        onJobLogs={vi.fn()}
        onJobStop={vi.fn()}
        onJobResume={vi.fn()}
        onJobDelete={vi.fn()}
        onJobResults={vi.fn()}
        onShowBatch={vi.fn()}
      />,
    );

    // KPI 待补充参数点击触发 onOpenPendingCases
    await user.click(screen.getByRole('button', { name: /待补充参数/ }));
    expect(onOpenPendingCases).toHaveBeenCalledTimes(1);

    // 运行中的任务卡片（state: '运行中'）应正确计数为 1，并显示取消任务按钮
    expect(screen.getByRole('button', { name: /取消任务/ })).toBeInTheDocument();

    // 动态流程条展示完成进度、aria-expanded 状态并支持收起/展开
    expect(screen.getByText(/已完成 5 \/ 6/)).toBeInTheDocument();
    const collapseBtn = screen.getByRole('button', { name: /收起为单行/ });
    expect(collapseBtn).toHaveAttribute('aria-expanded', 'true');
    await user.click(collapseBtn);
    expect(screen.getByText(/就绪度 5\/6/)).toBeInTheDocument();
    const expandBtn = screen.getByRole('button', { name: /展开流程/ });
    expect(expandBtn).toHaveAttribute('aria-expanded', 'false');
    await user.click(expandBtn);
    expect(screen.getByText(/已完成 5 \/ 6/)).toBeInTheDocument();

    // 分组后的最近任务标题与查看全部入口
    expect(screen.getByText('最近任务')).toBeInTheDocument();
    expect(screen.getByRole('button', { name: /查看全部任务/ })).toBeInTheDocument();

    // 最近执行筛选「仅看异常」、摘要 title、点击「打开用例」与整行点击
    const summaryCell = screen.getByTitle('2 行字段值不同');
    expect(summaryCell).toBeInTheDocument();
    await user.click(screen.getByRole('radio', { name: /仅看异常 \(1\)/ }));
    expect(screen.getByText('OrderMapper.select')).toBeInTheDocument();
    expect(screen.queryByText('UserMapper.get')).not.toBeInTheDocument();

    await user.click(screen.getByRole('button', { name: /打开用例/ }));
    expect(onOpenCase).toHaveBeenCalledWith('c1');

    // 文本选中时点击行不触发跳转
    const getSelectionSpy = vi
      .spyOn(window, 'getSelection')
      .mockReturnValue({ toString: () => 'selected text' });
    await user.click(screen.getByText('OrderMapper.select'));
    expect(onOpenRun).not.toHaveBeenCalled();
    getSelectionSpy.mockRestore();

    // 正常点击行打开详情
    await user.click(screen.getByText('OrderMapper.select'));
    expect(onOpenRun).toHaveBeenCalledWith('run-diff');
  });

  it('HomePage 统一识别全部异常状态（含未完成/部分验证/等待另一环境/回滚待确认）并处理 6/6 全就绪状态', async () => {
    const user = userEvent.setup();
    expect(isFailOrPendingRun({ status: '完成' })).toBe(false);
    expect(isFailOrPendingRun({ status: '测试通过', difference: '一致' })).toBe(false);
    expect(isFailOrPendingRun({ status: '已确认通过' })).toBe(false);
    expect(isFailOrPendingRun({ status: '空结果一致' })).toBe(false);
    expect(isFailOrPendingRun({ status: '执行通过' })).toBe(false);
    expect(isFailOrPendingRun({ status: '响应一致' })).toBe(false);
    expect(isFailOrPendingRun({ status: '未完成' })).toBe(true);
    expect(isFailOrPendingRun({ status: '部分验证' })).toBe(true);
    expect(isFailOrPendingRun({ status: '空结果待确认' })).toBe(true);
    expect(isFailOrPendingRun({ status: '数据差异 · 已回滚' })).toBe(true);
    expect(isFailOrPendingRun({ status: '回滚状态待确认' })).toBe(true);
    expect(isFailOrPendingRun({ status: '等待另一环境' })).toBe(true);

    renderWithConfirm(
      <HomePage
        state={{
          drivers: [{ id: 'd1' }],
          sources: [{ id: 's1' }, { id: 's2' }],
          repos: [{ id: 'r1' }],
          caseOptions: [{ id: 'c1', name: 'Case1' }],
          stats: { caseCount: 5, pendingCaseCount: 0, runCount: 7 },
          recentRuns: [
            { id: 'r1', name: 'A', status: '部分验证' },
            { id: 'r2', name: 'B', status: '空结果待确认' },
            { id: 'r3', name: 'C', status: '数据差异 · 已回滚' },
            { id: 'r4', name: 'D', status: '回滚状态待确认' },
            { id: 'r5', name: 'E', status: '等待另一环境' },
            { id: 'r6', name: 'F', status: '未完成' },
            { id: 'r7', name: 'G', status: '完成' },
          ],
        }}
        tasks={[]}
        busyKey=""
        onNavigate={vi.fn()}
        onOpenPendingCases={vi.fn()}
        onOpenRun={vi.fn()}
        onOpenCase={vi.fn()}
        onJobLogs={vi.fn()}
        onJobStop={vi.fn()}
        onJobResume={vi.fn()}
        onJobDelete={vi.fn()}
        onJobResults={vi.fn()}
        onShowBatch={vi.fn()}
      />,
    );

    // 6 条异常 + 1 条「完成」正常
    expect(screen.getByRole('radio', { name: /仅看异常 \(6\)/ })).toBeInTheDocument();
    expect(screen.getByText(/已完成 6 \/ 6/)).toBeInTheDocument();

    // 收起后移动端提示「全部步骤已就绪 ✓」而非「推荐下一步」
    await user.click(screen.getByRole('button', { name: /收起为单行/ }));
    expect(screen.getByText('全部步骤已就绪 ✓')).toBeInTheDocument();
    expect(screen.queryByText(/推荐下一步/)).not.toBeInTheDocument();
  });

  it('JobList 正确处理 total=0 失败任务显示 0%、取消中禁用与缺失字段兜底', () => {
    render(
      <JobList
        tasks={[
          {
            id: 't-fail-zero',
            name: '扫描仓库失败',
            type: '扫描',
            state: '失败',
            total: 0,
            updated: '刚刚',
            error: '鉴权失败',
          },
          {
            id: 't-cancelling',
            name: '批量执行取消中',
            type: '执行',
            state: '取消中',
            count: 2,
            total: 10,
            found: 2,
            updated: '刚刚',
          },
          {
            id: 't-done-zero',
            name: '空扫描完成',
            type: '扫描',
            state: '完成',
            total: 0,
            count: 0,
            found: 0,
            updated: '刚刚',
          },
        ]}
        onLogs={vi.fn()}
        onStop={vi.fn()}
        onResume={vi.fn()}
        onDelete={vi.fn()}
        onResults={vi.fn()}
        onShowBatch={vi.fn()}
        onGoCases={vi.fn()}
      />,
    );

    const bars = screen.getAllByRole('progressbar');
    expect(bars[0]).toHaveAttribute('aria-valuenow', '0');
    expect(screen.getByText('0%')).toBeInTheDocument();
    expect(screen.getAllByText(/0 \/ — 个文件 · 识别 0 项/)).toHaveLength(2);

    const cancelBtn = screen.getByRole('button', { name: '取消中…' });
    expect(cancelBtn).toBeDisabled();

    expect(bars[2]).toHaveAttribute('aria-valuenow', '1');
    expect(screen.getByText('100%')).toBeInTheDocument();
  });

  it('DiffBox 处理超大相同文本 0 差异、首次「上一处」跳到末项以及 HTTP 降级复制', async () => {
    const user = userEvent.setup();
    const execSpy = mockHttpNoClipboard(true);

    const huge = 'SELECT 1 FROM DUAL; '.repeat(3500); // > 70k chars each -> > 140k total
    const { rerender } = render(
      <DiffBox left={huge} right={huge} leftTitle="左" rightTitle="右" />,
    );
    expect(screen.getByText('内容完全一致')).toBeInTheDocument();

    rerender(
      <DiffBox
        left="SELECT a, b FROM t1"
        right="SELECT x, y FROM t2"
        leftTitle="左"
        rightTitle="右"
      />,
    );
    const prevBtn = screen.getByRole('button', { name: /上一处/ });
    await user.click(prevBtn);
    // Single changed line forms 1 contiguous diff hunk -> first click on 上一处 lands on 差异块 1 / 1
    expect(screen.getByText('差异块 1 / 1')).toBeInTheDocument();

    const copyButtons = screen.getAllByRole('button', { name: /^复制$/ });
    await user.click(copyButtons[0]);
    expect(execSpy).toHaveBeenCalledWith('copy');
    await waitFor(() => {
      expect(screen.getByRole('button', { name: '已复制' })).toBeInTheDocument();
    });
  });

  it('TaskLogsModal 支持运行中 2.5s 轮询（解耦自动滚动）、100 行环形缓冲滚动、HTTP 复制、空日志保护与取消中禁用', async () => {
    vi.useFakeTimers({ shouldAdvanceTime: true });
    const user = userEvent.setup({ advanceTimers: vi.advanceTimersByTime });
    const execSpy = mockHttpNoClipboard(true);
    const onToast = vi.fn();

    const makeRing = (start) =>
      Array.from({ length: 100 }, (_, i) => `[INFO] line-${start + i}`);

    let pollCount = 0;
    mockApi.mockImplementation(async () => {
      pollCount++;
      if (pollCount === 1) {
        return {
          task: { id: 't1', name: '批量任务', state: '运行中', count: 50, total: 100 },
          log: [...makeRing(10), 'ERROR: bare error line'],
        };
      }
      return {
        task: { id: 't1', name: '批量任务', state: '取消中', count: 60, total: 100 },
        log: [...makeRing(20), 'ERROR: second bare error'],
      };
    });

    const initial100 = makeRing(1);
    const { rerender, unmount } = renderWithConfirm(
      <ModalDialog open customChrome onClose={vi.fn()}>
        <TaskLogsModal
          taskId="t1"
          initialTask={{ id: 't1', name: '批量任务', state: '运行中', count: 10, total: 100 }}
          initialLog={initial100}
          onStop={vi.fn()}
          onToast={onToast}
        />
      </ModalDialog>,
    );

    // 取消勾选实时追踪，验证 2.5s 轮询仍继续更新任务与日志（解耦）
    const followCheckbox = screen.getByRole('checkbox', { name: '实时追踪' });
    await user.click(followCheckbox);
    expect(followCheckbox).not.toBeChecked();

    await act(async () => {
      await vi.advanceTimersByTimeAsync(2600);
    });
    expect(mockApi).toHaveBeenCalledWith('logs', { id: 't1' });
    expect(screen.getByText('ERROR: bare error line')).toBeInTheDocument();

    // 裸 ERROR 行同时匹配高亮样式（与「仅错误」筛选一致）
    const bareErrRow = screen.getByText('ERROR: bare error line').closest('div');
    expect(bareErrRow?.className).toContain('bg-[#45151a]/80');

    // 父组件以新的 initialLog 数组引用重渲染时，不得覆盖已轮询出的最新日志
    rerender(
      <ConfirmProvider>
        <ModalDialog open customChrome onClose={vi.fn()}>
          <TaskLogsModal
            taskId="t1"
            initialTask={{ id: 't1', name: '批量任务', state: '运行中', count: 10, total: 100 }}
            initialLog={['[INFO] stale-parent-ref']}
            onStop={vi.fn()}
            onToast={onToast}
          />
        </ModalDialog>
      </ConfirmProvider>,
    );
    expect(screen.getByText('ERROR: bare error line')).toBeInTheDocument();
    expect(screen.queryByText('[INFO] stale-parent-ref')).not.toBeInTheDocument();

    // 重新开启实时追踪，验证 100 行环形缓冲（长度不变、末行变化）触发自动滚动
    await user.click(followCheckbox);
    const consoleEl = bareErrRow.parentElement;
    Object.defineProperty(consoleEl, 'scrollHeight', { value: 2400, configurable: true });
    Object.defineProperty(consoleEl, 'clientHeight', { value: 300, configurable: true });
    consoleEl.scrollTop = 0;

    await act(async () => {
      await vi.advanceTimersByTimeAsync(2600);
    });
    expect(screen.getByText('ERROR: second bare error')).toBeInTheDocument();
    expect(consoleEl.scrollTop).toBe(2400);

    // 手动向上滚动超过 24px 时暂停自动滚动
    consoleEl.scrollTop = 100;
    fireEvent.scroll(consoleEl);
    expect(followCheckbox).not.toBeChecked();

    // 状态变为「取消中」时，停止按钮禁用并显示「取消中…」
    const stopBtn = screen.getByRole('button', { name: '取消中…' });
    expect(stopBtn).toBeDisabled();

    // HTTP 环境降级复制日志
    await user.click(screen.getByRole('button', { name: /复制日志/ }));
    expect(execSpy).toHaveBeenCalledWith('copy');
    expect(onToast).toHaveBeenCalledWith('任务日志已复制到剪贴板', 'success');
    unmount();

    // 空日志时不复制且弹出警告
    onToast.mockClear();
    execSpy.mockClear();
    renderWithConfirm(
      <TaskLogsModal
        taskId="t-empty"
        initialTask={{ id: 't-empty', name: '空任务', state: '完成' }}
        initialLog={[]}
        onToast={onToast}
      />,
    );
    await user.click(screen.getByRole('button', { name: /复制日志/ }));
    expect(execSpy).not.toHaveBeenCalled();
    expect(onToast).toHaveBeenCalledWith('暂无可复制的日志', 'warn');
  });

  it('TaskLogsModal 统一 PSQLException 警告+/错误计数、展示 100 行缓冲提示并支持复制筛选结果与闭环按钮', async () => {
    const user = userEvent.setup();
    const execSpy = mockHttpNoClipboard(true);
    const onToast = vi.fn();
    const onShowBatch = vi.fn();
    const onClose = vi.fn();

    const logs100 = [
      ...Array.from({ length: 98 }, (_, i) => `2026-12-26 12:00:00  [INFO] ok-${i}`),
      '2026-12-26 12:00:01  org.postgresql.util.PSQLException: column missing',
      '2026-12-26 12:00:02  [WARN] minor precision diff',
    ];

    renderWithConfirm(
      <ModalDialog open customChrome onClose={onClose}>
        <TaskLogsModal
          taskId="t-exec-100"
          initialTask={{
            id: 't-exec-100',
            type: '执行',
            name: '执行批次 #100',
            state: '完成',
            count: 20,
            total: 20,
            passed: 18,
            failed: 1,
            review: 1,
          }}
          initialLog={logs100}
          onShowBatch={onShowBatch}
          onToast={onToast}
        />
      </ModalDialog>,
    );

    // 100 行上限提示胶囊可见
    expect(screen.getByText('仅保留最近 100 条')).toBeInTheDocument();

    // 警告+ (2) 必须同时包含 PSQLException 和 WARN
    const warnRadio = screen.getByRole('radio', { name: '警告+ (2)' });
    await user.click(warnRadio);
    expect(screen.getByText(/PSQLException/)).toBeInTheDocument();
    expect(screen.getByText(/minor precision diff/)).toBeInTheDocument();
    expect(screen.getByText('显示 2 / 100 行')).toBeInTheDocument();

    // 筛选态下复制按钮明确提示「复制筛选 (2行)」
    await user.click(screen.getByRole('button', { name: '复制筛选 (2行)' }));
    expect(execSpy).toHaveBeenCalledWith('copy');
    expect(onToast).toHaveBeenCalledWith('已复制当前筛选的 2 行日志', 'success');

    // Footer 闭环按钮：直接跳转批次报告并关闭弹窗
    await user.click(screen.getByRole('button', { name: '查看批次报告 (20)' }));
    expect(onClose).toHaveBeenCalledTimes(1);
    expect(onShowBatch).toHaveBeenCalledWith('t-exec-100');
  });

  it('RunDetailModal 覆盖单元格弹窗 Esc 独立关闭/Portal/动画类、CompareTable sticky-key-col、HTTP 复制、DML 回滚报错与对齐竞态', async () => {
    const user = userEvent.setup();
    const execSpy = mockHttpNoClipboard(true);
    const onClose = vi.fn();
    const onOpenCase = vi.fn();
    const onError = vi.fn();
    const onToast = vi.fn();

    let resolveAlignA;
    mockApi.mockImplementation(
      () =>
        new Promise((resolve) => {
          resolveAlignA = resolve;
        }),
    );

    const baseRun = {
      id: 'run-1',
      caseId: 'c1',
      name: 'OrderMapper.selectDiff',
      service: 'order-service',
      type: 'SELECT',
      status: '存在差异',
      time: '2026-12-25 22:45:00',
      difference: '1 行存在差异',
      oracle: {
        columns: [{ name: 'ORDER_ID' }, { name: 'AMOUNT' }, { name: 'PAYLOAD' }],
        rows: [['O1', '100', '{"a":1}']],
        count: 1,
        ms: 10,
      },
      gauss: {
        columns: [{ name: 'ORDER_ID' }, { name: 'AMOUNT' }, { name: 'PAYLOAD' }],
        rows: [['O1', '200', '{"a":2}']],
        count: 1,
        ms: 25,
      },
      alignment: {
        keys: 'ORDER_ID',
        diffs: 1,
        pairs: [{ a: 0, b: 0, fields: [1, 2] }],
      },
    };

    const { rerender, unmount } = renderWithConfirm(
      <ModalDialog open customChrome onClose={onClose}>
        <RunDetailModal
          run={baseRun}
          canOpenCase
          onOpenCase={onOpenCase}
          onOpenRun={vi.fn()}
          onError={onError}
          onToast={onToast}
        />
      </ModalDialog>,
    );

    // Dialog 具备包含用例名称的有意义可访问标题
    const dialog = screen.getByRole('dialog', { name: /OrderMapper\.selectDiff/ });
    expect(dialog).toBeInTheDocument();

    // CompareTable: 仅「业务键」th 与 j===0 的 td 带 sticky-key-col，j>0 行的「字段」td 绝不带 sticky-key-col
    const compTable = dialog.querySelector('#comparison table');
    const stickyHeaders = compTable.querySelectorAll('th.sticky-key-col');
    expect(stickyHeaders).toHaveLength(1);
    expect(stickyHeaders[0].textContent).toBe('业务键');

    const bodyRows = compTable.querySelectorAll('tbody tr');
    expect(bodyRows).toHaveLength(2); // fields [1, 2] -> j=0 & j=1
    expect(bodyRows[0].querySelector('td.sticky-key-col')?.textContent).toBe('O1');
    expect(bodyRows[1].querySelector('td.sticky-key-col')).toBeNull();

    // 点击单元格展开弹窗：使用 cell-inspect-anim（而非 confirm-content-anim），Portaled 到 #dialog 容器内以兼容 Radix RemoveScroll/FocusScope
    await user.click(screen.getByText('{"a":1}'));
    const inspectDialog = screen.getByRole('dialog', { name: '单元格完整值详情' });
    expect(inspectDialog).toHaveClass('cell-inspect-anim');
    expect(inspectDialog).not.toHaveClass('confirm-content-anim');
    expect(inspectDialog.closest('#dialog')).not.toBeNull();

    // HTTP 降级复制单元格完整值，且不关闭父弹窗
    await user.click(within(inspectDialog).getByRole('button', { name: /复制完整值/ }));
    expect(execSpy).toHaveBeenCalledWith('copy');
    expect(onToast).toHaveBeenCalledWith('单元格完整值已复制', 'success');
    expect(onClose).not.toHaveBeenCalled();

    // 按 Escape 仅关闭单元格详情弹窗，父 ModalDialog 保持打开
    await user.keyboard('{Escape}');
    expect(screen.queryByRole('dialog', { name: '单元格完整值详情' })).not.toBeInTheDocument();
    expect(onClose).not.toHaveBeenCalled();
    expect(screen.getByRole('dialog', { name: /OrderMapper\.selectDiff/ })).toBeInTheDocument();

    // 展开完整技术记录并 HTTP 复制 JSON
    await user.click(screen.getByRole('button', { name: /完整技术记录/ }));
    await user.click(screen.getByRole('button', { name: /复制 JSON/ }));
    expect(onToast).toHaveBeenCalledWith('完整技术记录 JSON 已复制', 'success');

    // handleAlign 返回 { message } 无 pairs 时，不显示绿色成功提示且清空错误
    await user.click(screen.getByRole('button', { name: 'AMOUNT' }));
    await act(async () => {
      resolveAlignA({ message: '未找到唯一对齐键' });
    });
    await waitFor(() => {
      expect(screen.getByText('未找到唯一对齐键')).toBeInTheDocument();
    });
    expect(onError).toHaveBeenCalledWith('');
    expect(screen.queryByText('已更新对齐方式')).not.toBeInTheDocument();

    // 竞态验证：触发对齐请求后切换 run，旧请求失败不应污染新 run 的 onError
    let rejectStale;
    mockApi.mockImplementationOnce(
      () =>
        new Promise((_, reject) => {
          rejectStale = reject;
        }),
    );
    onError.mockClear();
    await user.click(screen.getByRole('button', { name: /重新对齐/ }));
    rerender(
      <ConfirmProvider>
        <ModalDialog open customChrome onClose={onClose}>
          <RunDetailModal
            run={{ ...baseRun, id: 'run-2', name: 'OrderMapper.next' }}
            canOpenCase
            onOpenCase={onOpenCase}
            onOpenRun={vi.fn()}
            onError={onError}
            onToast={onToast}
          />
        </ModalDialog>
      </ConfirmProvider>,
    );
    await act(async () => {
      rejectStale(new Error('stale align failure'));
    });
    expect(onError).not.toHaveBeenCalled();

    // Footer 直达打开用例
    await user.click(screen.getByRole('button', { name: /打开用例去编辑/ }));
    expect(onOpenCase).toHaveBeenCalledWith('c1');
    unmount();

    // DML 单侧失败（oracleAffected 缺失、gaussAffected 存在）+ 非 commitBlocked 回滚异常展示
    renderWithConfirm(
      <ModalDialog open customChrome onClose={vi.fn()}>
        <RunDetailModal
          run={{
            id: 'run-dml',
            name: 'OrderMapper.updateStatus',
            type: 'UPDATE',
            status: '回滚状态待确认',
            gaussAffected: 1,
            oracleCommitted: false,
            gaussCommitted: false,
            commitBlocked: false,
            oracleRollbackError: 'ORA-03114 not connected to ORACLE',
            gaussRollbackError: 'PSQLException: connection closed',
          }}
          onOpenRun={vi.fn()}
          onError={vi.fn()}
        />
      </ModalDialog>,
    );
    expect(screen.getByText('事务回滚异常，请立即核查数据库状态')).toBeInTheDocument();
    expect(screen.getByText('ORA-03114 not connected to ORACLE')).toBeInTheDocument();
    expect(screen.getByText('PSQLException: connection closed')).toBeInTheDocument();
    expect(screen.getByText('影响行数')).toBeInTheDocument();
  });

  it('ResourceMonitorDrawer 防止过时轮询覆盖释放结果、批量释放部分失败保留成功状态并清理卸载副作用', async () => {
    vi.useFakeTimers({ shouldAdvanceTime: true });
    const user = userEvent.setup({ advanceTimers: vi.advanceTimersByTime });
    const onClose = vi.fn();
    const onPoolChanged = vi.fn();

    const makeSnap = (ds1Init = true, ds2Init = true) => ({
      system: {
        heapPct: 25,
        heapUsedMb: 128,
        heapMaxMb: 512,
        javaVersion: '1.8',
        processors: 8,
        threadCount: 20,
        uptimeSec: 120,
      },
      summary: {
        poolCount: 1 + (ds1Init ? 1 : 0) + (ds2Init ? 1 : 0),
        activeConnections: 0,
        idleConnections: (ds1Init ? 2 : 0) + (ds2Init ? 1 : 0),
        totalConnections: (ds1Init ? 2 : 0) + (ds2Init ? 1 : 0),
        maxPoolSize: 52,
        threadsAwaitingConnection: 0,
        dynamicPoolCount: (ds1Init ? 1 : 0) + (ds2Init ? 1 : 0),
        configuredDatasourceCount: 2,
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
          idleConnections: ds1Init ? 2 : 0,
          totalConnections: ds1Init ? 2 : 0,
          maxPoolSize: 16,
        },
        {
          datasourceId: 'ds-2',
          name: 'GaussDB-SIT',
          role: 'target',
          dbType: 'GaussDB',
          initialized: ds2Init,
          activeConnections: 0,
          idleConnections: ds2Init ? 1 : 0,
          totalConnections: ds2Init ? 1 : 0,
          maxPoolSize: 16,
        },
      ],
    });

    let resolveStalePoll = null;
    let poolFetchCount = 0;
    mockApi.mockImplementation(async (endpoint, payload) => {
      if (endpoint === 'system/pools') {
        poolFetchCount++;
        if (poolFetchCount === 1) return makeSnap(true, true);
        // 2nd call is the 3s background poll — hold it until AFTER eviction finishes!
        return new Promise((resolve) => {
          resolveStalePoll = resolve;
        });
      }
      if (endpoint === 'system/pools/evict') {
        if (payload?.id === 'ds-1') return makeSnap(false, true);
        if (payload?.id === 'ds-2') throw new Error('pool busy');
      }
      return {};
    });

    // Simulate pre-existing hidden overflow to verify drawer never leaves body stuck hidden
    document.body.style.overflow = 'hidden';

    const { unmount } = renderWithConfirm(
      <ResourceMonitorDrawer
        open
        onClose={onClose}
        onPoolChanged={onPoolChanged}
      />,
    );

    await waitFor(() => {
      expect(screen.getByRole('button', { name: /释放全部空闲池 \(2\)/ })).toBeInTheDocument();
    });

    // Backdrop 不应有内联 zIndex: 55
    const backdrop = document.querySelector('.monitor-drawer-backdrop');
    expect(backdrop?.style.zIndex).toBe('');

    // 启动 3s 后台轮询（处于 pending 中）
    await act(async () => {
      await vi.advanceTimersByTimeAsync(3100);
    });
    expect(resolveStalePoll).toBeTypeOf('function');

    // 点击批量释放：确认弹窗打开时按 Esc 只关确认框，不关抽屉
    await user.click(screen.getByRole('button', { name: /释放全部空闲池 \(2\)/ }));
    expect(screen.getByText(/确认批量释放 2 个空闲业务连接池？/)).toBeInTheDocument();
    await user.keyboard('{Escape}');
    expect(screen.queryByText(/确认批量释放 2 个空闲业务连接池？/)).not.toBeInTheDocument();
    expect(onClose).not.toHaveBeenCalled();

    // 再次点击批量释放并确认：ds-1 成功、ds-2 失败（部分失败）
    await user.click(screen.getByRole('button', { name: /释放全部空闲池 \(2\)/ }));
    await user.click(screen.getByRole('button', { name: '批量释放' }));

    await waitFor(() => {
      expect(screen.getByText(/已释放 1 个空闲池，以下释放失败：GaussDB-SIT（pool busy）/)).toBeInTheDocument();
    });
    expect(onPoolChanged).toHaveBeenCalledTimes(1);
    expect(screen.getByText(/业务数据源连接池（已激活 1 \/ 总计 2）/)).toBeInTheDocument();

    // 此时让过时的 3s 轮询返回（仍显示 2 个激活池），绝不能覆盖刚刚释放后的最新状态！
    await act(async () => {
      resolveStalePoll(makeSnap(true, true));
    });
    expect(screen.getByText(/业务数据源连接池（已激活 1 \/ 总计 2）/)).toBeInTheDocument();

    // 卸载时清理 overflow 且不遗留 'hidden'
    unmount();
    expect(document.body.style.overflow).toBe('');
  });

  it('RunDetailModal 覆盖重试切换禁用、键盘 Enter 打开单元格详情、oracle.rows 缺失兜底与对齐 keys 同步', async () => {
    const user = userEvent.setup();
    let resolveSwitch;
    const onOpenRun = vi.fn(
      () =>
        new Promise((resolve) => {
          resolveSwitch = resolve;
        }),
    );
    mockApi.mockResolvedValueOnce({
      keys: 'ORDER_ID, USER_ID',
      diffs: 0,
      pairs: [],
    });

    renderWithConfirm(
      <ModalDialog open customChrome onClose={vi.fn()}>
        <RunDetailModal
          run={{
            id: 'run-orig',
            retryId: 'run-retry',
            name: 'OrderMapper.retryCheck',
            type: 'SELECT',
            status: '存在差异',
            oracle: {
              columns: [{ name: 'ORDER_ID' }, { name: 'USER_ID' }],
              // rows intentionally omitted to verify null-safe guard
              count: 0,
              ms: 5,
            },
            gauss: {
              columns: [{ name: 'ORDER_ID' }, { name: 'USER_ID' }],
              rows: [['O1', 'U1']],
              count: 1,
              ms: 8,
            },
            alignment: {
              keys: 'ORDER_ID',
              diffs: 1,
              pairs: [{ a: 0, b: 0, fields: [1] }],
            },
          }}
          onOpenRun={onOpenRun}
          onError={vi.fn()}
        />
      </ModalDialog>,
    );

    // 切换复测期间，切换按钮应禁用防连点
    const retryBtn = screen.getByRole('button', { name: '替代参数复测' });
    const origBtn = screen.getByRole('button', { name: '原始执行' });
    await user.click(retryBtn);
    expect(onOpenRun).toHaveBeenCalledWith('run-retry');
    expect(retryBtn).toBeDisabled();
    expect(origBtn).toBeDisabled();
    await act(async () => {
      resolveSwitch();
    });
    expect(retryBtn).not.toBeDisabled();

    // 重新对齐将后端返回的 next.keys 同步回输入框
    await user.click(screen.getByRole('button', { name: /重新对齐/ }));
    await waitFor(() => {
      expect(screen.getByPlaceholderText('指定键，逗号分隔')).toHaveValue(
        'ORDER_ID, USER_ID',
      );
    });
  });

  it('ResourceMonitorDrawer 在确认期间池变为活跃后重新过滤，不释放活跃连接池', async () => {
    const user = userEvent.setup();
    const initialSnap = {
      system: { heapPct: 20, heapUsedMb: 100, heapMaxMb: 512, javaVersion: '1.8', processors: 4, threadCount: 10, uptimeSec: 60 },
      summary: { poolCount: 3, activeConnections: 0, idleConnections: 3, totalConnections: 3, maxPoolSize: 52, threadsAwaitingConnection: 0, dynamicPoolCount: 2, configuredDatasourceCount: 2 },
      controlPlane: { name: 'H2', role: 'CONTROL_PLANE', dbType: 'H2', initialized: true, activeConnections: 0, idleConnections: 1, totalConnections: 1, maxPoolSize: 20 },
      datasources: [
        { datasourceId: 'ds-1', name: 'Oracle-SIT', role: 'source', dbType: 'Oracle', initialized: true, activeConnections: 0, idleConnections: 1, totalConnections: 1, maxPoolSize: 16 },
        { datasourceId: 'ds-2', name: 'GaussDB-SIT', role: 'target', dbType: 'GaussDB', initialized: true, activeConnections: 0, idleConnections: 1, totalConnections: 1, maxPoolSize: 16 },
      ],
    };
    const busyDs1Snap = {
      ...initialSnap,
      summary: { ...initialSnap.summary, activeConnections: 2 },
      datasources: [
        { ...initialSnap.datasources[0], activeConnections: 2 },
        initialSnap.datasources[1],
      ],
    };

    let fetchCount = 0;
    mockApi.mockImplementation(async (endpoint, payload) => {
      if (endpoint === 'system/pools') {
        fetchCount++;
        return fetchCount === 1 ? initialSnap : busyDs1Snap;
      }
      if (endpoint === 'system/pools/evict') {
        return {
          ...busyDs1Snap,
          datasources: [
            busyDs1Snap.datasources[0],
            { ...busyDs1Snap.datasources[1], initialized: false, idleConnections: 0, totalConnections: 0 },
          ],
        };
      }
      return {};
    });

    vi.useFakeTimers({ shouldAdvanceTime: true });
    const timedUser = userEvent.setup({ advanceTimers: vi.advanceTimersByTime });

    renderWithConfirm(
      <ResourceMonitorDrawer open onClose={vi.fn()} onPoolChanged={vi.fn()} />,
    );

    await waitFor(() => {
      expect(screen.getByRole('button', { name: /释放全部空闲池 \(2\)/ })).toBeInTheDocument();
    });

    // 打开批量确认弹窗后，等待 3s 自动刷新把 ds-1 更新为活跃连接=2
    await timedUser.click(screen.getByRole('button', { name: /释放全部空闲池 \(2\)/ }));
    await act(async () => {
      await vi.advanceTimersByTimeAsync(3100);
    });

    // 点击确认：仅释放仍然空闲的 ds-2，绝不释放已变活跃的 ds-1
    await timedUser.click(screen.getByRole('button', { name: '批量释放' }));
    await waitFor(() => {
      expect(mockApi).toHaveBeenCalledWith('system/pools/evict', { id: 'ds-2' });
    });
    expect(mockApi).not.toHaveBeenCalledWith('system/pools/evict', { id: 'ds-1' });
  });

  it('DiffBox 自动换行移除 w-max、忽略空白保留原始缩进、>120KB 单行变更不丢失未变更行', async () => {
    const user = userEvent.setup();
    const { container, rerender } = render(
      <DiffBox
        left={'  SELECT   a, b\n    FROM orders\n   WHERE id = 1'}
        right={'SELECT a, b\n  FROM orders\nWHERE id = 1'}
        leftTitle="旧 SQL"
        rightTitle="新 SQL"
      />,
    );

    // 默认不换行使用 w-max，勾选「自动换行」后切换为 w-full 且移除 w-max
    expect(container.querySelector('.w-max')).not.toBeNull();
    await user.click(screen.getByRole('checkbox', { name: '自动换行' }));
    expect(container.querySelector('.w-max')).toBeNull();
    expect(container.querySelectorAll('[data-row-key="0"]')[0].parentElement).toHaveClass('w-full');

    // 开启「忽略空白」：识别为内容完全一致，且左侧仍保留原始 4 空格缩进文本
    await user.click(screen.getByRole('checkbox', { name: '忽略空白' }));
    expect(screen.getByText('内容完全一致')).toBeInTheDocument();
    const row1Left = container.querySelectorAll('[data-row-key="1"]')[0];
    expect(row1Left.textContent).toContain('    FROM orders');

    // >120KB 文本仅中间 1 行发生变更：前后缀裁剪使差异准确命中 1 处差异块且不触发整块回退
    const commonBefore = Array.from(
      { length: 800 },
      (_, i) => `SELECT col_${String(i).padStart(4, '0')} FROM t_migration_archive_table WHERE tenant_id = 10001;`,
    );
    const commonAfter = Array.from(
      { length: 800 },
      (_, i) => `SELECT tail_${String(i).padStart(4, '0')} FROM t_migration_archive_table WHERE tenant_id = 10002;`,
    );
    const hugeLeft = [...commonBefore, 'SELECT OLD_ONLY_LINE FROM dual;', ...commonAfter].join('\n');
    const hugeRight = [...commonBefore, 'SELECT NEW_ONLY_LINE FROM dual;', ...commonAfter].join('\n');
    expect(hugeLeft.length + hugeRight.length).toBeGreaterThan(120000);

    rerender(<DiffBox left={hugeLeft} right={hugeRight} leftTitle="旧" rightTitle="新" />);
    expect(screen.getByText('共 1 处差异块')).toBeInTheDocument();
    expect(screen.queryByText(/变更区间超过 120 KB/)).not.toBeInTheDocument();
    expect(screen.getAllByText(/col_0000/).length).toBeGreaterThanOrEqual(2);
  });

  it('TaskLogsModal 筛选短日志不滞留回到底部按钮、不误判 ErrorLogMapper.xml 且切换 taskId 重置筛选', async () => {
    const user = userEvent.setup();
    const logsA = [
      '2026-12-26 12:00:00  acct-core / src/mapper/ErrorLogMapper.xml · 2 项',
      '2026-12-26 12:00:01  acct-core / src/mapper/WarnConfigDao.xml · 1 项',
      '2026-12-26 12:00:02  GAUSS-50001: connection refused',
    ];

    const { rerender } = renderWithConfirm(
      <ModalDialog open customChrome onClose={vi.fn()}>
        <TaskLogsModal
          taskId="task-a"
          initialTask={{ id: 'task-a', type: '扫描', name: '扫描任务 A', state: '完成', count: 2, total: 2, found: 0 }}
          initialLog={logsA}
          onResults={vi.fn()}
          onToast={vi.fn()}
        />
      </ModalDialog>,
    );

    // ErrorLogMapper.xml / WarnConfigDao.xml 不得误判为 ERROR / WARN，仅 GAUSS-50001 命中错误
    expect(screen.getByRole('radio', { name: '仅错误 (1)' })).toBeInTheDocument();
    expect(screen.getByRole('radio', { name: '警告+ (1)' })).toBeInTheDocument();
    const mapperRow = screen.getByText(/ErrorLogMapper\.xml/).closest('[class*="flex gap-3"]');
    expect(mapperRow?.className).not.toContain('bg-[#45151a]/80');

    // 筛选短日志（无滚动溢出）时，绝不显示悬浮「回到底部」按钮，且搜索关键字高亮为 <mark>
    await user.click(screen.getByRole('radio', { name: '仅错误 (1)' }));
    await user.type(screen.getByPlaceholderText('搜索日志关键字…'), 'GAUSS');
    expect(screen.getByText('GAUSS').tagName).toBe('MARK');
    expect(screen.getByText(/-50001: connection refused/)).toBeInTheDocument();
    expect(screen.queryByRole('button', { name: /回到底部/ })).not.toBeInTheDocument();

    // 切换 taskId 后，搜索框与级别筛选自动重置为初始态
    rerender(
      <ConfirmProvider>
        <ModalDialog open customChrome onClose={vi.fn()}>
          <TaskLogsModal
            taskId="task-b"
            initialTask={{ id: 'task-b', type: '执行', name: '执行任务 B', state: '完成', count: 1, total: 1 }}
            initialLog={['2026-12-26 12:05:00  [INFO] fresh task B log']}
            onToast={vi.fn()}
          />
        </ModalDialog>
      </ConfirmProvider>,
    );

    expect(screen.getByPlaceholderText('搜索日志关键字…')).toHaveValue('');
    expect(screen.getByRole('radio', { name: '全部 (1)' })).toHaveAttribute('aria-checked', 'true');
    expect(screen.getByText(/fresh task B log/)).toBeInTheDocument();
  });

  it('JobList short 模式优先展示运行中/排队中任务，HomePage 透传 onToast 与 onGoPendingCases', async () => {
    const user = userEvent.setup();
    const execSpy = mockHttpNoClipboard(true);
    const onToast = vi.fn();
    const onOpenPendingCases = vi.fn();

    const { unmount } = render(
      <JobList
        short
        sectionTitle="最近任务"
        tasks={[
          { id: 'done-1', type: '扫描', name: '已完成任务 1', state: '完成', count: 1, total: 1, updated: '12:03' },
          { id: 'done-2', type: '扫描', name: '已完成任务 2', state: '完成', count: 1, total: 1, updated: '12:02' },
          { id: 'done-3', type: '扫描', name: '已完成任务 3', state: '完成', count: 1, total: 1, updated: '12:01' },
          { id: 'run-old', type: '扫描', name: '续跑运行中任务', state: '运行中', count: 1, total: 4, epoch: Date.now() - 5000, updated: '12:04' },
          { id: 'queue-old', type: '参数', name: '排队中任务', state: '排队中', count: 0, total: 2, updated: '12:04' },
        ]}
        onLogs={vi.fn()}
        onStop={vi.fn()}
        onResume={vi.fn()}
        onDelete={vi.fn()}
        onResults={vi.fn()}
        onShowBatch={vi.fn()}
        onGoCases={vi.fn()}
      />,
    );

    expect(screen.getByText('续跑运行中任务')).toBeInTheDocument();
    expect(screen.getByText('排队中任务')).toBeInTheDocument();
    expect(screen.getByText('已完成任务 1')).toBeInTheDocument();
    expect(screen.queryByText('已完成任务 2')).not.toBeInTheDocument();
    expect(screen.queryByText('已完成任务 3')).not.toBeInTheDocument();
    unmount();

    // HomePage 透传 onToast（「复制报错」）与 onGoPendingCases（「处理待补充用例」）给 JobList
    renderWithConfirm(
      <HomePage
        state={{
          drivers: [],
          sources: [],
          repos: [],
          caseOptions: [],
          stats: { caseCount: 2, pendingCaseCount: 2, runCount: 0 },
          recentRuns: [],
        }}
        tasks={[
          {
            id: 't-err',
            type: '扫描',
            name: '失败扫描任务',
            state: '失败',
            count: 0,
            total: 2,
            error: 'Git 凭证校验失败',
            updated: '12:10',
          },
          {
            id: 't-param',
            type: '参数',
            name: '参数采样任务',
            state: '完成',
            count: 3,
            total: 3,
            pending: 2,
            updated: '12:09',
          },
        ]}
        busyKey=""
        onNavigate={vi.fn()}
        onOpenPendingCases={onOpenPendingCases}
        onOpenRun={vi.fn()}
        onOpenCase={vi.fn()}
        onJobLogs={vi.fn()}
        onJobStop={vi.fn()}
        onJobResume={vi.fn()}
        onJobDelete={vi.fn()}
        onJobResults={vi.fn()}
        onShowBatch={vi.fn()}
        onToast={onToast}
      />,
    );

    await user.click(screen.getByRole('button', { name: /复制报错/ }));
    expect(execSpy).toHaveBeenCalledWith('copy');
    expect(onToast).toHaveBeenCalledWith('错误信息已复制到剪贴板', 'success');

    await user.click(screen.getByRole('button', { name: /处理待补充用例 \(2\)/ }));
    expect(onOpenPendingCases).toHaveBeenCalledTimes(1);
  });

  it('JobsPage 顶部 KPI 卡片在存在任务时完整保留四色顶部强调边框类名', () => {
    renderWithConfirm(
      <JobsPage
        tasks={[
          { id: 'j-run', type: '执行', name: '运行任务', state: '运行中', count: 1, total: 2, updated: '2026-12-26 12:10:00' },
          { id: 'j-done', type: '扫描', name: '完成任务', state: '完成', count: 2, total: 2, found: 1, updated: '2026-12-26 12:05:00' },
          { id: 'j-fail', type: '扫描', name: '失败任务', state: '失败', count: 0, total: 2, error: 'boom', updated: '2026-12-26 12:00:00' },
        ]}
        busyKey=""
        onLogs={vi.fn()}
        onStop={vi.fn()}
        onResume={vi.fn()}
        onDelete={vi.fn()}
        onBatchDelete={vi.fn()}
        onResults={vi.fn()}
        onShowBatch={vi.fn()}
        onNavigate={vi.fn()}
      />,
    );

    const liveKpi = screen.getByRole('button', { name: /正在进行/ });
    const doneKpi = screen.getByRole('button', { name: /历史已完成/ });
    const failKpi = screen.getByRole('button', { name: /失败 \/ 已中止/ });
    const allKpi = screen.getByRole('button', { name: /历史总记录/ });

    expect(liveKpi.className).toContain('border-t-[#0284c7]');
    expect(liveKpi.className).toContain('border-[#006e68]');
    expect(doneKpi.className).toContain('border-t-[#0d9488]');
    expect(doneKpi.className).toContain('border-[#d8e3ec]');
    expect(failKpi.className).toContain('border-t-[#dc2626]');
    expect(failKpi.className).toContain('border-[#d8e3ec]');
    expect(allKpi.className).toContain('border-t-[#132a3e]');
    expect(allKpi.className).toContain('border-[#d8e3ec]');
  });
});
