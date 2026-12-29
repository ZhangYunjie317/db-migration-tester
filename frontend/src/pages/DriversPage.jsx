import React, { useEffect, useMemo, useRef, useState } from 'react';
import {
  AlertTriangle,
  ArrowRight,
  Check,
  ChevronRight,
  Copy,
  ChevronDown,
  Lock,
  Trash2,
  Upload,
} from 'lucide-react';
import { uploadDriver } from '../api/client';
import { copyTextSafe } from '../utils/clipboard';
import { isBuiltinDriver } from '../utils/uiHelpers';
import ModalDialog from '../components/ModalDialog';
import {
  Button,
  FileDropzone,
  FormField,
  Input,
  SearchInput,
  Segmented,
} from '../components/ui';
import { formatBytes, validateAcceptedFile } from '../components/ui/FileDropzone';

const MAX_DRIVER_BYTES = 80 * 1024 * 1024;
const JAVA_FQCN_PATTERN = /^[A-Za-z_$][A-Za-z0-9_$]*(\.[A-Za-z_$][A-Za-z0-9_$]*)+$/;

const COMMON_DRIVER_CLASSES = [
  { label: 'Oracle', value: 'oracle.jdbc.OracleDriver' },
  { label: 'openGauss / GaussDB', value: 'org.opengauss.Driver' },
  { label: 'PostgreSQL', value: 'org.postgresql.Driver' },
  { label: 'MySQL 8', value: 'com.mysql.cj.jdbc.Driver' },
  { label: '达梦 DM', value: 'dm.jdbc.driver.DmDriver' },
];

function formatCreatedAt(raw, builtin) {
  if (builtin) return '随平台内置';
  if (!raw) return '—';
  const d = new Date(raw);
  if (Number.isNaN(d.getTime())) {
    return String(raw).replace('T', ' ').slice(0, 16);
  }
  const pad = (n) => String(n).padStart(2, '0');
  return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())} ${pad(d.getHours())}:${pad(d.getMinutes())}`;
}

function formatDriverSize(driver, builtin) {
  if (builtin) return 'Classpath 内置';
  if (driver?.size != null && Number.isFinite(Number(driver.size))) {
    return formatBytes(driver.size);
  }
  return '已安装 JAR';
}

function renderRoleBadge(role) {
  if (role === 'source') {
    return (
      <span className="inline-flex items-center px-1.5 py-0.5 rounded border border-[#f6dc9c] bg-[#fff6e0] text-[#a16207] text-[11px] font-medium leading-none shrink-0">
        Oracle / 源
      </span>
    );
  }
  if (role === 'target') {
    return (
      <span className="inline-flex items-center px-1.5 py-0.5 rounded border border-[#bce8e2] bg-[#e6f7f5] text-[#0f766e] text-[11px] font-medium leading-none shrink-0">
        GaussDB / 目标
      </span>
    );
  }
  return (
    <span className="inline-flex items-center px-1.5 py-0.5 rounded border border-[#d8e3ec] bg-[#f4f8fa] text-[#52687c] text-[11px] font-medium leading-none shrink-0">
      未指定角色
    </span>
  );
}

export default function DriversPage({
  active = true,
  drivers,
  sources = [],
  busyKey,
  setNotice,
  onRefresh,
  onDelete,
  onNavigate,
}) {
  const driverList = useMemo(() => drivers || [], [drivers]);
  const sourceList = useMemo(() => sources || [], [sources]);

  // 列表筛选与微交互状态
  const [filterType, setFilterType] = useState('all');
  const [searchKeyword, setSearchKeyword] = useState('');
  const [copiedId, setCopiedId] = useState('');
  const [justAddedId, setJustAddedId] = useState('');

  // 全页拖拽浮层状态
  const [globalDragging, setGlobalDragging] = useState(false);
  const dragCounterRef = useRef(0);

  // 弹窗 1：上传 JDBC 驱动
  const [uploadOpen, setUploadOpen] = useState(false);
  const [selectedFile, setSelectedFile] = useState(null);
  const [fileError, setFileError] = useState('');
  const [driverClass, setDriverClass] = useState('');
  const [manualOpen, setManualOpen] = useState(false);
  const [classError, setClassError] = useState('');
  const [uploadError, setUploadError] = useState('');
  const [uploading, setUploading] = useState(false);
  const [uploadProgress, setUploadProgress] = useState(0);
  const [dropzoneKey, setDropzoneKey] = useState(0);
  const classInputRef = useRef(null);

  const [expanded, setExpanded] = useState(() => new Set());
  const expandDriver = (id, toggle = false) => {
    setExpanded(previous => {
      const next = new Set(previous);
      if (toggle && next.has(id)) next.delete(id);
      else next.add(id);
      return next;
    });
  };

  // 每个驱动被哪些数据源引用
  const sourcesByDriver = useMemo(() => {
    const map = new Map();
    for (const src of sourceList) {
      if (!src?.driver) continue;
      if (!map.has(src.driver)) map.set(src.driver, []);
      map.get(src.driver).push(src);
    }
    return map;
  }, [sourceList]);

  const counts = useMemo(() => {
    let builtin = 0;
    for (const d of driverList) {
      if (isBuiltinDriver(d)) builtin++;
    }
    return {
      all: driverList.length,
      builtin,
      custom: driverList.length - builtin,
    };
  }, [driverList]);

  const filteredDrivers = useMemo(() => {
    const kw = searchKeyword.trim().toLowerCase();
    return driverList.filter((d) => {
      const builtin = isBuiltinDriver(d);
      if (filterType === 'builtin' && !builtin) return false;
      if (filterType === 'custom' && builtin) return false;
      if (kw) {
        const nameMatch = String(d.name || '').toLowerCase().includes(kw);
        const classMatch = String(d.class || '').toLowerCase().includes(kw);
        const fileMatch = !builtin && String(d.file || '').toLowerCase().includes(kw);
        if (!nameMatch && !classMatch && !fileMatch) return false;
      }
      return true;
    });
  }, [driverList, filterType, searchKeyword]);

  useEffect(() => {
    const ids = new Set(driverList.map(driver => driver.id));
    setExpanded(previous => {
      const next = new Set([...previous].filter(id => ids.has(id)));
      return next.size === previous.size ? previous : next;
    });
  }, [driverList]);

  const duplicateWarning = useMemo(() => {
    if (!selectedFile) return '';
    const lowerName = String(selectedFile.name || '').toLowerCase();
    const sameName = driverList.find(
      (d) => String(d.name || '').toLowerCase() === lowerName,
    );
    if (sameName) {
      return `已存在同名驱动「${sameName.name}」，继续上传将新增一条独立记录，请注意在数据源配置时区分。`;
    }
    const trimmedClass = driverClass.trim().toLowerCase();
    if (trimmedClass) {
      const sameClass = driverList.find(
        (d) => String(d.class || '').toLowerCase() === trimmedClass,
      );
      if (sameClass) {
        return `已有驱动「${sameClass.name}」使用相同驱动类（${sameClass.class}）。如为升级或兼容特定版本，可继续上传。`;
      }
    }
    return '';
  }, [driverList, selectedFile, driverClass]);

  const openUploadModal = (prefillFile = null) => {
    setSelectedFile(null);
    setFileError('');
    setDriverClass('');
    setManualOpen(false);
    setClassError('');
    setUploadError('');
    setUploading(false);
    setUploadProgress(0);
    setDropzoneKey((k) => k + 1);
    setUploadOpen(true);

    if (prefillFile) {
      const err = validateAcceptedFile(prefillFile, {
        accept: '.jar',
        maxSizeBytes: MAX_DRIVER_BYTES,
      });
      if (err) {
        setFileError(err);
      } else {
        setSelectedFile(prefillFile);
      }
    }
  };

  const closeUploadModal = () => {
    if (uploading) return;
    setUploadOpen(false);
  };

  // 全页拖拽 .jar 支持
  useEffect(() => {
    if (!active) return;
    const hasFiles = (e) => {
      const types = e.dataTransfer?.types;
      if (!types) return false;
      return Array.from(types).includes('Files');
    };

    const isDragBlocked = () =>
      uploadOpen ||
      Boolean(document.querySelector('[role="alertdialog"]'));

    const resetDragState = () => {
      dragCounterRef.current = 0;
      setGlobalDragging(false);
    };

    const handleDragEnter = (e) => {
      if (isDragBlocked() || !hasFiles(e)) return;
      dragCounterRef.current += 1;
      setGlobalDragging(true);
    };

    const handleDragLeave = (e) => {
      if (e.relatedTarget === null) {
        resetDragState();
        return;
      }
      if (!hasFiles(e)) return;
      if (dragCounterRef.current > 0) {
        dragCounterRef.current -= 1;
      }
      if (dragCounterRef.current === 0) {
        setGlobalDragging(false);
      }
    };

    const handleDragOver = (e) => {
      if (isDragBlocked() || !hasFiles(e)) return;
      e.preventDefault();
    };

    const handleDrop = (e) => {
      if (isDragBlocked() || !hasFiles(e)) return;
      e.preventDefault();
      resetDragState();
      const dropped = e.dataTransfer?.files?.[0];
      if (dropped) {
        openUploadModal(dropped);
      }
    };

    window.addEventListener('dragenter', handleDragEnter);
    window.addEventListener('dragleave', handleDragLeave);
    window.addEventListener('dragover', handleDragOver);
    window.addEventListener('drop', handleDrop);
    window.addEventListener('dragend', resetDragState);
    window.addEventListener('blur', resetDragState);
    return () => {
      resetDragState();
      window.removeEventListener('dragenter', handleDragEnter);
      window.removeEventListener('dragleave', handleDragLeave);
      window.removeEventListener('dragover', handleDragOver);
      window.removeEventListener('drop', handleDrop);
      window.removeEventListener('dragend', resetDragState);
      window.removeEventListener('blur', resetDragState);
    };
  }, [active, uploadOpen]);

  // 新增行高亮自动消退
  useEffect(() => {
    if (!justAddedId) return undefined;
    const timer = window.setTimeout(() => setJustAddedId(''), 2800);
    return () => window.clearTimeout(timer);
  }, [justAddedId]);

  const handleCopyClass = async (driver) => {
    const text = driver?.class || '';
    if (!text) return;
    const copied = await copyTextSafe(text);
    if (copied) {
      setCopiedId(driver.id);
      window.setTimeout(() => {
        setCopiedId((cur) => (cur === driver.id ? '' : cur));
      }, 1600);
    } else if (setNotice) {
      setNotice('复制失败，请手动选中复制。', 'warn');
    }
  };

  const handleUploadSubmit = async () => {
    if (uploading) return;
    const validationErr = validateAcceptedFile(selectedFile, {
      accept: '.jar',
      maxSizeBytes: MAX_DRIVER_BYTES,
    });
    if (validationErr) {
      setFileError(validationErr);
      return;
    }

    const manualCls = driverClass.trim();
    if (manualCls && !JAVA_FQCN_PATTERN.test(manualCls)) {
      setManualOpen(true);
      setClassError(
        '驱动类名须为合法的 Java 全限定类名（仅支持 ASCII 字母、数字、下划线和点，例如 oracle.jdbc.OracleDriver）',
      );
      window.setTimeout(() => {
        classInputRef.current?.focus();
      }, 40);
      return;
    }

    setUploadError('');
    setClassError('');
    setUploading(true);
    setUploadProgress(0);

    try {
      const uploaded = await uploadDriver(selectedFile, manualCls, {
        onProgress: (pct) => setUploadProgress((prev) => Math.max(prev, pct)),
      });
      setUploadProgress(100);
      setUploadOpen(false);
      setUploading(false);
      if (filterType === 'builtin') {
        setFilterType('all');
      }
      setSearchKeyword('');
      if (uploaded?.id) {
        expandDriver(uploaded.id);
        setJustAddedId(uploaded.id);
      }

      const resolvedCls = uploaded?.class || manualCls;
      const modeHint = manualCls ? '手动指定驱动类' : '已自动识别 SPI 驱动类';
      const displayName = uploaded?.name || selectedFile.name;

      let refreshFailed = false;
      if (onRefresh) {
        try {
          await onRefresh();
        } catch {
          refreshFailed = true;
        }
      }

      if (setNotice) {
        if (refreshFailed) {
          setNotice(
            `安装成功：${displayName}，但刷新列表失败，请点击「刷新数据」重新加载。`,
            'warn',
          );
        } else {
          setNotice(
            resolvedCls
              ? `安装成功：${displayName}（${modeHint}：${resolvedCls}）`
              : `安装成功：${displayName}`,
            'success',
          );
        }
      }
    } catch (e) {
      const msg = e?.message || String(e);
      setUploading(false);
      setUploadProgress(0);
      setUploadError(msg);
      if (/驱动类|Driver|SPI/i.test(msg)) {
        setManualOpen(true);
        setClassError(
          msg.includes('未发现')
            ? '请核对驱动类全限定名是否存在于当前 JAR 包中'
            : '请填写或点选完整的 JDBC Driver 类名（例如 oracle.jdbc.OracleDriver）',
        );
        window.setTimeout(() => {
          classInputRef.current?.focus();
        }, 40);
      }
    }
  };

  const handleDeleteClick = (driver) => {
    if (!driver || isBuiltinDriver(driver)) return;
    const refs = sourcesByDriver.get(driver.id) || [];
    if (refs.length > 0) {
      expandDriver(driver.id);
      return;
    }
    const sizeText = formatDriverSize(driver, false);
    const targetParts = [driver.name, driver.class, sizeText].filter(Boolean);
    onDelete('drivers', driver.id, {
      title: '确认删除该自定义驱动？',
      targetText: targetParts.join(' · '),
      description:
        '将从本地驱动目录永久移除该 JAR 文件，删除后不可恢复。当前无任何数据源引用此驱动。',
      confirmText: '确认删除',
      cancelText: '取消',
      variant: 'danger',
      successMessage: `已删除驱动「${driver.name}」。`,
    });
  };

  const navigateToSources = () => {
    if (onNavigate) onNavigate('sources');
  };

  return (
    <>
      {/* 全页拖拽上传蒙层 */}
      {globalDragging ? (
        <div
          aria-hidden="true"
          className="fixed inset-0 z-[120] bg-[#0a1c34]/50 backdrop-blur-[2px] flex items-center justify-center p-6 pointer-events-none"
        >
          <div className="w-full max-w-lg rounded-2xl border-2 border-dashed border-[#38d6bd] bg-white/95 px-8 py-10 text-center shadow-2xl">
            <div className="mx-auto mb-3 flex h-14 w-14 items-center justify-center rounded-2xl bg-blue-50 text-blue-600">
              <Upload className="h-7 w-7" />
            </div>
            <div className="text-base font-semibold text-[#132a3e]">
              松开鼠标，立即上传 JDBC 驱动
            </div>
            <div className="mt-1 text-xs text-[#52687c]">
              自动识别 .jar 内的 SPI 驱动类（单文件最大 80 MB）
            </div>
          </div>
        </div>
      ) : null}
      <div className="flex flex-wrap items-center justify-between gap-3 mb-3">
        <span className="text-xs text-slate-600">可将 JDBC 驱动 JAR 文件拖入页面，单个文件最大 80 MB。</span>
        <Button variant="primary" size="sm" onClick={() => openUploadModal()}>
          <Upload className="h-3.5 w-3.5" />
          上传 JDBC 驱动
        </Button>
      </div>
      <div className="card">
        <div className="flex flex-wrap items-center gap-3 pb-3">
          <Segmented
            size="sm"
            aria-label="按驱动来源筛选"
            value={filterType}
            onChange={setFilterType}
            options={[
              { value: 'all', label: `全部 (${counts.all})` },
              { value: 'builtin', label: `内置 (${counts.builtin})` },
              { value: 'custom', label: `自定义 (${counts.custom})` },
            ]}
          />

          <div className="w-full sm:w-64 sm:ml-auto">
            <SearchInput
              id="driverSearch"
              size="sm"
              value={searchKeyword}
              onChange={(e) => setSearchKeyword(e.target.value)}
              placeholder="搜索名称、文件或驱动类名…"
            />
          </div>
          <Button size="sm" variant="ghost" disabled={!expanded.size} onClick={() => setExpanded(new Set())}>
            全部收起
          </Button>
        </div>

        {/* 驱动列表表格 */}
        <div className="table-wrap">
          <table className="w-full min-w-[690px] table-fixed">
            <thead>
              <tr>
                <th className="w-[30%]">驱动文件 / 来源</th>
                <th>驱动类名</th>
                <th className="w-[110px]">关联数据源</th>
                <th className="w-[175px] text-right">操作</th>
              </tr>
            </thead>
            <tbody>
              {filteredDrivers.length ? (
                filteredDrivers.map((x) => {
                  const builtin = isBuiltinDriver(x);
                  const refs = sourcesByDriver.get(x.id) || [];
                  const deleting = busyKey === `delete:drivers:${x.id}`;
                  const isCopied = copiedId === x.id;
                  const isNew = justAddedId === x.id;
                  const shown = expanded.has(x.id);
                  const toggle = () => expandDriver(x.id, true);
                  return (
                    <React.Fragment key={x.id}>
                      <tr className={`group ${isNew ? 'row-just-added' : ''} ${shown ? 'bg-blue-50' : ''}`}>
                        <td>
                          <button type="button" onClick={toggle} aria-expanded={shown}
                            className="flex max-w-full items-center gap-2 text-left [overflow-wrap:anywhere] bg-transparent border-0 p-0 cursor-pointer text-slate-800 hover:text-blue-700">
                            {shown ? <ChevronDown size={16} className="shrink-0" /> : <ChevronRight size={16} className="shrink-0" />}
                            <span>{x.name}<small className="block text-slate-500">{builtin ? '内置' : '自定义'}</small></span>
                          </button>
                        </td>
                        <td>
                          <div className="inline-flex items-center gap-1.5 max-w-full">
                            <code
                              className="mon-mono text-[12.5px] text-[#1e3a4f] break-all"
                              title={x.class || ''}
                            >
                              {x.class}
                            </code>
                            {x.class ? (
                              <button
                                type="button"
                                aria-label={`复制驱动类名 ${x.class}`}
                                title="复制驱动类名"
                                onClick={() => handleCopyClass(x)}
                                className={`ui-btn inline-flex items-center gap-1 rounded border-0 bg-transparent px-1.5 py-0.5 text-[11px] transition-all cursor-pointer shrink-0 ${
                                  isCopied
                                    ? 'bg-[#e6f7f2] text-[#0b6b5c] opacity-100'
                                    : 'text-[#647b8f] opacity-70 group-hover:opacity-100 focus:opacity-100 hover:bg-[#e8eff4] hover:text-[#132a3e]'
                                }`}
                              >
                                {isCopied ? (
                                  <>
                                    <Check className="h-3 w-3" />
                                    <span>已复制</span>
                                  </>
                                ) : (
                                  <Copy className="h-3.5 w-3.5" />
                                )}
                              </button>
                            ) : null}
                          </div>
                        </td>
                        <td>
                          {refs.length ? (
                            <button type="button" className="bg-transparent border-0 text-blue-700 cursor-pointer hover:underline"
                              onClick={() => expandDriver(x.id)}>{refs.length} 个数据源</button>
                          ) : <span className="text-xs text-slate-500">未引用</span>}
                        </td>
                        <td>
                          <div className="flex items-center justify-end gap-2">
                            <Button variant="ghost" size="xs" aria-expanded={shown} onClick={toggle}>
                              {shown ? '收起' : '展开'}
                            </Button>
                            {builtin ? (
                              <span className="inline-flex items-center gap-1 text-xs text-slate-500"><Lock size={13} />内置保护</span>
                            ) : refs.length ? (
                              shown ? <span className="text-xs text-slate-500">使用中</span> :
                                <Button variant="ghost" size="xs" onClick={() => expandDriver(x.id)}>查看引用</Button>
                            ) : (
                              <Button
                                variant="danger-outline"
                                size="xs"
                                loading={deleting}
                                onClick={() => handleDeleteClick(x)}
                              >
                                {!deleting ? <Trash2 className="h-3.5 w-3.5" /> : null}
                                <span>删除</span>
                              </Button>
                            )}
                          </div>
                        </td>
                      </tr>
                      {shown && (
                        <tr>
                          <td colSpan={4} className="bg-blue-50/50">
                            <div className="grid gap-4 sm:grid-cols-2 text-xs text-slate-600">
                              <div className="break-all">
                                <div className="mb-1">驱动文件 · {formatDriverSize(x, builtin)}</div>
                                <div className="text-slate-800">{builtin ? x.name : x.file || x.name}</div>
                                <div className="mt-1">安装时间　{formatCreatedAt(x.createdAt, builtin)}</div>
                              </div>
                              <div>
                                <div>关联数据源（{refs.length}）</div>
                                {refs.map(s => (
                                  <div key={s.id} className="my-1 break-all">
                                    {renderRoleBadge(s.role)} <span className="text-blue-800">{s.name}</span>
                                    {s.url && <div className="font-mono">{s.url}</div>}
                                  </div>
                                ))}
                                {builtin ? '内置驱动无法删除。' : refs.length
                                  ? '删除前，请先在数据源管理中更换上述驱动引用。'
                                  : '暂无引用，可从列表删除。'}
                              </div>
                            </div>
                          </td>
                        </tr>
                      )}
                    </React.Fragment>
                  );
                })
              ) : (
                <tr>
                  <td colSpan={4} className="py-10 text-center">
                    <div className="text-[13px] font-medium text-[#3b556a]">
                      {driverList.length
                        ? '未找到匹配的 JDBC 驱动'
                        : '暂无已安装驱动'}
                    </div>
                    <div className="mt-1 text-xs text-[#647b8f]">
                      {driverList.length
                        ? '可切换筛选条件、清空搜索关键词，或点击右上角上传新的驱动 JAR。'
                        : '点击右上角「上传 JDBC 驱动」或将 .jar 文件拖入页面即可安装。'}
                    </div>
                  </td>
                </tr>
              )}
            </tbody>
          </table>
        </div>

        {/* 底部跨页引导 */}
        {onNavigate ? (
          <div className="mt-3 flex flex-wrap items-center justify-between gap-2 text-xs text-slate-500">
            <span>共 {filteredDrivers.length} 项 · 已展开 {filteredDrivers.filter(x => expanded.has(x.id)).length} 项</span>
            <button
              type="button"
              onClick={navigateToSources}
              className="ui-btn inline-flex items-center gap-1 border-0 bg-transparent p-0 font-medium text-[#2563eb] hover:text-[#1d4ed8] hover:underline cursor-pointer"
            >
              <span>前往数据源管理</span>
              <ArrowRight className="h-3.5 w-3.5" />
            </button>
          </div>
        ) : null}
      </div>

      {/* 弹窗 1：上传 JDBC 驱动（560px 规范化弹窗） */}
      <ModalDialog
        open={uploadOpen}
        onClose={closeUploadModal}
        title="上传 JDBC 驱动"
        titleIcon={
          <span className="flex h-6 w-6 items-center justify-center rounded-md bg-[#eff6ff] text-[#2563eb]">
            <Upload className="h-3.5 w-3.5" />
          </span>
        }
        size="md"
        fullscreenable={false}
        closable={!uploading}
        error={uploadError}
        footer={
          <>
            <Button
              variant="outline"
              size="sm"
              disabled={uploading}
              onClick={closeUploadModal}
            >
              取消
            </Button>
            <Button
              variant="primary"
              size="sm"
              loading={uploading}
              disabled={!selectedFile || Boolean(fileError) || uploading}
              onClick={handleUploadSubmit}
            >
              {!uploading ? <Upload className="h-3.5 w-3.5" /> : null}
              <span>{uploading ? '上传中…' : '上传并安装'}</span>
            </Button>
          </>
        }
      >
        <div className="space-y-4">
          <FormField label="驱动 JAR 文件" htmlFor="driverFile" required>
            <FileDropzone
              key={dropzoneKey}
              id="driverFile"
              accept=".jar"
              maxSizeBytes={MAX_DRIVER_BYTES}
              file={selectedFile}
              error={fileError}
              title="点击选择或拖拽 .jar 文件到此处"
              hint="支持标准 JDBC 驱动包，单文件最大 80 MB，默认自动识别 SPI 驱动类"
              disabled={uploading}
              onReject={(msg) => {
                setFileError(msg);
                if (msg) setUploadError('');
              }}
              onFileChange={(f) => {
                setSelectedFile(f);
                setUploadError('');
                setClassError('');
              }}
            />
          </FormField>

          {duplicateWarning ? (
            <div className="flex items-start gap-2 rounded-[7px] border border-[#f4dca0] bg-[#fffbeb] px-3 py-2 text-xs text-[#925808]">
              <AlertTriangle className="h-4 w-4 shrink-0 mt-0.5 text-[#d97706]" />
              <span className="leading-relaxed">{duplicateWarning}</span>
            </div>
          ) : null}

          {/* 手动指定驱动类名（可选，报错时自动展开并聚焦） */}
          <div className="rounded-[8px] border border-[#e2ebf1] bg-[#fafcfd] overflow-hidden">
            <button
              type="button"
              disabled={uploading}
              aria-expanded={manualOpen}
              onClick={() => setManualOpen((prev) => !prev)}
              className="ui-btn flex w-full items-center justify-between border-0 bg-transparent px-3.5 py-2.5 text-left text-xs font-medium text-[#2d4c63] hover:text-[#132a3e] cursor-pointer disabled:opacity-60"
            >
              <span className="flex items-center gap-1.5">
                <ChevronRight
                  className={`h-3.5 w-3.5 transition-transform duration-150 ${
                    manualOpen ? 'rotate-90' : ''
                  }`}
                />
                <span>手动指定驱动类名（可选，默认自动识别 SPI）</span>
              </span>
              {driverClass.trim() ? (
                <span className="rounded-full bg-[#eff6ff] px-2 py-0.5 text-[11px] font-medium text-[#1d4ed8]">
                  已填写
                </span>
              ) : null}
            </button>

            {manualOpen ? (
              <div className="border-t border-[#e7eff5] bg-white px-3.5 py-3 space-y-2.5">
                <FormField error={classError}>
                  <Input
                    ref={classInputRef}
                    id="driverClass"
                    mono
                    allowClear
                    error={Boolean(classError)}
                    value={driverClass}
                    onChange={(e) => {
                      setDriverClass(e.target.value);
                      if (classError) setClassError('');
                      if (uploadError) setUploadError('');
                    }}
                    placeholder="例如 oracle.jdbc.OracleDriver"
                    disabled={uploading}
                  />
                </FormField>

                <div className="space-y-1.5">
                  <div className="text-[11px] text-[#647b8f]">常见驱动类一键填入：</div>
                  <div className="flex flex-wrap gap-1.5">
                    {COMMON_DRIVER_CLASSES.map((item) => (
                      <button
                        key={item.value}
                        type="button"
                        disabled={uploading}
                        onClick={() => {
                          setDriverClass(item.value);
                          setClassError('');
                          setUploadError('');
                          classInputRef.current?.focus();
                        }}
                        className="ui-btn rounded-full border border-[#d6e2ec] bg-[#f4f8fb] px-2.5 py-0.5 text-[11px] font-medium text-[#284860] hover:border-[#2563eb] hover:bg-[#eff6ff] hover:text-[#2563eb] transition-colors cursor-pointer disabled:opacity-50"
                      >
                        {item.label}
                      </button>
                    ))}
                  </div>
                </div>
              </div>
            ) : null}
          </div>

          {uploading ? (
            <div className="space-y-1.5 rounded-[7px] border border-[#cde0db] bg-[#f4fbfa] px-3 py-2.5">
              <div className="flex items-center justify-between text-xs">
                <span className="font-medium text-[#0f5c57]">
                  {uploadProgress < 90
                    ? '正在上传 JAR 文件…'
                    : '正在校验 JAR 并识别 SPI 驱动类…'}
                </span>
                <span className="mon-mono text-[#2563eb]">{uploadProgress}%</span>
              </div>
              <div className="h-1.5 w-full overflow-hidden rounded-full bg-[#d8ece9]">
                <div
                  className="h-full rounded-full bg-[#2563eb] transition-all duration-150"
                  style={{ width: `${Math.max(8, uploadProgress)}%` }}
                />
              </div>
            </div>
          ) : null}
        </div>
      </ModalDialog>

    </>
  );
}
