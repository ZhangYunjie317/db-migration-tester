import React, { useRef } from 'react';
import { cn } from '../../lib/utils';

function moveRadioFocus(e, options, currentIndex, disabled, btnRefs, onChange) {
  if (disabled || !options.length) return;
  let nextIdx = -1;
  const total = options.length;

  const findNext = (start, step) => {
    let idx = start;
    for (let i = 0; i < total; i += 1) {
      idx = (idx + step + total) % total;
      if (!options[idx]?.disabled) return idx;
    }
    return -1;
  };

  if (e.key === 'ArrowRight' || e.key === 'ArrowDown') {
    nextIdx = findNext(currentIndex, 1);
  } else if (e.key === 'ArrowLeft' || e.key === 'ArrowUp') {
    nextIdx = findNext(currentIndex, -1);
  } else if (e.key === 'Home') {
    nextIdx = options.findIndex((o) => !o?.disabled);
  } else if (e.key === 'End') {
    for (let i = total - 1; i >= 0; i -= 1) {
      if (!options[i]?.disabled) {
        nextIdx = i;
        break;
      }
    }
  } else {
    return;
  }

  if (nextIdx >= 0) {
    e.preventDefault();
    btnRefs.current[nextIdx]?.focus();
    if (onChange) onChange(options[nextIdx].value);
  }
}

export function Segmented({
  value,
  onChange,
  options = [],
  size = 'md',
  fullWidth = false,
  disabled = false,
  className,
  'aria-label': ariaLabel,
  'aria-labelledby': ariaLabelledBy,
}) {
  const btnRefs = useRef([]);
  const normalizedValue = value ?? '';
  const activeIndex = options.findIndex(
    (opt) =>
      !disabled &&
      !opt.disabled &&
      String(opt.value ?? '') === String(normalizedValue),
  );
  const firstEnabledIndex = options.findIndex((opt) => !disabled && !opt.disabled);
  const focusableIndex = activeIndex >= 0 ? activeIndex : firstEnabledIndex;

  return (
    <div
      role="radiogroup"
      aria-label={ariaLabel}
      aria-labelledby={ariaLabelledBy}
      className={cn(
        'inline-flex items-center p-[3px] rounded-[7px] bg-[#e7eef4] border border-[#cad7e2] gap-0.5',
        fullWidth && 'w-full',
        disabled && 'opacity-60',
        className,
      )}
    >
      {options.map((opt, idx) => {
        const active = String(opt.value ?? '') === String(normalizedValue);
        const itemDisabled = Boolean(disabled || opt.disabled);
        return (
          <button
            key={String(opt.value ?? idx)}
            ref={(el) => {
              btnRefs.current[idx] = el;
            }}
            type="button"
            role="radio"
            aria-checked={active}
            tabIndex={itemDisabled ? -1 : idx === focusableIndex ? 0 : -1}
            disabled={itemDisabled}
            onClick={() => onChange && onChange(opt.value)}
            onKeyDown={(e) =>
              moveRadioFocus(e, options, idx, disabled, btnRefs, onChange)
            }
            className={cn(
              'ui-btn border-0 rounded-[5px] font-medium transition-all duration-150 cursor-pointer whitespace-nowrap select-none focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-[#006e68]/35 focus-visible:ring-offset-1 disabled:cursor-not-allowed',
              size === 'sm' ? 'h-6 px-2.5 text-xs' : 'h-7 px-3 text-xs',
              fullWidth && 'flex-1 justify-center',
              opt.mono && 'font-mono',
              active
                ? opt.danger
                  ? 'bg-white text-[#dc2626] shadow-ui-xs'
                  : 'bg-white text-[#005e59] shadow-ui-xs'
                : opt.danger
                  ? 'bg-transparent text-[#b91c1c]/80 hover:text-[#dc2626]'
                  : 'bg-transparent text-[#4b6478] hover:text-[#132a3e]',
            )}
          >
            {opt.label}
          </button>
        );
      })}
    </div>
  );
}

export function RadioCards({
  value,
  onChange,
  options = [],
  columns = 3,
  disabled = false,
  className,
  'aria-label': ariaLabel,
  'aria-labelledby': ariaLabelledBy,
}) {
  const btnRefs = useRef([]);
  const normalizedValue = value ?? '';
  const activeIndex = options.findIndex(
    (opt) =>
      !disabled &&
      !opt.disabled &&
      String(opt.value ?? '') === String(normalizedValue),
  );
  const firstEnabledIndex = options.findIndex((opt) => !disabled && !opt.disabled);
  const focusableIndex = activeIndex >= 0 ? activeIndex : firstEnabledIndex;

  const colCls =
    columns === 2
      ? 'grid-cols-1 sm:grid-cols-2'
      : columns === 1
        ? 'grid-cols-1'
        : 'grid-cols-1 sm:grid-cols-3';

  return (
    <div
      role="radiogroup"
      aria-label={ariaLabel}
      aria-labelledby={ariaLabelledBy}
      className={cn('grid gap-2.5', colCls, className)}
    >
      {options.map((opt, idx) => {
        const active = String(opt.value ?? '') === String(normalizedValue);
        const isDanger = Boolean(opt.danger);
        const itemDisabled = Boolean(disabled || opt.disabled);
        return (
          <button
            key={String(opt.value ?? idx)}
            ref={(el) => {
              btnRefs.current[idx] = el;
            }}
            type="button"
            role="radio"
            aria-checked={active}
            tabIndex={itemDisabled ? -1 : idx === focusableIndex ? 0 : -1}
            disabled={itemDisabled}
            onClick={() => onChange && onChange(opt.value)}
            onKeyDown={(e) =>
              moveRadioFocus(e, options, idx, disabled, btnRefs, onChange)
            }
            className={cn(
              'ui-btn flex flex-col items-start text-left p-3 rounded-[8px] border transition-all duration-150 cursor-pointer whitespace-normal focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-[#006e68]/35 focus-visible:ring-offset-1 disabled:opacity-55 disabled:cursor-not-allowed',
              active
                ? isDanger
                  ? 'border-[#dc2626] bg-[#fef2f2] ring-1 ring-[#dc2626]'
                  : 'border-[#006e68] bg-[#e6f5f3] ring-1 ring-[#006e68]'
                : 'border-[#cfdce6] bg-[#f4f7fa] hover:border-[#9bb4c8] hover:bg-[#edf2f7]',
            )}
          >
            <div className="flex items-center gap-2 w-full">
              <span
                className={cn(
                  'w-3.5 h-3.5 rounded-full border flex items-center justify-center shrink-0',
                  active
                    ? isDanger
                      ? 'border-[#dc2626]'
                      : 'border-[#0f766e]'
                    : 'border-[#9eb3c4]',
                )}
              >
                {active ? (
                  <span
                    className={cn(
                      'w-2 h-2 rounded-full',
                      isDanger ? 'bg-[#dc2626]' : 'bg-[#0f766e]',
                    )}
                  />
                ) : null}
              </span>
              <span
                className={cn(
                  'text-[13px] font-semibold',
                  isDanger ? 'text-[#b91c1c]' : 'text-[#132a3e]',
                )}
              >
                {opt.title}
              </span>
              {opt.badge ? (
                <span
                  className={cn(
                    'ml-auto text-[11px] px-1.5 py-0.5 rounded font-medium leading-none whitespace-nowrap shrink-0',
                    isDanger
                      ? 'bg-[#feeceb] text-[#b91c1c]'
                      : 'bg-[#e6f7f5] text-[#0f766e]',
                  )}
                >
                  {opt.badge}
                </span>
              ) : null}
            </div>
            {opt.description ? (
              <div className="text-xs text-[#546b7e] mt-1.5 pl-5 leading-snug">
                {opt.description}
              </div>
            ) : null}
          </button>
        );
      })}
    </div>
  );
}

export default Segmented;
