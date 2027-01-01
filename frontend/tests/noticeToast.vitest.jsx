import React from 'react';
import fs from 'node:fs';
import path from 'node:path';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { act, fireEvent, render, screen } from '@testing-library/react';
import { LayoutDashboard } from 'lucide-react';
import NoticeToastStack from '../src/components/NoticeToastStack';
import ModalDialog from '../src/components/ModalDialog';
import Workspace from '../src/components/Workspace';

vi.mock('../src/components/EngineStatusCard', () => ({ default: () => null }));

afterEach(() => {
  vi.useRealTimers();
  localStorage.clear();
  document.documentElement.classList.remove('ws-sidebar-folded');
});

describe('NoticeToastStack 轻重分层全局通知组件', () => {
  it('分别以轻胶囊（pill）与结构化卡片（card）渲染，支持复制、常驻标识与手动关闭', async () => {
    const writeText = vi.fn().mockResolvedValue(undefined);
    Object.defineProperty(navigator, 'clipboard', {
      configurable: true,
      value: { writeText },
    });

    vi.useFakeTimers();
    const onDismiss = vi.fn();

    render(
      <NoticeToastStack
        notices={[
          {
            id: 1,
            tone: 'success',
            variant: 'pill',
            title: '',
            message: '用例已保存',
            durationMs: 3200,
            updatedAt: 100,
          },
          {
            id: 2,
            tone: 'error',
            variant: 'card',
            title: '操作失败 · ORA-00942',
            message: 'ORA-00942 table or view does not exist',
            durationMs: 0,
            updatedAt: 101,
          },
        ]}
        onDismiss={onDismiss}
      />,
    );

    expect(screen.getByText('用例已保存')).toBeInTheDocument();
    expect(screen.getByText('操作失败 · ORA-00942')).toBeInTheDocument();
    expect(screen.getByText('需手动关闭')).toBeInTheDocument();

    // 点击卡片复制按钮
    const copyBtn = screen.getByRole('button', { name: '复制' });
    await act(async () => {
      fireEvent.click(copyBtn);
      await Promise.resolve();
    });
    expect(writeText).toHaveBeenCalledWith('ORA-00942 table or view does not exist');

    // 点击第一个关闭按钮触发退场并在 170ms 后回调 onDismiss
    const closeBtns = screen.getAllByRole('button', { name: '关闭通知' });
    act(() => {
      fireEvent.click(closeBtns[0]);
      vi.advanceTimersByTime(180);
    });
    expect(onDismiss).toHaveBeenCalledWith(1);
  });

  it('悬停时暂停自动消失计时，移出后继续倒计时', () => {
    vi.useFakeTimers();
    const onDismiss = vi.fn();

    render(
      <NoticeToastStack
        notices={[
          {
            id: 10,
            tone: 'info',
            variant: 'pill',
            title: '',
            message: '任务已提交',
            durationMs: 2000,
            updatedAt: 200,
          },
        ]}
        onDismiss={onDismiss}
      />,
    );

    const statusNode = screen.getByRole('status');
    act(() => {
      vi.advanceTimersByTime(1000);
      fireEvent.mouseEnter(statusNode);
      vi.advanceTimersByTime(5000);
    });
    expect(onDismiss).not.toHaveBeenCalled();

    act(() => {
      fireEvent.mouseLeave(statusNode);
      vi.advanceTimersByTime(1300);
    });
    expect(onDismiss).toHaveBeenCalledWith(10);
  });

  it('timed -> hover -> sticky -> mouseLeave -> timed 恢复自动消失且不锁死 pausedRef', () => {
    vi.useFakeTimers();
    const onDismiss = vi.fn();

    const base = {
      id: 20,
      tone: 'warn',
      variant: 'card',
      title: '状态提醒',
      message: '任务重连中',
      durationMs: 2000,
      updatedAt: 100,
    };

    const { rerender } = render(
      <NoticeToastStack notices={[base]} onDismiss={onDismiss} />,
    );
    const statusNode = screen.getByRole('status');

    act(() => {
      fireEvent.mouseEnter(statusNode);
    });

    // 悬停期间更新为 sticky (durationMs: 0)
    rerender(
      <NoticeToastStack
        notices={[{ ...base, durationMs: 0, updatedAt: 101 }]}
        onDismiss={onDismiss}
      />,
    );

    // 鼠标在 sticky 状态下离开
    act(() => {
      fireEvent.mouseLeave(statusNode);
    });

    // 随后恢复为 timed
    rerender(
      <NoticeToastStack
        notices={[{ ...base, durationMs: 1500, updatedAt: 102 }]}
        onDismiss={onDismiss}
      />,
    );

    act(() => {
      vi.advanceTimersByTime(1700);
    });
    expect(onDismiss).toHaveBeenCalledWith(20);
  });

  it('同毫秒刷新（refreshSeq 变化）重置倒计时，且 onDismiss 引用变化不重置计时', () => {
    vi.useFakeTimers();
    const onDismiss1 = vi.fn();
    const onDismiss2 = vi.fn();

    const item = {
      id: 30,
      tone: 'info',
      variant: 'pill',
      title: '',
      message: '刷新测试',
      durationMs: 2000,
      updatedAt: 500,
      refreshSeq: 1,
    };

    const { rerender } = render(
      <NoticeToastStack notices={[item]} onDismiss={onDismiss1} />,
    );

    act(() => {
      vi.advanceTimersByTime(1200);
    });
    // 仅更换 onDismiss 回调，不应重置倒计时
    rerender(<NoticeToastStack notices={[item]} onDismiss={onDismiss2} />);
    act(() => {
      vi.advanceTimersByTime(1000);
    });
    expect(onDismiss2).toHaveBeenCalledWith(30);
    expect(onDismiss1).not.toHaveBeenCalled();

    // 同毫秒 refreshSeq 更新重置计时
    const onDismiss3 = vi.fn();
    const { rerender: rerender2 } = render(
      <NoticeToastStack
        notices={[{ ...item, id: 31, updatedAt: 500, refreshSeq: 1 }]}
        onDismiss={onDismiss3}
      />,
    );
    act(() => {
      vi.advanceTimersByTime(1500);
    });
    rerender2(
      <NoticeToastStack
        notices={[{ ...item, id: 31, updatedAt: 500, refreshSeq: 2 }]}
        onDismiss={onDismiss3}
      />,
    );
    act(() => {
      vi.advanceTimersByTime(1000);
    });
    expect(onDismiss3).not.toHaveBeenCalled();
    act(() => {
      vi.advanceTimersByTime(1300);
    });
    expect(onDismiss3).toHaveBeenCalledWith(31);
  });

  it('键盘 focus 暂停自动消失，blur 离开后恢复倒计时', () => {
    vi.useFakeTimers();
    const onDismiss = vi.fn();

    render(
      <NoticeToastStack
        notices={[
          {
            id: 40,
            tone: 'info',
            variant: 'pill',
            title: '',
            message: '键盘焦点测试',
            durationMs: 2000,
            updatedAt: 600,
          },
        ]}
        onDismiss={onDismiss}
      />,
    );

    const closeBtn = screen.getByRole('button', { name: '关闭通知' });
    act(() => {
      vi.advanceTimersByTime(1000);
      fireEvent.focus(closeBtn);
      vi.advanceTimersByTime(5000);
    });
    expect(onDismiss).not.toHaveBeenCalled();

    act(() => {
      fireEvent.blur(closeBtn, { relatedTarget: null });
      vi.advanceTimersByTime(1300);
    });
    expect(onDismiss).toHaveBeenCalledWith(40);
  });

  it('异步复制未完成前卸载组件不会泄漏计时器或抛出警告', async () => {
    let resolveCopy;
    const writeText = vi.fn(
      () =>
        new Promise((resolve) => {
          resolveCopy = resolve;
        }),
    );
    Object.defineProperty(navigator, 'clipboard', {
      configurable: true,
      value: { writeText },
    });

    vi.useFakeTimers();
    const { unmount } = render(
      <NoticeToastStack
        notices={[
          {
            id: 50,
            tone: 'error',
            variant: 'card',
            title: '操作失败',
            message: '待复制内容',
            durationMs: 0,
            updatedAt: 700,
          },
        ]}
        onDismiss={vi.fn()}
      />,
    );

    fireEvent.click(screen.getByRole('button', { name: '复制' }));
    unmount();

    await act(async () => {
      resolveCopy();
      await Promise.resolve();
    });
    expect(vi.getTimerCount()).toBe(0);
  });

  it('ModalDialog 打开且无 navigator.clipboard 时点击通知复制走弹窗内 execCommand 降级且不关闭弹窗', async () => {
    const originalClipboard = navigator.clipboard;
    Object.defineProperty(navigator, 'clipboard', {
      configurable: true,
      value: undefined,
    });
    const execCommand = vi.fn(() => {
      const dialog = document.querySelector('[role="dialog"]');
      const ta = dialog?.querySelector('textarea');
      return Boolean(ta && ta.value === 'ORA-00942 详情');
    });
    document.execCommand = execCommand;

    const onModalClose = vi.fn();
    const onDismiss = vi.fn();
    try {
      render(
        <>
          <ModalDialog open title="测试弹窗" onClose={onModalClose}>
            <div>弹窗正文</div>
          </ModalDialog>
          <NoticeToastStack
            notices={[
              {
                id: 60,
                tone: 'error',
                variant: 'card',
                title: '操作失败',
                message: 'ORA-00942 详情',
                durationMs: 0,
                updatedAt: 800,
              },
            ]}
            onDismiss={onDismiss}
          />
        </>,
      );

      const copyBtn = screen.getByRole('button', { name: '复制' });
      await act(async () => {
        fireEvent.pointerDown(copyBtn);
        fireEvent.click(copyBtn);
        await Promise.resolve();
      });

      expect(execCommand).toHaveBeenCalledWith('copy');
      expect(screen.getByText('已复制')).toBeInTheDocument();
      expect(onModalClose).not.toHaveBeenCalled();
      expect(document.querySelector('[role="dialog"] textarea')).toBeNull();
    } finally {
      Object.defineProperty(navigator, 'clipboard', {
        configurable: true,
        value: originalClipboard,
      });
    }
  });

  it('通知容器避开 52px 顶栏（top: 62px），并随侧栏折叠态同步根元素类名居中于主内容区', () => {
    const css = fs.readFileSync(
      path.resolve(process.cwd(), 'src/styles/noticeToast.css'),
      'utf8',
    );
    expect(css).toMatch(/\.notice-toast-viewport\s*\{[^}]*top:\s*62px;/s);
    expect(css).not.toMatch(/1150px[\s\S]*--notice-left-offset:\s*188px/);
    expect(css).toMatch(
      /:root\.ws-sidebar-folded\s+\.notice-toast-viewport\s*\{[^}]*--notice-left-offset:\s*62px;/s,
    );

    const { unmount } = render(
      <>
        <Workspace
          pages={[['home', '工作台', LayoutDashboard]]}
          page="home"
          tabs={['home']}
          navigate={vi.fn()}
          close={vi.fn()}
          counts={{}}
          refreshing={false}
          refresh={vi.fn()}
        >
          <div>内容区</div>
        </Workspace>
        <NoticeToastStack
          notices={[
            {
              id: 70,
              tone: 'info',
              variant: 'pill',
              title: '',
              message: '居中定位检查',
              durationMs: 0,
              updatedAt: 900,
            },
          ]}
          onDismiss={vi.fn()}
        />
      </>,
    );

    const viewport = document.body.querySelector('.notice-toast-viewport');
    expect(viewport).not.toBeNull();
    expect(viewport.parentElement).toBe(document.body);
    expect(document.documentElement).not.toHaveClass('ws-sidebar-folded');

    fireEvent.click(screen.getByRole('button', { name: '切换侧栏' }));
    expect(document.documentElement).toHaveClass('ws-sidebar-folded');

    fireEvent.click(screen.getByRole('button', { name: '切换侧栏' }));
    expect(document.documentElement).not.toHaveClass('ws-sidebar-folded');

    fireEvent.click(screen.getByRole('button', { name: '切换侧栏' }));
    expect(document.documentElement).toHaveClass('ws-sidebar-folded');
    unmount();
    expect(document.documentElement).not.toHaveClass('ws-sidebar-folded');
  });
});
