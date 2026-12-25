import React, { useEffect, useRef, useState } from 'react';
import { FileArchive, Upload, X } from 'lucide-react';
import { cn } from '../../lib/utils';

export function formatBytes(size) {
  const n = Number(size) || 0;
  if (n < 1024) return `${n} B`;
  if (n < 1024 * 1024) return `${(n / 1024).toFixed(1)} KB`;
  return `${(n / (1024 * 1024)).toFixed(2)} MB`;
}

export function validateAcceptedFile(file, { accept = '', maxSizeBytes = 0 } = {}) {
  if (!file) return '请选择文件';
  const allowedExts = String(accept || '')
    .split(',')
    .map((s) => s.trim().toLowerCase())
    .filter((s) => s.startsWith('.'));
  if (allowedExts.length > 0) {
    const lowerName = String(file.name || '').toLowerCase();
    if (!allowedExts.some((ext) => lowerName.endsWith(ext))) {
      return `文件「${file.name}」格式不受支持，仅支持 ${allowedExts.join(' / ')} 文件。`;
    }
  }
  if ((Number(file.size) || 0) <= 0) {
    return '文件内容为空，请检查后重新选择。';
  }
  if (maxSizeBytes > 0 && file.size > maxSizeBytes) {
    return `文件体积为 ${formatBytes(file.size)}，超出 ${formatBytes(maxSizeBytes)} 上传上限。`;
  }
  return '';
}

export function FileDropzone({
  id,
  accept = '.jar',
  file = null,
  onFileChange,
  onReject,
  maxSizeBytes = 0,
  error = '',
  title = '点击选择或拖拽文件到此处上传',
  hint = '支持 .jar 驱动文件，单文件最大 80 MB，默认自动识别 SPI 驱动类',
  disabled = false,
  className,
}) {
  const inputRef = useRef(null);
  const dragCounterRef = useRef(0);
  const [dragging, setDragging] = useState(false);

  useEffect(() => {
    if (disabled) {
      dragCounterRef.current = 0;
      setDragging(false);
    }
  }, [disabled]);

  const pickFile = (nextFile) => {
    if (!nextFile || disabled) return;
    const errMsg = validateAcceptedFile(nextFile, { accept, maxSizeBytes });
    if (errMsg) {
      if (inputRef.current) inputRef.current.value = '';
      if (onFileChange) onFileChange(null);
      if (onReject) onReject(errMsg);
      return;
    }
    if (onReject) onReject('');
    if (onFileChange) onFileChange(nextFile);
  };

  const handleClear = (e) => {
    e.stopPropagation();
    if (inputRef.current) inputRef.current.value = '';
    if (onReject) onReject('');
    if (onFileChange) onFileChange(null);
  };

  const hasError = Boolean(error);

  return (
    <div className={cn('space-y-2', className)}>
      <div
        role="button"
        tabIndex={disabled ? -1 : 0}
        aria-disabled={disabled}
        onClick={() => !disabled && inputRef.current?.click()}
        onKeyDown={(e) => {
          if (!disabled && (e.key === 'Enter' || e.key === ' ')) {
            e.preventDefault();
            inputRef.current?.click();
          }
        }}
        onDragEnter={(e) => {
          e.preventDefault();
          e.stopPropagation();
          if (disabled) return;
          dragCounterRef.current += 1;
          setDragging(true);
        }}
        onDragOver={(e) => {
          e.preventDefault();
          e.stopPropagation();
          if (!disabled && !dragging) setDragging(true);
        }}
        onDragLeave={(e) => {
          e.preventDefault();
          e.stopPropagation();
          dragCounterRef.current = Math.max(0, dragCounterRef.current - 1);
          if (dragCounterRef.current === 0) {
            setDragging(false);
          }
        }}
        onDrop={(e) => {
          e.preventDefault();
          e.stopPropagation();
          dragCounterRef.current = 0;
          setDragging(false);
          const dropped = e.dataTransfer?.files?.[0];
          if (dropped) pickFile(dropped);
        }}
        className={cn(
          'rounded-[8px] border border-dashed px-4 py-5 text-center transition-all duration-150 cursor-pointer select-none focus:outline-none focus:ring-2 focus:ring-[#006e68]/25',
          dragging
            ? 'border-[#006e68] bg-[#e6f5f3]'
            : hasError
              ? 'border-[#dc2626] bg-[#fef2f2] hover:border-[#b91c1c]'
              : 'border-[#a9bfd0] bg-[#f3f6f9] hover:border-[#006e68] hover:bg-[#edf7f6]',
          disabled && 'opacity-55 cursor-not-allowed pointer-events-none',
        )}
      >
        <input
          ref={inputRef}
          id={id}
          type="file"
          accept={accept}
          disabled={disabled}
          className="hidden"
          onClick={(e) => e.stopPropagation()}
          onChange={(e) => {
            const chosen = e.target.files?.[0] || null;
            e.target.value = '';
            if (chosen) pickFile(chosen);
          }}
        />
        <div className="flex flex-col items-center gap-1.5">
          <div className="w-9 h-9 rounded-lg bg-[#e6f7f5] text-[#0f766e] flex items-center justify-center">
            <Upload className="h-4 w-4" />
          </div>
          <div className="text-[13px] font-medium text-[#132a3e]">{title}</div>
          <div className="text-xs text-[#5d7487]">{hint}</div>
        </div>
      </div>

      {typeof error === 'string' && error ? (
        <p role="alert" className="m-0 text-xs text-[#dc2626] leading-snug">
          {error}
        </p>
      ) : null}

      {file ? (
        <div className="flex items-center justify-between gap-2 px-3 py-2 rounded-[6px] border border-[#cde0db] bg-[#f4fbfa] text-xs">
          <div className="flex items-center gap-2 min-w-0">
            <FileArchive className="h-4 w-4 text-[#0f766e] shrink-0" />
            <span className="font-mono text-[#132a3e] truncate">
              {file.name}
            </span>
            <span className="text-[#5d7487] font-mono shrink-0">
              {formatBytes(file.size)}
            </span>
          </div>
          <button
            type="button"
            aria-label="移除已选文件"
            disabled={disabled}
            onClick={handleClear}
            className="ui-btn p-1 rounded border-0 bg-transparent text-[#5d7487] hover:text-[#dc2626] hover:bg-[#feeceb] cursor-pointer flex items-center disabled:opacity-40"
          >
            <X className="h-3.5 w-3.5" />
          </button>
        </div>
      ) : null}
    </div>
  );
}

export default FileDropzone;
