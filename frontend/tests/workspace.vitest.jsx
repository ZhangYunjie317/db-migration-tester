import React from 'react';
import { describe, it, expect, vi, afterEach } from 'vitest';
import { fireEvent, render, screen } from '@testing-library/react';
import { LayoutDashboard, FileCode2 } from 'lucide-react';
import TaskRate, { taskRate } from '../src/components/TaskRate';
import Workspace, { PageSlot, useWorkspace } from '../src/components/Workspace';

vi.mock('../src/components/EngineStatusCard', () => ({ default: () => null }));

function Sample() {
  const { page, setPage, tabs, remove } = useWorkspace();
  return (
    <Workspace pages={[[ 'home', '工作台', LayoutDashboard ], [ 'cases', 'SQL 测试', FileCode2 ]]}
      page={page} tabs={tabs} navigate={setPage} counts={{}} close={key => { setPage('home'); remove(key); }}>
      {tabs.map(id => <PageSlot key={id} active={id === page}><input aria-label={id} /></PageSlot>)}
    </Workspace>
  );
}

afterEach(() => { vi.restoreAllMocks(); localStorage.clear(); });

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
});
