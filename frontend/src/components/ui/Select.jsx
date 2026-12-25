import React, { useEffect, useMemo, useRef, useState } from 'react';
import * as Popover from '@radix-ui/react-popover';
import { Check, ChevronsUpDown, Search, X } from 'lucide-react';
import { cn } from '../../lib/utils';
import { useModalPortalContainer } from './ModalPortalContext';

const BADGE_TONES = {
  brand: 'bg-[#e6f5f3] text-[#005c57] border-[#b7e2dc]',
  amber: 'bg-[#fff6e0] text-[#a16207] border-[#f6dc9c]',
  danger: 'bg-[#feeceb] text-[#b91c1c] border-[#f8c4c0]',
  neutral: 'bg-[#e8eff5] text-[#455e72] border-[#cddbe6]',
};

export function Select({
  id,
  value = '',
  onChange,
  options = [],
  placeholder = '请选择',
  searchable,
  searchPlaceholder = '输入关键词搜索…',
  allowClear = false,
  emptyText = '无匹配选项',
  size = 'md',
  disabled = false,
  className,
  popoverClassName,
  'aria-label': ariaLabel,
}) {
  const [open, setOpen] = useState(false);
  const [query, setQuery] = useState('');
  const searchRef = useRef(null);
  const portalContainer = useModalPortalContainer();

  const normalizedOptions = useMemo(
    () =>
      (options || []).map((opt) =>
        typeof opt === 'string'
          ? { value: opt, label: opt }
          : {
              ...opt,
              value: opt.value ?? '',
              label: opt.label ?? String(opt.value ?? ''),
            },
      ),
    [options],
  );

  const showSearch =
    searchable !== undefined ? Boolean(searchable) : normalizedOptions.length >= 8;

  const selectedOption = useMemo(
    () => normalizedOptions.find((o) => String(o.value) === String(value)),
    [normalizedOptions, value],
  );

  const filteredOptions = useMemo(() => {
    const q = query.trim().toLowerCase();
    if (!q) return normalizedOptions;
    return normalizedOptions.filter((opt) => {
      const hay = [
        opt.label,
        opt.value,
        opt.description,
        opt.badge,
        opt.group,
        opt.searchText,
      ]
        .filter(Boolean)
        .join(' ')
        .toLowerCase();
      return hay.includes(q);
    });
  }, [normalizedOptions, query]);

  const groupedSections = useMemo(() => {
    const hasGroups = filteredOptions.some((o) => Boolean(o.group));
    if (!hasGroups) return [{ group: '', items: filteredOptions }];
    const map = new Map();
    for (const item of filteredOptions) {
      const g = item.group || '';
      if (!map.has(g)) map.set(g, []);
      map.get(g).push(item);
    }
    return Array.from(map.entries()).map(([group, items]) => ({ group, items }));
  }, [filteredOptions]);

  useEffect(() => {
    if (open) {
      setQuery('');
      if (showSearch) {
        const timer = window.setTimeout(() => searchRef.current?.focus(), 20);
        return () => window.clearTimeout(timer);
      }
    }
    return undefined;
  }, [open, showSearch]);

  const heightCls = size === 'sm' ? 'h-8 text-xs' : 'h-9 text-[13px]';
  const hasSelectedValue =
    selectedOption && String(selectedOption.value) !== '';

  return (
    <Popover.Root open={open} onOpenChange={(next) => !disabled && setOpen(next)}>
      <Popover.Trigger asChild>
        <button
          id={id}
          type="button"
          role="combobox"
          aria-expanded={open}
          aria-label={ariaLabel}
          disabled={disabled}
          className={cn(
            'ui-btn flex items-center justify-between gap-2 w-full px-2.5 rounded-[7px] border border-[#c2d1de] bg-[#f3f6f9] text-left text-[#132a3e] shadow-[inset_0_1px_2px_rgba(15,34,52,0.045)] transition-all duration-150 cursor-pointer hover:bg-[#ebf0f5] hover:border-[#8ea7bc] focus:outline-none focus:bg-white focus:border-[#006e68] focus:shadow-none focus:ring-[3px] focus:ring-[#006e68]/20 disabled:opacity-55 disabled:cursor-not-allowed',
            open && 'bg-white border-[#006e68] shadow-none ring-[3px] ring-[#006e68]/20',
            heightCls,
            className,
          )}
        >
          <span className="flex items-center gap-2 min-w-0 flex-1">
            {selectedOption?.dotColor ? (
              <span
                className="w-2 h-2 rounded-full shrink-0"
                style={{ backgroundColor: selectedOption.dotColor }}
              />
            ) : null}
            <span
              className={cn(
                'truncate',
                !selectedOption && 'text-[#748b9e]',
                selectedOption?.mono && 'font-mono text-xs',
              )}
            >
              {selectedOption ? selectedOption.label : placeholder}
            </span>
            {selectedOption?.badge ? (
              <span
                className={cn(
                  'text-[11px] px-1.5 py-0.5 rounded border leading-none shrink-0 font-medium',
                  BADGE_TONES[selectedOption.badgeTone] || BADGE_TONES.neutral,
                )}
              >
                {selectedOption.badge}
              </span>
            ) : null}
          </span>
          <span className="flex items-center gap-1 shrink-0 text-[#6c8295]">
            {allowClear && hasSelectedValue && !disabled ? (
              <span
                role="button"
                tabIndex={-1}
                aria-label="清空选择"
                onClick={(e) => {
                  e.preventDefault();
                  e.stopPropagation();
                  if (onChange) onChange('');
                }}
                className="p-0.5 rounded hover:bg-[#e8f0f5] hover:text-[#132a3e]"
              >
                <X className="h-3.5 w-3.5" />
              </span>
            ) : null}
            <ChevronsUpDown className="h-3.5 w-3.5 opacity-75" />
          </span>
        </button>
      </Popover.Trigger>

      <Popover.Portal container={portalContainer || undefined}>
        <Popover.Content
          align="start"
          sideOffset={5}
          collisionPadding={12}
          className={cn(
            'z-[80] w-[var(--radix-popover-trigger-width)] min-w-[210px] max-w-[min(520px,92vw)] rounded-[8px] border border-[#cfdbe5] bg-white text-[#132a3e] shadow-ui-popover outline-none overflow-hidden',
            popoverClassName,
          )}
        >
          {showSearch ? (
            <div className="px-2.5 py-2 border-b border-[#e5edf3] flex items-center gap-2 bg-[#fafcfd]">
              <Search className="h-3.5 w-3.5 text-[#6c8295] shrink-0" />
              <input
                ref={searchRef}
                type="text"
                value={query}
                onChange={(e) => setQuery(e.target.value)}
                placeholder={searchPlaceholder}
                className="ui-native-reset w-full bg-transparent border-0 outline-none text-xs text-[#132a3e] placeholder:text-[#8297a8]"
              />
              {query ? (
                <button
                  type="button"
                  aria-label="清空搜索"
                  onClick={() => setQuery('')}
                  className="ui-btn p-0.5 border-0 bg-transparent text-[#6c8295] hover:text-[#132a3e] cursor-pointer"
                >
                  <X className="h-3.5 w-3.5" />
                </button>
              ) : null}
            </div>
          ) : null}

          <div
            role="listbox"
            className="max-h-64 overflow-y-auto p-1.5 space-y-0.5"
          >
            {filteredOptions.length === 0 ? (
              <div className="py-5 text-center text-xs text-[#6c8295]">
                {emptyText}
              </div>
            ) : (
              groupedSections.map((sec, sIdx) => (
                <div key={sec.group || `sec-${sIdx}`}>
                  {sec.group ? (
                    <div
                      className={cn(
                        'px-2 py-1 text-[11px] font-semibold text-[#647b8f] select-none',
                        sIdx > 0 && 'mt-1 pt-2 border-t border-[#e8eff4]',
                      )}
                    >
                      {sec.group}
                    </div>
                  ) : null}
                  {sec.items.map((opt) => {
                    const isSelected = String(opt.value) === String(value);
                    return (
                      <button
                        key={`${sec.group}::${opt.value}`}
                        type="button"
                        role="option"
                        aria-selected={isSelected}
                        disabled={opt.disabled}
                        onClick={() => {
                          if (onChange) onChange(opt.value);
                          setOpen(false);
                        }}
                        className={cn(
                          'ui-btn flex items-center justify-between gap-2 w-full px-2.5 py-1.5 rounded-[5px] border-0 text-left text-[13px] transition-colors cursor-pointer disabled:opacity-50 disabled:cursor-not-allowed',
                          isSelected
                            ? 'bg-[#e6f5f3] text-[#005853] font-medium'
                            : 'bg-transparent text-[#132a3e] hover:bg-[#eef4f8]',
                        )}
                      >
                        <div className="min-w-0 flex-1">
                          <div className="flex items-center gap-2 min-w-0">
                            {opt.dotColor ? (
                              <span
                                className="w-2 h-2 rounded-full shrink-0"
                                style={{ backgroundColor: opt.dotColor }}
                              />
                            ) : null}
                            <span
                              className={cn(
                                'truncate',
                                opt.mono && 'font-mono text-xs',
                              )}
                            >
                              {opt.label}
                            </span>
                            {opt.badge ? (
                              <span
                                className={cn(
                                  'text-[11px] px-1.5 py-0.5 rounded border leading-none shrink-0 font-medium',
                                  BADGE_TONES[opt.badgeTone] || BADGE_TONES.neutral,
                                )}
                              >
                                {opt.badge}
                              </span>
                            ) : null}
                          </div>
                          {opt.description ? (
                            <div className="text-[11px] font-mono text-[#647b8f] truncate mt-0.5">
                              {opt.description}
                            </div>
                          ) : null}
                        </div>
                        {isSelected ? (
                          <Check className="h-3.5 w-3.5 text-[#006e68] shrink-0" />
                        ) : null}
                      </button>
                    );
                  })}
                </div>
              ))
            )}
          </div>
        </Popover.Content>
      </Popover.Portal>
    </Popover.Root>
  );
}

export default Select;
