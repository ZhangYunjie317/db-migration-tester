import React, { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { usePreference, CommitRange, RefPicker, ServiceProgress, Cleanup, InlineDiff, EndpointList, GroupTitle, changeKind, groupKey } from './ScanPanels';
import {
  AlertCircle,
  AlertTriangle,
  ArrowLeft,
  ArrowLeftRight,
  ArrowRight,
  Check,
  CheckCircle2,
  ChevronRight,
  Copy,
  Download,
  Eye,
  FileCode2,
  FileText,
  FolderGit2,
  GitBranch,
  GitCommitHorizontal,
  Link2,
  Maximize2,
  Minimize2,
  Play,
  RefreshCw,
  ScanSearch,
  Square,
  Trash2,
  X,
} from 'lucide-react';
import { address, draftsFor } from '../utils/apiDrafts';
import { api } from '../api/client';
import { copyTextSafe } from '../utils/clipboard';
import { prettyJson } from '../utils/jsonExact';
import { isActiveTask } from '../utils/sqlHelpers';
import { cn } from '../lib/utils';
import Badge from '../components/Badge';
import DiffBox from '../components/DiffBox';
import ModalDialog, { useModalChrome } from '../components/ModalDialog';
import {
  Button,
  Checkbox,
  FormField,
  Input,
  SearchInput,
  Segmented,
  Select,
  Switch,
} from '../components/ui';
import { ElapsedTimer } from '../components/ui/ElapsedTimer';

const EMPTY_ARRAY = [];
const EMPTY_OBJ = {};
const PAGE_SIZE_OPTIONS = [
  { value: '20', label: '20 条/页' },
  { value: '50', label: '50 条/页' },
  { value: '100', label: '100 条/页' },
];
const EMPTY_IMPORT_SUMMARY = {
  total: 0,
  confirmed: 0,
  manual: 0,
  byService: EMPTY_ARRAY,
  dupCount: 0,
  sameIdDupCount: 0,
  sameNameDupCount: 0,
  missingDsServices: EMPTY_ARRAY,
};

function hasRealIncludeTag(item) {
  if (!item) return false;
  return /<include\b/i.test(`${item.oldRaw || ''}${item.newRaw || ''}`);
}

function normalizeBranches(res) {
  if (!res) return [];
  const items = [];
  const pushEntry = (entry, fallbackType = '', currentName = '') => {
    if (!entry) return;
    if (typeof entry === 'string') {
      const ref = entry.trim();
      if (!ref) return;
      const type =
        fallbackType || (ref.startsWith('refs/tags/') ? 'tag' : 'branch');
      const isCurrent = Boolean(currentName && ref === currentName);
      items.push({
        ref,
        fullRef: ref,
        type,
        displayName: ref,
        commitId: '',
        label: `${type === 'tag' ? '[Tag] ' : ''}${ref}${isCurrent ? '（当前）' : ''}`,
        current: isCurrent,
      });
      return;
    }
    if (typeof entry === 'object') {
      const ref = String(entry.name || entry.ref || entry.id || '').trim();
      if (!ref) return;
      const rawType = entry.type || fallbackType;
      const type =
        rawType === 'tag' || (!rawType && ref.startsWith('refs/tags/'))
          ? 'tag'
          : 'branch';
      const isCurrent = Boolean(
        entry.current || (currentName && ref === currentName),
      );
      const commitId = String(entry.commitId || entry.head || '').trim();
      items.push({
        ref,
        fullRef: String(entry.ref || ref).trim(),
        type,
        displayName: ref,
        commitId,
        label:
          entry.label ||
          `${type === 'tag' ? '[Tag] ' : ''}${ref}${isCurrent ? '（当前）' : ''}`,
        current: isCurrent,
      });
    }
  };

  if (Array.isArray(res)) {
    for (const entry of res) pushEntry(entry);
  } else if (typeof res === 'object') {
    const currentName =
      typeof res.current === 'string' ? res.current.trim() : '';
    if (Array.isArray(res.branches)) {
      for (const b of res.branches) pushEntry(b, 'branch', currentName);
    }
    if (Array.isArray(res.tags)) {
      for (const t of res.tags) pushEntry(t, 'tag', currentName);
    }
    if (Array.isArray(res.refs)) {
      for (const r of res.refs) pushEntry(r, '', currentName);
    }
  }

  // Deduplicate by fullRef (or type + ref) so same-name branches and tags are both kept;
  // if a tag collides with a branch's short ref name, disambiguate its value using fullRef.
  const seenFull = new Set();
  const seenShort = new Set();
  const out = [];
  for (const item of items) {
    const fullKey =
      item.fullRef && item.fullRef !== item.ref
        ? item.fullRef
        : `${item.type}::${item.ref}`;
    if (seenFull.has(fullKey)) continue;
    seenFull.add(fullKey);
    if (seenShort.has(item.ref)) {
      const disambiguatedRef =
        item.fullRef && item.fullRef !== item.ref
          ? item.fullRef
          : item.type === 'tag'
            ? `refs/tags/${item.ref}`
            : `refs/heads/${item.ref}`;
      out.push({ ...item, ref: disambiguatedRef });
      seenShort.add(disambiguatedRef);
    } else {
      seenShort.add(item.ref);
      out.push(item);
    }
  }
  return out;
}

const selectionStyle = 'data-[state=checked]:!bg-blue-600 data-[state=checked]:!border-blue-600 data-[state=indeterminate]:!bg-blue-600 data-[state=indeterminate]:!border-blue-600';

function formatCommitTime(raw) {
  if (!raw) return '';
  const d = new Date(raw);
  if (Number.isNaN(d.getTime())) {
    return String(raw).slice(0, 16);
  }
  const pad = (n) => String(n).padStart(2, '0');
  return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())} ${pad(d.getHours())}:${pad(d.getMinutes())}`;
}

function shortRef(val) {
  const s = String(val || '').trim();
  if (!s) return '';
  if (/^[a-fA-F0-9]{12,40}$/.test(s)) return s.slice(0, 8);
  return s;
}

function inferSqlType(item) {
  if (!item) return 'SQL';
  if (item.type) return String(item.type).toUpperCase();
  const name = String(item.name || '');
  const path = String(item.path || '');
  if (name.includes('Wrapper 或 Provider')) return 'Wrapper';
  if (path.endsWith('.sql') || name.includes('SQL 文件')) return 'SQL文件';
  if (path.endsWith('.java')) return 'JAVA注解';
  const raw = String(item.newRaw || item.oldRaw || item.newScript || item.oldScript || '').trim();
  const tagMatch = raw.match(/^<(select|insert|update|delete)\b/i);
  if (tagMatch) return tagMatch[1].toUpperCase();
  const kwMatch = raw.match(/\b(SELECT|INSERT|UPDATE|DELETE)\b/i);
  if (kwMatch) return kwMatch[1].toUpperCase();
  return 'SQL';
}

const SQL_TYPE_BADGE = {
  SELECT: 'bg-[#e0f2fe] text-[#0369a1] border-[#bae6fd]',
  INSERT: 'bg-[#dcfce7] text-[#15803d] border-[#bbf7d0]',
  UPDATE: 'bg-[#fef3c7] text-[#b45309] border-[#fde68a]',
  DELETE: 'bg-[#fee2e2] text-[#b91c1c] border-[#fecaca]',
  JAVA注解: 'bg-[#f3e8ff] text-[#7e22ce] border-[#e9d5ff]',
  SQL文件: 'bg-[#f1f5f9] text-[#334155] border-[#cbd5e1]',
  Wrapper: 'bg-[#ffedd5] text-[#c2410c] border-[#fed7aa]',
  SQL: 'bg-[#f1f5f9] text-[#334155] border-[#cbd5e1]',
};

function classifyFileStatus(st) {
  const s = String(st || '');
  if (s.startsWith('未处理') || s.includes('失败')) return 'error';
  if (s === '新增') return 'add';
  if (s === '删除') return 'del';
  return 'mod';
}

const FILE_STATUS_BADGE = {
  mod: 'bg-[#fff7e0] text-[#9a5b00] border-[#f4dca0]',
  add: 'bg-[#e6f7f2] text-[#0b6b5c] border-[#b7e6da]',
  del: 'bg-[#fef1f0] text-[#b91c1c] border-[#f5c6c4]',
  error: 'bg-[#fee2e2] text-[#991b1b] border-[#fca5a5] font-semibold',
};

function validateRepoConfig(cfg) {
  if (cfg?.issue) return { ok:false, text:cfg.issue, cls:'bg-red-50 border-red-200 text-red-700' };
  const before = String(cfg?.before || '').trim();
  const after = String(cfg?.after || '').trim();
  if (!before && !after) {
    return {
      ok: false,
      code: 'empty',
      text: '待选版本',
      cls: 'bg-[#f1f5f9] text-[#52687c] border-[#cbd7e2]',
    };
  }
  if (!before) {
    return {
      ok: false,
      code: 'no-before',
      text: '缺改造前起点',
      cls: 'bg-[#fff7e0] text-[#9a5b00] border-[#f4dca0]',
    };
  }
  if (!after) {
    return {
      ok: false,
      code: 'no-after',
      text: '缺改造后版本',
      cls: 'bg-[#fff7e0] text-[#9a5b00] border-[#f4dca0]',
    };
  }
  if (before === after) {
    return {
      ok: false,
      code: 'same',
      text: '前后版本相同',
      cls: 'bg-[#fef1f0] text-[#b91c1c] border-[#f5c6c4]',
    };
  }
  if (/\s/.test(before) || /\s/.test(after) || before.startsWith('-') || after.startsWith('-')) {
    return {
      ok: false,
      code: 'invalid',
      text: 'Ref 格式无效',
      cls: 'bg-[#fef1f0] text-[#b91c1c] border-[#f5c6c4]',
    };
  }
  return {
    ok: true,
    code: 'ready',
    text: '已就绪',
    cls: 'bg-[#e6f7f2] text-[#0b6b5c] border-[#b7e6da]',
  };
}

function ScanDiffReviewBody({
  items,
  index,
  initialTab,
  checkedIds,
  existingCaseNames,
  existingCaseIds,
  importingSingle,
  onStepIndex,
  onToggleChecked,
  onImportSingle,
  onToast,
}) {
  const chrome = useModalChrome();
  const safeIndex =
    items.length > 0 ? Math.max(0, Math.min(items.length - 1, index)) : 0;
  const item = items[safeIndex] || null;
  const [viewTab, setViewTab] = useState(initialTab || 'raw');

  const hasRealInclude = hasRealIncludeTag(item);
  const hasExpanded = Boolean(
    item &&
      (item.oldScript || item.newScript) &&
      (item.oldScript !== item.oldRaw || item.newScript !== item.newRaw),
  );
  const endpoints = Array.isArray(item?.endpoints) ? item.endpoints : EMPTY_ARRAY;
  const hasEndpoints = endpoints.length > 0;

  useEffect(() => {
    setViewTab(initialTab || 'raw');
  }, [initialTab]);

  useEffect(() => {
    setViewTab((prev) => {
      if (prev === 'expanded' && !hasExpanded) return 'raw';
      if (prev === 'endpoints' && !hasEndpoints) return 'raw';
      return prev;
    });
  }, [safeIndex, hasExpanded, hasEndpoints]);

  useEffect(() => {
    const onKeyDown = (e) => {
      if (
        e.defaultPrevented ||
        e.altKey ||
        e.ctrlKey ||
        e.metaKey ||
        e.shiftKey
      ) {
        return;
      }
      const activeEl = document.activeElement;
      const tag = activeEl?.tagName;
      if (
        ['INPUT', 'TEXTAREA', 'SELECT'].includes(tag) ||
        activeEl?.isContentEditable ||
        activeEl?.getAttribute?.('role') === 'radio'
      ) {
        return;
      }
      if (e.key === 'ArrowLeft') {
        e.preventDefault();
        onStepIndex(-1);
      } else if (e.key === 'ArrowRight') {
        e.preventDefault();
        onStepIndex(1);
      }
    };
    window.addEventListener('keydown', onKeyDown);
    return () => window.removeEventListener('keydown', onKeyDown);
  }, [onStepIndex]);

  if (!item) {
    return (
      <div className="flex flex-col h-full min-h-0">
        <div className="shrink-0 flex items-center justify-between gap-3 px-5 py-3 bg-[#f6f9fb] border-b border-[#dde7ef]">
          <h2 className="m-0 text-[15px] font-semibold text-[#132a3e]">
            SQL 差异审阅
          </h2>
          {chrome?.onClose ? (
            <Button
              variant="ghost"
              size="icon"
              className="h-7 w-7 text-[#5b7184] hover:text-[#132a3e]"
              aria-label="关闭弹窗"
              onClick={chrome.onClose}
            >
              <X className="h-4 w-4" />
            </Button>
          ) : null}
        </div>
        <div className="flex-1 flex flex-col items-center justify-center p-8 text-center text-xs text-[#647b8f] gap-3">
          <span>当前筛选结果为空，没有可预览的 SQL 变更项。</span>
          {chrome?.onClose ? (
            <Button variant="outline" size="sm" onClick={chrome.onClose}>
              关闭
            </Button>
          ) : null}
        </div>
      </div>
    );
  }

  const sqlType = inferSqlType(item);
  const warningText = String(item.warning || '').trim();
  const isChecked = checkedIds.has(item.id);
  const alreadyImportedSameId = Boolean(
    item.id && existingCaseIds && existingCaseIds.has(item.id),
  );
  const alreadyInLibrary =
    alreadyImportedSameId ||
    existingCaseNames.has(`${item.service || ''}::${item.name || ''}`);
  const leftSql =
    viewTab === 'expanded'
      ? item.oldScript || ''
      : item.oldRaw || item.oldScript || '';
  const rightSql =
    viewTab === 'expanded'
      ? item.newScript || ''
      : item.newRaw || item.newScript || '';

  const tabOptions = [
    { value: 'raw', label: '原始源码对比' },
    ...(hasExpanded
      ? [
          {
            value: 'expanded',
            label: hasRealInclude ? '展开 <include> 片段后' : 'SQL 模板',
          },
        ]
      : []),
    ...(hasEndpoints
      ? [{ value: 'endpoints', label: `接口调用链 (${endpoints.length})` }]
      : []),
  ];

  const handleCopy = async (text, label) => {
    const ok = await copyTextSafe(text);
    if (onToast) {
      onToast(ok ? `已复制${label}` : '复制失败，请手动选中', ok ? 'success' : 'warn');
    }
  };

  return (
    <div className="flex flex-col h-full min-h-0">
      {/* Sticky Contextual Header */}
      <div className="shrink-0 px-5 py-3 bg-[#f6f9fb] border-b border-[#dde7ef]">
        <div className="flex items-center justify-between gap-3">
          <div className="flex items-center gap-2 min-w-0 flex-wrap">
            <span
              className={cn(
                'px-2 py-0.5 rounded border text-xs font-mono font-semibold shrink-0',
                SQL_TYPE_BADGE[sqlType] || SQL_TYPE_BADGE.SQL,
              )}
            >
              {sqlType}
            </span>
            <h2 className="m-0 text-[15px] font-semibold text-[#132a3e] truncate max-w-[680px]">
              {item.name || 'SQL 差异对比'}
            </h2>
            <Badge text={item.status} />
            {alreadyImportedSameId ? (
              <span className="px-1.5 py-0.5 rounded text-[11px] bg-[#e6f7f2] text-[#0b6b5c] border border-[#b7e6da] font-medium">
                已导入用例库
              </span>
            ) : alreadyInLibrary ? (
              <span className="px-1.5 py-0.5 rounded text-[11px] bg-[#e0f2fe] text-[#0369a1] border border-[#bae6fd] font-medium">
                用例库已有同名
              </span>
            ) : null}
          </div>
          <div className="flex items-center gap-1 shrink-0">
            {chrome?.fullscreenable ? (
              <Button
                variant="ghost"
                size="icon"
                className="h-7 w-7 text-[#5b7184] hover:text-[#132a3e]"
                aria-label={chrome.fullscreen ? '还原弹窗大小' : '全屏查看'}
                title={chrome.fullscreen ? '还原大小' : '全屏查看'}
                onClick={chrome.toggleFullscreen}
              >
                {chrome.fullscreen ? (
                  <Minimize2 className="h-3.5 w-3.5" />
                ) : (
                  <Maximize2 className="h-3.5 w-3.5" />
                )}
              </Button>
            ) : null}
            {chrome?.onClose ? (
              <Button
                variant="ghost"
                size="icon"
                className="h-7 w-7 text-[#5b7184] hover:text-[#132a3e]"
                aria-label="关闭弹窗"
                onClick={chrome.onClose}
              >
                <X className="h-4 w-4" />
              </Button>
            ) : null}
          </div>
        </div>

        <div className="mt-1.5 flex flex-wrap items-center gap-x-2.5 gap-y-1 text-xs text-[#52687c]">
          {item.service ? (
            <span>
              微服务：<strong className="text-[#132a3e]">{item.service}</strong>
            </span>
          ) : null}
          {item.path ? (
            <>
              <span>·</span>
              <span className="font-mono truncate max-w-[520px]" title={item.path}>
                {item.path}
              </span>
              <button
                type="button"
                onClick={() => handleCopy(item.path, '文件路径')}
                className="ui-btn text-xs text-[#006e68] hover:underline bg-transparent border-0 p-0 cursor-pointer"
              >
                复制路径
              </button>
            </>
          ) : null}
          {item.before || item.after ? (
            <>
              <span>·</span>
              <span className="font-mono">
                Commit: {shortRef(item.before)} → {shortRef(item.after)}
              </span>
            </>
          ) : null}
        </div>
      </div>

      {/* Main Flex-Fill Body */}
      <div className="flex-1 min-h-0 flex flex-col p-4 gap-3 overflow-hidden">
        {warningText ? (
          <div className="shrink-0 px-3.5 py-2 rounded-[8px] border border-[#f4dca0] bg-[#fffbeb] text-[#92400e] text-xs flex items-start gap-2 leading-relaxed">
            <AlertTriangle className="h-4 w-4 shrink-0 mt-0.5 text-[#d97706]" />
            <span>
              <strong>需人工关注：</strong>
              {warningText}
            </span>
          </div>
        ) : null}

        {viewTab === 'endpoints' ? (
          <>
            <div className="shrink-0 flex items-center justify-between gap-2 flex-wrap">
              <Segmented
                size="sm"
                value={viewTab}
                onChange={setViewTab}
                options={tabOptions}
              />
              <span className="text-xs text-[#52687c]">
                深度分析共命中 {endpoints.length} 个可能调用该 SQL 的 Spring MVC 接口
              </span>
            </div>
            <div className="flex-1 min-h-0 overflow-auto space-y-2.5">
              {endpoints.map((ep, idx) => {
                const method = String(ep.method || 'GET').toUpperCase();
                return (
                  <div
                    key={`${ep.path || ''}-${ep.controller || ''}-${idx}`}
                    className="p-3.5 rounded-[8px] border border-[#d8e3ec] bg-[#fafcfd] space-y-2"
                  >
                    <div className="flex flex-wrap items-center justify-between gap-2">
                      <div className="flex items-center gap-2 flex-wrap">
                        <span
                          className={cn(
                            'px-2 py-0.5 rounded font-mono text-xs font-bold',
                            method === 'GET'
                              ? 'bg-[#e0f2fe] text-[#0369a1]'
                              : method === 'DELETE'
                                ? 'bg-[#fee2e2] text-[#b91c1c]'
                                : 'bg-[#dcfce7] text-[#15803d]',
                          )}
                        >
                          {method}
                        </span>
                        <span className="font-mono text-[13px] font-semibold text-[#132a3e]">
                          {ep.path || '/'}
                        </span>
                        {ep.controller ? (
                          <span className="text-xs text-[#647b8f]">
                            ({ep.controller})
                          </span>
                        ) : null}
                      </div>
                      <Button
                        variant="outline"
                        size="xs"
                        onClick={() => handleCopy(ep.path || '', '接口路径')}
                      >
                        <Copy className="h-3.5 w-3.5" />
                        <span>复制 URL</span>
                      </Button>
                    </div>
                    {ep.params && Object.keys(ep.params).length > 0 ? (
                      <div className="text-xs font-mono text-[#3b556a] bg-white px-3 py-2 rounded border border-[#e5edf3]">
                        识别参数：{prettyJson(ep.params)}
                      </div>
                    ) : null}
                  </div>
                );
              })}
            </div>
          </>
        ) : (
          <DiffBox
            fillHeight
                scanMode="full"
            left={leftSql}
            right={rightSql}
            leftTitle="改造前（Oracle）"
            rightTitle="改造后（GaussDB）"
            leftMeta={shortRef(item.before)}
            rightMeta={shortRef(item.after)}
            toolbarPrefix={
              tabOptions.length > 1 ? (
                <Segmented
                  size="sm"
                  value={viewTab}
                  onChange={setViewTab}
                  options={tabOptions}
                />
              ) : null
            }
          />
        )}
      </div>

      {/* Review Loop Footer */}
      <div className="shrink-0 flex flex-wrap items-center justify-between gap-2 px-5 py-3 bg-[#f6f9fb] border-t border-[#dde7ef]">
        <div className="flex items-center gap-2">
          <Button
            variant="outline"
            size="sm"
            disabled={safeIndex <= 0}
            onClick={() => onStepIndex(-1)}
          >
            <ArrowLeft className="h-3.5 w-3.5" />
            <span>上一条</span>
          </Button>
          <span className="text-xs font-mono text-[#52687c] tabular-nums px-1">
            {safeIndex + 1} / {items.length}
          </span>
          <Button
            variant="outline"
            size="sm"
            disabled={safeIndex >= items.length - 1}
            onClick={() => onStepIndex(1)}
          >
            <span>下一条</span>
            <ArrowRight className="h-3.5 w-3.5" />
          </Button>
          <span className="hidden sm:inline text-xs text-[#748b9e] ml-1">
            支持键盘 ← / → 切换
          </span>
        </div>

        <div className="flex items-center gap-2 flex-wrap">
          {changeKind(item) !== '删除' && <>
          <div
            className={cn(
              'px-3 py-1.5 rounded-[7px] border transition-colors',
              isChecked
                ? 'border-[#006e68] bg-[#e6f7f5]'
                : 'border-[#cbd7e2] bg-white',
            )}
          >
            <Checkbox
              id={`diff-modal-check-${item.id}`}
              label={isChecked ? '已勾选纳入本次导入' : '勾选纳入本次导入'}
              checked={isChecked}
              onCheckedChange={(on) => onToggleChecked(item.id, Boolean(on))}
            />
          </div>
          <Button
            variant={alreadyImportedSameId ? 'outline' : 'primary'}
            size="sm"
            disabled={alreadyImportedSameId}
            loading={!alreadyImportedSameId && importingSingle}
            onClick={() => onImportSingle(item)}
          >
            {alreadyImportedSameId ? (
              <Check className="h-3.5 w-3.5 text-[#006e68]" />
            ) : !importingSingle ? (
              <Download className="h-3.5 w-3.5" />
            ) : null}
            <span>{alreadyImportedSameId ? '已导入用例库' : '单独导入此条'}</span>
          </Button>
          </>}
          {chrome?.onClose ? (
            <Button variant="outline" size="sm" onClick={chrome.onClose}>
              关闭
            </Button>
          ) : null}
        </div>
      </div>
    </div>
  );
}

function ScanPage({
  repos = EMPTY_ARRAY,
  sources = EMPTY_ARRAY,
  caseOptions = EMPTY_ARRAY,
  tasks = EMPTY_ARRAY,
  scanLists = EMPTY_OBJ,
  setScanLists,
  scanBranches = EMPTY_OBJ,
  setScanBranches,
  scanSettings = EMPTY_OBJ,
  setScanSettings,
  scanDeep = false,
  setScanDeep,
  scanResult = EMPTY_ARRAY,
  setScanResult,
  scanChanges = EMPTY_ARRAY,
  setScanChanges,
  activeScanTaskId = '',
  setActiveScanTaskId,
  scanActiveTab = 'config',
  setScanActiveTab,
  busyKey = '',
  runAction,
  setNotice,
  onLaunch,
  onImportCases, existingApis, afterGenerate,
  onShowImported, onBatchDelete,
  onJobLogs,
  onJobStop,
  onJobResume,
  onJobDelete,
  onJobResults,
  onNavigate,
}) {
  const [generateRows, setGenerateRows] = useState(null);
  const [inlineId, setInlineId] = useState('');
  const [groupMode, setGroupMode] = usePreference('scan.group', 'mapper');
  const [changeFilter, setChangeFilter] = useState('全部');
  const [folded, setFolded] = useState(new Set());
  const [lastImport, setLastImport] = useState([]);
  const [confirmPartial, setConfirmPartial] = useState(false);
  const toggleGroup = key => setFolded(prev => {
    const next = new Set(prev);
    if (next.has(key)) next.delete(key); else next.add(key);
    return next;
  });
  const requests = useRef(new Map());
  const restoreOnce = useRef(false);
  const storageKey = 'scan.settings.v1';
  const [localBranches, setLocalBranches] = useState(EMPTY_OBJ);
  const [localTab, setLocalTab] = useState('config');
  const [expandedRepos, setExpandedRepos] = useState(() => new Set());
  const [repoSearch, setRepoSearch] = useState('');
  const [repoProject, setRepoProject] = useState('');
  const [repoView, setRepoView] = useState('all');

  const [taskFilter, setTaskFilter] = useState('all');
  const [justFinishedTaskId, setJustFinishedTaskId] = useState('');

  const [resultsSubView, setResultsSubView] = useState('sql');
  const [resSearch, setResSearch] = useState('');
  const [resService, setResService] = useState('');
  const [resStatus, setResStatus] = useState('all');
  const [resPage, setResPage] = useState(0);
  const [resPageSize, setResPageSize] = useState(50);
  const [checkedIds, setCheckedIds] = useState(() => new Set());

  const [filesStatus, setFilesStatus] = useState('all');
  const [filesSearch, setFilesSearch] = useState('');
  const [filesRawJson, setFilesRawJson] = useState(false);
  const [filesPage, setFilesPage] = useState(0);
  const [filesPageSize, setFilesPageSize] = useState(50);

  // Modal states (Batch Config, Import Confirm, Diff Review, Files Fullscreen)
  const [batchOpen, setBatchOpen] = useState(false);
  const [batchStrategy, setBatchStrategy] = useState('single');
  const [batchScope, setBatchScope] = useState('all');
  const [batchBaseBranch, setBatchBaseBranch] = useState('main');
  const [batchTargetBranch, setBatchTargetBranch] = useState('');
  const [batchSingleBranch, setBatchSingleBranch] = useState('');
  const [batchCommitsMap, setBatchCommitsMap] = useState(EMPTY_OBJ);
  const [batchLoading, setBatchLoading] = useState(false);
  const [batchError, setBatchError] = useState('');

  const [importOpen, setImportOpen] = useState(false);
  const [importAction, setImportAction] = useState('');
  const [importingSingle, setImportingSingle] = useState(false);
  const importSubmitting = Boolean(importAction);

  const [diffModal, setDiffModal] = useState({
    open: false,
    index: 0,
    initialTab: 'raw',
  });
  const [filesModalOpen, setFilesModalOpen] = useState(false);
  const [filesModalSearch, setFilesModalSearch] = useState('');
  const [filesModalPage, setFilesModalPage] = useState(0);

  const branchesMap = setScanBranches ? scanBranches : localBranches;
  const updateBranchesMap = setScanBranches || setLocalBranches;
  const activeTab = setScanActiveTab ? scanActiveTab : localTab;
  const changeTab = useCallback(
    (next) => {
      if (setScanActiveTab) setScanActiveTab(next);
      else setLocalTab(next);
      if (next === 'results') setJustFinishedTaskId('');
    },
    [setScanActiveTab],
  );

  const mountedRef = useRef(true);
  const prevTaskStatesRef = useRef(new Map());
  const autoLoadedInitialRef = useRef(false);
  const initialLoadSeqRef = useRef(0);
  const completionSeqRef = useRef(0);
  const scanSettingsRef = useRef(scanSettings);
  scanSettingsRef.current = scanSettings;

  const uiLockRef = useRef({
    importOpen: false,
    diffOpen: false,
    activeScanTaskId: '',
    hasResults: false,
  });
  uiLockRef.current = {
    importOpen,
    diffOpen: diffModal.open,
    activeScanTaskId,
    hasResults: (scanResult || EMPTY_ARRAY).length > 0,
  };

  useEffect(() => {
    mountedRef.current = true;
    return () => {
      mountedRef.current = false;
      initialLoadSeqRef.current += 1;
      completionSeqRef.current += 1;
    };
  }, []);

  // Once any batch has been active, never re-trigger initial auto-load (e.g. after deleting active batch)
  useEffect(() => {
    if (activeScanTaskId) {
      autoLoadedInitialRef.current = true;
      initialLoadSeqRef.current += 1;
    }
  }, [activeScanTaskId]);

  const scanTasks = useMemo(
    () => (tasks || EMPTY_ARRAY).filter((t) => t.type === '扫描'),
    [tasks],
  );
  const runningScanTasks = useMemo(
    () => scanTasks.filter(isActiveTask),
    [scanTasks],
  );

  // Auto-load latest completed scan task results on first visit when empty
  useEffect(() => {
    if (
      autoLoadedInitialRef.current ||
      activeScanTaskId ||
      (scanResult && scanResult.length > 0)
    ) {
      return;
    }
    const latestDone =
      scanTasks.find((t) => t.state === '完成' && (t.found || 0) > 0) ||
      scanTasks.find((t) => t.state === '完成');
    if (!latestDone) return;

    autoLoadedInitialRef.current = true;
    const seq = ++initialLoadSeqRef.current;
    api('results', { id: latestDone.id })
      .then((res) => {
        if (
          !mountedRef.current ||
          initialLoadSeqRef.current !== seq ||
          uiLockRef.current.activeScanTaskId ||
          uiLockRef.current.hasResults
        ) {
          return;
        }
        if (setActiveScanTaskId) setActiveScanTaskId(latestDone.id);
        setScanResult(res.cases || []);
        setScanChanges(res.changes || []);
      })
      .catch(() => {});
  }, [
    scanTasks,
    activeScanTaskId,
    scanResult,
    setActiveScanTaskId,
    setScanResult,
    setScanChanges,
  ]);

  // 完成时仅提示，由用户主动切换批次。
  useEffect(() => {
    const prevMap = prevTaskStatesRef.current;
    let newlyCompleted = null;
    for (const t of scanTasks) {
      const prevState = prevMap.get(t.id);
      if (
        prevState &&
        ['运行中', '排队中', '取消中'].includes(prevState) &&
        t.state === '完成'
      ) {
        newlyCompleted = t;
      }
    }
    const nextMap = new Map();
    for (const t of scanTasks) nextMap.set(t.id, t.state);
    prevTaskStatesRef.current = nextMap;

    if (!newlyCompleted) return;

    setJustFinishedTaskId(newlyCompleted.id);
    setNotice?.('扫描已完成，点击查看扫描结果', 'success');
  }, [scanTasks, setNotice]);

  // Reset checked result IDs when scanResult changes (bail out when membership is identical)
  useEffect(() => {
    const list = scanResult.filter(x => changeKind(x) !== '删除');
    const confirmed = list.filter((x) => x.status === '待确认');
    const defaults = confirmed.length ? confirmed : list;
    const nextIds = defaults.map((x) => x.id);
    setCheckedIds((prev) => {
      if (
        prev.size === nextIds.length &&
        nextIds.every((id) => prev.has(id))
      ) {
        return prev;
      }
      return new Set(nextIds);
    });
  }, [scanResult]);

  const sourceMap = useMemo(() => {
    const m = new Map();
    for (const s of sources || EMPTY_ARRAY) m.set(s.id, s);
    return m;
  }, [sources]);

  const repoByName = useMemo(() => {
    const m = new Map();
    for (const r of repos || EMPTY_ARRAY) {
      if (r && r.name) m.set(r.name, r);
    }
    return m;
  }, [repos]);

  const existingCaseIds = useMemo(() => {
    const s = new Set();
    for (const c of caseOptions || EMPTY_ARRAY) {
      if (c && c.id) s.add(c.id);
    }
    return s;
  }, [caseOptions]);

  const existingCaseNames = useMemo(() => {
    const s = new Set();
    for (const c of caseOptions || EMPTY_ARRAY) {
      s.add(`${c.service || ''}::${c.name || ''}`);
    }
    return s;
  }, [caseOptions]);

  const projects = useMemo(() => {
    const set = new Set();
    for (const r of repos || EMPTY_ARRAY) {
      if (r.project) set.add(r.project);
    }
    return [...set].sort();
  }, [repos]);

  const getSetting = useCallback(
    (id) =>
      scanSettings[id] || {
        before: '',
        after: '',
        ref: '',
        mode: 'branch',
        baseRef: '',
        targetRef: '',
        beforeLocked: false,
        checked: false,
      },
    [scanSettings],
  );

  const updateSetting = useCallback(
    (id, patch) => {
      if ('before' in patch || 'after' in patch || 'mode' in patch) {
        requests.current.delete(id);
        patch = {issue:'', ...patch};
      }
      setScanSettings((prev) => ({
        ...prev,
        [id]: {
          ...(prev[id] || {
            before: '',
            after: '',
            ref: '',
            mode: 'branch',
            baseRef: '',
            targetRef: '',
            beforeLocked: false,
            checked: false,
          }),
          ...patch,
        },
      }));
    },
    [setScanSettings],
  );

  const toggleExpandRepo = (id) => {
    if (!expandedRepos.has(id) && !scanLists[id] && !requests.current.has(id)) {
      const repo = repos.find(r => r.id === id);
      if (repo) runAction('loadCommits:'+id, () => fetchRepoGitData(repo,false));
    }
    setExpandedRepos((prev) => {
      const next = new Set(prev);
      if (next.has(id)) next.delete(id);
      else next.add(id);
      return next;
    });
  };

  const fetchRepoGitData = useCallback(
    async (repo, autoCheck = true) => {
      const ticket = {};
      requests.current.set(repo.id, ticket);
      try {
        const curBeforeFetch = scanSettingsRef.current[repo.id] || EMPTY_OBJ;
        const modeBefore = curBeforeFetch.mode || 'branch';
        const commitPayload =
          modeBefore === 'branch' && curBeforeFetch.ref
            ? { path: repo.path, ref: curBeforeFetch.ref }
            : { path: repo.path };
        const [history, branchesRes] = await Promise.all([
          api('commits', commitPayload).then(list => ({list}), error => ({error})),
          api('branches', {path:repo.path}),
        ]);
        if (!mountedRef.current || requests.current.get(repo.id)!==ticket) return { list:[], branchItems:[] };
        const branchItems = normalizeBranches(branchesRes);
        const currentRef =
          (branchesRes && !Array.isArray(branchesRes) && branchesRes.current) ||
          branchItems.find((b) => b.current)?.ref ||
          branchItems[0]?.ref ||
          '';
        updateBranchesMap((prev) => ({ ...prev, [repo.id]: branchItems }));
        if (history.error) throw history.error;
        const list = history.list;
        setScanLists((prev) => ({ ...prev, [repo.id]: list }));
        setScanSettings((prev) => {
          const cur = prev[repo.id] || EMPTY_OBJ;
          const curMode = cur.mode || 'branch';
          if (curMode === 'manual') {
            return {
              ...prev,
              [repo.id]: {
                ...cur,
                mode: 'manual',
                checked: autoCheck ? true : Boolean(cur.checked),
              },
            };
          }
          if (curMode === 'cross') {
            const baseB =
              branchItems.find(
                (b) => b.ref === cur.baseRef || b.fullRef === cur.baseRef,
              ) || null;
            const targetB =
              branchItems.find(
                (b) => b.ref === cur.targetRef || b.fullRef === cur.targetRef,
              ) || null;
            return {
              ...prev,
              [repo.id]: {
                ...cur,
                mode: 'cross',
                issue: baseB && targetB ? '' : '分支或标签已失效',
                before: baseB ? baseB.commitId || baseB.ref : '',
                after: targetB ? targetB.commitId || targetB.ref : '',
                checked: autoCheck ? true : Boolean(cur.checked),
              },
            };
          }
          const resolvedRef = cur.ref || currentRef;
          const missing = cur.ref && !branchItems.some(b=>b.ref===cur.ref || b.fullRef===cur.ref);
          return {
            ...prev,
            [repo.id]: {
              ...cur,
              mode: 'branch',
              ref: resolvedRef,
              issue: missing ? '分支或标签已失效' : '',
              before: cur.pinned || cur.beforeLocked ? cur.before : list[0]?.parent || '',
              after: cur.pinned ? cur.after : list[0]?.id || '',
              beforeLocked: Boolean(cur.beforeLocked),
              checked: autoCheck ? true : Boolean(cur.checked),
            },
          };
        });
        return { list, branchItems, currentRef };
      } catch (err) {
        if (mountedRef.current && requests.current.get(repo.id)===ticket) {
          updateSetting(repo.id, {issue:'读取失败，请刷新'});
        }
        throw err;
      } finally {
        if (requests.current.get(repo.id)===ticket) requests.current.delete(repo.id);
      }
    },
    [updateBranchesMap, setScanLists, setScanSettings, updateSetting],
  );
  useEffect(()=>{
    if (restoreOnce.current || !repos.length || !setScanSettings || Object.keys(scanSettings).length) return;
    let snapshot;
    try { snapshot = JSON.parse(localStorage.getItem(storageKey)); } catch { return; }
    if (!Array.isArray(snapshot?.items)) return;
    const restored = {};
    for(const r of repos){
      const cfg = snapshot.items.find(x=>x.id===r.id);
      if(cfg) restored[r.id] = {...cfg, checked:true, issue:cfg.mode==='manual'?'':'正在校验'};
    }
    if(!Object.keys(restored).length) return;
    restoreOnce.current = true;
    setScanDeep?.(!!snapshot.deep);
    setScanSettings(restored);
  }, [repos, scanSettings, setScanSettings, setScanDeep]);

  useEffect(()=>{
    for(const r of repos){
      if (requests.current.size >= 3) break;
      if(scanSettings[r.id]?.issue==='正在校验' && !requests.current.has(r.id)){
        fetchRepoGitData(r,false).catch(()=>{ /* 行内提供重试 */ });
      }
    }
  }, [repos, scanSettings, fetchRepoGitData]);


  const handleLoadCommits = (repo) =>
    runAction(`loadCommits:${repo.id}`, async () => {
      const { list, branchItems } = await fetchRepoGitData(repo, true);
      setExpandedRepos((prev) => new Set(prev).add(repo.id));
      if (setNotice) {
        setNotice(
          `已读取 ${repo.name} 的 ${branchItems.length} 个分支/标签与 ${list.length} 条提交`,
          'success',
        );
      }
    });

  const handleBatchLoadSelected = () =>
    runAction('batchLoadSelected', async () => {
      const targets = (repos || []).filter((r) => getSetting(r.id).checked);
      if (!targets.length) {
        if (setNotice) setNotice('请先勾选需要读取 Commit 的微服务', 'warn');
        return;
      }
      let ok = 0;
      const failed = [];
      for (const r of targets) {
        try {
          await fetchRepoGitData(r, true);
          ok += 1;
        } catch {
          failed.push(r.name);
        }
      }
      if (setNotice) {
        if (!failed.length) {
          setNotice(`已一键读取 ${ok} 个已选微服务的最新分支与 Commit`, 'success');
        } else {
          setNotice(
            `已读取 ${ok} 个微服务，${failed.length} 个失败（${failed.join('、')}）`,
            'warn',
          );
        }
      }
    });

  const handleChangeRef = (repo, ref) =>
    runAction(`loadCommits:${repo.id}`, async () => {
      const ticket = {};
      requests.current.set(repo.id,ticket);
      try {
        const payload = ref ? { path: repo.path, ref } : { path: repo.path };
        const list = await api('commits', payload);
        if (!mountedRef.current || requests.current.get(repo.id)!==ticket) return;
        setScanLists((prev) => ({ ...prev, [repo.id]: list }));
        updateSetting(repo.id, {
          ref, pinned:false,
          before: list[0]?.parent || '',
          after: list[0]?.id || '',
          beforeLocked: false,
          checked: true,
        });
      } finally {
        if(requests.current.get(repo.id)===ticket) requests.current.delete(repo.id);
      }
    });

  const handleSwitchMode = (repo, nextMode) => {
    const branchItems = branchesMap[repo.id] || [];
    const cur = getSetting(repo.id);
    if (nextMode === 'cross') {
      if (!branchItems.length) {
        runAction(`loadBranches:${repo.id}`, async () => {
          const branchesRes = await api('branches', { path: repo.path });
          const items = normalizeBranches(branchesRes);
          updateBranchesMap((prev) => ({ ...prev, [repo.id]: items }));
          const targetB = items.find((b) => b.current) || items[0];
          const baseB =
            items.find((b) => b.ref !== targetB?.ref && /^(main|master)$/i.test(b.ref)) ||
            items.find((b) => b.ref !== targetB?.ref) ||
            targetB;
          updateSetting(repo.id, {
            mode: 'cross',
            baseRef: baseB?.ref || '',
            targetRef: targetB?.ref || '',
            before: baseB?.commitId || baseB?.ref || '',
            after: targetB?.commitId || targetB?.ref || '',
          });
        });
        return;
      }
      const targetB =
        branchItems.find((b) => b.ref === cur.targetRef) ||
        branchItems.find((b) => b.current) ||
        branchItems[0];
      const baseB =
        branchItems.find((b) => b.ref === cur.baseRef) ||
        branchItems.find((b) => b.ref !== targetB?.ref && /^(main|master)$/i.test(b.ref)) ||
        branchItems.find((b) => b.ref !== targetB?.ref) ||
        targetB;
      updateSetting(repo.id, {
        mode: 'cross',
        baseRef: baseB?.ref || '',
        targetRef: targetB?.ref || '',
        before: baseB?.commitId || baseB?.ref || '',
        after: targetB?.commitId || targetB?.ref || '',
      });
      return;
    }
    if(nextMode==='branch'){
      setScanLists(prev=>({...prev,[repo.id]:[]}));
      updateSetting(repo.id,{mode:'branch',before:'',after:'',beforeLocked:false,pinned:false});
      handleChangeRef(repo,cur.ref || '');
    } else updateSetting(repo.id, {mode:nextMode});
  };

  const handleSwapCommits = (repoId) => {
    const cfg = getSetting(repoId);
    if (cfg.mode === 'cross') {
      updateSetting(repoId, {
        baseRef: cfg.targetRef || '',
        targetRef: cfg.baseRef || '',
        before: cfg.after || '',
        after: cfg.before || '',
      });
    } else {
      updateSetting(repoId, {
        before: cfg.after || '',
        after: cfg.before || '',
        beforeLocked: true, pinned:true,
      });
    }
  };

  const handleScan = () =>
    runAction('scan', async () => {
      const chosen = (repos || [])
        .filter(r => getSetting(r.id).checked && validateRepoConfig(getSetting(r.id)).ok)
        .map((r) => {
          const cfg = getSetting(r.id);
          return {
            id:r.id, name:r.name,
            before: (cfg.before || '').trim(),
            after: (cfg.after || '').trim(),
          };
        });
      if (!chosen.length) {
        throw new Error('请至少勾选 1 个微服务');
      }
      for (const r of chosen) {
        const v = validateRepoConfig(r);
        if (!v.ok) {
          throw new Error(`${r.name}：${v.text}`);
        }
      }
      await onLaunch(
        { type: '扫描', repos: chosen, deep: scanDeep },
        { stayOnScan: true },
      );
      const items = chosen.map(({id})=>{
        const {mode,ref,baseRef,targetRef,before,after,beforeLocked,pinned} = getSetting(id);
        return {id,mode,ref,baseRef,targetRef,before,after,beforeLocked,pinned};
      });
      try { localStorage.setItem(storageKey, JSON.stringify({items,deep:scanDeep})); } catch { /* 隐私模式 */ }
      setTaskFilter('all');
    });

  // Filtered repos for Tab 1
  const checkedRepos = useMemo(
    () => (repos || []).filter((r) => getSetting(r.id).checked),
    [repos, getSetting],
  );
  const readyRepos = useMemo(
    () => checkedRepos.filter((r) => validateRepoConfig(getSetting(r.id)).ok),
    [checkedRepos, getSetting],
  );
  const issueRepos = useMemo(
    () => checkedRepos.filter((r) => !validateRepoConfig(getSetting(r.id)).ok),
    [checkedRepos, getSetting],
  );

  const filteredRepos = useMemo(() => {
    const kw = repoSearch.trim().toLowerCase();
    return (repos || []).filter((r) => {
      const cfg = getSetting(r.id);
      if (repoProject && r.project !== repoProject) return false;
      if (repoView === 'checked' && !cfg.checked) return false;
      if (repoView === 'issue' && (!cfg.checked || validateRepoConfig(cfg).ok)) {
        return false;
      }
      if (
        kw &&
        !`${r.name || ''} ${r.project || ''} ${r.path || ''}`
          .toLowerCase()
          .includes(kw)
      ) {
        return false;
      }
      return true;
    });
  }, [repos, repoProject, repoView, repoSearch, getSetting]);

  const handleSelectFilteredRepos = (checked) => {
    setScanSettings((prev) => {
      const next = { ...prev };
      for (const r of filteredRepos) {
        next[r.id] = {
          ...(next[r.id] || {
            before: '',
            after: '',
            ref: '',
            mode: 'branch',
            baseRef: '',
            targetRef: '',
            beforeLocked: false,
          }),
          checked,
        };
      }
      return next;
    });
  };

  // Filtered tasks & memoized counts for Tab 2
  const taskCounts = useMemo(() => {
    let done = 0;
    let stopped = 0;
    for (const t of scanTasks) {
      if (t.state === '完成') done += 1;
      else if (!isActiveTask(t)) stopped += 1;
    }
    return { done, stopped };
  }, [scanTasks]);

  const filteredTasks = useMemo(
    () =>
      scanTasks.filter((t) => {
        if (taskFilter === 'running') return isActiveTask(t);
        if (taskFilter === 'done') return t.state === '完成';
        if (taskFilter === 'stopped') return !isActiveTask(t) && t.state !== '完成';
        return true;
      }).sort((a,b)=>Number(isActiveTask(b))-Number(isActiveTask(a))),
    [scanTasks, taskFilter],
  );

  // Tab 3 results filtering, memoized counts & pagination
  const activeTask = useMemo(
    () => scanTasks.find((t) => t.id === activeScanTaskId) || null,
    [scanTasks, activeScanTaskId],
  );

  const resultStatusCounts = useMemo(() => {
    let confirmed = 0;
    let manual = 0;
    for (const x of scanResult || EMPTY_ARRAY) {
      if (x.status === '待确认') confirmed += 1;
      else if (x.status === '待人工处理') manual += 1;
    }
    const total = (scanResult || EMPTY_ARRAY).length;
    return { confirmed, manual, nonConfirmed: total - confirmed };
  }, [scanResult]);

  const resultServices = useMemo(() => {
    const s = new Set();
    for (const x of scanResult || EMPTY_ARRAY) {
      if (x.service) s.add(x.service);
    }
    return [...s].sort();
  }, [scanResult]);

  // P0 Fix: never leave resService stuck on a service absent from the current batch
  useEffect(() => {
    if (resService && !resultServices.includes(resService)) {
      setResService('');
    }
  }, [resService, resultServices]);

  // Reset Tab 3 filters & pagination when switching active scan batch
  useEffect(() => {
    setFolded(new Set());
    setInlineId('');
    setChangeFilter('全部');
    setImportOpen(false);
    setGenerateRows(null);
    setLastImport([]);
    setResService('');
    setResSearch('');
    setResStatus('all');
    setResPage(0);
    setFilesStatus('all');
    setFilesSearch('');
    setFilesPage(0);
    setFilesModalSearch('');
    setFilesModalPage(0);
  }, [activeScanTaskId]);

  const filteredResults = useMemo(() => {
    const kw = resSearch.trim().toLowerCase();
    return (scanResult || EMPTY_ARRAY).filter((x) => {
      if(changeFilter!=='全部' && changeKind(x)!==changeFilter) return false;
      if (resService && x.service !== resService) return false;
      if (resStatus !== 'all' && x.status !== resStatus) return false;
      if (kw) {
        const hay = `${x.name || ''} ${x.path || ''} ${x.service || ''} ${x.warning || ''} ${inferSqlType(x)}`.toLowerCase();
        if (!hay.includes(kw)) return false;
      }
      return true;
    }).sort((a,b)=>groupMode==='mapper'?groupKey(a).localeCompare(groupKey(b)):0);
  }, [scanResult, resService, resStatus, resSearch, changeFilter, groupMode]);

  useEffect(() => {
    setResPage(0);
  }, [resSearch, resService, resStatus, resPageSize, changeFilter, groupMode]);

  const resTotalPages = Math.max(
    1,
    Math.ceil(filteredResults.length / resPageSize),
  );

  useEffect(() => {
    if (resPage >= resTotalPages) {
      setResPage(Math.max(0, resTotalPages - 1));
    }
  }, [resPage, resTotalPages]);

  const pagedResults = useMemo(() => {
    const start = resPage * resPageSize;
    return filteredResults.slice(start, start + resPageSize);
  }, [filteredResults, resPage, resPageSize]);

  const selectedResults = useMemo(
    () => (scanResult || EMPTY_ARRAY).filter((x) => checkedIds.has(x.id) && changeKind(x)!=='删除'),
    [scanResult, checkedIds],
  );

  const selectable = filteredResults.filter(x=>changeKind(x)!=='删除');
  const allFilteredChecked = selectable.length>0 && selectable.every(x=>checkedIds.has(x.id));
  const someFilteredChecked = !allFilteredChecked && selectable.some(x=>checkedIds.has(x.id));
  const hiddenCount = selectedResults.length - selectable.filter(x=>checkedIds.has(x.id)).length;

  const toggleSelectFilteredResults = (on) => {
    setCheckedIds((prev) => {
      const next = new Set(prev);
      for (const x of selectable) {
        if (on) next.add(x.id);
        else next.delete(x.id);
      }
      return next;
    });
  };

  const toggleSingleResult = useCallback((id, on) => {
    setCheckedIds((prev) => {
      const next = new Set(prev);
      if (on) next.add(id);
      else next.delete(id);
      return next;
    });
  }, []);

  const handleSelectOnlyConfirmed = () => {
    const confirmed = (scanResult || EMPTY_ARRAY).filter((x) => changeKind(x)!=='删除' && x.status === '待确认');
    setCheckedIds(new Set(confirmed.map((x) => x.id)));
    if (setNotice) {
      setNotice(`已仅勾选 ${confirmed.length} 条「待确认」变更`, 'info');
    }
  };

  // Structured file changes filtering & pagination
  const fileCounts = useMemo(() => {
    const c = { all: (scanChanges || EMPTY_ARRAY).length, mod: 0, add: 0, del: 0, error: 0 };
    for (const ch of scanChanges || EMPTY_ARRAY) {
      c[classifyFileStatus(ch.status)] += 1;
    }
    return c;
  }, [scanChanges]);

  const filteredFiles = useMemo(() => {
    const kw = filesSearch.trim().toLowerCase();
    return (scanChanges || EMPTY_ARRAY).filter((ch) => {
      if (filesStatus !== 'all' && classifyFileStatus(ch.status) !== filesStatus) {
        return false;
      }
      if (
        kw &&
        !`${ch.service || ''} ${ch.path || ''} ${ch.status || ''}`
          .toLowerCase()
          .includes(kw)
      ) {
        return false;
      }
      return true;
    }).sort((a,b)=>String(a.service||'').localeCompare(String(b.service||'')));
  }, [scanChanges, filesStatus, filesSearch]);

  useEffect(() => {
    setFilesPage(0);
  }, [filesSearch, filesStatus, filesPageSize]);

  const filesTotalPages = Math.max(
    1,
    Math.ceil(filteredFiles.length / filesPageSize),
  );

  useEffect(() => {
    if (filesPage >= filesTotalPages) {
      setFilesPage(Math.max(0, filesTotalPages - 1));
    }
  }, [filesPage, filesTotalPages]);

  const pagedFiles = useMemo(() => {
    const start = filesPage * filesPageSize;
    return filteredFiles.slice(start, start + filesPageSize);
  }, [filteredFiles, filesPage, filesPageSize]);

  const filesRawJsonText = useMemo(
    () =>
      activeTab === 'results' && resultsSubView === 'files' && filesRawJson
        ? prettyJson(scanChanges)
        : '',
    [activeTab, resultsSubView, filesRawJson, scanChanges],
  );

  // Modal ⑦ filtered & paginated file list (only computed while open)
  const modalFilteredFiles = useMemo(() => {
    if (!filesModalOpen) return EMPTY_ARRAY;
    const kw = filesModalSearch.trim().toLowerCase();
    if (!kw) return scanChanges || EMPTY_ARRAY;
    return (scanChanges || EMPTY_ARRAY).filter((ch) =>
      `${ch.service || ''} ${ch.path || ''} ${ch.status || ''}`
        .toLowerCase()
        .includes(kw),
    );
  }, [filesModalOpen, scanChanges, filesModalSearch]);

  const filesModalPageSize = 100;
  const filesModalTotalPages = Math.max(
    1,
    Math.ceil(modalFilteredFiles.length / filesModalPageSize),
  );
  const modalPagedFiles = useMemo(() => {
    if (!filesModalOpen) return EMPTY_ARRAY;
    const safePage = Math.min(filesModalPage, filesModalTotalPages - 1);
    const start = Math.max(0, safePage) * filesModalPageSize;
    return modalFilteredFiles.slice(start, start + filesModalPageSize);
  }, [filesModalOpen, modalFilteredFiles, filesModalPage, filesModalTotalPages]);

  // Modal ①: Batch Branch / Cross-Branch Config helpers
  const batchTargets = useMemo(() => {
    if (!batchOpen) return EMPTY_ARRAY;
    return batchScope === 'checked'
      ? (repos || EMPTY_ARRAY).filter((r) => getSetting(r.id).checked)
      : repos || EMPTY_ARRAY;
  }, [batchOpen, repos, batchScope, getSetting]);

  const openBatchConfigModal = () => {
    setBatchScope(checkedRepos.length?'checked':'all');
    setBatchError('');
    setBatchCommitsMap(EMPTY_OBJ);
    const allBranchNames = [];
    for (const r of repos || EMPTY_ARRAY) {
      for (const b of branchesMap[r.id] || EMPTY_ARRAY) {
        allBranchNames.push(b);
      }
    }
    if (!batchTargetBranch) {
      const curB = allBranchNames.find((b) => b.current)?.ref || '';
      if (curB && curB !== 'main' && curB !== 'master') {
        setBatchTargetBranch(curB);
        setBatchSingleBranch(curB);
      } else if (curB) {
        setBatchSingleBranch(curB);
      }
    }
    setBatchOpen(true);
  };

  const handleBatchFetchBranches = async () => {
    if (!batchTargets.length || batchLoading) return;
    setBatchLoading(true);
    setBatchError('');
    try {
      const nextBranches = {};
      const nextCommits = {};
      const failed = [];
      const singleRef = batchSingleBranch.trim() || undefined;
      const CHUNK_SIZE = 4;

      for (let i = 0; i < batchTargets.length; i += CHUNK_SIZE) {
        const chunk = batchTargets.slice(i, i + CHUNK_SIZE);
        await Promise.all(
          chunk.map(async (r) => {
            try {
              const [bRes, cRes] = await Promise.all([
                api('branches', { path: r.path }),
                batchStrategy === 'single'
                  ? api('commits', {
                      path: r.path,
                      ref: singleRef,
                    }).catch(() => null)
                  : Promise.resolve(null),
              ]);
              nextBranches[r.id] = normalizeBranches(bRes);
              if (Array.isArray(cRes)) {
                nextCommits[r.id] = cRes;
              }
            } catch {
            nextBranches[r.id] = [];
              failed.push(r.name);
            }
          }),
        );
      }

      if (!mountedRef.current) return;
      if (Object.keys(nextBranches).length) {
        updateBranchesMap((prev) => ({ ...prev, ...nextBranches }));
      }
      // Keep fetched preview commits in modal-local state until user clicks "应用"
      setBatchCommitsMap(nextCommits);
      if (failed.length) {
        setBatchError(`以下微服务读取分支失败：${failed.join('、')}`);
      }
    } finally {
      if (mountedRef.current) setBatchLoading(false);
    }
  };

  const batchPreviewRows = useMemo(() => {
    if (!batchOpen) return EMPTY_ARRAY;
    return batchTargets.map((r) => {
      const bList = branchesMap[r.id] || EMPTY_ARRAY;
      if (!bList.length) {
        return { repo: r, ok: false, reason: '尚未拉取分支，请点击上方「拉取最新分支并预检」' };
      }
      if (batchStrategy === 'single') {
        const targetName = batchSingleBranch.trim();
        const matchedB = targetName
          ? bList.find((b) => b.ref === targetName || b.fullRef === targetName)
          : bList.find((b) => b.current) || bList[0];
        if (!matchedB) {
          return { repo: r, ok: false, reason: `未找到分支 ${targetName}` };
        }
        const localCommits = batchCommitsMap[r.id];
        const cachedCommits = scanLists[r.id];
        const matchedLocal = Array.isArray(localCommits)
          ? localCommits.find((c) => c.id === matchedB.commitId)
          : null;
        const matchedCached =
          !matchedLocal && Array.isArray(cachedCommits)
            ? cachedCommits.find((c) => c.id === matchedB.commitId)
            : null;
        const headCommit = matchedLocal || matchedCached || null;
        const sourceList = matchedLocal
          ? localCommits
          : matchedCached
            ? cachedCommits
            : null;

        if (!headCommit) {
          return {
            repo: r,
            ok: false,
            reason: '尚未拉取该分支提交，请点击上方「拉取最新分支并预检」',
          };
        }
        if (!headCommit.parent) {
          return {
            repo: r,
            ok: false,
            reason: '该分支仅 1 条提交，无父提交可对比',
          };
        }
        return {
          repo: r,
          ok: true,
          mode: 'branch',
          ref: matchedB.ref,
          before: headCommit.parent,
          after: headCommit.id,
          desc: `${matchedB.ref} 最新提交对比父提交`,
          commitsList: sourceList,
        };
      }

      const bName = batchBaseBranch.trim();
      const tName = batchTargetBranch.trim();
      if (!bName || !tName) {
        return { repo: r, ok: false, reason: '请填写改造前基准分支与改造后目标分支' };
      }
      const b1 = bList.find((b) => b.ref === bName || b.fullRef === bName);
      const b2 = bList.find((b) => b.ref === tName || b.fullRef === tName);
      if (!b1 && !b2) {
        return { repo: r, ok: false, reason: `缺少 ${bName} 与 ${tName}` };
      }
      if (!b1) return { repo: r, ok: false, reason: `未找到基准分支 ${bName}` };
      if (!b2) return { repo: r, ok: false, reason: `未找到目标分支 ${tName}` };
      const sha1 = b1.commitId || b1.ref;
      const sha2 = b2.commitId || b2.ref;
      if (sha1 === sha2) {
        return { repo: r, ok: false, reason: '双分支指向同一个 Commit' };
      }
      return {
        repo: r,
        ok: true,
        mode: 'cross',
        baseRef: b1.ref,
        targetRef: b2.ref,
        before: sha1,
        after: sha2,
        desc: `${b1.ref} → ${b2.ref}`,
      };
    });
  }, [
    batchOpen,
    batchTargets,
    branchesMap,
    batchCommitsMap,
    scanLists,
    batchStrategy,
    batchBaseBranch,
    batchTargetBranch,
    batchSingleBranch,
  ]);

  const batchOkRows = useMemo(
    () => (batchOpen ? batchPreviewRows.filter((row) => row.ok) : EMPTY_ARRAY),
    [batchOpen, batchPreviewRows],
  );

  const handleApplyBatchConfig = () => {
    if (!batchOkRows.length) return;
    const commitsToPromote = {};
    for (const row of batchOkRows) {
      if (Array.isArray(row.commitsList) && row.commitsList.length) {
        commitsToPromote[row.repo.id] = row.commitsList;
      }
    }
    if (Object.keys(commitsToPromote).length) {
      setScanLists((prev) => ({ ...prev, ...commitsToPromote }));
    }
    for(const row of batchPreviewRows) requests.current.delete(row.repo.id);
    setScanSettings((prev) => {
      const next = { ...prev };
      for(const row of batchPreviewRows) {
        if(!row.ok){
          next[row.repo.id] = {...prev[row.repo.id],checked:true,issue:row.reason};
          continue;
        }
        const cur = next[row.repo.id] || EMPTY_OBJ;
        next[row.repo.id] = {
          ...cur,
          issue:'', pinned:false,
          mode: row.mode,
          ref: row.ref || cur.ref || '',
          baseRef: row.baseRef || cur.baseRef || '',
          targetRef: row.targetRef || cur.targetRef || '',
          before: row.before,
          after: row.after,
          beforeLocked: false,
          checked: true,
        };
      }
      return next;
    });
    setBatchOpen(false);
    setBatchCommitsMap(EMPTY_OBJ);
    if (setNotice) {
      setNotice(`已为 ${batchOkRows.length} 个微服务批量应用版本配置并勾选就绪`, 'success');
    }
  };

  // Modal ⑤: Import Confirm summary (skipped while closed, O(1) repo lookup)
  const importSummary = useMemo(() => {
    if (!importOpen) return EMPTY_IMPORT_SUMMARY;
    const confirmed = selectedResults.filter((x) => x.status === '待确认').length;
    const manual = selectedResults.length - confirmed;
    const byService = new Map();
    let sameIdDupCount = 0;
    let sameNameDupCount = 0;
    for (const x of selectedResults) {
      const svc = x.service || '未命名服务';
      byService.set(svc, (byService.get(svc) || 0) + 1);
      if (x.id && existingCaseIds.has(x.id)) {
        sameIdDupCount += 1;
      } else if (existingCaseNames.has(`${x.service || ''}::${x.name || ''}`)) {
        sameNameDupCount += 1;
      }
    }
    const missingDsServices = [];
    for (const svc of byService.keys()) {
      const matchedRepo = repoByName.get(svc);
      if (matchedRepo) {
        const hasSrc = Boolean(matchedRepo.source && sourceMap.has(matchedRepo.source));
        const hasTgt = Boolean(matchedRepo.target && sourceMap.has(matchedRepo.target));
        if (!hasSrc || !hasTgt) {
          missingDsServices.push(svc);
        }
      }
    }
    return {
      total: selectedResults.length,
      confirmed,
      manual,
      byService: [...byService.entries()],
      dupCount: sameIdDupCount + sameNameDupCount,
      sameIdDupCount,
      sameNameDupCount,
      missingDsServices,
    };
  }, [
    importOpen,
    selectedResults,
    existingCaseIds,
    existingCaseNames,
    repoByName,
    sourceMap,
  ]);

  const handleConfirmImport = async (stayOnPage) => {
    if (!selectedResults.length || importSubmitting) return;
    setImportAction(stayOnPage ? 'stay' : 'go');
    try {
      const ids = await onImportCases(selectedResults,{stayOnPage});
      if(mountedRef.current){
        setLastImport(ids || []);
        setCheckedIds(new Set());
        setImportOpen(false);
      }
    } catch (e) {
      if (setNotice) setNotice(e?.message || '导入失败', 'error');
    } finally {
      if (mountedRef.current) setImportAction('');
    }
  };

  const handleImportSingle = async (item) => {
    if (!item || importingSingle || (item.id && existingCaseIds.has(item.id))) return;
    setImportingSingle(true);
    try {
      const ids = await onImportCases([item], {stayOnPage:true});
      if(mountedRef.current) setLastImport(ids||[]);
    } catch (e) {
      if (setNotice) setNotice(e?.message || '导入失败', 'error');
    } finally {
      if (mountedRef.current) setImportingSingle(false);
    }
  };

  const openDiffModalAt = (idx, initialTab = 'raw') => {
    if (!filteredResults.length) return;
    const safeIdx = Math.max(0, Math.min(filteredResults.length - 1, idx));
    setDiffModal({ open: true, index: safeIdx, initialTab });
  };

  // Clamp or close Modal ⑥ if filteredResults shrinks while open
  useEffect(() => {
    if (!diffModal.open) return;
    if (!filteredResults.length) {
      setDiffModal((prev) => (prev.open ? { ...prev, open: false, index: 0 } : prev));
    } else if (diffModal.index >= filteredResults.length) {
      setDiffModal((prev) => ({
        ...prev,
        index: filteredResults.length - 1,
      }));
    }
  }, [diffModal.open, diffModal.index, filteredResults.length]);

  const stepDiffModal = useCallback(
    (delta) => {
      setDiffModal((prev) => {
        const nextIdx = prev.index + delta;
        if (nextIdx < 0 || nextIdx >= filteredResults.length) return prev;
        return { ...prev, index: nextIdx };
      });
    },
    [filteredResults.length],
  );

  const handleCopyText = async (text, label) => {
    const ok = await copyTextSafe(text);
    if (setNotice) {
      setNotice(ok ? `已复制${label}` : '复制失败，请手动选中', ok ? 'success' : 'warn');
    }
  };

  const renderDbHealthPill = (repo) => {
    const hasSrc = Boolean(repo.source && sourceMap.has(repo.source));
    const hasTgt = Boolean(repo.target && sourceMap.has(repo.target));
    if (hasSrc && hasTgt) {
      return (
        <span
          title={`源库：${sourceMap.get(repo.source)?.name || ''} / 目标库：${sourceMap.get(repo.target)?.name || ''}`}
          className="px-1.5 py-0.5 rounded text-[11px] bg-[#e6f7f2] text-[#0b6b5c] border border-[#b7e6da]"
        >
          源✓ 标✓
        </span>
      );
    }
    const label = !hasSrc && !hasTgt ? '未绑数据源' : !hasSrc ? '缺源数据源' : '缺目标数据源';
    return (
      <span
        title="不影响 Git 扫描，但导入用例执行双库比对前需在「项目与微服务」补全数据源绑定"
        className="px-1.5 py-0.5 rounded text-[11px] bg-[#fff7e0] text-[#9a5b00] border border-[#f4dca0]"
      >
        {label}
      </span>
    );
  };

  // Cross-tab live progress or just-finished banner
  const primaryRunningTask = runningScanTasks[0] || null;
  const justFinishedTask = useMemo(
    () =>
      justFinishedTaskId
        ? scanTasks.find((t) => t.id === justFinishedTaskId && t.state === '完成')
        : null,
    [justFinishedTaskId, scanTasks],
  );

  const renderLiveBanner = () => {
    if (primaryRunningTask && activeTab !== 'tasks') {
      const pct = primaryRunningTask.total
        ? Math.min(
            100,
            Math.round(((primaryRunningTask.count || 0) / primaryRunningTask.total) * 100),
          )
        : 35;
      return (
        <div className="px-4 py-2.5 bg-[#f0f9ff] border-b border-[#bae6fd] text-[#075985] text-xs flex flex-wrap items-center justify-between gap-2.5">
          <div className="flex items-center gap-2.5 min-w-0 flex-1 flex-wrap">
            <span className="w-2 h-2 rounded-full bg-[#0284c7] animate-pulse shrink-0" />
            <strong>正在扫描：</strong>
            <span className="font-mono truncate max-w-[380px]">
              {primaryRunningTask.current || primaryRunningTask.name}
            </span>
            <div className="w-28 h-1.5 rounded-full bg-[#bae6fd] overflow-hidden shrink-0">
              <div
                className="h-full bg-[#0284c7] transition-all duration-300"
                style={{ width: `${pct}%` }}
              />
            </div>
            <span className="font-mono tabular-nums">
              {primaryRunningTask.count || 0}/{primaryRunningTask.total || '—'} · 识别{' '}
              {primaryRunningTask.found || 0} 项
            </span>
          </div>
          <div className="flex items-center gap-1.5 shrink-0">
            <Button
              variant="outline"
              size="xs"
              onClick={() => onJobLogs(primaryRunningTask.id)}
            >
              实时日志
            </Button>
            <Button
              variant="outline"
              size="xs"
              className="border-[#0284c7]/40 text-[#0369a1]"
              onClick={() => changeTab('tasks')}
            >
              查看详情
            </Button>
            <Button
              variant="danger-outline"
              size="xs"
              onClick={() => onJobStop(primaryRunningTask.id)}
            >
              取消
            </Button>
          </div>
        </div>
      );
    }

    if (
      justFinishedTask &&
      (activeTab !== 'results' || justFinishedTask.id !== activeScanTaskId)
    ) {
      const isAlreadyLoaded = justFinishedTask.id === activeScanTaskId;
      const foundCount = isAlreadyLoaded
        ? scanResult.length
        : justFinishedTask.found ?? 0;
      return (
        <div className="px-4 py-2.5 bg-[#eefaf8] border-b border-[#b7e4dd] text-[#0b5c55] text-xs flex flex-wrap items-center justify-between gap-2.5">
          <div className="flex items-center gap-2 min-w-0 flex-1 flex-wrap">
            <CheckCircle2 className="h-4 w-4 text-[#006e68] shrink-0" />
            <strong>扫描已完成：</strong>
            <span>
              {justFinishedTask.name} 共识别{' '}
              <strong className="font-mono">{foundCount}</strong> 个 SQL 变更项
              {isAlreadyLoaded ? (
                <>
                  {' / '}
                  <strong className="font-mono">{scanChanges.length}</strong> 个变更文件
                </>
              ) : null}
            </span>
          </div>
          <div className="flex items-center gap-1.5 shrink-0">
            <Button
              variant="primary"
              size="xs"
              loading={busyKey === `results:${justFinishedTask.id}`}
              onClick={() => {
                const targetId = justFinishedTask.id;
                setJustFinishedTaskId('');
                if (activeScanTaskId !== targetId && onJobResults) {
                  onJobResults(targetId);
                } else {
                  changeTab('results');
                }
              }}
            >
              <span>
                {isAlreadyLoaded ? '立即前往审阅与导入' : '切换查看最新结果'}
              </span>
              <ArrowRight className="h-3.5 w-3.5" />
            </Button>
            <Button
              variant="ghost"
              size="icon"
              className="h-6 w-6 text-[#5b7184]"
              aria-label="关闭提示"
              onClick={() => setJustFinishedTaskId('')}
            >
              <X className="h-3.5 w-3.5" />
            </Button>
          </div>
        </div>
      );
    }

    return null;
  };

  const batchSelectOptions = useMemo(
    () =>
      scanTasks.map((t) => ({
        value: t.id,
        label: t.name,
        mono: true,
        badge: `${t.state} · ${t.found ?? 0}项`,
        badgeTone:
          t.state === '完成'
            ? 'brand'
            : /失败/.test(t.state || '')
              ? 'danger'
              : 'amber',
        searchText: `${t.name} ${(t.services || []).join(' ')} ${t.state}`,
      })),
    [scanTasks],
  );

  return (
    <div className="space-y-4 scan-workspace">
      {confirmPartial && <ModalDialog open title="确认扫描范围" onClose={()=>setConfirmPartial(false)}
        footer={<><Button onClick={()=>setConfirmPartial(false)}>返回配置</Button>
          <Button variant="primary" disabled={!readyRepos.length} onClick={()=>{setConfirmPartial(false);handleScan();}}>仅扫描就绪的 {readyRepos.length} 个服务</Button></>}>
        以下微服务保留勾选，本次跳过
        {issueRepos.map(r=><p key={r.id} className="text-red-700">{r.name} · {validateRepoConfig(getSetting(r.id)).text}</p>)}
      </ModalDialog>}
      {/* Main 3-Step Tabbed Workspace Shell */}
      <div className="bg-white border border-[#d8e3ec] rounded-[11px] shadow-[0_1px_3px_rgba(15,34,52,0.045)] overflow-hidden">
        {/* Top Tab Navigation Bar + Contextual Actions */}
        <div className="flex flex-wrap items-stretch justify-between gap-3 px-4 sm:px-5 bg-[#f7fafc] border-b border-[#dde7ef]">
          <div className="flex items-stretch gap-1 overflow-x-auto" role="tablist">
            {[
              {
                key: 'config',
                step: '1',
                label: '选择服务与版本',
                badge: `就绪 ${readyRepos.length}/${checkedRepos.length}`,
                running: false,
              },
              {
                key: 'tasks',
                step: '2',
                label: '扫描进度与记录',
                badge: runningScanTasks.length
                  ? `运行中 ${runningScanTasks.length}`
                  : String(scanTasks.length),
                running: runningScanTasks.length > 0,
              },
              {
                key: 'results',
                step: '3',
                label: '变更结果与导入',
                badge: `${scanResult.length} 项`,
                running: false,
              },
            ].map((tab) => {
              const isAct = activeTab === tab.key;
              return (
                <button
                  key={tab.key}
                  type="button"
                  role="tab"
                  aria-selected={isAct}
                  onClick={() => changeTab(tab.key)}
                  className={cn(
                    'ui-btn relative inline-flex items-center gap-2 px-3.5 py-3 border-0 bg-transparent text-[13.5px] whitespace-nowrap cursor-pointer transition-colors',
                    isAct
                      ? 'text-[#2563eb] font-semibold'
                      : 'text-[#52687c] font-medium hover:text-[#132a3e]',
                  )}
                >
                  <span
                    className={cn(
                      'w-5 h-5 rounded-full text-[11px] font-bold inline-flex items-center justify-center',
                      isAct
                        ? 'bg-[#2563eb] text-white'
                        : 'bg-[#e2ebf1] text-[#4b6478]',
                    )}
                  >
                    {tab.step}
                  </span>
                  <span>{tab.label}</span>
                  <span
                    className={cn(
                      'px-1.5 py-0.5 rounded-full text-[11px] font-mono tabular-nums leading-none inline-flex items-center gap-1',
                      tab.running
                        ? 'bg-[#e0f2fe] text-[#0369a1] font-semibold'
                        : isAct
                          ? 'bg-[#dff4f0] text-[#005c57] font-semibold'
                          : 'bg-[#e8eff5] text-[#4b6478]',
                    )}
                  >
                    {tab.running ? (
                      <span className="w-1.5 h-1.5 rounded-full bg-[#0284c7] animate-pulse" />
                    ) : null}
                    {tab.badge}
                  </span>
                  {isAct ? (
                    <span className="absolute left-3 right-3 bottom-0 h-[3px] rounded-t bg-[#2563eb]" />
                  ) : null}
                </button>
              );
            })}
          </div>

          {/* Right Contextual Quick Actions (changes cleanly per active tab) */}
          <div className="flex items-center gap-2 py-2 flex-wrap">
            {activeTab === 'config' ? (
              <>
                <Button
                  variant="outline"
                  size="xs"
                  loading={busyKey === 'batchLoadSelected'}
                  disabled={!checkedRepos.length}
                  onClick={handleBatchLoadSelected}
                >
                  {busyKey !== 'batchLoadSelected' ? (
                    <GitCommitHorizontal className="h-3.5 w-3.5 text-[#006e68]" />
                  ) : null}
                  <span>一键读取已选 Commit</span>
                </Button>
                <Button
                  variant="outline"
                  size="xs"
                  className="border-[#006e68]/40 bg-[#eefaf8] text-[#005c57] hover:bg-[#ddf4f0]"
                  disabled={!(repos || []).length}
                  onClick={openBatchConfigModal}
                >
                  <GitBranch className="h-3.5 w-3.5" />
                  <span>批量配置 / 跨分支对比</span>
                </Button>
              </>
            ) : activeTab === 'tasks' ? (
              <>
                {onNavigate ? (
                  <Button
                    variant="outline"
                    size="xs"
                    onClick={() => onNavigate('jobs')}
                  >
                    前往全局任务中心 →
                  </Button>
                ) : null}
                <Button
                  variant="primary"
                  size="xs"
                  onClick={() => changeTab('config')}
                >
                  + 新建扫描
                </Button>
              </>
            ) : (
              <>
                <Button
                  variant="outline"
                  size="xs"
                  disabled={!scanResult.length}
                  onClick={handleSelectOnlyConfirmed}
                >
                  仅勾选「待确认」
                </Button>
                <Button
                  variant="primary"
                  size="xs"
                  disabled={!selectedResults.length}
                  onClick={() => setGenerateRows(selectedResults)}
                >生成接口草稿</Button>
                <Button variant="outline" size="xs" disabled={!selectedResults.length}
                  onClick={() => setImportOpen(true)}
                >
                  <Download className="h-3.5 w-3.5" />
                  <span>
                    {selectedResults.length
                      ? `加入测试用例 (${selectedResults.length})`
                      : '加入测试用例'}
                  </span>
                </Button>
              </>
            )}
          </div>
        </div>

        {/* Cross-Tab Live Progress / Completion Banner */}
        {renderLiveBanner()}

        {/* ============================================================
            TAB 1: 选择服务与版本
        ============================================================ */}
        {activeTab === 'config' ? (
          <div className="p-4 sm:p-5 space-y-3.5">
            {(repos || []).length ? (
              <>
                {/* Search / Project / Status Filter Toolbar */}
                <div className="flex flex-wrap items-center justify-between gap-2.5">
                  <div className="flex items-center gap-2 flex-wrap">
                    <SearchInput
                      size="sm"
                      value={repoSearch}
                      onChange={(e) => setRepoSearch(e.target.value)}
                      placeholder="搜索微服务名 / 路径…"
                      className="w-56"
                    />
                    {projects.length > 0 ? (
                      <Select
                        size="sm"
                        className="w-44"
                        value={repoProject}
                        onChange={setRepoProject}
                        options={[
                          { value: '', label: '全部项目' },
                          ...projects.map((p) => ({ value: p, label: p })),
                        ]}
                      />
                    ) : null}
                    <Segmented
                      size="sm"
                      value={repoView}
                      onChange={setRepoView}
                      options={[
                        { value: 'all', label: `全部 (${repos.length})` },
                        { value: 'checked', label: `已勾选 (${checkedRepos.length})` },
                        { value: 'issue', label: `待补齐 (${issueRepos.length})` },
                      ]}
                    />
                  </div>
                  <div className="flex items-center gap-1.5">
                    <Button size="xs" disabled={!!busyKey} onClick={()=>{
                      requests.current.clear();
                      setScanSettings({});
                      setScanLists({});
                      updateBranchesMap({});
                      setExpandedRepos(new Set());
                      try { localStorage.removeItem(storageKey); } catch { /* 临时会话 */ }
                    }}>清空版本配置</Button>
                    <Button
                      variant="outline"
                      size="xs"
                      onClick={() => handleSelectFilteredRepos(true)}
                    >
                      全选当前
                    </Button>
                    <Button
                      variant="outline"
                      size="xs"
                      onClick={() => handleSelectFilteredRepos(false)}
                    >
                      清空勾选
                    </Button>
                  </div>
                </div>

                {/* Compact / Expandable Microservice Rows */}
                <div className="space-y-2.5">
                  {filteredRepos.length ? (
                    filteredRepos.map((x) => {
                      const cfg = getSetting(x.id);
                      const list = scanLists[x.id];
                      const branchItems = branchesMap[x.id] || [];
                      const loadingCommits =
                        busyKey === `loadCommits:${x.id}` ||
                        busyKey === `loadBranches:${x.id}`;
                      const v = validateRepoConfig(cfg);
                      const isExpanded = expandedRepos.has(x.id);
                      const mode = cfg.mode || (list ? 'branch' : 'manual');

                      // Performance: build Select options and format commit dates ONLY for expanded cards
                      let branchOptions = EMPTY_ARRAY;
                      let crossBranchOptions = EMPTY_ARRAY;

                      if (isExpanded) {
                        branchOptions = [
                          {
                            value: '',
                            label: '当前 HEAD（默认）',
                            searchText: 'HEAD 默认 当前',
                          },
                          ...branchItems.map((b) => ({
                            value: b.ref,
                            label: b.displayName || b.ref,
                            mono: true,
                            group: b.type === 'tag' ? '标签' : '分支',
                            badge: b.current ? '当前' : undefined,
                            badgeTone: b.current ? 'brand' : undefined,
                            description: b.commitId ? shortRef(b.commitId) : undefined,
                            searchText: `${b.ref} ${b.fullRef || ''} ${b.commitId || ''} ${b.type === 'tag' ? 'tag 标签' : 'branch 分支'}`,
                          })),
                        ];

                        crossBranchOptions = branchItems.map((b) => ({
                          value: b.ref,
                          label: `${b.displayName || b.ref}${b.commitId ? ` (${shortRef(b.commitId)})` : ''}`,
                          mono: true,
                          group: b.type === 'tag' ? '标签' : '分支',
                          badge: b.current ? '当前' : undefined,
                          badgeTone: b.current ? 'brand' : undefined,
                          searchText: `${b.ref} ${b.fullRef || ''} ${b.commitId || ''}`,
                        }));

                      }

                      return (
                        <div
                          key={x.id}
                          className={cn(
                            'rounded-[9px] border transition-colors',
                            cfg.checked
                              ? v.ok
                                ? 'border-[#96d6cd] bg-[#fbfefe]'
                                : 'border-[#f4dca0] bg-[#fffdf7]'
                              : 'border-[#e2ebf1] bg-white hover:border-[#bfd0dd]',
                          )}
                        >
                          {/* Compact Header Line */}
                          <div className="px-3.5 py-2.5 flex flex-wrap items-center justify-between gap-2.5">
                            <div className="flex items-center gap-2 min-w-0 flex-1 flex-wrap">
                              <Checkbox
                                id={`scan-check-${x.id}`}
                                className={'scan-check ' + selectionStyle}
                                aria-label={`选择微服务 ${x.name}`}
                                checked={Boolean(cfg.checked)}
                                onCheckedChange={(checked) => {
                                  updateSetting(x.id, { checked: Boolean(checked) });
                                  if (checked) {
                                if (!isExpanded) toggleExpandRepo(x.id);
                                  }
                                }}
                              />
                              <button
                                type="button"
                                onClick={() => toggleExpandRepo(x.id)}
                                className="ui-btn inline-flex items-center gap-1 bg-transparent border-0 p-0 text-left text-[14px] font-semibold text-[#132a3e] hover:text-[#006e68] cursor-pointer"
                              >
                                <ChevronRight
                                  className={cn(
                                    'h-4 w-4 text-[#647b8f] transition-transform',
                                    isExpanded && 'rotate-90',
                                  )}
                                />
                                <span>{x.name}</span>
                              </button>
                              {x.project ? (
                                <span className="px-1.5 py-0.5 rounded text-[11px] bg-[#eef4f7] text-[#4b6478]">
                                  {x.project}
                                </span>
                              ) : null}
                              {renderDbHealthPill(x)}
                              {mode === 'cross' ? (
                                <span className="px-1.5 py-0.5 rounded text-[11px] bg-[#eff6ff] text-[#1d4ed8] border border-[#bfdbfe]">
                                  跨分支对比
                                </span>
                              ) : mode === 'manual' && (cfg.before || cfg.after) ? (
                                <span className="px-1.5 py-0.5 rounded text-[11px] bg-[#f3e8ff] text-[#6b21a8] border border-[#e9d5ff]">
                                  手填 Ref/SHA
                                </span>
                              ) : null}
                              {!isExpanded ? (
                                cfg.before || cfg.after ? (
                              <span className="basis-full pl-8 text-xs text-slate-500 break-all">
                                {mode==='cross'?cfg.baseRef+' → '+cfg.targetRef:mode==='branch'?cfg.ref || 'HEAD':'手动版本'}　
                                <code>{shortRef(cfg.before)||'—'} → {shortRef(cfg.after)||'—'}</code>
                              </span>
                                ) : (
                                  <span className="text-xs text-[#8ba0b2]">
                                    未配置版本
                                  </span>
                                )
                              ) : null}
                            </div>

                            <div className="flex items-center gap-2 shrink-0 flex-wrap">
                              {cfg.checked ? (
                                <span
                                  className={cn(
                                    'px-2 py-0.5 rounded-full border text-[11px] font-medium',
                                    v.cls,
                                  )}
                                >
                                  {v.text}
                                </span>
                              ) : null}
                              <Button
                                variant="outline"
                                size="xs"
                                loading={loadingCommits}
                                onClick={() => handleLoadCommits(x)}
                              >
                                {!loadingCommits ? (
                                  <RefreshCw className="h-3 w-3 text-[#006e68]" />
                                ) : null}
                                <span>{list ? '刷新 Commit' : '读取 Commit'}</span>
                              </Button>
                              <Button
                                variant="ghost"
                                size="xs"
                                onClick={() => toggleExpandRepo(x.id)}
                              >
                                {isExpanded ? '收起' : '配置版本'}
                              </Button>
                            </div>
                          </div>

                          {/* Expanded Version Config Body */}
                          {isExpanded ? (
                            <div
                              id={`commit-${x.id}`}
                              className="px-3.5 pb-3.5 pt-2.5 border-t border-[#ebf1f5] bg-[#f9fbfd] rounded-b-[9px] space-y-2.5"
                            >
                              <div className="flex flex-wrap items-center justify-between gap-2">
                                <Segmented
                                  size="sm"
                                  value={mode}
                                  onChange={(nextMode) =>
                                    handleSwitchMode(x, nextMode)
                                  }
                                  options={[
                                    { value: 'branch', label: '同分支历史' },
                                    { value: 'cross', label: '跨分支 / 标签对比' },
                                    { value: 'manual', label: '手填 SHA / Ref' },
                                  ]}
                                />
                                {x.path ? (
                                  <span
                                    className="text-[11.5px] text-[#647b8f] font-mono truncate max-w-[440px]"
                                    title={x.path}
                                  >
                                    {x.path}
                                  </span>
                                ) : null}
                              </div>

                              {mode === 'branch' ? (
                                list ? (
                                  <>
                              <div className="max-w-md">
                                        <FormField
                                          label="分支 / 标签"
                                          htmlFor={`branch-${x.id}`}
                                        >
                                          <RefPicker
                                            id={`branch-${x.id}`}
                                            value={cfg.ref || ''}
                                            disabled={loadingCommits}
                                            options={branchOptions}
                                            searchable
                                            searchPlaceholder="搜索分支或标签…"
                                            placeholder="当前 HEAD（默认）"
                                            onChange={(val) =>
                                              handleChangeRef(x, val)
                                            }
                                          />
                                        </FormField>
                                      </div>
                              <CommitRange formatTime={formatCommitTime} list={list} cfg={cfg} swap={()=>handleSwapCommits(x.id)}
                                update={patch=>updateSetting(x.id,patch)} />
                                    {cfg.beforeLocked ? (
                                      <div className="text-[11.5px] text-[#006e68]">
                                        已锁定你手动选择的改造前基线，切换「改造后 Commit」时不会静默覆盖。
                                      </div>
                                    ) : null}
                                  </>
                                ) : (
                                  <div className="py-3.5 px-3.5 rounded-[8px] border border-dashed border-[#cfdce6] bg-white flex flex-wrap items-center justify-between gap-2 text-xs text-[#52687c]">
                                    <span>
                                      尚未读取该仓库的分支与提交历史（只读快照，不切换本地分支）。
                                    </span>
                                    <Button
                                      variant="primary"
                                      size="xs"
                                      loading={loadingCommits}
                                      onClick={() => handleLoadCommits(x)}
                                    >
                                      立即读取 Commit
                                    </Button>
                                  </div>
                                )
                              ) : mode === 'cross' ? (
                                branchItems.length > 0 ? (
                                  <>
                                    <div className="grid grid-cols-1 md:grid-cols-11 gap-2.5 items-end">
                                      <div className="md:col-span-5">
                                        <FormField
                                          label="改造前分支 / 标签（Oracle 基准）"
                                          htmlFor={`cross-base-${x.id}`}
                                        >
                                          <RefPicker
                                            id={`cross-base-${x.id}`}
                                            value={cfg.baseRef || ''}
                                            options={crossBranchOptions}
                                            searchable
                                            searchPlaceholder="搜索基准分支或标签…"
                                            placeholder="选择改造前分支或标签"
                                            onChange={(val) => {
                                              const b = branchItems.find(
                                                (item) => item.ref === val,
                                              );
                                              updateSetting(x.id, {
                                                baseRef: val,
                                                before: b?.commitId || val,
                                              });
                                            }}
                                          />
                                        </FormField>
                                      </div>
                                      <div className="md:col-span-1 flex justify-center">
                                        <Button
                                          variant="outline"
                                          size="icon"
                                          className="h-9 w-9"
                                          title="互换对比方向"
                                          aria-label="互换对比方向"
                                          onClick={() => handleSwapCommits(x.id)}
                                        >
                                          <ArrowLeftRight className="h-3.5 w-3.5" />
                                        </Button>
                                      </div>
                                      <div className="md:col-span-5">
                                        <FormField
                                          label="改造后分支 / 标签（GaussDB 目标）"
                                          htmlFor={`cross-target-${x.id}`}
                                        >
                                          <RefPicker
                                            id={`cross-target-${x.id}`}
                                            value={cfg.targetRef || ''}
                                            options={crossBranchOptions}
                                            searchable
                                            searchPlaceholder="搜索目标分支或标签…"
                                            placeholder="选择改造后分支或标签"
                                            onChange={(val) => {
                                              const b = branchItems.find(
                                                (item) => item.ref === val,
                                              );
                                              updateSetting(x.id, {
                                                targetRef: val,
                                                after: b?.commitId || val,
                                              });
                                            }}
                                          />
                                        </FormField>
                                      </div>
                                    </div>
                                    <div className="text-[11.5px] font-mono text-[#52687c]">
                                      实际快照：
                                      <strong className="text-[#92400e]">
                                        {shortRef(cfg.before) || '—'}
                                      </strong>
                                      {cfg.baseRef ? ` (${cfg.baseRef})` : ''} →{' '}
                                      <strong className="text-[#006e68]">
                                        {shortRef(cfg.after) || '—'}
                                      </strong>
                                      {cfg.targetRef ? ` (${cfg.targetRef})` : ''}
                                    </div>
                                  </>
                                ) : (
                                  <div className="py-3.5 px-3.5 rounded-[8px] border border-dashed border-[#cfdce6] bg-white flex flex-wrap items-center justify-between gap-2 text-xs text-[#52687c]">
                                    <span>
                                      请先拉取该仓库的分支与标签列表以启用跨分支对比。
                                    </span>
                                    <Button
                                      variant="primary"
                                      size="xs"
                                      loading={loadingCommits}
                                      onClick={() => handleSwitchMode(x, 'cross')}
                                    >
                                      读取分支列表
                                    </Button>
                                  </div>
                                )
                              ) : (
                                <>
                                  <div className="grid grid-cols-1 md:grid-cols-11 gap-2.5 items-end">
                                    <div className="md:col-span-5">
                                      <FormField
                                        label="改造前版本（Commit SHA / 分支名 / Tag / HEAD~1）"
                                        htmlFor={`before-${x.id}`}
                                      >
                                        <Input
                                          id={`before-${x.id}`}
                                          mono
                                          allowClear
                                          placeholder="如 7a2c91f8 或 main 或 HEAD~1"
                                          value={cfg.before}
                                          onChange={(e) =>
                                            updateSetting(x.id, {
                                              before: e.target.value,
                                              beforeLocked: true,
                                            })
                                          }
                                        />
                                      </FormField>
                                    </div>
                                    <div className="md:col-span-1 flex justify-center">
                                      <Button
                                        variant="outline"
                                        size="icon"
                                        className="h-9 w-9"
                                        title="交换前后版本"
                                        aria-label="交换前后版本"
                                        onClick={() => handleSwapCommits(x.id)}
                                      >
                                        <ArrowLeftRight className="h-3.5 w-3.5" />
                                      </Button>
                                    </div>
                                    <div className="md:col-span-5">
                                      <FormField
                                        label="改造后版本（Commit SHA / 分支名 / Tag / HEAD）"
                                        htmlFor={`after-${x.id}`}
                                      >
                                        <Input
                                          id={`after-${x.id}`}
                                          mono
                                          allowClear
                                          placeholder="如 d4e8120b 或 feat/gaussdb-migration"
                                          value={cfg.after}
                                          onChange={(e) =>
                                            updateSetting(x.id, {
                                              after: e.target.value,
                                            })
                                          }
                                        />
                                      </FormField>
                                    </div>
                                  </div>
                                  <div className="text-[11.5px] text-[#52687c]">
                                    {list
                                      ? '已保留缓存的提交历史，可随时切回「同分支历史」无需重拉；'
                                      : ''}
                                    后端将自动解析分支名、标签与相对引用（如{' '}
                                    <code>HEAD~1</code>）为精确 Commit SHA。
                                  </div>
                                </>
                              )}
                            </div>
                          ) : null}
                        </div>
                      );
                    })
                  ) : (
                    <div className="py-8 px-4 rounded-[8px] border border-dashed border-[#cfdce6] bg-[#fafcfd] text-center text-xs text-[#647b8f]">
                      当前筛选条件下没有匹配的微服务。
                    </div>
                  )}
                </div>

                {/* Bottom Compact Launch Bar */}
                <div className="mt-4 p-3.5 rounded-[9px] border border-[#d5e4ec] bg-[#f5f9fb] flex flex-wrap items-center justify-between gap-3">
                  <div className="flex items-center gap-3 min-w-0">
                    <Switch
                      id="deep"
                      checked={scanDeep}
                      onCheckedChange={setScanDeep}
                    />
                    <label
                      htmlFor="deep"
                      className="m-0 cursor-pointer select-none"
                    >
                      <div className="flex items-center gap-1.5 flex-wrap">
                        <span className="text-[13px] font-semibold text-[#132a3e]">
                          深度分析接口调用链
                        </span>
                        <span className="text-[11px] px-1.5 py-0.5 rounded bg-[#e6f7f5] text-[#005c57] font-medium">
                          JavaParser
                        </span>
                      </div>
                      <div className="text-xs text-[#546b7e]">
                        追踪 Controller → Service → Mapper 路径（默认仅扫描 SQL）
                      </div>
                    </label>
                  </div>

                  <div className="flex items-center gap-3 flex-wrap">
                    <span className="text-xs">
                      {!checkedRepos.length ? (
                        <span className="text-[#647b8f]">
                          请至少勾选 1 个微服务
                        </span>
                      ) : issueRepos.length > 0 ? (
                        <span className="text-[#b45309] font-medium">
                          还有 {issueRepos.length} 个已选服务待补齐版本
                        </span>
                      ) : (
                        <span className="text-[#0b6b5c] font-medium">
                          ✓ 已选 {checkedRepos.length} 个服务均已就绪
                        </span>
                      )}
                    </span>
                    <Button
                      variant="primary"
                      size="md"
                      loading={busyKey === 'scan'}
                    disabled={!readyRepos.length || batchLoading || Boolean(busyKey)}
                    onClick={()=>issueRepos.length?setConfirmPartial(true):handleScan()}
                    >
                      {busyKey !== 'scan' ? (
                        <ScanSearch className="h-4 w-4" />
                      ) : null}
                      <span>
                        {checkedRepos.length
                          ? `开始扫描所选微服务 (${checkedRepos.length})`
                          : '开始扫描所选微服务'}
                      </span>
                    </Button>
                  </div>
                </div>
              </>
            ) : (
              <div className="py-10 px-4 rounded-[8px] border border-dashed border-[#cfdce6] bg-[#f8fbfd] text-center space-y-2.5">
                <div className="w-10 h-10 rounded-full bg-[#e6f7f5] text-[#006e68] mx-auto flex items-center justify-center">
                  <FolderGit2 className="h-5 w-5" />
                </div>
                <p className="m-0 text-sm font-semibold text-[#1e3a4f]">
                  尚未添加任何微服务仓库
                </p>
                <p className="m-0 text-xs text-[#647b8f]">
                  请先前往「项目与微服务」发现或手动添加本地 Git 仓库，再进行变更扫描。
                </p>
                {onNavigate ? (
                  <div>
                    <Button
                      variant="primary"
                      size="sm"
                      onClick={() => onNavigate('repos')}
                    >
                      前往项目与微服务
                    </Button>
                  </div>
                ) : null}
              </div>
            )}
          </div>
        ) : null}

        {/* ============================================================
            TAB 2: 扫描进度与记录
        ============================================================ */}
        {activeTab === 'tasks' ? (
          <div className="p-4 sm:p-5 space-y-3.5">
            <div className="flex flex-wrap items-center justify-between gap-2">
              <Segmented
                size="sm"
                value={taskFilter}
                onChange={setTaskFilter}
                options={[
                  { value: 'all', label: `全部 (${scanTasks.length})` },
                  {
                    value: 'running',
                    label: `运行中 (${runningScanTasks.length})`,
                  },
                  {
                    value: 'done',
                    label: `已完成 (${taskCounts.done})`,
                  },
                  {
                    value: 'stopped',
                    label: `已中止/失败 (${taskCounts.stopped})`,
                  },
                ]}
              />
              {onBatchDelete && <Cleanup tasks={scanTasks} remove={onBatchDelete}/>}
            </div>

            {filteredTasks.length ? (
              <div className="space-y-2.5">
                {filteredTasks.map((t, index) => {
                  const running = isActiveTask(t);
                  const isCurrent = t.id === activeScanTaskId;
                  const isIndeterminate = running && !t.total;
                  const pct = isIndeterminate
                    ? 40
                    : t.total
                      ? Math.min(
                          100,
                          Math.max(
                            0,
                            Math.round(((t.count || 0) / t.total) * 100),
                          ),
                        )
                      : t.state === '完成'
                        ? 100
                        : 0;
                  const barColor = /失败/.test(t.state || '')
                    ? '#dc2626'
                    : /取消|中断|中止|停止/.test(t.state || '')
                      ? '#d97706'
                      : running
                        ? '#0284c7'
                        : '#0d9488';
                  const servicesList = Array.isArray(t.services)
                    ? t.services.filter(Boolean)
                    : [];

                  return (
                  <React.Fragment key={t.id}>
                  {(!index || isActiveTask(filteredTasks[index-1])!==running) &&
                    <h3 className="bg-blue-50 rounded px-3 py-2 text-sm text-blue-800">{running?'正在扫描':'历史记录'}</h3>}
                  <div
                      className={cn(
                        'rounded-[9px] border p-3.5 transition-colors',
                        isCurrent
                          ? 'border-[#006e68] bg-[#f3fbfa] ring-1 ring-[#006e68]/15'
                          : running
                            ? 'border-[#7dd3fc] bg-[#f7fcff]'
                            : /失败/.test(t.state || '')
                              ? 'border-[#f5c6c4] bg-[#fffafa]'
                              : 'border-[#e2ebf1] bg-[#fbfdfe]',
                      )}
                    >
                      <div className="flex flex-wrap items-center justify-between gap-2 mb-2">
                        <div className="flex items-center gap-2 flex-wrap min-w-0">
                          <span className="text-[14px] font-semibold text-[#132a3e] break-words">
                            {t.name}
                          </span>
                          <Badge text={t.state} />
                          {isCurrent ? (
                            <span className="px-2 py-0.5 rounded-full text-[11px] bg-[#006e68] text-white font-medium">
                              当前结果批次
                            </span>
                          ) : null}
                          {t.deep ? (
                            <span className="px-1.5 py-0.5 rounded text-[11px] bg-[#eff6ff] text-[#1d4ed8] border border-[#bfdbfe]">
                              深度接口分析
                            </span>
                          ) : null}
                        </div>
                        <span className="text-xs text-[#52687c] font-mono tabular-nums shrink-0">
                          {servicesList.length ? (
                            <>服务：{servicesList.join('、')} · </>
                          ) : null}
                          最近进度 {t.updated}
                          {running && (t.startedEpoch || t.epoch) ? (
                            <>
                              {' · 已用 '}
                              <strong className="text-[#0369a1]">
                                <ElapsedTimer
                                  epoch={t.startedEpoch || t.epoch}
                                  active={running}
                                />
                              </strong>
                            </>
                          ) : null}
                        </span>
                      </div>
                    <ServiceProgress task={t} busy={!!busyKey} retry={items=>runAction('retryScan',async()=>{
                      if(items.some(i=>!repos.some(repo=>repo.id===i.id))) throw new Error('微服务已移除，请重新选择仓库');
                      await onLaunch({type:'扫描',repos:items.map(({id,before,after})=>({id,before,after})),deep:t.deep},{stayOnScan:true});
                      setTaskFilter('all');
                    })}/>
                      <div className="flex items-center gap-3 my-2">
                        <div className="flex-1 h-2 rounded-full bg-[#e4edf3] overflow-hidden">
                          <div
                            className={cn(
                              'h-full rounded-full transition-all duration-300',
                              isIndeterminate && 'animate-pulse',
                            )}
                            style={{ width: `${pct}%`, backgroundColor: barColor }}
                          />
                        </div>
                        <span className="text-xs font-mono text-[#4b6478] tabular-nums shrink-0">
                          {t.count ?? 0} / {t.total || '—'} 文件 · 识别{' '}
                          {t.found ?? 0} 项 ({isIndeterminate ? '…' : `${pct}%`})
                        </span>
                      </div>

                      {t.error ? (
                        <div className="mb-2.5 px-3 py-2 rounded-[6px] bg-[#fef2f2] border border-[#fecaca] text-xs text-[#b91c1c] break-words">
                          {t.error}
                        </div>
                      ) : t.current ? (
                        <div className="mb-2.5 text-xs font-mono text-[#52687c] truncate">
                          {t.current}
                        </div>
                      ) : null}

                      <div className="flex flex-wrap items-center justify-between gap-2 pt-2 border-t border-[#e6eff5]">
                        <div className="flex items-center gap-1.5 flex-wrap">
                          <Button
                            variant="outline"
                            size="xs"
                            loading={busyKey === `logs:${t.id}`}
                            onClick={() => onJobLogs(t.id)}
                          >
                            {busyKey !== `logs:${t.id}` ? (
                              <FileText className="h-3.5 w-3.5" />
                            ) : null}
                            <span>查看日志</span>
                          </Button>
                          {!running && t.state !== '完成' ? (
                            <Button
                              variant="outline"
                              size="xs"
                              className="border-[#006e68]/40 text-[#005c57] hover:bg-[#eefaf8]"
                              loading={busyKey === `resume:${t.id}`}
                              onClick={() => onJobResume(t.id)}
                            >
                              {busyKey !== `resume:${t.id}` ? (
                                <Play className="h-3.5 w-3.5" />
                              ) : null}
                              <span>继续任务（断点续扫）</span>
                            </Button>
                          ) : null}
                        </div>

                        <div className="flex items-center gap-1.5 flex-wrap">
                          {running ? (
                            <Button
                              variant="danger-outline"
                              size="xs"
                              loading={busyKey === `stop:${t.id}`}
                              disabled={t.state === '取消中'}
                              onClick={() => onJobStop(t.id)}
                            >
                              {busyKey !== `stop:${t.id}` ? (
                                <Square className="h-3.5 w-3.5" />
                              ) : null}
                              <span>
                                {t.state === '取消中' ? '取消中…' : '取消任务'}
                              </span>
                            </Button>
                          ) : (
                            <Button
                              variant="ghost"
                              size="xs"
                              className="text-[#b91c1c] hover:text-[#991b1b] hover:bg-[#fef2f2]"
                              loading={busyKey === `deleteTask:${t.id}`}
                              onClick={() => {
                                autoLoadedInitialRef.current = true;
                                initialLoadSeqRef.current += 1;
                                onJobDelete(t.id);
                              }}
                            >
                              {busyKey !== `deleteTask:${t.id}` ? (
                                <Trash2 className="h-3.5 w-3.5" />
                              ) : null}
                              <span>删除任务</span>
                            </Button>
                          )}
                          <Button
                            variant="primary"
                            size="xs"
                            loading={busyKey === `results:${t.id}`}
                            onClick={() => {
                              autoLoadedInitialRef.current = true;
                              initialLoadSeqRef.current += 1;
                              onJobResults(t.id);
                            }}
                          >
                            <span>查看扫描结果</span>
                            <ArrowRight className="h-3.5 w-3.5" />
                          </Button>
                        </div>
                      </div>
                    </div>
                  </React.Fragment>
                  );
                })}
              </div>
            ) : (
              <div className="py-10 px-4 rounded-[8px] border border-dashed border-[#cfdce6] bg-[#fafcfd] text-center space-y-2">
                <p className="m-0 text-xs text-[#647b8f]">
                  {scanTasks.length
                    ? '当前筛选条件下没有扫描记录。'
                    : '暂无扫描任务，请先前往「① 选择服务与版本」发起扫描。'}
                </p>
                {!scanTasks.length ? (
                  <Button
                    variant="primary"
                    size="xs"
                    onClick={() => changeTab('config')}
                  >
                    前往配置并扫描
                  </Button>
                ) : null}
              </div>
            )}
          </div>
        ) : null}

        {/* ============================================================
            TAB 3: 变更结果与导入（来源批次下拉 + SQL/文件二合一子视图）
        ============================================================ */}
        {activeTab === 'results' ? (
          <div className="p-4 sm:p-5 space-y-3.5">
            {lastImport.length>0 && <div role="status" className="flex items-center gap-3 bg-teal-50 text-teal-800 rounded-lg px-4 py-2 text-sm">
              已成功导入 {lastImport.length} 条用例
              <Button size="xs" onClick={()=>onShowImported(lastImport)}>查看本次用例</Button>
              <Button size="xs" variant="ghost" onClick={()=>setLastImport([])}>关闭</Button>
            </div>}
            <div className="px-3.5 py-2.5 rounded-[8px] border border-[#dce6ee] bg-[#f7fafc] flex flex-wrap items-center justify-between gap-2.5">
              <div className="flex items-center gap-2.5 flex-wrap flex-1 min-w-[260px]">
                <span className="text-xs font-semibold text-[#3b556a] shrink-0">
                  来源扫描批次：
                </span>
                <div className="w-[min(360px,100%)]">
                  <Select
                    size="sm"
                    value={activeScanTaskId || ''}
                    disabled={!scanTasks.length || busyKey.startsWith('results:')}
                    options={batchSelectOptions}
                    searchable
                    searchPlaceholder="搜索扫描任务…"
                    placeholder={
                      scanTasks.length ? '请选择要查看的扫描批次' : '暂无扫描批次'
                    }
                    onChange={(nextId) => {
                      if (nextId) {
                        autoLoadedInitialRef.current = true;
                        initialLoadSeqRef.current += 1;
                        onJobResults(nextId, { stayInTab: true });
                      }
                    }}
                  />
                </div>
                {activeTask && Array.isArray(activeTask.services) && activeTask.services.length ? (
                  <span className="text-xs text-[#52687c]">
                    覆盖服务：
                    <strong className="text-[#132a3e]">
                      {activeTask.services.join('、')}
                    </strong>
                  </span>
                ) : null}
              </div>

              <div className="flex items-center gap-1.5 shrink-0">
                {activeTask ? (
                  <Button
                    variant="outline"
                    size="xs"
                    loading={busyKey === `logs:${activeTask.id}`}
                    onClick={() => onJobLogs(activeTask.id)}
                  >
                    <FileText className="h-3.5 w-3.5" />
                    <span>查看本次日志</span>
                  </Button>
                ) : null}
                <Button
                  variant="outline"
                  size="xs"
                  onClick={() => changeTab('config')}
                >
                  重新扫描
                </Button>
              </div>
            </div>

            {/* Sub-view Switcher: SQL Changes vs All Changed Files */}
            <div className="flex flex-wrap items-center justify-between gap-2">
              <Segmented
                size="sm"
                value={resultsSubView}
                onChange={setResultsSubView}
                options={[
                  { value: 'sql', label: `SQL 变更项 (${scanResult.length})` },
                  { value: 'files', label: `全部变更文件 (${scanChanges.length})` },
                  { value: 'api', label: '关联接口' },
                ]}
              />
              <span className="text-xs font-mono text-[#52687c] tabular-nums">
                {resultsSubView === 'sql'
                  ? `待确认 ${resultStatusCounts.confirmed} · 待人工 ${resultStatusCounts.nonConfirmed} · 已勾选 ${selectedResults.length} · 筛选外 ${hiddenCount}`
                : resultsSubView === 'api' ? '按微服务、请求方式及路径汇总'
                  : `共 ${fileCounts.all} 个文件 · 修改 ${fileCounts.mod} · 新增 ${fileCounts.add} · 删除 ${fileCounts.del}${fileCounts.error ? ` · 异常 ${fileCounts.error}` : ''}`}
              </span>
            </div>

            {resultsSubView === 'api' ? <EndpointList rows={scanResult} deep={activeTask?.deep}
              locate={x=>{
                setResultsSubView('sql');setResSearch(x.name);setResService(x.service||'');
                setResStatus('all');setChangeFilter('全部');setResPage(0);setFolded(new Set());setInlineId(x.id);
              }} generate={items=>setGenerateRows(items.filter(x=>changeKind(x)!=='删除'))}/>
            : resultsSubView === 'sql' ? (
              <>
                {/* SQL Filter Toolbar */}
                <div className="flex flex-wrap items-center justify-between gap-2">
                  <div className="flex items-center gap-2 flex-wrap">
                    <SearchInput
                      size="sm"
                      value={resSearch}
                      onChange={(e) => setResSearch(e.target.value)}
                      placeholder="搜索 SQL ID / 路径 / 告警…"
                      className="w-56"
                    />
                    {resultServices.length > 1 || Boolean(resService) ? (
                      <Select
                        size="sm"
                        className="w-44"
                        value={resService}
                        onChange={setResService}
                        options={[
                          {
                            value: '',
                            label: `全部微服务 (${resultServices.length})`,
                          },
                          ...resultServices.map((s) => ({ value: s, label: s })),
                        ]}
                      />
                    ) : null}
                    <Segmented
                      size="sm"
                      value={resStatus}
                      onChange={setResStatus}
                      options={[
                        { value: 'all', label: `全部 (${scanResult.length})` },
                        {
                          value: '待确认',
                          label: `待确认 (${resultStatusCounts.confirmed})`,
                        },
                        {
                          value: '待人工处理',
                          label: `待人工 (${resultStatusCounts.manual})`,
                        },
                      ]}
                    />
                  </div>
                  <span className="text-xs font-mono text-[#647b8f] tabular-nums">
                    显示 {filteredResults.length} / {scanResult.length} 条
                  </span>
                </div>

                <div className="flex items-center gap-2 flex-wrap">
                  <Segmented value={groupMode} size="sm" onChange={setGroupMode} options={[{value:'mapper',label:'按 Mapper 分组'},{value:'flat',label:'平铺列表'}]}/>
                  <Segmented value={changeFilter} size="sm" onChange={setChangeFilter}
                    options={['全部','新增','修改','删除'].map(value=>({label:value,value}))}/>
                  <Button size="xs" onClick={()=>setCheckedIds(new Set())}>清空选择</Button>
                </div>
                <div className="table-wrap">
                  <table>
                    <thead>
                      <tr>
                        <th className="w-10">
                          <Checkbox
                            className={selectionStyle} aria-label="全选当前筛选变更"
                            checked={
                              allFilteredChecked
                                ? true
                                : someFilteredChecked
                                  ? 'indeterminate'
                                  : false
                            }
                        disabled={!selectable.length}
                            onCheckedChange={(on) =>
                              toggleSelectFilteredResults(Boolean(on))
                            }
                          />
                        </th>
                        <th>SQL 标识 / 文件定位</th>
                        <th>类型与接口链</th>
                        <th>状态</th>
                        <th className="text-right">操作</th>
                      </tr>
                    </thead>
                    <tbody>
                      {pagedResults.length ? (
                        pagedResults.map((x, idx) => {
                          const globalIdx = resPage * resPageSize + idx;
                          const isChecked = checkedIds.has(x.id);
                          const sqlType = inferSqlType(x);
                          const warningText = String(x.warning || '').trim();
                          const endpoints = Array.isArray(x.endpoints)
                            ? x.endpoints
                            : EMPTY_ARRAY;
                          const hasInclude = hasRealIncludeTag(x);
                          const importedSameId = Boolean(
                            x.id && existingCaseIds.has(x.id),
                          );
                          const inLibrary =
                            importedSameId ||
                            existingCaseNames.has(
                              `${x.service || ''}::${x.name || ''}`,
                            );

                        const key = groupKey(x);
                        const grouped = groupMode==='mapper';
                        return <React.Fragment key={x.id || globalIdx}>
                          {grouped && (!idx || groupKey(pagedResults[idx-1])!==key) &&
                            <GroupTitle title={ (x.service||'')+' · '+(x.path||'未标注文件') } folded={folded.has(key)} toggle={()=>toggleGroup(key)}/>}
                          {(!grouped || !folded.has(key)) && <>
                            <tr
                              key={x.id || globalIdx}
                              className={isChecked ? 'bg-[#f4fbfa]/70' : ''}
                            >
                              <td className="align-top pt-3">
                                <Checkbox
                                  className={'case-check ' + selectionStyle}
                                  aria-label={`选择 ${x.name || globalIdx + 1}`}
                              disabled={changeKind(x)==='删除'}
                                  checked={isChecked}
                                  onCheckedChange={(on) =>
                                    toggleSingleResult(x.id, Boolean(on))
                                  }
                                />
                              </td>
                              <td className="align-top max-w-none">
                                <div className="flex items-center gap-1.5 flex-wrap">
                              <span className={changeKind(x)==='删除'?'text-red-700':changeKind(x)==='新增'?'text-teal-700':'text-blue-700'}>{changeKind(x)}</span>
                                  <span className="font-semibold text-[#132a3e] break-all">
                                    {x.name}
                                  </span>
                                  {hasInclude ? (
                                    <span className="px-1.5 py-0.5 rounded text-[10.5px] font-mono bg-[#eef4f7] text-[#3b556a]">
                                      含 &lt;include&gt;
                                    </span>
                                  ) : null}
                                  {importedSameId ? (
                                    <span className="px-1.5 py-0.5 rounded text-[10.5px] bg-[#e6f7f2] text-[#0b6b5c] border border-[#b7e6da]">
                                      已导入
                                    </span>
                                  ) : inLibrary ? (
                                    <span className="px-1.5 py-0.5 rounded text-[10.5px] bg-[#e0f2fe] text-[#0369a1] border border-[#bae6fd]">
                                      用例库已有同名
                                    </span>
                                  ) : null}
                                </div>
                                {!grouped && <div className="mt-1 flex items-center gap-1.5 flex-wrap text-xs text-[#647b8f]">
                                  {x.service ? (
                                    <span className="px-1.5 py-0.5 rounded bg-[#f1f5f9] text-[#1e3a4f] font-medium">
                                      {x.service}
                                    </span>
                                  ) : null}
                                  {x.path ? (
                                    <span className="font-mono text-[11.5px] break-all">
                                      {x.path}
                                    </span>
                                  ) : null}
                                </div>}
                                {warningText ? (
                                  <div className="mt-1.5 inline-flex items-start gap-1.5 px-2 py-1 rounded-[6px] border border-[#fde68a] bg-[#fffbeb] text-[11.5px] text-[#92400e]">
                                    <AlertTriangle className="h-3.5 w-3.5 shrink-0 mt-0.5 text-[#d97706]" />
                                    <span>{warningText}</span>
                                  </div>
                                ) : null}
                              </td>
                              <td className="align-top whitespace-nowrap">
                                <div className="flex flex-col items-start gap-1.5">
                                  <span
                                    className={cn(
                                      'px-2 py-0.5 rounded border text-[11px] font-mono font-semibold',
                                      SQL_TYPE_BADGE[sqlType] ||
                                        SQL_TYPE_BADGE.SQL,
                                    )}
                                  >
                                    {sqlType}
                                  </span>
                                  {endpoints.length > 0 ? (
                                    <button
                                      type="button"
                                      onClick={() =>
                                        openDiffModalAt(globalIdx, 'endpoints')
                                      }
                                      className="ui-btn inline-flex items-center gap-1 px-1.5 py-0.5 rounded border border-[#bfdbfe] bg-[#eff6ff] hover:bg-[#dbeafe] text-[11px] font-medium text-[#1d4ed8] cursor-pointer"
                                    >
                                      <Link2 className="h-3 w-3" />
                                      <span>{endpoints.length} 个接口调用链</span>
                                    </button>
                                  ) : (
                                    <span className="text-[11px] text-[#9cb0c0]">
                                      无接口链
                                    </span>
                                  )}
                                </div>
                              </td>
                              <td className="align-top whitespace-nowrap">
                                <Badge text={x.status} />
                              </td>
                              <td className="align-top cell-actions text-right">
                                <div className="inline-flex items-center gap-1.5">
                                  <Button
                                    variant="outline"
                                    size="xs"
                                    className="border-[#006e68]/40 bg-[#eefaf8] text-[#005c57] hover:bg-[#ddf4f0]"
                                  onClick={()=>setInlineId(inlineId===x.id?null:x.id)}
                                  >
                                    <Eye className="h-3.5 w-3.5" />
                                  <span>{inlineId===x.id?'收起差异':'查看差异'}</span>
                                  </Button>
                                  <Button
                                    variant="outline"
                                    size="xs"
                                    title="复制 SQL 标识"
                                    onClick={() =>
                                      handleCopyText(x.name || '', ' SQL 标识')
                                    }
                                  >
                                    <Copy className="h-3 w-3" />
                                  </Button>
                                </div>
                              </td>
                            </tr>
                          {inlineId===x.id && <tr><td colSpan={5}>
                            <InlineDiff item={x} enlarge={tab=>openDiffModalAt(globalIdx,tab)}/>
                          </td></tr>}
                          </>}
                        </React.Fragment>;
                        })
                      ) : (
                        <tr>
                          <td
                            colSpan={5}
                            className="py-10 text-center text-xs text-[#647b8f]"
                          >
                            {scanResult.length
                              ? '没有符合当前筛选条件的 SQL 变更记录。'
                              : '当前批次暂无识别到 SQL 变更项，可在上方切换其他扫描批次或重新扫描。'}
                          </td>
                        </tr>
                      )}
                    </tbody>
                  </table>
                </div>

                {filteredResults.length > 20 ? (
                  <div className="flex flex-wrap items-center justify-between gap-2 pt-1 text-xs text-[#52687c]">
                    <div className="flex items-center gap-2">
                      <span className="font-mono tabular-nums">
                        第 {resPage + 1} / {resTotalPages} 页 · 共 {filteredResults.length} 条
                      </span>
                      <Select
                        size="sm"
                        className="w-28"
                        aria-label="每页显示条数"
                        searchable={false}
                        value={String(resPageSize)}
                        onChange={(v) => setResPageSize(Number(v) || 50)}
                        options={PAGE_SIZE_OPTIONS}
                      />
                    </div>
                    <div className="flex items-center gap-1.5">
                      <Button
                        variant="outline"
                        size="xs"
                        disabled={resPage <= 0}
                        onClick={() => setResPage((p) => Math.max(0, p - 1))}
                      >
                        上一页
                      </Button>
                      <Button
                        variant="outline"
                        size="xs"
                        disabled={resPage >= resTotalPages - 1}
                        onClick={() =>
                          setResPage((p) => Math.min(resTotalPages - 1, p + 1))
                        }
                      >
                        下一页
                      </Button>
                    </div>
                  </div>
                ) : null}
              </>
            ) : (
              /* Structured Changed Files Sub-view */
              <>
                <div className="flex flex-wrap items-center justify-between gap-2">
                  <div className="flex items-center gap-1.5 flex-wrap">
                    {[
                      ['all', '全部'],
                      ['mod', '修改'],
                      ['add', '新增'],
                      ['del', '删除'],
                      ['error', '异常'],
                    ].map(([k, lb]) => (
                      <button
                        key={k}
                        type="button"
                        onClick={() => setFilesStatus(k)}
                        className={cn(
                          'ui-btn h-7 px-2.5 rounded-full border text-xs cursor-pointer transition-colors',
                          filesStatus === k
                            ? 'border-[#006e68] bg-[#e6f7f5] text-[#005c57] font-semibold'
                            : 'border-[#d5e2ec] bg-white text-[#52687c] hover:bg-[#f4f8fa]',
                        )}
                      >
                        {lb} ({fileCounts[k]})
                      </button>
                    ))}
                  </div>
                  <div className="flex items-center gap-2 flex-wrap">
                    <SearchInput
                      size="sm"
                      value={filesSearch}
                      onChange={(e) => setFilesSearch(e.target.value)}
                      placeholder="过滤文件路径…"
                      className="w-52"
                    />
                    <Button
                      variant="outline"
                      size="xs"
                      onClick={() => setFilesRawJson((v) => !v)}
                    >
                      <FileCode2 className="h-3.5 w-3.5" />
                      <span>{filesRawJson ? '切换表格视图' : '查看原始 JSON'}</span>
                    </Button>
                    <Button
                      variant="outline"
                      size="xs"
                      className="border-[#006e68]/40 text-[#005c57]"
                      disabled={!scanChanges.length}
                      onClick={() => {
                        setFilesModalSearch('');
                        setFilesModalPage(0);
                        setFilesModalOpen(true);
                      }}
                    >
                      <Maximize2 className="h-3.5 w-3.5" />
                      <span>放大清单</span>
                    </Button>
                  </div>
                </div>

                {filesRawJson ? (
                  <pre className="m-0 max-h-[54vh]">{filesRawJsonText}</pre>
                ) : (
                  <>
                    <div className="table-wrap">
                      <table>
                        <thead>
                          <tr>
                            <th className="w-12">#</th>
                            <th>微服务</th>
                            <th>变更状态</th>
                            <th>文件路径</th>
                            <th className="text-right">操作</th>
                          </tr>
                        </thead>
                        <tbody>
                          {pagedFiles.length ? (
                            pagedFiles.map((ch, idx) => {
                              const globalIdx = filesPage * filesPageSize + idx;
                              const kind = classifyFileStatus(ch.status);
                        const key = 'service:'+ch.service;
                        return <React.Fragment key={globalIdx}>
                          {(!idx || pagedFiles[idx-1].service!==ch.service) &&
                            <GroupTitle title={ch.service||'未命名服务'} folded={folded.has(key)} toggle={()=>toggleGroup(key)}/>}
                          {!folded.has(key) &&
                                <tr key={`${ch.service || ''}-${ch.path || globalIdx}-${globalIdx}`}>
                                  <td className="font-mono text-xs text-[#647b8f] tabular-nums">
                                    {globalIdx + 1}
                                  </td>
                                  <td className="whitespace-nowrap font-medium text-[#132a3e]">
                                    {ch.service || '—'}
                                  </td>
                                  <td className="whitespace-nowrap">
                                    <span
                                      className={cn(
                                        'px-2 py-0.5 rounded border text-xs',
                                        FILE_STATUS_BADGE[kind],
                                      )}
                                    >
                                      {ch.status || '修改'}
                                    </span>
                                  </td>
                                  <td className="cell-path max-w-none">{ch.path}</td>
                                  <td className="text-right whitespace-nowrap">
                                    <Button
                                      variant="outline"
                                      size="xs"
                                      onClick={() =>
                                        handleCopyText(ch.path || '', '文件路径')
                                      }
                                    >
                                      <Copy className="h-3 w-3" />
                                      <span>复制</span>
                                    </Button>
                                  </td>
                                </tr>
                          }</React.Fragment>;
                            })
                          ) : (
                            <tr>
                              <td
                                colSpan={5}
                                className="py-10 text-center text-xs text-[#647b8f]"
                              >
                                暂无变更文件记录。
                              </td>
                            </tr>
                          )}
                        </tbody>
                      </table>
                    </div>

                    {filteredFiles.length > 20 ? (
                      <div className="flex flex-wrap items-center justify-between gap-2 pt-1 text-xs text-[#52687c]">
                        <div className="flex items-center gap-2">
                          <span className="font-mono tabular-nums">
                            第 {filesPage + 1} / {filesTotalPages} 页 · 共 {filteredFiles.length} 个文件
                          </span>
                          <Select
                            size="sm"
                            className="w-28"
                            aria-label="每页显示文件数"
                            searchable={false}
                            value={String(filesPageSize)}
                            onChange={(v) => setFilesPageSize(Number(v) || 50)}
                            options={PAGE_SIZE_OPTIONS}
                          />
                        </div>
                        <div className="flex items-center gap-1.5">
                          <Button
                            variant="outline"
                            size="xs"
                            disabled={filesPage <= 0}
                            onClick={() => setFilesPage((p) => Math.max(0, p - 1))}
                          >
                            上一页
                          </Button>
                          <Button
                            variant="outline"
                            size="xs"
                            disabled={filesPage >= filesTotalPages - 1}
                            onClick={() =>
                              setFilesPage((p) =>
                                Math.min(filesTotalPages - 1, p + 1),
                              )
                            }
                          >
                            下一页
                          </Button>
                        </div>
                      </div>
                    ) : null}
                  </>
                )}
              </>
            )}
          </div>
        ) : null}
      </div>

      {/* ============================================================
          MODAL ①: 批量配置版本 / 跨分支对比弹窗
      ============================================================ */}
      {generateRows && <GenerateApis repos={repos} rows={generateRows} existing={existingApis}
        close={()=>setGenerateRows(null)} afterGenerate={afterGenerate} onImport={onImportCases}/>}
      {batchOpen ? (
        <ModalDialog
          open={batchOpen}
          closable={!batchLoading}
          onClose={() => {
            if (!batchLoading) {
              setBatchOpen(false);
              setBatchCommitsMap(EMPTY_OBJ);
            }
          }}
          title="批量配置版本 / 跨分支对比"
          titleIcon={<GitBranch className="h-4 w-4 text-[#006e68]" />}
          size="lg"
          error={batchError}
          footer={
            <>
              <Button
                variant="outline"
                size="sm"
                disabled={batchLoading}
                onClick={() => {
                  setBatchOpen(false);
                  setBatchCommitsMap(EMPTY_OBJ);
                }}
              >
                取消
              </Button>
              <Button
                variant="primary"
                size="sm"
                disabled={batchLoading || !batchOkRows.length}
                onClick={handleApplyBatchConfig}
              >
                应用到 {batchOkRows.length} 个微服务并勾选
              </Button>
            </>
          }
        >
          <div className="space-y-4">
            <div className="grid grid-cols-1 md:grid-cols-2 gap-3">
              <button
                type="button"
                onClick={() => setBatchStrategy('single')}
                className={cn(
                  'ui-btn text-left p-3.5 rounded-[8px] border cursor-pointer transition-all',
                  batchStrategy === 'single'
                    ? 'border-[#006e68] bg-[#eefaf8] ring-2 ring-[#006e68]/15'
                    : 'border-[#d8e3ec] bg-white hover:border-[#9cb4c7]',
                )}
              >
                <div className="text-[13px] font-semibold text-[#132a3e]">
                  单分支最新提交模式（增量回归）
                </div>
                <div className="text-xs text-[#52687c] mt-1">
                  统一切换指定分支，自动对比最新提交与其第一父提交
                </div>
              </button>
              <button
                type="button"
                onClick={() => setBatchStrategy('cross')}
                className={cn(
                  'ui-btn text-left p-3.5 rounded-[8px] border cursor-pointer transition-all',
                  batchStrategy === 'cross'
                    ? 'border-[#006e68] bg-[#eefaf8] ring-2 ring-[#006e68]/15'
                    : 'border-[#d8e3ec] bg-white hover:border-[#9cb4c7]',
                )}
              >
                <div className="text-[13px] font-semibold text-[#132a3e]">
                  跨分支对比模式（迁移验收）
                </div>
                <div className="text-xs text-[#52687c] mt-1">
                  统一对比「Oracle 基线分支」→「GaussDB 改造分支」
                </div>
              </button>
            </div>

            <div className="p-3.5 rounded-[8px] bg-[#f7fafc] border border-[#e2ebf1] space-y-3">
              <div className="grid grid-cols-1 md:grid-cols-3 gap-3 items-end">
                <FormField label="应用范围">
                  <Select
                    value={batchScope}
                    onChange={setBatchScope}
                    options={[
                      { value: 'all', label: `全部微服务 (${repos.length})` },
                      {
                        value: 'checked',
                        label: `仅已勾选 (${checkedRepos.length})`,
                      },
                    ]}
                  />
                </FormField>

                {batchStrategy === 'cross' ? (
                  <>
                    <FormField label="改造前基准分支名">
                      <Input
                        mono
                        value={batchBaseBranch}
                        placeholder="如 main / master"
                        onChange={(e) => setBatchBaseBranch(e.target.value)}
                      />
                    </FormField>
                    <FormField label="改造后目标分支名">
                      <Input
                        mono
                        value={batchTargetBranch}
                        placeholder="如 feat/gaussdb"
                        onChange={(e) => setBatchTargetBranch(e.target.value)}
                      />
                    </FormField>
                  </>
                ) : (
                  <div className="md:col-span-2">
                    <FormField label="目标分支名（留空则使用各仓库当前分支）">
                      <Input
                        mono
                        value={batchSingleBranch}
                        placeholder="如 feat/gaussdb（留空表示当前分支）"
                        onChange={(e) => {
                          setBatchSingleBranch(e.target.value);
                          setBatchCommitsMap(EMPTY_OBJ);
                        }}
                      />
                    </FormField>
                  </div>
                )}
              </div>

              <div className="flex items-center justify-between gap-2 flex-wrap">
                <span className="text-xs text-[#52687c]">
                  点击右侧按钮并发拉取所选范围仓库的最新分支与 Commit 进行实时匹配预检：
                </span>
                <Button
                  variant="outline"
                  size="xs"
                  loading={batchLoading}
                  disabled={!batchTargets.length}
                  onClick={handleBatchFetchBranches}
                >
                  {!batchLoading ? <RefreshCw className="h-3.5 w-3.5 text-[#006e68]" /> : null}
                  <span>拉取最新分支并预检</span>
                </Button>
              </div>
            </div>

            <div>
              <div className="flex items-center justify-between mb-2 text-xs">
                <strong className="text-[#132a3e]">实时匹配预检结果</strong>
                <span className="font-mono text-[#52687c] tabular-nums">
                  成功匹配 <strong className="text-[#006e68]">{batchOkRows.length}</strong> /{' '}
                  {batchPreviewRows.length} 个微服务（未命中的服务保持原配置）
                </span>
              </div>
              <div className="table-wrap max-h-[300px]">
                <table>
                  <thead>
                    <tr>
                      <th>微服务</th>
                      <th>预检状态</th>
                      <th>解析后的版本区间</th>
                    </tr>
                  </thead>
                  <tbody>
                    {batchPreviewRows.length ? (
                      batchPreviewRows.map((row) => (
                        <tr key={row.repo.id}>
                          <td className="font-semibold text-[#132a3e]">
                            {row.repo.name}
                            {row.repo.project ? (
                              <span className="font-normal text-xs text-[#647b8f] ml-1.5">
                                ({row.repo.project})
                              </span>
                            ) : null}
                          </td>
                          <td>
                            {row.ok ? (
                              <span className="px-2 py-0.5 rounded-full text-xs bg-[#e6f7f2] text-[#0b6b5c] border border-[#b7e6da]">
                                匹配成功
                              </span>
                            ) : (
                              <span className="px-2 py-0.5 rounded-full text-xs bg-[#fff7e0] text-[#9a5b00] border border-[#f4dca0]">
                                {row.reason}
                              </span>
                            )}
                          </td>
                          <td className="font-mono text-xs text-[#3b556a]">
                            {row.ok
                              ? `${shortRef(row.before)} → ${shortRef(row.after)} (${row.desc})`
                              : '—'}
                          </td>
                        </tr>
                      ))
                    ) : (
                      <tr>
                        <td colSpan={3} className="text-center text-xs text-[#647b8f] py-6">
                          当前应用范围内没有微服务。
                        </td>
                      </tr>
                    )}
                  </tbody>
                </table>
              </div>
            </div>
          </div>
        </ModalDialog>
      ) : null}

      {/* ============================================================
          MODAL ⑤: 导入测试用例确认弹窗
      ============================================================ */}
      {importOpen ? (
        <ModalDialog
          open={importOpen}
          closable={!importSubmitting}
          onClose={() => {
            if (!importSubmitting) setImportOpen(false);
          }}
          title="确认加入 SQL 测试用例"
          titleIcon={<Download className="h-4 w-4 text-[#006e68]" />}
          size="md"
          fullscreenable={false}
          footer={
            <>
              <Button
                variant="outline"
                size="sm"
                disabled={importSubmitting}
                onClick={() => setImportOpen(false)}
              >
                取消
              </Button>
            <Button variant="primary" size="sm" loading={importSubmitting}
              disabled={!selectedResults.length || importSubmitting} onClick={()=>handleConfirmImport(true)}>
              确认导入 ({Math.max(0,selectedResults.length-importSummary.sameIdDupCount)})
            </Button>
            </>
          }
        >
          <div className="space-y-3.5 text-xs">
            <div className="grid grid-cols-3 gap-2.5">
              <div className="p-3 rounded-[8px] border border-[#dce6ee] bg-[#f8fbfd]">
                <div className="text-[#52687c]">本次导入总数</div>
                <div className="text-xl font-bold font-mono text-[#132a3e] mt-1 tabular-nums">
                  {importSummary.total} 条
                </div>
              </div>
              <div className="p-3 rounded-[8px] border border-[#b7e6da] bg-[#ecfdf5] text-[#065f46]">
                <div>可直接测试（待确认）</div>
                <div className="text-xl font-bold font-mono mt-1 tabular-nums">
                  {importSummary.confirmed} 条
                </div>
              </div>
              <div className="p-3 rounded-[8px] border border-[#f4dca0] bg-[#fffbeb] text-[#92400e]">
                <div>待人工处理</div>
                <div className="text-xl font-bold font-mono mt-1 tabular-nums">
                  {importSummary.manual} 条
                </div>
              </div>
            </div>

            <div className="p-3 rounded-[8px] border border-[#e2ebf1] bg-white">
              <div className="font-semibold text-[#132a3e] mb-2">按微服务分布</div>
              <div className="flex flex-wrap gap-2">
                {importSummary.byService.map(([svc, cnt]) => (
                  <span
                    key={svc}
                    className="px-2.5 py-1 rounded-full bg-[#eef4f7] text-[#1e3a4f] font-medium"
                  >
                    {svc} · <strong className="font-mono">{cnt}</strong> 条
                  </span>
                ))}
              </div>
            </div>

            {importSummary.manual > 0 ? (
              <div className="p-3 rounded-[8px] border border-[#f4dca0] bg-[#fffbeb] text-[#92400e] flex items-start gap-2 leading-relaxed">
                <AlertTriangle className="h-4 w-4 shrink-0 mt-0.5 text-[#d97706]" />
                <span>
                  <strong>提示：</strong>包含 {importSummary.manual} 条「待人工处理」项（原生 SQL 文件、Java 常量注解或 Wrapper 动态 SQL），导入后需在「SQL 测试」页补充完整 SQL 与参数后执行。
                </span>
              </div>
            ) : null}

            {importSummary.dupCount > 0 ? (
              <div className="p-3 rounded-[8px] border border-[#bae6fd] bg-[#f0f9ff] text-[#075985] flex items-start gap-2 leading-relaxed">
                <AlertCircle className="h-4 w-4 shrink-0 mt-0.5 text-[#0284c7]" />
                <span>
                  <strong>重复说明：</strong>
                  {importSummary.sameIdDupCount > 0
                    ? `同批次已导入的 ${importSummary.sameIdDupCount} 条将自动跳过`
                    : ''}
                  {importSummary.sameIdDupCount > 0 && importSummary.sameNameDupCount > 0
                    ? '；'
                    : ''}
                  {importSummary.sameNameDupCount > 0
                    ? `跨批次同名的 ${importSummary.sameNameDupCount} 条将作为新用例导入并自动继承历史参数`
                    : ''}
                  。
                </span>
              </div>
            ) : null}

            {importSummary.missingDsServices.length > 0 ? (
              <div className="p-3 rounded-[8px] border border-[#f5c6c4] bg-[#fef2f2] text-[#991b1b] flex items-start gap-2 leading-relaxed">
                <AlertCircle className="h-4 w-4 shrink-0 mt-0.5 text-[#dc2626]" />
                <span>
                  <strong>数据源体检：</strong>微服务「{importSummary.missingDsServices.join('、')}」尚未完整绑定 Oracle/GaussDB 数据源，可正常导入，但执行双库比对前请先前往「项目与微服务」补全绑定。
                </span>
              </div>
            ) : (
              <div className="p-3 rounded-[8px] border border-[#b7e6da] bg-[#eefaf8] text-[#0b5c55] flex items-center gap-2">
                <Check className="h-4 w-4 shrink-0 text-[#006e68]" />
                <span>
                  所涉及微服务均已完整绑定 Oracle 源库与 GaussDB 目标库，导入后可直接生成参数并执行回归测试。
                </span>
              </div>
            )}
            <details>
              <summary className="cursor-pointer text-blue-700">查看全部明细 · 含筛选外 {hiddenCount} 项</summary>
              {selectedResults.map(x=><div className="flex gap-2 items-center border-b py-2" key={x.id}>
                <span className="flex-1 break-all">{x.service} · {x.name}</span>
                {existingCaseIds.has(x.id)?'自动跳过':existingCaseNames.has((x.service||'')+'::'+(x.name||''))?'新建 · 尝试继承参数':'新建'}
                <Button size="xs" disabled={importSubmitting} onClick={()=>toggleSingleResult(x.id,false)}>排除</Button>
              </div>)}
            </details>
          </div>
        </ModalDialog>
      ) : null}

      {/* ============================================================
          MODAL ⑥: SQL 差异连续审阅闭环弹窗
      ============================================================ */}
      {diffModal.open ? (
        <ModalDialog
          open={diffModal.open}
          onClose={() => setDiffModal((prev) => ({ ...prev, open: false }))}
          ariaTitle="SQL 差异审阅"
          size="xl"
          customChrome
          fullscreenable
        >
          <ScanDiffReviewBody
            items={filteredResults}
            index={diffModal.index}
            initialTab={diffModal.initialTab}
            checkedIds={checkedIds}
            existingCaseNames={existingCaseNames}
            existingCaseIds={existingCaseIds}
            importingSingle={importingSingle}
            onStepIndex={stepDiffModal}
            onToggleChecked={toggleSingleResult}
            onImportSingle={handleImportSingle}
            onToast={setNotice}
          />
        </ModalDialog>
      ) : null}

      {/* ============================================================
          MODAL ⑦: 全部变更文件清单大弹窗
      ============================================================ */}
      {filesModalOpen ? (
        <ModalDialog
          open={filesModalOpen}
          onClose={() => setFilesModalOpen(false)}
          title={`全部变更文件清单（共 ${scanChanges.length} 个文件）`}
          titleIcon={<FileCode2 className="h-4 w-4 text-[#006e68]" />}
          size="lg"
          headerExtra={
            <Button
              variant="outline"
              size="xs"
              onClick={() =>
                handleCopyText(
                  (scanChanges || EMPTY_ARRAY)
                    .map(
                      (c) =>
                        `[${c.status || '修改'}] ${c.service ? `${c.service}: ` : ''}${c.path}`,
                    )
                    .join('\n'),
                  '全部文件清单',
                )
              }
            >
              <Copy className="h-3.5 w-3.5" />
              <span>复制全部清单</span>
            </Button>
          }
        >
          <div className="space-y-3">
            <div className="flex flex-wrap items-center justify-between gap-2">
              <SearchInput
                size="sm"
                value={filesModalSearch}
                onChange={(e) => {
                  setFilesModalSearch(e.target.value);
                  setFilesModalPage(0);
                }}
                placeholder="按微服务、状态或路径过滤…"
                className="w-64"
              />
              <span className="text-xs font-mono text-[#647b8f] tabular-nums">
                显示 {modalFilteredFiles.length} / {scanChanges.length} 个文件
              </span>
            </div>

            <div className="table-wrap max-h-none">
              <table>
                <thead>
                  <tr>
                    <th className="w-12">#</th>
                    <th>微服务</th>
                    <th>变更状态</th>
                    <th>文件路径</th>
                  </tr>
                </thead>
                <tbody>
                  {modalPagedFiles.length ? (
                    modalPagedFiles.map((ch, idx) => {
                      const safePage = Math.min(
                        filesModalPage,
                        filesModalTotalPages - 1,
                      );
                      const globalIdx =
                        Math.max(0, safePage) * filesModalPageSize + idx;
                      const kind = classifyFileStatus(ch.status);
                      return (
                        <tr key={`${ch.service || ''}-${ch.path || globalIdx}-${globalIdx}`}>
                          <td className="font-mono text-xs text-[#647b8f] tabular-nums">
                            {globalIdx + 1}
                          </td>
                          <td className="whitespace-nowrap font-medium text-[#132a3e]">
                            {ch.service || '—'}
                          </td>
                          <td className="whitespace-nowrap">
                            <span
                              className={cn(
                                'px-2 py-0.5 rounded border text-xs',
                                FILE_STATUS_BADGE[kind],
                              )}
                            >
                              {ch.status || '修改'}
                            </span>
                          </td>
                          <td className="cell-path max-w-none">{ch.path}</td>
                        </tr>
                      );
                    })
                  ) : (
                    <tr>
                      <td
                        colSpan={4}
                        className="py-8 text-center text-xs text-[#647b8f]"
                      >
                        没有匹配的变更文件。
                      </td>
                    </tr>
                  )}
                </tbody>
              </table>
            </div>

            {filesModalTotalPages > 1 ? (
              <div className="flex items-center justify-between gap-2 text-xs text-[#52687c]">
                <span className="font-mono tabular-nums">
                  第 {Math.min(filesModalPage, filesModalTotalPages - 1) + 1} /{' '}
                  {filesModalTotalPages} 页
                </span>
                <div className="flex items-center gap-1.5">
                  <Button
                    variant="outline"
                    size="xs"
                    disabled={filesModalPage <= 0}
                    onClick={() => setFilesModalPage((p) => Math.max(0, p - 1))}
                  >
                    上一页
                  </Button>
                  <Button
                    variant="outline"
                    size="xs"
                    disabled={filesModalPage >= filesModalTotalPages - 1}
                    onClick={() =>
                      setFilesModalPage((p) =>
                        Math.min(filesModalTotalPages - 1, p + 1),
                      )
                    }
                  >
                    下一页
                  </Button>
                </div>
              </div>
            ) : null}
          </div>
        </ModalDialog>
      ) : null}
    </div>
  );
}

export default React.memo(ScanPage);

function GenerateApis({repos,rows,existing,close,afterGenerate,onImport}) {
  const [env,setEnv]=useState(()=>{
    const config = repos.find(r=>r.path===rows[0]?.repo && r.name===rows[0]?.service)?.apiEnv;
    return [config?.oracleBase || '',config?.gaussBase || '',config?.prefix || ''];
  });
  const [busy,setBusy]=useState(false);
  const [error,setError]=useState('');
  const [saved,setSaved]=useState([]);
  const [omit,setOmit]=useState([]);
  const drafts=draftsFor(rows,...env,[...(existing || []),...saved]);
  const keyOf = x => JSON.stringify([x.method,x.path,x.body]);
  const chosen = drafts.filter(x=>!omit.includes(keyOf(x)));
  const available = new Set(drafts.map(keyOf));
  const candidates = draftsFor(rows,...env,[]);
  async function generate(){
    setBusy(true);
    try {
      for(const base of env.slice(0,2)){
        const url=new URL(base);
        if(!['https:','http:'].includes(url.protocol)||url.username||url.password||url.search||url.hash) throw Error('请填写不带账号、查询串的 HTTP 服务地址');
      }
      if (new Set(rows.map(x=>x.repo || x.service)).size>1) throw Error('请按微服务分开生成，避免地址误用');
      await onImport(rows.filter(x=>chosen.some(c=>c.caseId===x.id)),{stayOnPage:true});
      for(const item of chosen){
        await api('save',{type:'apis',item,compact:true});
        setSaved(prev=>[...prev,item]);
      }
      await afterGenerate();
      close();
    } catch(e){setError(e.message);} finally{setBusy(false);}
  }
  return <ModalDialog open title="生成双环境接口用例" size="lg" error={error} closable={!busy} onClose={close}
    footer={<div className="flex gap-3 items-center"><span>已选 {chosen.length} 项</span>
      <Button variant="primary" disabled={!chosen.length || !env[0] || !env[1]} loading={busy} onClick={generate}>导入关联 SQL 并保存草稿</Button></div>}>
    <p>仅保存草稿，不发送请求。重复接口保留首条 SQL 关联，路径占位符和业务参数请在测试前补全。</p>
    <div className="grid md:grid-cols-3 gap-3 my-4">{['原系统地址','迁移后地址','服务前缀（可选）'].map((label,i)=>
      <label key={label}>{label}<input className="w-full rounded-lg border p-2" disabled={busy} value={env[i]} onChange={e=>setEnv(env.map((v,k)=>k===i?e.target.value:v))}/></label>)}</div>
    {!candidates.length ? <p>无接口，请确认已开启深度扫描并选择关联 SQL。</p> : <>
      <div className="flex gap-3 items-center px-3 py-2 bg-blue-50 rounded-t-lg">
        <Checkbox className={selectionStyle} aria-label="全选新接口" disabled={busy||!drafts.length}
          checked={!chosen.length?false:chosen.length===drafts.length?true:'indeterminate'}
          onCheckedChange={on=>setOmit(on?[]:drafts.map(keyOf))}/>
        <b>请求方式与路径</b><span className="ml-auto text-xs text-slate-500">可生成 {drafts.length} 项</span>
      </div>
      {candidates.map(x=>{
        const key=keyOf(x), exists=!available.has(key);
        return <div className="flex gap-3 items-center border-b px-3 py-3" key={key}>
          <Checkbox className={selectionStyle} aria-label={x.name} disabled={busy||exists} checked={!exists&&!omit.includes(key)}
            onCheckedChange={on=>setOmit(old=>on?old.filter(y=>y!==key):[...old,key])}/>
          <div className="flex-1 break-all"><b>{x.name}</b>
            <div className="grid md:grid-cols-2 gap-2 font-mono text-xs text-slate-500">
              <div>{address(env[0],x.path)}</div><div>{address(env[1],x.path)}</div>
            </div>
          </div>
          {exists && <span className="text-slate-500">已存在</span>}
        </div>;
      })}
    </>}
  </ModalDialog>;
}
