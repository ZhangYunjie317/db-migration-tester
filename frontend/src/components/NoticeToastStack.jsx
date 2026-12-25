import React, { memo, useCallback, useEffect, useRef, useState } from 'react';
import { createPortal } from 'react-dom';
import { copyTextSafe } from '../utils/clipboard';
import '../styles/noticeToast.css';

function ToneIcon({ tone }) {
  const props = {
    viewBox: '0 0 20 20',
    fill: 'none',
    stroke: 'currentColor',
    strokeWidth: '2.1',
    strokeLinecap: 'round',
    strokeLinejoin: 'round',
    'aria-hidden': 'true',
  };
  switch (tone) {
    case 'success':
      return (
        <svg {...props}>
          <path d="M4.5 10.5 8 14l7.5-8" />
        </svg>
      );
    case 'warn':
      return (
        <svg {...props}>
          <path d="M10 3.2 17.5 16.5H2.5L10 3.2Z" />
          <path d="M10 8.2V12" />
          <path d="M10 14.4h.01" />
        </svg>
      );
    case 'error':
      return (
        <svg {...props}>
          <circle cx="10" cy="10" r="7.5" />
          <path d="m12.8 7.2-5.6 5.6M7.2 7.2l5.6 5.6" />
        </svg>
      );
    default:
      return (
        <svg {...props}>
          <circle cx="10" cy="10" r="7.5" />
          <path d="M10 9v4.5" />
          <path d="M10 6.5h.01" />
        </svg>
      );
  }
}

const NoticeToastItem = memo(function NoticeToastItem({ item, onDismiss }) {
  const [closing, setClosing] = useState(false);
  const [paused, setPaused] = useState(false);
  const [copied, setCopied] = useState(false);
  const remainingRef = useRef(item.durationMs || 0);
  const startedAtRef = useRef(0);
  const dismissTimerRef = useRef(null);
  const closeAnimTimerRef = useRef(null);
  const copiedTimerRef = useRef(null);
  const closingRef = useRef(false);
  const pausedRef = useRef(false);
  const hoveredRef = useRef(false);
  const focusedRef = useRef(false);
  const unmountedRef = useRef(false);
  const onDismissRef = useRef(onDismiss);
  onDismissRef.current = onDismiss;

  const triggerDismiss = useCallback(() => {
    if (closingRef.current) return;
    closingRef.current = true;
    if (dismissTimerRef.current) {
      window.clearTimeout(dismissTimerRef.current);
      dismissTimerRef.current = null;
    }
    if (closeAnimTimerRef.current) {
      window.clearTimeout(closeAnimTimerRef.current);
      closeAnimTimerRef.current = null;
    }
    setClosing(true);
    closeAnimTimerRef.current = window.setTimeout(() => {
      closeAnimTimerRef.current = null;
      if (!unmountedRef.current) {
        onDismissRef.current?.(item.id);
      }
    }, 170);
  }, [item.id]);

  const scheduleTimer = useCallback(
    (delayMs) => {
      if (!delayMs || delayMs <= 0) return;
      if (dismissTimerRef.current) {
        window.clearTimeout(dismissTimerRef.current);
      }
      startedAtRef.current = Date.now();
      remainingRef.current = delayMs;
      dismissTimerRef.current = window.setTimeout(() => {
        dismissTimerRef.current = null;
        triggerDismiss();
      }, delayMs);
    },
    [triggerDismiss],
  );

  // 同条消息重复刷新（updatedAt / refreshSeq / durationMs / 内容变化）时取消残留退场动画并重置倒计时
  useEffect(() => {
    if (closeAnimTimerRef.current) {
      window.clearTimeout(closeAnimTimerRef.current);
      closeAnimTimerRef.current = null;
    }
    closingRef.current = false;
    setClosing(false);
    remainingRef.current = item.durationMs || 0;

    if (!item.durationMs || item.durationMs <= 0) {
      if (dismissTimerRef.current) {
        window.clearTimeout(dismissTimerRef.current);
        dismissTimerRef.current = null;
      }
      if (!hoveredRef.current && !focusedRef.current) {
        pausedRef.current = false;
        setPaused(false);
      }
    } else if (!pausedRef.current && !hoveredRef.current && !focusedRef.current) {
      scheduleTimer(item.durationMs);
    }

    return () => {
      if (dismissTimerRef.current) {
        window.clearTimeout(dismissTimerRef.current);
        dismissTimerRef.current = null;
      }
    };
  }, [
    item.id,
    item.updatedAt,
    item.refreshSeq,
    item.durationMs,
    item.message,
    item.tone,
    scheduleTimer,
  ]);

  useEffect(() => {
    unmountedRef.current = false;
    return () => {
      unmountedRef.current = true;
      if (dismissTimerRef.current) window.clearTimeout(dismissTimerRef.current);
      if (closeAnimTimerRef.current) window.clearTimeout(closeAnimTimerRef.current);
      if (copiedTimerRef.current) window.clearTimeout(copiedTimerRef.current);
    };
  }, []);

  const pauseCountdown = () => {
    if (!item.durationMs || closingRef.current) return;
    if (pausedRef.current) return;
    pausedRef.current = true;
    setPaused(true);
    if (dismissTimerRef.current) {
      window.clearTimeout(dismissTimerRef.current);
      dismissTimerRef.current = null;
      const elapsed = Date.now() - startedAtRef.current;
      remainingRef.current = Math.max(400, remainingRef.current - elapsed);
    }
  };

  const resumeCountdown = () => {
    if (hoveredRef.current || focusedRef.current) return;
    pausedRef.current = false;
    setPaused(false);
    if (!item.durationMs || closingRef.current) return;
    scheduleTimer(remainingRef.current || item.durationMs);
  };

  const handleMouseEnter = () => {
    hoveredRef.current = true;
    pauseCountdown();
  };

  const handleMouseLeave = () => {
    hoveredRef.current = false;
    resumeCountdown();
  };

  const handleFocus = () => {
    focusedRef.current = true;
    pauseCountdown();
  };

  const handleBlur = (e) => {
    if (e.currentTarget.contains(e.relatedTarget)) return;
    focusedRef.current = false;
    resumeCountdown();
  };

  const handleCopy = async () => {
    const ok = await copyTextSafe(item.message);
    if (unmountedRef.current) return;
    if (ok) {
      setCopied(true);
      if (copiedTimerRef.current) window.clearTimeout(copiedTimerRef.current);
      copiedTimerRef.current = window.setTimeout(() => {
        if (!unmountedRef.current) {
          setCopied(false);
        }
      }, 1600);
    }
  };

  const isError = item.tone === 'error';
  const isCard = item.variant === 'card';
  const isSticky = item.durationMs === 0;
  const progressKey = `${item.updatedAt ?? ''}-${item.refreshSeq ?? ''}-${item.durationMs}`;

  return (
    <div
      className={`notice-toast-item variant-${isCard ? 'card' : 'pill'} tone-${item.tone}${
        closing ? ' is-closing' : ''
      }${paused ? ' is-paused' : ''}`}
      role={isError ? 'alert' : 'status'}
      aria-live={isError ? 'assertive' : 'polite'}
      onMouseEnter={handleMouseEnter}
      onMouseLeave={handleMouseLeave}
      onFocus={handleFocus}
      onBlur={handleBlur}
    >
      {isCard ? (
        <>
          <div className="notice-toast-card-head">
            <div className="notice-toast-card-title-wrap">
              <span className="notice-toast-icon">
                <ToneIcon tone={item.tone} />
              </span>
              <span className="notice-toast-card-title">{item.title}</span>
              {isSticky ? (
                <span className="notice-toast-sticky-tag">需手动关闭</span>
              ) : null}
            </div>
            <div className="notice-toast-actions">
              <button
                type="button"
                className={`ui-btn notice-toast-action-btn${copied ? ' is-copied' : ''}`}
                title="复制通知内容"
                onClick={handleCopy}
              >
                {copied ? '已复制' : '复制'}
              </button>
              <button
                type="button"
                className="ui-btn notice-toast-close-btn"
                aria-label="关闭通知"
                title="关闭通知"
                onClick={triggerDismiss}
              >
                <svg
                  viewBox="0 0 16 16"
                  fill="none"
                  stroke="currentColor"
                  strokeWidth="1.8"
                  strokeLinecap="round"
                >
                  <path d="M4 4l8 8M12 4l-8 8" />
                </svg>
              </button>
            </div>
          </div>
          <div className="notice-toast-card-body">{item.message}</div>
        </>
      ) : (
        <div className="notice-toast-pill-row">
          <span className="notice-toast-icon">
            <ToneIcon tone={item.tone} />
          </span>
          <span className="notice-toast-pill-text">{item.message}</span>
          <button
            type="button"
            className="ui-btn notice-toast-close-btn"
            aria-label="关闭通知"
            title="关闭通知"
            onClick={triggerDismiss}
          >
            <svg
              viewBox="0 0 16 16"
              fill="none"
              stroke="currentColor"
              strokeWidth="1.8"
              strokeLinecap="round"
            >
              <path d="M4 4l8 8M12 4l-8 8" />
            </svg>
          </button>
        </div>
      )}
      {item.durationMs > 0 ? (
        <div
          key={progressKey}
          className="notice-toast-progress"
          style={{ animationDuration: `${item.durationMs}ms` }}
          aria-hidden="true"
        />
      ) : null}
    </div>
  );
});

export const NoticeToastStack = memo(function NoticeToastStack({
  notices = [],
  onDismiss,
}) {
  if (!Array.isArray(notices) || notices.length === 0) {
    return null;
  }

  const content = (
    <div className="notice-toast-viewport" aria-label="系统通知队列">
      {notices.map((item) => (
        <NoticeToastItem key={item.id} item={item} onDismiss={onDismiss} />
      ))}
    </div>
  );

  if (typeof document !== 'undefined' && document.body) {
    return createPortal(content, document.body);
  }
  return content;
});

export default NoticeToastStack;
