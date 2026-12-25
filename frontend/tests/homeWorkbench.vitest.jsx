import React from 'react';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import { render, screen, waitFor } from '@testing-library/react';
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
import TaskLogsModal from '../src/components/TaskLogsModal';
import RunDetailModal from '../src/components/RunDetailModal';
import ResourceMonitorDrawer from '../src/components/ResourceMonitorDrawer';

function renderWithConfirm(ui) {
  return render(<ConfirmProvider>{ui}</ConfirmProvider>);
}

beforeEach(() => {
  mockApi.mockReset();
  try {
    window.localStorage?.removeItem?.('dmt:home-stepper-collapsed');
  } catch {
    // ignore in Node localStorage shim
  }
});

describe('首页工作台与弹窗全量优化测试', () => {
  it('HomePage 支持待补充参数直达筛选、动态箭头流程条收起展开、最近执行异常筛选与整行点击', async () => {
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
            state: '执行中',
            count: 5,
            total: 10,
            found: 5,
            passed: 4,
            failed: 1,
            epoch: Date.now() - 65000,
            updated: '刚刚',
            current: '执行中',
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

    // 动态流程条展示完成进度并支持收起/展开
    expect(screen.getByText(/已完成 5 \/ 6/)).toBeInTheDocument();
    await user.click(screen.getByRole('button', { name: /收起为单行/ }));
    expect(screen.getByText(/就绪度 5\/6/)).toBeInTheDocument();
    await user.click(screen.getByRole('button', { name: /展开流程/ }));
    expect(screen.getByText(/已完成 5 \/ 6/)).toBeInTheDocument();

    // 分组后的最近任务标题与查看全部入口
    expect(screen.getByText('最近任务')).toBeInTheDocument();
    expect(screen.getByRole('button', { name: /查看全部任务/ })).toBeInTheDocument();

    // 最近执行筛选「仅看异常」与整行点击
    await user.click(screen.getByRole('radio', { name: /仅看异常 \(1\)/ }));
    expect(screen.getByText('OrderMapper.select')).toBeInTheDocument();
    expect(screen.queryByText('UserMapper.get')).not.toBeInTheDocument();

    // 点击「打开用例」而不是误导性的「重新测试」
    await user.click(screen.getByRole('button', { name: /打开用例/ }));
    expect(onOpenCase).toHaveBeenCalledWith('c1');

    // 点击行打开详情
    await user.click(screen.getByText('OrderMapper.select'));
    expect(onOpenRun).toHaveBeenCalledWith('run-diff');
  });

  it('TaskLogsModal 支持日志关键字过滤、错误级别筛选与刷新', async () => {
    const user = userEvent.setup();
    mockApi.mockResolvedValue({
      task: { id: 't1', name: '批量任务', state: '完成', count: 2, total: 2 },
      log: ['[INFO] start', '[WARN] slow query', '[ERROR] ORA-00942 table not found'],
    });

    renderWithConfirm(
      <ModalDialog open customChrome onClose={vi.fn()}>
        <TaskLogsModal
          taskId="t1"
          initialTask={{ id: 't1', name: '批量任务', state: '执行中', count: 1, total: 2 }}
          initialLog={['[INFO] start', '[ERROR] ORA-00942 table not found']}
        />
      </ModalDialog>,
    );

    expect(screen.getByText('批量任务')).toBeInTheDocument();
    await user.click(screen.getByRole('radio', { name: '仅错误' }));
    expect(screen.queryByText('[INFO] start')).not.toBeInTheDocument();
    expect(screen.getByText(/ORA-00942/)).toBeInTheDocument();

    await user.click(screen.getByRole('button', { name: /刷新日志/ }));
    await waitFor(() => {
      expect(mockApi).toHaveBeenCalledWith('logs', { id: 't1' });
    });
  });

  it('RunDetailModal 支持列名快捷对齐、单元格弹窗检视、RawSideTable 库名标识与 HTTP 自定义 DiffBox 标题', async () => {
    const user = userEvent.setup();
    mockApi.mockResolvedValue({
      keys: 'ORDER_ID, USER_ID',
      diffs: 1,
      pairs: [{ a: 0, b: 0, fields: [2] }],
    });
    const onOpenCase = vi.fn();

    const { unmount } = renderWithConfirm(
      <ModalDialog open customChrome onClose={vi.fn()}>
        <RunDetailModal
          run={{
            id: 'run-1',
            caseId: 'c1',
            name: 'OrderMapper.selectDiff',
            service: 'order-service',
            type: 'SELECT',
            status: '存在差异',
            time: '2026-12-25 22:45:00',
            difference: '1 行存在差异',
            oracle: {
              columns: [{ name: 'ORDER_ID' }, { name: 'USER_ID' }, { name: 'PAYLOAD' }],
              rows: [['O1', 'U1', '{"a":1}']],
              count: 1,
              ms: 10,
            },
            gauss: {
              columns: [{ name: 'ORDER_ID' }, { name: 'USER_ID' }, { name: 'PAYLOAD' }],
              rows: [['O1', 'U1', '{"a":2}']],
              count: 1,
              ms: 25,
            },
            alignment: {
              keys: 'ORDER_ID',
              diffs: 1,
              pairs: [{ a: 0, b: 0, fields: [2] }],
            },
          }}
          canOpenCase
          onOpenCase={onOpenCase}
          onOpenRun={vi.fn()}
          onError={vi.fn()}
        />
      </ModalDialog>,
    );

    // 点击列名快捷 Chip 触发重新对齐
    await user.click(screen.getByRole('button', { name: 'USER_ID' }));
    await waitFor(() => {
      expect(mockApi).toHaveBeenCalledWith('align', {
        id: 'run-1',
        keys: 'ORDER_ID, USER_ID',
      });
    });

    // 点击单元格展开完整值气泡
    await user.click(screen.getByText('{"a":1}'));
    expect(screen.getByRole('button', { name: /复制完整值/ })).toBeInTheDocument();
    await user.click(screen.getByRole('button', { name: '关闭值详情' }));

    // Footer 直达打开用例
    await user.click(screen.getByRole('button', { name: /打开用例去编辑/ }));
    expect(onOpenCase).toHaveBeenCalledWith('c1');
    unmount();

    // 验证降级 RawSideTable 显示 Oracle / GaussDB 标题 + HTTP 响应正文自定义 DiffBox 标题
    renderWithConfirm(
      <ModalDialog open customChrome onClose={vi.fn()}>
        <RunDetailModal
          run={{
            id: 'run-http',
            name: 'POST /api/orders',
            type: 'HTTP',
            status: '存在差异',
            oracle: { code: 200, ms: 20, body: '{"a":1}' },
            gauss: { code: 200, ms: 25, body: '{"a":2}' },
          }}
          onOpenRun={vi.fn()}
          onError={vi.fn()}
        />
      </ModalDialog>,
    );
    expect(screen.getByText('Oracle 响应正文')).toBeInTheDocument();
    expect(screen.getByText('GaussDB 响应正文')).toBeInTheDocument();
  });

  it('ResourceMonitorDrawer 在多个空闲激活池时支持批量释放空闲池', async () => {
    const user = userEvent.setup();
    const initialSnap = {
      system: { heapPct: 25, heapUsedMb: 128, heapMaxMb: 512, javaVersion: '1.8', processors: 8, threadCount: 20, uptimeSec: 120 },
      summary: { poolCount: 3, activeConnections: 0, idleConnections: 4, totalConnections: 4, maxPoolSize: 52, threadsAwaitingConnection: 0, dynamicPoolCount: 2, configuredDatasourceCount: 2 },
      controlPlane: { name: 'H2', role: 'CONTROL_PLANE', dbType: 'H2', initialized: true, activeConnections: 0, idleConnections: 1, totalConnections: 1, maxPoolSize: 20 },
      datasources: [
        { datasourceId: 'ds-1', name: 'Oracle-SIT', role: 'source', dbType: 'Oracle', initialized: true, activeConnections: 0, idleConnections: 2, totalConnections: 2, maxPoolSize: 16 },
        { datasourceId: 'ds-2', name: 'GaussDB-SIT', role: 'target', dbType: 'GaussDB', initialized: true, activeConnections: 0, idleConnections: 1, totalConnections: 1, maxPoolSize: 16 },
      ],
    };
    mockApi.mockImplementation(async (endpoint) => {
      if (endpoint === 'system/pools') return initialSnap;
      if (endpoint === 'system/pools/evict') {
        return {
          ...initialSnap,
          summary: { ...initialSnap.summary, poolCount: 1, dynamicPoolCount: 0 },
          datasources: initialSnap.datasources.map((d) => ({ ...d, initialized: false, idleConnections: 0, totalConnections: 0 })),
        };
      }
      return {};
    });

    renderWithConfirm(
      <ResourceMonitorDrawer open onClose={vi.fn()} onPoolChanged={vi.fn()} />,
    );

    await waitFor(() => {
      expect(screen.getByRole('button', { name: /释放全部空闲池 \(2\)/ })).toBeInTheDocument();
    });
    await user.click(screen.getByRole('button', { name: /释放全部空闲池 \(2\)/ }));
    expect(screen.getByText(/确认批量释放 2 个空闲业务连接池？/)).toBeInTheDocument();
    await user.click(screen.getByRole('button', { name: '批量释放' }));

    await waitFor(() => {
      expect(mockApi).toHaveBeenCalledWith('system/pools/evict', { id: 'ds-1' });
      expect(mockApi).toHaveBeenCalledWith('system/pools/evict', { id: 'ds-2' });
    });
  });
});
