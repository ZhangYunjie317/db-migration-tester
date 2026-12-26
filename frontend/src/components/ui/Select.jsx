import React, { useEffect, useId, useMemo, useRef, useState } from 'react';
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

export const Select = React.forwardRef(function Select(
  {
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
  },
  ref,
) {
  const [open, setOpen] = useState(false);
  const [query, setQuery] = useState('');
  const [activeIndex, setActiveIndex] = useState(-1);
  const searchRef = useRef(null);
  const optionRefs = useRef([]);
  const portalContainer = useModalPortalContainer();
  const baseId = useId();
  const listboxId = `${baseId}-listbox`;

  const normalizedValue = value ?? '';
  const effectiveOpen = disabled ? false : open;

  const normalizedOptions = useMemo(() => {
    const list = [];
    for (const opt of options || []) {
      if (opt === null || opt === undefined) continue;
      if (typeof opt === 'string' || typeof opt === 'number') {
        list.push({ value: opt, label: String(opt) });
      } else if (typeof opt === 'object') {
        list.push({
          ...opt,
          value: opt.value ?? '',
          label: opt.label ?? String(opt.value ?? ''),
        });
      }
    }
    return list;
  }, [options]);

  const showSearch =
    searchable !== undefined ? Boolean(searchable) : normalizedOptions.length >= 8;

  const selectedOption = useMemo(
    () =>
      normalizedOptions.find((o) => String(o.value) === String(normalizedValue)),
    [normalizedOptions, normalizedValue],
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
        .filter((part) => part !== null && part !== undefined && part !== '')
        .map((part) => String(part))
        .join(' ')
        .toLowerCase();
      return hay.includes(q);
    });
  }, [normalizedOptions, query]);

  const { groupedSections, flatItems } = useMemo(() => {
    const hasGroups = filteredOptions.some((o) => Boolean(o.group));
    let sections;
    if (!hasGroups) {
      sections = [{ group: '', items: filteredOptions }];
    } else {
      const map = new Map();
      for (const item of filteredOptions) {
        const g = item.group || '';
        if (!map.has(g)) map.set(g, []);
        map.get(g).push(item);
      }
      sections = Array.from(map.entries()).map(([group, items]) => ({
        group,
        items,
      }));
    }
    const flat = [];
    const indexedSections = sections.map((sec) => ({
      group: sec.group,
      items: sec.items.map((opt) => {
        const flatIdx = flat.length;
        flat.push(opt);
        return { opt, flatIdx };
      }),
    }));
    return { groupedSections: indexedSections, flatItems: flat };
  }, [filteredOptions]);

  useEffect(() => {
    if (disabled) {
      setOpen(false);
    }
  }, [disabled]);

  useEffect(() => {
    if (effectiveOpen) {
      setQuery('');
      if (showSearch) {
        const timer = window.setTimeout(() => searchRef.current?.focus(), 20);
        return () => window.clearTimeout(timer);
      }
    }
    return undefined;
  }, [effectiveOpen, showSearch]);

  useEffect(() => {
    if (!effectiveOpen) {
      setActiveIndex(-1);
      return;
    }
    const selectedIdx = flatItems.findIndex(
      (opt) => !opt.disabled && String(opt.value) === String(normalizedValue),
    );
    if (selectedIdx >= 0) {
      setActiveIndex(selectedIdx);
    } else {
      const firstEnabled = flatItems.findIndex((opt) => !opt.disabled);
      setActiveIndex(firstEnabled);
    }
  }, [effectiveOpen, flatItems, normalizedValue]);

  useEffect(() => {
    if (effectiveOpen && activeIndex >= 0) {
      optionRefs.current[activeIndex]?.scrollIntoView?.({ block: 'nearest' });
    }
  }, [effectiveOpen, activeIndex]);

  const moveActive = (delta) => {
    if (!flatItems.length) return;
    const total = flatItems.length;
    let idx = activeIndex;
    for (let step = 0; step < total; step += 1) {
      if (idx < 0) {
        idx = delta > 0 ? 0 : total - 1;
      } else {
        idx = (idx + delta + total) % total;
      }
      if (!flatItems[idx]?.disabled) {
        setActiveIndex(idx);
        return;
      }
    }
  };

  const moveToEdge = (fromEnd) => {
    if (!flatItems.length) return;
    if (fromEnd) {
      for (let i = flatItems.length - 1; i >= 0; i -= 1) {
        if (!flatItems[i]?.disabled) {
          setActiveIndex(i);
          return;
        }
      }
    } else {
      for (let i = 0; i < flatItems.length; i += 1) {
        if (!flatItems[i]?.disabled) {
          setActiveIndex(i);
          return;
        }
      }
    }
  };

  const selectOption = (opt) => {
    if (!opt || opt.disabled) return;
    if (onChange) onChange(opt.value);
    setOpen(false);
  };

  const handleListKeyDown = (e) => {
    if (e.nativeEvent?.isComposing || e.keyCode === 229) return;
    const inSearch = e.target === searchRef.current;
    if (e.key === 'ArrowDown') {
      e.preventDefault();
      moveActive(1);
    } else if (e.key === 'ArrowUp') {
      e.preventDefault();
      moveActive(-1);
    } else if (e.key === 'Home' && (!inSearch || !query)) {
      e.preventDefault();
      moveToEdge(false);
    } else if (e.key === 'End' && (!inSearch || !query)) {
      e.preventDefault();
      moveToEdge(true);
    } else if (e.key === 'Enter') {
      if (activeIndex >= 0 && flatItems[activeIndex]) {
        e.preventDefault();
        selectOption(flatItems[activeIndex]);
      }
    } else if (e.key === 'Escape') {
      e.preventDefault();
      setOpen(false);
    }
  };

  const handleTriggerKeyDown = (e) => {
    if (disabled) return;
    if (!effectiveOpen) {
      if (e.key === 'ArrowDown' || e.key === 'ArrowUp') {
        e.preventDefault();
        setOpen(true);
      }
      return;
    }
    handleListKeyDown(e);
  };

  const heightCls = size === 'sm' ? 'h-8 text-xs' : 'h-9 text-[13px]';
  const hasSelectedValue = String(normalizedValue) !== '';
  const isStaleValue = hasSelectedValue && !selectedOption;
  const showClearBtn = Boolean(allowClear && hasSelectedValue && !disabled);
  const activeOptionId =
    effectiveOpen && activeIndex >= 0
      ? `${baseId}-opt-${activeIndex}`
      : undefined;

  return (
    <Popover.Root
      open={effectiveOpen}
      onOpenChange={(next) => {
        if (disabled) {
          setOpen(false);
          return;
        }
        setOpen(next);
      }}
    >
      <div className={cn('relative flex items-center w-full', className)}>
        <Popover.Trigger asChild>
          <button
            ref={ref}
            id={id}
            type="button"
            role="combobox"
            aria-expanded={effectiveOpen}
            aria-controls={effectiveOpen ? listboxId : undefined}
            aria-activedescendant={activeOptionId}
            aria-label={ariaLabel}
            disabled={disabled}
            onKeyDown={handleTriggerKeyDown}
            className={cn(
              'ui-btn flex items-center justify-between gap-2 w-full px-2.5 rounded-[7px] border border-[#c2d1de] bg-[#f3f6f9] text-left text-[#132a3e] shadow-[inset_0_1px_2px_rgba(15,34,52,0.045)] transition-all duration-150 cursor-pointer hover:bg-[#ebf0f5] hover:border-[#8ea7bc] focus:outline-none focus:bg-white focus:border-[#006e68] focus:shadow-none focus:ring-[3px] focus:ring-[#006e68]/20 disabled:opacity-55 disabled:cursor-not-allowed',
              effectiveOpen &&
                'bg-white border-[#006e68] shadow-none ring-[3px] ring-[#006e68]/20',
              showClearBtn && 'pr-12',
              heightCls,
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
                  !selectedOption && !isStaleValue && 'text-[#52687c]',
                  isStaleValue && 'text-[#b45309] font-medium',
                  selectedOption?.mono && 'font-mono text-xs',
                )}
              >
                {selectedOption
                  ? selectedOption.label
                  : isStaleValue
                    ? `已失效选项 (${normalizedValue})`
                    : placeholder}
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
            <span className="flex items-center shrink-0 text-[#6c8295]">
              <ChevronsUpDown className="h-3.5 w-3.5 opacity-75" />
            </span>
          </button>
        </Popover.Trigger>
        {showClearBtn ? (
          <button
            type="button"
            aria-label="清空选择"
            onClick={(e) => {
              e.preventDefault();
              e.stopPropagation();
              if (onChange) onChange('');
            }}
            className="ui-btn absolute right-7 top-1/2 -translate-y-1/2 p-0.5 rounded border-0 bg-transparent text-[#52687c] hover:bg-[#e8f0f5] hover:text-[#132a3e] focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-[#006e68]/35 cursor-pointer flex items-center justify-center"
          >
            <X className="h-3.5 w-3.5" />
          </button>
        ) : null}
      </div>

      <Popover.Portal container={portalContainer || undefined}>
        <Popover.Content
          align="start"
          sideOffset={5}
          collisionPadding={12}
          onKeyDown={handleListKeyDown}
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
                aria-controls={listboxId}
                aria-activedescendant={activeOptionId}
                onChange={(e) => setQuery(e.target.value)}
                placeholder={searchPlaceholder}
                className="ui-native-reset w-full bg-transparent border-0 outline-none text-xs text-[#132a3e] placeholder:text-[#52687c]"
              />
              {query ? (
                <button
                  type="button"
                  aria-label="清空搜索"
                  onClick={() => setQuery('')}
                  className="ui-btn p-0.5 rounded border-0 bg-transparent text-[#52687c] hover:text-[#132a3e] focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-[#006e68]/35 cursor-pointer"
                >
                  <X className="h-3.5 w-3.5" />
                </button>
              ) : null}
            </div>
          ) : null}

          <div
            id={listboxId}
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
                  {sec.items.map(({ opt, flatIdx }, itemIdx) => {
                    const isSelected =
                      String(opt.value) === String(normalizedValue);
                    const isActive = flatIdx === activeIndex;
                    return (
                      <button
                        key={`${sec.group}::${String(opt.value)}::${itemIdx}`}
                        ref={(el) => {
                          optionRefs.current[flatIdx] = el;
                        }}
                        id={`${baseId}-opt-${flatIdx}`}
                        type="button"
                        role="option"
                        aria-selected={isSelected}
                        data-active={isActive ? 'true' : undefined}
                        disabled={opt.disabled}
                        onMouseEnter={() => {
                          if (!opt.disabled) setActiveIndex(flatIdx);
                        }}
                        onClick={() => selectOption(opt)}
                        className={cn(
                          'ui-btn flex items-center justify-between gap-2 w-full px-2.5 py-1.5 rounded-[5px] border-0 text-left text-[13px] transition-colors cursor-pointer focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-[#006e68]/35 focus-visible:ring-inset disabled:opacity-50 disabled:cursor-not-allowed',
                          isSelected
                            ? 'bg-[#e6f5f3] text-[#005853] font-medium'
                            : isActive
                              ? 'bg-[#eef4f8] text-[#132a3e]'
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
});

export default Select;
