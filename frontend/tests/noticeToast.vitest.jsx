import React from 'react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { act, fireEvent, render, screen } from '@testing-library/react';
import NoticeToastStack from '../src/components/NoticeToastStack';

afterEach(() => {
  vi.useRealTimers();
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
});
