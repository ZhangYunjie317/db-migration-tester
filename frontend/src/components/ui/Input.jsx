import React, { useEffect, useMemo, useRef, useState } from 'react';
import { Eye, EyeOff, Minus, Plus, Search, X } from 'lucide-react';
import { cn } from '../../lib/utils';

export const Input = React.forwardRef(function Input(
  {
    id,
    type = 'text',
    value,
    onChange,
    placeholder,
    disabled = false,
    error = false,
    size = 'md',
    mono = false,
    prefix,
    suffix,
    leftIcon,
    allowClear = false,
    onClear,
    className,
    inputClassName,
    ...rest
  },
  ref,
) {
  const internalRef = useRef(null);
  const setInputRef = (node) => {
    internalRef.current = node;
    if (typeof ref === 'function') {
      ref(node);
    } else if (ref) {
      ref.current = node;
    }
  };
  const heightCls = size === 'sm' ? 'h-8 text-xs' : 'h-9 text-[13px]';
  const hasValue = value !== undefined && value !== null && String(value).length > 0;

  return (
    <div
      className={cn(
        'ui-input-wrap relative flex items-center w-full rounded-[7px] border text-[#132a3e] transition-all duration-150 overflow-hidden',
        heightCls,
        error
          ? 'bg-[#fff8f8] border-[#dc2626] focus-within:bg-white focus-within:border-[#dc2626] focus-within:ring-[3px] focus-within:ring-[#dc2626]/15'
          : 'bg-[#f3f6f9] border-[#c2d1de] shadow-[inset_0_1px_2px_rgba(15,34,52,0.045)] hover:bg-[#ebf0f5] hover:border-[#8ea7bc] focus-within:bg-white focus-within:border-[#006e68] focus-within:shadow-none focus-within:ring-[3px] focus-within:ring-[#006e68]/20',
        disabled && 'opacity-60 bg-[#edf2f6] cursor-not-allowed hover:bg-[#edf2f6] hover:border-[#c2d1de]',
        className,
      )}
    >
      {prefix ? (
        <span className="h-full px-2.5 flex items-center text-xs font-mono text-[#486175] bg-[#e7eef4] border-r border-[#cddbe6] shrink-0 select-none">
          {prefix}
        </span>
      ) : null}
      {leftIcon ? (
        <span className="pl-2.5 text-[#5b7488] flex items-center shrink-0 pointer-events-none">
          {leftIcon}
        </span>
      ) : null}
      <input
        ref={setInputRef}
        id={id}
        type={type}
        value={value}
        onChange={onChange}
        placeholder={placeholder}
        disabled={disabled}
        aria-invalid={error ? 'true' : undefined}
        className={cn(
          'ui-native-reset w-full h-full bg-transparent border-0 outline-none px-2.5 text-[#132a3e] placeholder:text-[#52687c] disabled:cursor-not-allowed',
          leftIcon && 'pl-2',
          mono && 'font-mono text-[12.5px]',
          inputClassName,
        )}
        {...rest}
      />
      {allowClear && hasValue && !disabled ? (
        <button
          type="button"
          tabIndex={-1}
          aria-label="清空输入"
          onClick={() => {
            if (onClear) {
              onClear();
            } else if (onChange) {
              onChange({ target: { value: '' }, currentTarget: { value: '' } });
            }
            internalRef.current?.focus();
          }}
          className="ui-btn mr-1.5 p-1 rounded text-[#52687c] hover:text-[#132a3e] hover:bg-[#edf3f7] focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-[#006e68]/35 transition-colors border-0 bg-transparent cursor-pointer flex items-center justify-center shrink-0"
        >
          <X className="h-3.5 w-3.5" />
        </button>
      ) : null}
      {suffix ? (
        <span className="pr-2.5 text-xs text-[#647b8f] flex items-center shrink-0 select-none">
          {suffix}
        </span>
      ) : null}
    </div>
  );
});

export const PasswordInput = React.forwardRef(function PasswordInput(
  { id, value, onChange, placeholder, disabled = false, error = false, size = 'md', className, ...rest },
  ref,
) {
  const [visible, setVisible] = useState(false);

  return (
    <div
      className={cn(
        'ui-input-wrap relative flex items-center w-full rounded-[7px] border text-[#132a3e] transition-all duration-150 overflow-hidden',
        size === 'sm' ? 'h-8 text-xs' : 'h-9 text-[13px]',
        error
          ? 'bg-[#fff8f8] border-[#dc2626] focus-within:bg-white focus-within:border-[#dc2626] focus-within:ring-[3px] focus-within:ring-[#dc2626]/15'
          : 'bg-[#f3f6f9] border-[#c2d1de] shadow-[inset_0_1px_2px_rgba(15,34,52,0.045)] hover:bg-[#ebf0f5] hover:border-[#8ea7bc] focus-within:bg-white focus-within:border-[#006e68] focus-within:shadow-none focus-within:ring-[3px] focus-within:ring-[#006e68]/20',
        disabled && 'opacity-60 bg-[#edf2f6] cursor-not-allowed',
        className,
      )}
    >
      <input
        ref={ref}
        id={id}
        type={visible ? 'text' : 'password'}
        value={value}
        onChange={onChange}
        placeholder={placeholder}
        disabled={disabled}
        aria-invalid={error ? 'true' : undefined}
        className="ui-native-reset w-full h-full bg-transparent border-0 outline-none px-2.5 font-mono text-[12.5px] text-[#132a3e] placeholder:text-[#52687c]"
        {...rest}
      />
      <button
        type="button"
        tabIndex={-1}
        aria-label={visible ? '隐藏密码' : '显示密码'}
        title={visible ? '隐藏密码' : '显示密码'}
        disabled={disabled}
        onClick={() => setVisible((prev) => !prev)}
        className="ui-btn mr-1.5 p-1 rounded text-[#52687c] hover:text-[#132a3e] hover:bg-[#edf3f7] focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-[#006e68]/35 transition-colors border-0 bg-transparent cursor-pointer flex items-center justify-center shrink-0"
      >
        {visible ? <EyeOff className="h-4 w-4" /> : <Eye className="h-4 w-4" />}
      </button>
    </div>
  );
});

export function SearchInput({
  id,
  value = '',
  onChange,
  onSearch,
  onKeyDown,
  placeholder = '搜索…',
  size = 'md',
  className,
  ...rest
}) {
  return (
    <Input
      id={id}
      type="text"
      value={value}
      onChange={onChange}
      placeholder={placeholder}
      size={size}
      allowClear
      onClear={() => {
        if (onChange) onChange({ target: { value: '' }, currentTarget: { value: '' } });
        if (onSearch) onSearch('');
      }}
      leftIcon={<Search className="h-3.5 w-3.5" />}
      onKeyDown={(e) => {
        if (onKeyDown) onKeyDown(e);
        if (
          !e.defaultPrevented &&
          e.key === 'Enter' &&
          !e.nativeEvent?.isComposing &&
          e.keyCode !== 229 &&
          onSearch
        ) {
          onSearch(value);
        }
      }}
      className={className}
      {...rest}
    />
  );
}

export function NumberStepper({
  id,
  value,
  onChange,
  min = 0,
  max = Number.MAX_SAFE_INTEGER,
  step = 1,
  suffix,
  size = 'md',
  disabled = false,
  className,
  'aria-label': ariaLabel,
}) {
  const isEmptyValue = value === '' || value === undefined || value === null;
  const [draftText, setDraftText] = useState(isEmptyValue ? '' : String(value));

  useEffect(() => {
    const empty = value === '' || value === undefined || value === null;
    setDraftText(empty ? '' : String(value));
  }, [value]);

  const numericValue = isEmptyValue ? NaN : Number(value);
  const currentNum = Number.isFinite(numericValue)
    ? Math.max(min, Math.min(max, numericValue))
    : min;

  const commit = (next) => {
    const clamped = Math.max(min, Math.min(max, next));
    setDraftText(String(clamped));
    if (onChange) onChange(clamped);
  };

  const commitDraft = () => {
    const trimmed = draftText.trim();
    if (/^-?\d+$/.test(trimmed)) {
      commit(Number(trimmed));
    } else if (trimmed === '') {
      commit(min);
    } else {
      const fallback = Math.max(min, Math.min(max, currentNum));
      setDraftText(String(fallback));
      if (fallback !== numericValue && onChange) {
        onChange(fallback);
      }
    }
  };

  const getStepBase = () => {
    const trimmed = draftText.trim();
    if (/^-?\d+$/.test(trimmed)) {
      return Number(trimmed);
    }
    return currentNum;
  };

  const heightCls = size === 'sm' ? 'h-8' : 'h-9';
  const btnWidthCls = size === 'sm' ? 'w-7' : 'w-8';

  return (
    <div
      className={cn(
        'ui-input-wrap inline-flex items-center rounded-[7px] border border-[#c2d1de] bg-[#f3f6f9] shadow-[inset_0_1px_2px_rgba(15,34,52,0.045)] overflow-hidden transition-all duration-150 hover:bg-[#ebf0f5] hover:border-[#8ea7bc] focus-within:bg-white focus-within:border-[#006e68] focus-within:shadow-none focus-within:ring-[3px] focus-within:ring-[#006e68]/20',
        heightCls,
        disabled && 'opacity-60 bg-[#edf2f6] cursor-not-allowed',
        className,
      )}
    >
      <button
        type="button"
        aria-label="减少"
        disabled={disabled || currentNum <= min}
        onClick={() => commit(currentNum - step)}
        className={cn(
          'ui-btn h-full flex items-center justify-center border-0 border-r border-[#cedbe6] bg-[#e9eff5] text-[#3a5469] hover:bg-[#dde6ef] hover:text-[#005c57] cursor-pointer disabled:opacity-40 disabled:cursor-not-allowed shrink-0',
          btnWidthCls,
        )}
      >
        <Minus className="h-3.5 w-3.5" />
      </button>
      <input
        id={id}
        type="text"
        role="spinbutton"
        inputMode="numeric"
        aria-label={ariaLabel}
        aria-valuemin={min}
        aria-valuemax={max}
        aria-valuenow={currentNum}
        value={draftText}
        disabled={disabled}
        onChange={(e) => {
          const raw = e.target.value;
          setDraftText(raw);
          const trimmed = raw.trim();
          if (/^-?\d+$/.test(trimmed)) {
            const parsed = Number(trimmed);
            if (parsed >= min && parsed <= max && onChange) {
              onChange(parsed);
            }
          }
        }}
        onKeyDown={(e) => {
          if (e.key === 'ArrowUp') {
            e.preventDefault();
            commit(getStepBase() + step);
          } else if (e.key === 'ArrowDown') {
            e.preventDefault();
            commit(getStepBase() - step);
          } else if (e.key === 'Enter') {
            e.preventDefault();
            commitDraft();
          }
        }}
        onBlur={commitDraft}
        className="ui-native-reset w-full min-w-[40px] h-full bg-transparent border-0 outline-none text-center font-mono text-[13px] font-medium text-[#132a3e] px-1.5"
      />
      {suffix ? (
        <span className="pr-2 text-xs text-[#546b7e] shrink-0 select-none">
          {suffix}
        </span>
      ) : null}
      <button
        type="button"
        aria-label="增加"
        disabled={disabled || currentNum >= max}
        onClick={() => commit(currentNum + step)}
        className={cn(
          'ui-btn h-full flex items-center justify-center border-0 border-l border-[#cedbe6] bg-[#e9eff5] text-[#3a5469] hover:bg-[#dde6ef] hover:text-[#005c57] cursor-pointer disabled:opacity-40 disabled:cursor-not-allowed shrink-0',
          btnWidthCls,
        )}
      >
        <Plus className="h-3.5 w-3.5" />
      </button>
    </div>
  );
}

export const Textarea = React.forwardRef(function Textarea(
  { id, value, onChange, placeholder, disabled = false, error = false, mono = true, rows = 4, className, ...rest },
  ref,
) {
  return (
    <textarea
      ref={ref}
      id={id}
      rows={rows}
      value={value}
      onChange={onChange}
      placeholder={placeholder}
      disabled={disabled}
      aria-invalid={error ? 'true' : undefined}
      className={cn(
        'ui-native-reset w-full rounded-[7px] border px-3 py-2 text-[13px] leading-relaxed text-[#132a3e] placeholder:text-[#52687c] transition-all duration-150 outline-none resize-y',
        mono && 'font-mono text-[12.5px]',
        error
          ? 'bg-[#fff8f8] border-[#dc2626] focus:bg-white focus:border-[#dc2626] focus:ring-[3px] focus:ring-[#dc2626]/15'
          : 'bg-[#f3f6f9] border-[#c2d1de] shadow-[inset_0_1px_2px_rgba(15,34,52,0.045)] hover:bg-[#ebf0f5] hover:border-[#8ea7bc] focus:bg-white focus:border-[#006e68] focus:shadow-none focus:ring-[3px] focus:ring-[#006e68]/20',
        disabled && 'opacity-60 bg-[#edf2f6] cursor-not-allowed',
        className,
      )}
      {...rest}
    />
  );
});

export function CodeTextarea({
  id,
  label,
  badge,
  actions,
  value,
  onChange,
  placeholder,
  disabled = false,
  minHeight = 96,
  className,
  textareaClassName,
  ...rest
}) {
  return (
    <div
      className={cn(
        'rounded-[8px] border border-[#c2d1de] bg-[#f7f9fb] shadow-[inset_0_1px_2px_rgba(15,34,52,0.04)] overflow-hidden transition-all duration-150 hover:border-[#8ea7bc] focus-within:bg-white focus-within:border-[#006e68] focus-within:shadow-none focus-within:ring-[3px] focus-within:ring-[#006e68]/20',
        disabled && 'opacity-60 bg-[#edf2f6] cursor-not-allowed',
        className,
      )}
    >
      {label || badge || actions ? (
        <div className="px-3 py-1.5 bg-[#eef3f7] border-b border-[#d5e0ea] flex items-center justify-between gap-2">
          <div className="flex items-center gap-2 min-w-0">
            {label ? (
              <label
                htmlFor={id}
                className="m-0 text-xs font-semibold text-[#234157] truncate"
              >
                {label}
              </label>
            ) : null}
            {badge ? (
              <span className="text-[11px] font-mono px-1.5 py-0.5 rounded bg-white border border-[#d0dde7] text-[#425c70] shrink-0">
                {badge}
              </span>
            ) : null}
          </div>
          {actions ? (
            <div className="flex items-center gap-2 shrink-0">{actions}</div>
          ) : null}
        </div>
      ) : null}
      <textarea
        id={id}
        value={value}
        onChange={onChange}
        placeholder={placeholder}
        disabled={disabled}
        style={{ minHeight }}
        className={cn(
          'ui-native-reset block w-full border-0 outline-none bg-transparent focus:bg-white px-3 py-2.5 font-mono text-[12.5px] leading-[1.6] text-[#132a3e] placeholder:text-[#52687c] resize-y transition-colors duration-150',
          textareaClassName,
        )}
        {...rest}
      />
    </div>
  );
}

function parseTags(str) {
  if (!str) return [];
  return String(str)
    .split(/[,，\n]/)
    .map((s) => s.trim())
    .filter(Boolean);
}

export function TagInput({
  id,
  value = '',
  onChange,
  placeholder = '输入后按回车或逗号添加…',
  disabled = false,
  className,
}) {
  const [draft, setDraft] = useState('');
  const inputRef = useRef(null);
  const tags = useMemo(() => parseTags(value), [value]);

  const emitTags = (nextList) => {
    const deduped = [];
    const seen = new Set();
    for (const item of nextList) {
      if (!seen.has(item)) {
        seen.add(item);
        deduped.push(item);
      }
    }
    if (onChange) onChange(deduped.join(', '));
  };

  const addDraft = (raw) => {
    const parts = parseTags(raw);
    if (!parts.length) {
      setDraft('');
      return;
    }
    emitTags([...tags, ...parts]);
    setDraft('');
  };

  const removeTag = (target) => {
    emitTags(tags.filter((t) => t !== target));
  };

  return (
    <div
      onClick={() => inputRef.current?.focus()}
      className={cn(
        'min-h-[38px] w-full rounded-[7px] border border-[#c2d1de] bg-[#f3f6f9] px-2 py-1.5 shadow-[inset_0_1px_2px_rgba(15,34,52,0.045)] flex flex-wrap items-center gap-1.5 cursor-text transition-all duration-150 hover:bg-[#ebf0f5] hover:border-[#8ea7bc] focus-within:bg-white focus-within:border-[#006e68] focus-within:shadow-none focus-within:ring-[3px] focus-within:ring-[#006e68]/20',
        disabled && 'opacity-60 bg-[#edf2f6] cursor-not-allowed',
        className,
      )}
    >
      {tags.map((tag) => (
        <span
          key={tag}
          className="inline-flex items-center gap-1 px-2 py-0.5 rounded-[5px] border border-[#bfd0dd] bg-white shadow-ui-xs font-mono text-xs text-[#16364d]"
        >
          <span>{tag}</span>
          {!disabled ? (
            <button
              type="button"
              aria-label={`移除 ${tag}`}
              onClick={(e) => {
                e.stopPropagation();
                removeTag(tag);
              }}
              className="ui-btn p-0 rounded border-0 bg-transparent text-[#52687c] hover:text-[#dc2626] focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-[#006e68]/35 cursor-pointer flex items-center"
            >
              <X className="h-3 w-3" />
            </button>
          ) : null}
        </span>
      ))}
      <input
        ref={inputRef}
        id={id}
        type="text"
        value={draft}
        disabled={disabled}
        placeholder={tags.length ? '继续添加…' : placeholder}
        onChange={(e) => {
          const nextVal = e.target.value;
          if (!e.nativeEvent?.isComposing && /[,，\n]/.test(nextVal)) {
            if (/[,，\n]\s*$/.test(nextVal)) {
              addDraft(nextVal);
            } else {
              const segments = nextVal.split(/[,，\n]/);
              const trailing = segments.pop() ?? '';
              const completed = segments.map((s) => s.trim()).filter(Boolean);
              if (completed.length) {
                emitTags([...tags, ...completed]);
              }
              setDraft(trailing.trimStart());
            }
            return;
          }
          setDraft(nextVal);
        }}
        onPaste={(e) => {
          const pasted = e.clipboardData?.getData('text') || '';
          if (/[,，\n]/.test(pasted)) {
            e.preventDefault();
            addDraft(draft ? `${draft},${pasted}` : pasted);
          }
        }}
        onKeyDown={(e) => {
          if (e.nativeEvent?.isComposing || e.keyCode === 229) return;
          if (e.key === 'Enter' || e.key === ',' || e.key === '，') {
            e.preventDefault();
            addDraft(draft);
          } else if (e.key === 'Backspace' && !draft && tags.length > 0) {
            emitTags(tags.slice(0, -1));
          }
        }}
        onBlur={() => {
          if (draft.trim()) addDraft(draft);
        }}
        className="ui-native-reset flex-1 min-w-[120px] bg-transparent border-0 outline-none font-mono text-xs text-[#132a3e] placeholder:text-[#52687c] py-0.5"
      />
    </div>
  );
}

export default Input;
