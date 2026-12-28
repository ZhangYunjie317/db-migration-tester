import React, { useEffect, useMemo, useRef, useState } from 'react';
import {
  AlertTriangle,
  ArrowRight,
  Check,
  ChevronRight,
  Copy,
  Eye,
  Lock,
  Package,
  ShieldCheck,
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

  // 弹窗 2：驱动详情与引用关系
  const [detailDriverId, setDetailDriverId] = useState('');

  // 弹窗 3：删除依赖拦截弹窗
  const [blockedDriverId, setBlockedDriverId] = useState('');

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
        if (!nameMatch && !classMatch) return false;
      }
      return true;
    });
  }, [driverList, filterType, searchKeyword]);

  const detailDriver = useMemo(
    () => driverList.find((d) => d.id === detailDriverId) || null,
    [driverList, detailDriverId],
  );

  const blockedDriver = useMemo(
    () => driverList.find((d) => d.id === blockedDriverId) || null,
    [driverList, blockedDriverId],
  );

  const blockedDriverRefs = useMemo(
    () => (blockedDriver ? sourcesByDriver.get(blockedDriver.id) || [] : []),
    [blockedDriver, sourcesByDriver],
  );

  // 若后台刷新后依赖已解除，自动关闭拦截弹窗
  useEffect(() => {
    if (blockedDriverId && (!blockedDriver || blockedDriverRefs.length === 0)) {
      setBlockedDriverId('');
    }
  }, [blockedDriverId, blockedDriver, blockedDriverRefs.length]);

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
      Boolean(detailDriverId) ||
      Boolean(blockedDriverId) ||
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
  }, [active, uploadOpen, detailDriverId, blockedDriverId]);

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
      if (uploaded?.id) {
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
      setBlockedDriverId(driver.id);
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
    setDetailDriverId('');
    setBlockedDriverId('');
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
            <div className="mx-auto mb-3 flex h-14 w-14 items-center justify-center rounded-2xl bg-[#e6f7f5] text-[#006e68]">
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

      {/* 主视图卡片：已安装驱动 */}
      <div className="card">
        <div className="flex flex-wrap items-start justify-between gap-3 pb-4 border-b border-[#edf2f6]">
          <div className="min-w-0">
            <div className="flex flex-wrap items-center gap-2.5">
              <h2 className="m-0">已安装 JDBC 驱动</h2>
              <span className="inline-flex items-center rounded-full border border-[#d5e2ec] bg-[#f4f8fb] px-2.5 py-0.5 text-xs text-[#4b6478]">
                共 {counts.all} 个 · 内置 {counts.builtin} · 自定义 {counts.custom}
              </span>
            </div>
            <p className="mt-1.5 mb-0 text-xs text-[#5d7487]">
              平台已预置 Oracle 与 openGauss 内置驱动；如需其他版本，可点击右侧上传或直接将{' '}
              <code className="rounded bg-[#f1f5f9] px-1 py-0.5 text-[#1e3a4f]">.jar</code>{' '}
              文件拖入页面任意位置。
            </p>
          </div>

          <Button
            variant="primary"
            size="sm"
            onClick={() => openUploadModal()}
          >
            <Upload className="h-3.5 w-3.5" />
            <span>上传 JDBC 驱动</span>
          </Button>
        </div>

        {/* 筛选与搜索栏 */}
        <div className="flex flex-wrap items-center justify-between gap-3 py-3.5">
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

          <div className="w-full sm:w-72">
            <SearchInput
              id="driverSearch"
              size="sm"
              value={searchKeyword}
              onChange={(e) => setSearchKeyword(e.target.value)}
              placeholder="搜索文件名或驱动类名…"
            />
          </div>
        </div>

        {/* 驱动列表表格 */}
        <div className="table-wrap">
          <table className="w-full min-w-[820px]">
            <thead>
              <tr>
                <th className="min-w-[210px]">驱动文件 / 来源</th>
                <th className="min-w-[230px]">驱动类名</th>
                <th className="whitespace-nowrap">关联数据源</th>
                <th className="whitespace-nowrap">体积 / 安装时间</th>
                <th className="whitespace-nowrap text-right">操作</th>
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

                  return (
                    <tr
                      key={x.id}
                      className={`group${isNew ? ' row-just-added' : ''}`}
                    >
                      <td>
                        <div className="flex items-center gap-2.5 min-w-[200px]">
                          <span
                            className={
                              builtin
                                ? 'flex h-8 w-8 shrink-0 items-center justify-center rounded-lg bg-[#e6f7f5] text-[#0f766e]'
                                : 'flex h-8 w-8 shrink-0 items-center justify-center rounded-lg bg-[#edf3f8] text-[#355a75]'
                            }
                          >
                            {builtin ? (
                              <ShieldCheck className="h-4 w-4" />
                            ) : (
                              <Package className="h-4 w-4" />
                            )}
                          </span>
                          <div className="min-w-0">
                            <div className="flex flex-wrap items-center gap-1.5">
                              <span className="font-medium text-[#132a3e] break-words">
                                {x.name}
                              </span>
                              <span
                                className={
                                  builtin
                                    ? 'inline-flex items-center rounded-full border border-[#bce8e2] bg-[#e6f7f5] px-2 py-0.5 text-[11px] font-medium text-[#0b6b5c] leading-none shrink-0'
                                    : 'inline-flex items-center rounded-full border border-[#d5e2ec] bg-[#f0f5f9] px-2 py-0.5 text-[11px] font-medium text-[#365773] leading-none shrink-0'
                                }
                              >
                                {builtin ? '内置' : '自定义'}
                              </span>
                            </div>
                          </div>
                        </div>
                      </td>

                      <td className="min-w-[230px]">
                        <div className="inline-flex items-center gap-1.5 max-w-full">
                          <code
                            className="mon-mono text-[12.5px] text-[#1e3a4f] whitespace-nowrap"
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
                                  : 'text-[#647b8f] opacity-0 group-hover:opacity-100 focus:opacity-100 hover:bg-[#e8eff4] hover:text-[#132a3e]'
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

                      <td className="whitespace-nowrap">
                        {refs.length > 0 ? (
                          <button
                            type="button"
                            onClick={() => setDetailDriverId(x.id)}
                            className="ui-btn inline-flex items-center gap-1 rounded-full border border-[#bce3dd] bg-[#eefaf8] px-2.5 py-0.5 text-xs font-medium text-[#0b6b5c] hover:bg-[#ddf4f0] transition-colors cursor-pointer"
                          >
                            <span>{refs.length} 个数据源</span>
                            <ChevronRight className="h-3 w-3" />
                          </button>
                        ) : (
                          <span className="text-xs text-[#8095a6]">未被引用</span>
                        )}
                      </td>

                      <td className="whitespace-nowrap">
                        <div className="mon-mono text-xs text-[#2b485e]">
                          {formatDriverSize(x, builtin)}
                        </div>
                        <div className="text-[11px] text-[#738a9c] mt-0.5">
                          {formatCreatedAt(x.createdAt, builtin)}
                        </div>
                      </td>

                      <td className="cell-actions text-right">
                        <div className="inline-flex items-center justify-end gap-1.5">
                          <Button
                            variant="outline"
                            size="xs"
                            onClick={() => setDetailDriverId(x.id)}
                          >
                            <Eye className="h-3.5 w-3.5" />
                            <span>详情</span>
                          </Button>

                          {builtin ? (
                            <span
                              className="inline-flex items-center gap-1 pl-1 text-xs text-[#8095a6] select-none"
                              title="平台内置驱动随应用打包，不可删除"
                            >
                              <Lock className="h-3.5 w-3.5" />
                              <span>不可删</span>
                            </span>
                          ) : refs.length > 0 ? (
                            <Button
                              variant="outline"
                              size="xs"
                              title={`正被 ${refs.length} 个数据源引用，点击查看详情`}
                              className="border-[#e7c5a1] bg-[#fffaf2] text-[#9a5b00] hover:bg-[#fff2dc] hover:border-[#d9a46b] hover:text-[#7c4700]"
                              onClick={() => handleDeleteClick(x)}
                            >
                              <Trash2 className="h-3.5 w-3.5" />
                              <span>删除</span>
                            </Button>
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
                  );
                })
              ) : (
                <tr>
                  <td colSpan={5} className="py-10 text-center">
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
          <div className="mt-3.5 flex flex-wrap items-center justify-between gap-2 text-xs text-[#647b8f]">
            <span>提示：安装新驱动后，可在「数据源管理」中绑定并执行连接测试。</span>
            <button
              type="button"
              onClick={navigateToSources}
              className="ui-btn inline-flex items-center gap-1 border-0 bg-transparent p-0 font-medium text-[#006e68] hover:text-[#00524d] hover:underline cursor-pointer"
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
          <span className="flex h-6 w-6 items-center justify-center rounded-md bg-[#e6f7f5] text-[#006e68]">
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
                <span className="rounded-full bg-[#e6f7f5] px-2 py-0.5 text-[11px] font-medium text-[#0f766e]">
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
                        className="ui-btn rounded-full border border-[#d6e2ec] bg-[#f4f8fb] px-2.5 py-0.5 text-[11px] font-medium text-[#284860] hover:border-[#006e68] hover:bg-[#e6f7f5] hover:text-[#006e68] transition-colors cursor-pointer disabled:opacity-50"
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
                <span className="mon-mono text-[#006e68]">{uploadProgress}%</span>
              </div>
              <div className="h-1.5 w-full overflow-hidden rounded-full bg-[#d8ece9]">
                <div
                  className="h-full rounded-full bg-[#006e68] transition-all duration-150"
                  style={{ width: `${Math.max(8, uploadProgress)}%` }}
                />
              </div>
            </div>
          ) : null}
        </div>
      </ModalDialog>

      {/* 弹窗 2：驱动详情与引用关系（560px 信息弹窗） */}
      <ModalDialog
        open={Boolean(detailDriver)}
        onClose={() => setDetailDriverId('')}
        title="驱动详情与引用关系"
        size="md"
        fullscreenable={false}
        headerExtra={
          detailDriver ? (
            <span
              className={
                isBuiltinDriver(detailDriver)
                  ? 'mr-1 inline-flex items-center rounded-full border border-[#bce8e2] bg-[#e6f7f5] px-2 py-0.5 text-[11px] font-medium text-[#0b6b5c]'
                  : 'mr-1 inline-flex items-center rounded-full border border-[#d5e2ec] bg-[#f0f5f9] px-2 py-0.5 text-[11px] font-medium text-[#365773]'
              }
            >
              {isBuiltinDriver(detailDriver) ? '内置驱动' : '自定义驱动'}
            </span>
          ) : null
        }
        footer={
          <div className="flex w-full items-center justify-between gap-2">
            {onNavigate ? (
              <button
                type="button"
                onClick={navigateToSources}
                className="ui-btn inline-flex items-center gap-1 border-0 bg-transparent p-0 text-xs font-medium text-[#006e68] hover:underline cursor-pointer"
              >
                <span>前往数据源管理</span>
                <ArrowRight className="h-3.5 w-3.5" />
              </button>
            ) : (
              <span />
            )}
            <Button
              variant="outline"
              size="sm"
              onClick={() => setDetailDriverId('')}
            >
              关闭
            </Button>
          </div>
        }
      >
        {detailDriver ? (() => {
          const builtin = isBuiltinDriver(detailDriver);
          const refs = sourcesByDriver.get(detailDriver.id) || [];
          const isCopied = copiedId === detailDriver.id;
          return (
            <div className="space-y-4">
              <div className="grid grid-cols-1 sm:grid-cols-2 gap-3 rounded-[8px] border border-[#e2ebf1] bg-[#fafcfd] p-3.5 text-xs">
                <div className="sm:col-span-2">
                  <div className="text-[#647b8f]">驱动名称 / 文件</div>
                  <div className="mt-0.5 font-medium text-[#132a3e] text-[13px] break-all">
                    {detailDriver.name}
                  </div>
                </div>
                <div className="sm:col-span-2">
                  <div className="text-[#647b8f]">驱动类名</div>
                  <div className="mt-0.5 flex items-center gap-2">
                    <code className="mon-mono text-[#132a3e] break-all">
                      {detailDriver.class}
                    </code>
                    {detailDriver.class ? (
                      <Button
                        variant="outline"
                        size="xs"
                        className="h-6 px-2 text-[11px]"
                        onClick={() => handleCopyClass(detailDriver)}
                      >
                        {isCopied ? (
                          <>
                            <Check className="h-3 w-3 text-[#0b6b5c]" />
                            <span>已复制</span>
                          </>
                        ) : (
                          <>
                            <Copy className="h-3 w-3" />
                            <span>复制</span>
                          </>
                        )}
                      </Button>
                    ) : null}
                  </div>
                </div>
                <div>
                  <div className="text-[#647b8f]">文件体积</div>
                  <div className="mt-0.5 mon-mono text-[#132a3e]">
                    {formatDriverSize(detailDriver, builtin)}
                  </div>
                </div>
                <div>
                  <div className="text-[#647b8f]">安装时间</div>
                  <div className="mt-0.5 text-[#132a3e]">
                    {formatCreatedAt(detailDriver.createdAt, builtin)}
                  </div>
                </div>
              </div>

              <div className="space-y-2">
                <div className="text-xs font-semibold text-[#3b556a]">
                  关联数据源（{refs.length}）
                </div>
                {refs.length > 0 ? (
                  <div className="space-y-2">
                    {refs.map((s) => (
                      <div
                        key={s.id}
                        className="rounded-[7px] border border-[#dce6ee] bg-[#f8fbfd] px-3 py-2"
                      >
                        <div className="flex items-center justify-between gap-2">
                          <span className="font-medium text-[#132a3e] text-[13px] truncate">
                            {s.name}
                          </span>
                          {renderRoleBadge(s.role)}
                        </div>
                        {s.url ? (
                          <div className="mt-1 mon-mono text-xs text-[#5d7487] break-all">
                            {s.url}
                          </div>
                        ) : null}
                      </div>
                    ))}
                  </div>
                ) : (
                  <div className="rounded-[7px] border border-dashed border-[#cfdce6] bg-[#f8fbfd] px-4 py-5 text-center text-xs text-[#647b8f]">
                    暂无数据源引用该驱动，可在「数据源管理」中新建或编辑数据源时选用。
                  </div>
                )}
              </div>
            </div>
          );
        })() : null}
      </ModalDialog>

      {/* 弹窗 3：删除依赖拦截引导弹窗（480px 警告态） */}
      <ModalDialog
        open={Boolean(blockedDriver && blockedDriverRefs.length > 0)}
        onClose={() => setBlockedDriverId('')}
        title="无法删除：该驱动仍被数据源引用"
        titleIcon={
          <span className="flex h-6 w-6 items-center justify-center rounded-md bg-[#fff4d8] text-[#b45309]">
            <AlertTriangle className="h-3.5 w-3.5" />
          </span>
        }
        size="sm"
        fullscreenable={false}
        footer={
          <>
            <Button
              variant="outline"
              size="sm"
              onClick={() => setBlockedDriverId('')}
            >
              我知道了
            </Button>
            {onNavigate ? (
              <Button
                variant="primary"
                size="sm"
                onClick={navigateToSources}
              >
                <span>前往数据源管理</span>
                <ArrowRight className="h-3.5 w-3.5" />
              </Button>
            ) : null}
          </>
        }
      >
        {blockedDriver ? (() => {
          const refs = sourcesByDriver.get(blockedDriver.id) || [];
          return (
            <div className="space-y-3">
              <div className="rounded-[6px] border border-[#dce6ee] bg-[#f4f8fa] px-2.5 py-2 text-xs text-[#1c3a50] break-all">
                <div className="font-medium text-[#132a3e]">{blockedDriver.name}</div>
                <div className="mon-mono text-[11px] text-[#52687c] mt-0.5">
                  {blockedDriver.class}
                </div>
              </div>

              <p className="m-0 text-[13px] text-[#4f667a] leading-relaxed">
                以下 {refs.length} 个数据源正在使用此驱动，请先切换它们的驱动或删除对应数据源后再尝试删除：
              </p>

              <div className="max-h-48 overflow-y-auto space-y-1.5">
                {refs.map((s) => (
                  <div
                    key={s.id}
                    className="rounded-[6px] border border-[#e6edf3] bg-[#fafcfd] px-2.5 py-2"
                  >
                    <div className="flex items-center justify-between gap-2">
                      <span className="text-xs font-medium text-[#132a3e] truncate">
                        {s.name}
                      </span>
                      {renderRoleBadge(s.role)}
                    </div>
                    {s.url ? (
                      <div className="mt-0.5 mon-mono text-[11px] text-[#647b8f] truncate">
                        {s.url}
                      </div>
                    ) : null}
                  </div>
                ))}
              </div>
            </div>
          );
        })() : null}
      </ModalDialog>
    </>
  );
}
