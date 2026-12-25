import React, { useState } from 'react';
import * as RadixCollapsible from '@radix-ui/react-collapsible';
import { ChevronDown } from 'lucide-react';
import { cn } from '../../lib/utils';

export function Collapsible({
  title,
  badge,
  defaultOpen = false,
  open,
  onOpenChange,
  disabled = false,
  children,
  className,
  bodyClassName,
}) {
  const [internalOpen, setInternalOpen] = useState(Boolean(defaultOpen));
  const isControlled = open !== undefined;
  const currentOpen = isControlled ? Boolean(open) : internalOpen;

  const handleOpenChange = (next) => {
    if (disabled) return;
    if (!isControlled) setInternalOpen(next);
    if (onOpenChange) onOpenChange(next);
  };

  return (
    <RadixCollapsible.Root
      open={currentOpen}
      disabled={disabled}
      onOpenChange={handleOpenChange}
      className={cn(
        'rounded-[8px] border border-[#cfdce6] bg-white overflow-hidden',
        disabled && 'opacity-60',
        className,
      )}
    >
      <RadixCollapsible.Trigger asChild>
        <button
          type="button"
          disabled={disabled}
          className="ui-btn w-full px-3.5 py-2.5 flex items-center justify-between gap-2 border-0 bg-[#eef3f7] hover:bg-[#e5edf4] text-left text-[13px] font-semibold text-[#1d3f57] cursor-pointer transition-colors focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-[#006e68]/30 focus-visible:ring-inset disabled:cursor-not-allowed"
        >
          <span className="flex items-center gap-2 min-w-0 flex-wrap">
            <span className="truncate">{title}</span>
            {badge ? <span className="shrink-0">{badge}</span> : null}
          </span>
          <ChevronDown
            className={cn(
              'h-4 w-4 text-[#5d7487] shrink-0 transition-transform duration-150',
              currentOpen && 'rotate-180',
            )}
          />
        </button>
      </RadixCollapsible.Trigger>
      <RadixCollapsible.Content
        className={cn(
          'border-t border-[#e5edf3] px-3.5 py-3 bg-white',
          bodyClassName,
        )}
      >
        {children}
      </RadixCollapsible.Content>
    </RadixCollapsible.Root>
  );
}

export default Collapsible;
