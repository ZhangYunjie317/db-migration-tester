import React, { useId } from 'react';
import * as RadixSwitch from '@radix-ui/react-switch';
import { AlertTriangle } from 'lucide-react';
import { cn } from '../../lib/utils';

export function Switch({
  id,
  checked = false,
  onCheckedChange,
  disabled = false,
  variant = 'default',
  size = 'md',
  className,
  'aria-label': ariaLabel,
}) {
  const isSmall = size === 'sm';
  return (
    <RadixSwitch.Root
      id={id}
      checked={Boolean(checked)}
      disabled={disabled}
      aria-label={ariaLabel}
      onCheckedChange={onCheckedChange}
      className={cn(
        'ui-btn peer relative inline-flex shrink-0 cursor-pointer items-center rounded-full border-2 border-transparent p-0 transition-colors duration-150 focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-[#006e68]/30 focus-visible:ring-offset-1 disabled:cursor-not-allowed disabled:opacity-50 bg-[#b8c8d6]',
        isSmall ? 'h-[19px] w-[34px]' : 'h-[22px] w-[40px]',
        variant === 'danger'
          ? 'data-[state=checked]:bg-[#dc2626]'
          : 'data-[state=checked]:bg-[#006e68]',
        className,
      )}
    >
      <RadixSwitch.Thumb
        className={cn(
          'pointer-events-none block rounded-full bg-white shadow-sm ring-0 transition-transform duration-150 translate-x-0',
          isSmall
            ? 'h-[15px] w-[15px] data-[state=checked]:translate-x-[15px]'
            : 'h-[18px] w-[18px] data-[state=checked]:translate-x-[18px]',
        )}
      />
    </RadixSwitch.Root>
  );
}

export function SwitchCard({
  id,
  checked = false,
  onCheckedChange,
  title,
  description,
  badge,
  variant = 'default',
  warningBanner,
  disabled = false,
  className,
}) {
  const autoId = useId();
  const switchId = id || autoId;
  const isDanger = variant === 'danger';
  const activeDanger = isDanger && Boolean(checked);

  return (
    <div
      className={cn(
        'rounded-[8px] border p-3 transition-colors duration-150',
        activeDanger
          ? 'border-[#e58d8a] bg-[#fff8f8]'
          : 'border-[#cfdce6] bg-[#f4f7fa] hover:border-[#9bb4c8]',
        disabled && 'opacity-60',
        className,
      )}
    >
      <div className="flex items-center justify-between gap-3">
        <label
          htmlFor={switchId}
          className={cn(
            'm-0 min-w-0 flex-1 cursor-pointer select-none',
            disabled && 'cursor-not-allowed',
          )}
        >
          <div className="flex items-center gap-2 flex-wrap">
            <span className="text-[13px] font-semibold text-[#132a3e]">
              {title}
            </span>
            {badge ? (
              <span
                className={cn(
                  'text-[11px] px-1.5 py-0.5 rounded font-medium leading-none',
                  isDanger
                    ? 'bg-[#feeceb] text-[#b91c1c]'
                    : 'bg-[#e6f7f5] text-[#0f766e]',
                )}
              >
                {badge}
              </span>
            ) : null}
          </div>
          {description ? (
            <div className="text-xs text-[#546b7e] mt-0.5 leading-relaxed">
              {description}
            </div>
          ) : null}
        </label>
        <Switch
          id={switchId}
          checked={checked}
          onCheckedChange={onCheckedChange}
          disabled={disabled}
          variant={variant}
        />
      </div>

      {activeDanger && warningBanner ? (
        <div className="mt-2.5 px-3 py-2 rounded-[6px] border border-[#f5c2bf] bg-[#fef2f2] text-xs text-[#b91c1c] flex items-start gap-2 leading-relaxed">
          <AlertTriangle className="h-3.5 w-3.5 shrink-0 mt-0.5" />
          <span>{warningBanner}</span>
        </div>
      ) : null}
    </div>
  );
}

export default Switch;
