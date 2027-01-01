import React from 'react';
import fs from 'node:fs';
import path from 'node:path';
import { describe, it, expect, vi, afterEach } from 'vitest';
import { fireEvent, render, screen, waitFor } from '@testing-library/react';
import { LayoutDashboard, FileCode2, Plug } from 'lucide-react';
import TaskRate, { taskRate } from '../src/components/TaskRate';
import Workspace, { PageSlot, useWorkspace } from '../src/components/Workspace';
import { InlineLogs, IssuePreview } from '../src/components/JobDetails';
import SourcesPage from '../src/pages/SourcesPage';
import JobsPage from '../src/pages/JobsPage';
import { ConfirmProvider } from '../src/components/ui';

const { mockApi } = vi.hoisted(() => ({ mockApi: vi.fn() }));
vi.mock('../src/api/client', () => ({ api: mockApi }));
vi.mock('../src/components/EngineStatusCard', () => ({ default: () => null }));

function Sample({ counts = {} }) {
  const { page, setPage, tabs, remove } = useWorkspace();
  return (
    <Workspace
      pages={[
        ['home', '工作台', LayoutDashboard],
        ['cases', 'SQL 测试', FileCode2],
        ['mcp', 'MCP 协作', Plug],
      ]}
      page={page}
      tabs={tabs}
      navigate={setPage}
      counts={counts}
      close={key => { setPage('home'); remove(key); }}
    >
      {tabs.map(id => <PageSlot key={id} active={id === page}><input aria-label={id} /></PageSlot>)}
    </Workspace>
  );
}

afterEach(() => {
  vi.useRealTimers();
  vi.restoreAllMocks();
  mockApi.mockReset();
  localStorage.clear();
  document.documentElement.classList.remove('ws-sidebar-folded');
});

describe('工作台', () => {
  it('切换保留输入，不重复开页，关闭后释放页面，显示偏好可恢复', () => {
    vi.spyOn(window, 'scrollTo').mockImplementation(() => {});
    const { unmount } = render(<Sample />);
    const nav = name => fireEvent.click(screen.getAllByRole('button', { name })[0]);
    nav('SQL 测试');
    fireEvent.change(screen.getByRole('textbox'), {target: {value:'草稿'}});
    nav('工作台');
    expect(screen.getByRole('textbox')).toHaveValue('');
    nav('SQL 测试');
    nav('SQL 测试');
    expect(screen.getByRole('textbox')).toHaveValue('草稿');
    expect(screen.getAllByRole('button', {name:'关闭SQL 测试'})).toHaveLength(1);
    nav('关闭SQL 测试');
    expect(screen.queryByLabelText('cases')).toBeNull();
    nav('显示设置');
    fireEvent.click(screen.getByRole('radio', {name:'紧凑'}));
    nav('切换侧栏');
    unmount();
    render(<Sample />);
    expect(screen.getByRole('button',{name:'切换侧栏'})).toHaveAttribute('aria-expanded','false');
    nav('显示设置');
    expect(screen.getByRole('radio',{name:'紧凑'})).toHaveAttribute('aria-checked','true');
  });

  it('空结果一致只计一次，跳过、待补充和未处理不进入分母', () => {
    const task = {type:'执行', state:'运行中', total:100, passed:54, empty:4, failed:2, review:4, skipped:4, pending:1};
    expect(taskRate(task)).toEqual({passed:58, empty:4, total:64, percent:'90.6%'});
    render(<TaskRate task={task} />);
    expect(screen.getByText('90.6%')).toBeInTheDocument();
    expect(screen.getByText('含空结果一致 4 条')).toBeInTheDocument();
    expect(taskRate({type:'执行', skipped:10}).percent).toBe('—');
    expect(taskRate({type:'执行', empty:3}).percent).toBe('100.0%');
    expect(taskRate({type:'扫描'})).toBeNull();
  });

  it('Shell 微调：显示设置补齐 title，折叠态保留计数角标与圆点，标签栏溢出切换渐隐类', () => {
    vi.spyOn(window, 'scrollTo').mockImplementation(() => {});
    render(<Sample counts={{ cases: 120, mcp: '未保存' }} />);

    expect(screen.getByRole('button', { name: '显示设置' })).toHaveAttribute('title', '显示设置');

    const casesNav = screen.getByRole('button', { name: 'SQL 测试' });
    const mcpNav = screen.getByRole('button', { name: 'MCP 协作' });
    expect(casesNav).toHaveAttribute('title', 'SQL 测试（120）');
    expect(casesNav.querySelector('small')).toHaveTextContent('120');
    expect(mcpNav.querySelector('small')).toHaveClass('is-dot');

    fireEvent.click(screen.getByRole('button', { name: '切换侧栏' }));
    expect(document.documentElement).toHaveClass('ws-sidebar-folded');
    expect(casesNav.querySelector('small')).toHaveTextContent('99+');

    const tabsBar = screen.getByLabelText('已打开模块');
    Object.defineProperty(tabsBar, 'scrollWidth', { configurable: true, value: 420 });
    Object.defineProperty(tabsBar, 'clientWidth', { configurable: true, value: 200 });
    Object.defineProperty(tabsBar, 'scrollLeft', { configurable: true, writable: true, value: 0 });
    fireEvent.scroll(tabsBar);
    expect(tabsBar).toHaveClass('is-overflow-right');
    expect(tabsBar).not.toHaveClass('is-overflow-left');

    tabsBar.scrollLeft = 40;
    fireEvent.scroll(tabsBar);
    expect(tabsBar).toHaveClass('is-overflow-left');
    expect(tabsBar).toHaveClass('is-overflow-right');
  });

  it('InlineLogs 在非运行任务处于隐藏页签时不泄漏 2.5s 定时器，IssuePreview 防止折行', () => {
    vi.useFakeTimers();
    mockApi.mockResolvedValue({ log: ['line1'] });

    render(
      <div hidden>
        <InlineLogs task={{ id: 'done-1', state: '完成' }} onLogs={vi.fn()} onToast={vi.fn()} />
      </div>,
    );

    expect(mockApi).not.toHaveBeenCalled();
    expect(vi.getTimerCount()).toBe(0);

    const { container } = render(
      <IssuePreview task={{ id: 'exec-1', type: '执行', review: 2, failed: 1 }} onShowBatch={vi.fn()} />,
    );
    expect(container.querySelector('summary')).toHaveClass('whitespace-nowrap');
  });

  it('SourcesPage 表格右侧操作列固定且可视化连接串徽标按 URL 协议与角色识别达梦/openGauss/Oracle', async () => {
    mockApi.mockResolvedValue({ datasources: [] });
    const { container } = render(
      <ConfirmProvider>
        <SourcesPage
          sources={[
            {
              id: 'src-dm',
              name: '达梦DM8-核心财务测试库',
              role: 'target',
              driver: 'drv-dm',
              url: 'jdbc:dm://10.10.1.8:5236/SYSDBA',
              user: 'SYSDBA',
              schema: '',
            },
            {
              id: 'src-custom',
              name: '自定义目标库',
              role: 'target',
              driver: 'drv-dm',
              url: 'jdbc:kingbase8://10.10.1.9:54321/TEST',
              user: 'kb',
              schema: '',
            },
          ]}
          drivers={[{ id: 'drv-dm', name: '达梦驱动', class: 'dm.jdbc.driver.DmDriver' }]}
          repos={[]}
          busyKey=""
          setNotice={vi.fn()}
          onSave={vi.fn()}
          onDelete={vi.fn()}
          onNavigate={vi.fn()}
        />
      </ConfirmProvider>,
    );

    await waitFor(() => expect(mockApi).toHaveBeenCalledWith('system/pools'));

    const actionHeader = screen.getByRole('columnheader', { name: '操作' });
    expect(actionHeader).toHaveClass('sticky', 'right-0');
    const actionCells = container.querySelectorAll('tbody tr td:last-child');
    expect(actionCells[0]).toHaveClass('sticky', 'right-0', 'z-[1]');

    // 编辑达梦数据源 -> 折叠条徽标显示「达梦 DM」
    const editButtons = screen.getAllByRole('button', { name: '编辑' });
    fireEvent.click(editButtons[0]);
    const builderToggle = screen.getByRole('button', { name: /可视化生成 \/ 解析 JDBC 连接串/ });
    expect(builderToggle).toHaveTextContent('达梦 DM');

    // 修改 URL 为 postgresql -> 识别为「openGauss / GaussDB」
    fireEvent.change(document.getElementById('surl'), {
      target: { value: 'jdbc:postgresql://10.10.1.8:5432/app' },
    });
    expect(builderToggle).toHaveTextContent('openGauss / GaussDB');

    // 关闭后编辑未知协议 + target 角色 -> 按角色回退显示「openGauss / GaussDB」
    fireEvent.click(screen.getByRole('button', { name: '取消' }));
    fireEvent.click(editButtons[1]);
    expect(
      screen.getByRole('button', { name: /可视化生成 \/ 解析 JDBC 连接串/ }),
    ).toHaveTextContent('openGauss / GaussDB');
  });

  it('JobsPage 历史表格固定操作列 z-[1]、窄屏列宽紧凑且行内日志搜索框受宽约束', async () => {
    mockApi.mockResolvedValue({ log: ['测试日志行'] });
    const { container } = render(
      <ConfirmProvider>
        <JobsPage
          tasks={[
            {
              id: 'j-1',
              type: '执行',
              name: '历史批量回归任务',
              state: '完成',
              count: 10,
              total: 10,
              passed: 8,
              review: 1,
              failed: 1,
              time: '2026-12-26 10:00:00',
              updated: '2026-12-26 10:05:00',
            },
          ]}
          onLogs={vi.fn()}
          onBatchDelete={vi.fn()}
        />
      </ConfirmProvider>,
    );

    const stickyActionTd = container.querySelector('tbody tr td.sticky.right-0');
    expect(stickyActionTd).not.toBeNull();
    expect(stickyActionTd).toHaveClass('z-[1]');
    expect(stickyActionTd).not.toHaveClass('z-[2]');

    // 展开行内日志 -> 搜索日志框带有受限宽度类，不撑满整个滚动表宽
    fireEvent.click(screen.getByRole('button', { name: '日志' }));
    const logSearchInput = await screen.findByPlaceholderText('搜索日志');
    expect(logSearchInput.closest('.ui-input-wrap')).toHaveClass('w-48');
  });

  it('全局样式守卫：空态单元格不被压扁、矮屏侧栏紧凑、sticky 层级正确且废弃旧选择器已清理', () => {
    const workspaceCss = fs.readFileSync(
      path.resolve(process.cwd(), 'src/styles/workspace.css'),
      'utf8',
    );
    const styleCss = fs.readFileSync(
      path.resolve(process.cwd(), 'src/styles/style.css'),
      'utf8',
    );

    expect(workspaceCss).toContain(':where(.ws-main td) { padding-block: var(--td); }');
    expect(workspaceCss).not.toMatch(/(?<!:where\()\.ws-main td\s*\{/);
    expect(workspaceCss).toMatch(/\.wb-task-head\s*\{[^}]*minmax\(0,\s*1\.3fr\)/);
    expect(workspaceCss).toMatch(/@media\s*\(max-height:\s*780px\)\s*\{[\s\S]*\.ws-brand[\s\S]*\.ws-group[\s\S]*\.ws-sidebar nav button/);

    expect(styleCss).toMatch(/td\.sticky-key-col\s*\{[^}]*z-index:\s*1;/s);
    expect(styleCss).not.toMatch(/\.collection\b|\.eyebrow\b|\.logo\b|\.leaf\b|\.mobile-monitor-btn\b|\.workbench\b/);
  });
});
