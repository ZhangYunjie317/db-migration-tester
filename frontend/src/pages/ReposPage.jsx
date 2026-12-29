import React, { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import {
  AlertCircle,
  AlertTriangle,
  ArrowRight,
  Check,
  CheckCircle2,
  ChevronRight,
  Copy,
  FolderGit2,
  FolderPlus,
  FolderSearch,
  GitBranch,
  GitCompareArrows,
  Layers,
  Loader2,
  Pencil,
  Plus,
  RefreshCw,
  Save,
  SlidersHorizontal,
  Sparkles,
  Trash2,
} from 'lucide-react';
import { api } from '../api/client';
import { copyTextSafe } from '../utils/clipboard';
import ModalDialog from '../components/ModalDialog';
import {
  Button,
  Checkbox,
  FormField,
  Input,
  SearchInput,
  Segmented,
  Select,
} from '../components/ui';

const EMPTY_ARRAY = [];

function setsEqual(a, b) {
  if (a === b) return true;
  if (!a || !b || a.size !== b.size) return false;
  for (const v of a) {
    if (!b.has(v)) return false;
  }
  return true;
}

const BATCH_MODE_OPTIONS = [
  { value: 'keep', label: '保持原值' },
  { value: 'set', label: '统一修改' },
  { value: 'clear', label: '清空' },
];

function stripWrappingQuotes(raw) {
  let s = String(raw ?? '').trim();
  while (
    s.length >= 2 &&
    ((s.startsWith('"') && s.endsWith('"')) ||
      (s.startsWith("'") && s.endsWith("'")))
  ) {
    s = s.slice(1, -1).trim();
  }
  return s;
}

function normalizeRepoPath(raw) {
  let cleaned = stripWrappingQuotes(raw);
  if (!cleaned) return '';
  if (/^[a-zA-Z]:/.test(cleaned)) {
    cleaned = cleaned.replace(/\//g, '\\');
    if (cleaned.length > 3) {
      cleaned = cleaned.replace(/\\+$/, '');
    }
    return cleaned.toLowerCase();
  }
  if (cleaned.length > 1) {
    cleaned = cleaned.replace(/\/+$/, '');
  }
  return cleaned;
}

function basenameOfPath(raw) {
  const cleaned = stripWrappingQuotes(raw).replace(/[\\/]+$/, '');
  if (!cleaned) return '';
  const parts = cleaned.split(/[\\/]/).filter(Boolean);
  return parts[parts.length - 1] || '';
}

function formatMiddlePath(raw, maxLen = 42) {
  const s = String(raw || '').trim();
  if (!s || s.length <= maxLen) return s;
  const sep = s.includes('\\') ? '\\' : '/';
  const parts = s.split(/[\\/]/).filter(Boolean);
  if (parts.length <= 2) {
    const keep = Math.max(10, Math.floor((maxLen - 1) / 2));
    return `${s.slice(0, keep)}…${s.slice(-keep)}`;
  }
  const prefix = s.startsWith('/') ? `/${parts[0]}` : parts[0];
  const tailTwo = `${parts[parts.length - 2]}${sep}${parts[parts.length - 1]}`;
  const candidate = `${prefix}${sep}…${sep}${tailTwo}`;
  if (candidate.length <= maxLen + 8) {
    return candidate;
  }
  return `${prefix}${sep}…${sep}${parts[parts.length - 1]}`;
}

function parseEndpointSummary(url) {
  if (!url) return '';
  const oraSvc = url.match(
    /jdbc:oracle:thin:@\/\/(\[[^\]]+\]|[^:/?;\s]+):(\d+)\/([^?;&\s]+)/i,
  );
  if (oraSvc) return `${oraSvc[1]}:${oraSvc[2]} / ${oraSvc[3]}`;
  const oraSid = url.match(
    /jdbc:oracle:thin:@(\[[^\]]+\]|[^:/?;\s]+):(\d+):([^?;&\s]+)/i,
  );
  if (oraSid) return `${oraSid[1]}:${oraSid[2]}:${oraSid[3]}`;
  const generic = url.match(/jdbc:[^:]+:\/\/([^/?;\s]+)\/([^?;\s]+)/i);
  if (generic) return `${generic[1]} / ${generic[2]}`;
  return url;
}

function formatCreatedAt(raw) {
  if (!raw) return '—';
  const d = new Date(raw);
  if (Number.isNaN(d.getTime())) {
    return String(raw).replace('T', ' ').slice(0, 16);
  }
  const pad = (n) => String(n).padStart(2, '0');
  return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())} ${pad(d.getHours())}:${pad(d.getMinutes())}`;
}

function getSourceRoleMeta(role) {
  if (role === 'source') {
    return { badge: 'Oracle / 源', badgeTone: 'amber' };
  }
  if (role === 'target') {
    return { badge: 'GaussDB / 目标', badgeTone: 'brand' };
  }
  return { badge: '未指定', badgeTone: 'neutral' };
}

function buildRoleGroupedSourceOptions(sources, preferredRole) {
  const list = sources || [];
  const preferredGroup =
    preferredRole === 'source' ? '推荐 · Oracle / 源' : '推荐 · GaussDB / 目标';
  const otherGroup =
    preferredRole === 'source' ? '其他 · GaussDB / 目标' : '其他 · Oracle / 源';

  const preferred = [];
  const neutral = [];
  const others = [];

  for (const s of list) {
    const roleMeta = getSourceRoleMeta(s.role);
    const opt = {
      value: s.id,
      label: s.name,
      badge: roleMeta.badge,
      badgeTone: roleMeta.badgeTone,
      description: parseEndpointSummary(s.url) || s.url || undefined,
      searchText: `${s.url || ''} ${s.schema || ''}`,
    };
    if (s.role === preferredRole) {
      preferred.push({ ...opt, group: preferredGroup });
    } else if (!s.role) {
      neutral.push({ ...opt, group: '未指定角色' });
    } else {
      others.push({ ...opt, group: otherGroup });
    }
  }

  return [...preferred, ...neutral, ...others];
}

function normalizeBranchProbe(res) {
  const branches = [];
  const tags = [];
  let current = '';

  const pushEntry = (entry, fallbackType = '', currentHint = '') => {
    if (!entry) return;
    if (typeof entry === 'string') {
      const name = entry.trim();
      if (!name) return;
      const isTag = fallbackType === 'tag' || name.startsWith('refs/tags/');
      if (isTag) tags.push(name);
      else branches.push(name);
      if (!current && currentHint && name === currentHint) {
        current = name;
      }
      return;
    }
    if (typeof entry === 'object') {
      const name = String(entry.name || entry.ref || entry.id || '').trim();
      if (!name) return;
      const rawType = entry.type || fallbackType;
      const isTag = rawType === 'tag' || (!rawType && name.startsWith('refs/tags/'));
      if (isTag) tags.push(name);
      else branches.push(name);
      if (entry.current || (currentHint && name === currentHint)) {
        current = name;
      }
    }
  };

  if (Array.isArray(res)) {
    for (const item of res) pushEntry(item);
  } else if (res && typeof res === 'object') {
    const hint = typeof res.current === 'string' ? res.current.trim() : '';
    if (hint) current = hint;
    if (Array.isArray(res.branches)) {
      for (const b of res.branches) pushEntry(b, 'branch', hint);
    }
    if (Array.isArray(res.tags)) {
      for (const t of res.tags) pushEntry(t, 'tag', hint);
    }
    if (Array.isArray(res.refs)) {
      for (const r of res.refs) pushEntry(r, '', hint);
    }
  }

  const dedupBranches = [...new Set(branches)];
  const dedupTags = [...new Set(tags)];
  const hasCurrent = Boolean(current);
  const preview = [];
  const seenPreview = new Set();
  if (hasCurrent) {
    const curIsTag = !dedupBranches.includes(current) && dedupTags.includes(current);
    preview.push({ name: current, isTag: curIsTag, isCurrent: true });
    seenPreview.add(`${curIsTag ? 'tag' : 'branch'}:${current}`);
  }
  for (const b of dedupBranches) {
    if (preview.length >= 6) break;
    const key = `branch:${b}`;
    if (!seenPreview.has(key)) {
      seenPreview.add(key);
      preview.push({ name: b, isTag: false, isCurrent: false });
    }
  }
  for (const t of dedupTags) {
    if (preview.length >= 8) break;
    const key = `tag:${t}`;
    if (!seenPreview.has(key)) {
      seenPreview.add(key);
      preview.push({ name: t, isTag: true, isCurrent: false });
    }
  }

  return {
    ok: true,
    hasCurrent,
    current: hasCurrent
      ? current
      : dedupBranches[0] || (dedupTags[0] ? `[Tag] ${dedupTags[0]}` : 'HEAD'),
    branchCount: dedupBranches.length,
    tagCount: dedupTags.length,
    totalCount: dedupBranches.length + dedupTags.length,
    preview,
  };
}

function ReposPage({
  repos = EMPTY_ARRAY,
  sources = EMPTY_ARRAY,
  presets = EMPTY_ARRAY,
  caseOptions = EMPTY_ARRAY,
  projectRoot = '',
  setProjectRoot,
  discovered = EMPTY_ARRAY,
  setDiscovered,
  busyKey = '',
  setNotice,
  onSave,
  onDelete,
  onNavigate,
  onOpenServiceCases,
}) {
  const repoList = useMemo(() => repos || EMPTY_ARRAY, [repos]);
  const sourceList = useMemo(() => sources || EMPTY_ARRAY, [sources]);
  const presetList = useMemo(() => presets || EMPTY_ARRAY, [presets]);
  const caseOptionList = useMemo(() => caseOptions || EMPTY_ARRAY, [caseOptions]);
  const discoveredList = useMemo(() => discovered || EMPTY_ARRAY, [discovered]);

  // 主列表筛选、搜索、分页、多选与微交互状态
  const [statusFilter, setStatusFilter] = useState('all'); // 'all' | 'ready' | 'pending'
  const [projectFilter, setProjectFilter] = useState('__all__');
  const [searchKeyword, setSearchKeyword] = useState('');
  const [repoPage, setRepoPage] = useState(1);
  const [repoPageSize, setRepoPageSize] = useState(20);
  const [selectedIds, setSelectedIds] = useState(() => new Set());
  const [copiedId, setCopiedId] = useState('');
  const [justAddedIds, setJustAddedIds] = useState(() => new Set());
  const mountedRef = useRef(true);
  const copyTimerRef = useRef(null);
  const discoverFocusTimerRef = useRef(null);
  const editorFocusTimerRef = useRef(null);
  const lastScannedRootRef = useRef('');

  useEffect(() => {
    mountedRef.current = true;
    return () => {
      mountedRef.current = false;
      if (copyTimerRef.current) window.clearTimeout(copyTimerRef.current);
      if (discoverFocusTimerRef.current) {
        window.clearTimeout(discoverFocusTimerRef.current);
      }
      if (editorFocusTimerRef.current) {
        window.clearTimeout(editorFocusTimerRef.current);
      }
    };
  }, []);

  // Git 路径探测结果缓存（按 repo.id 存储）
  const [gitProbeMap, setGitProbeMap] = useState(() => ({}));
  const [probingRowIds, setProbingRowIds] = useState(() => new Set());
  const [checkingAll, setCheckingAll] = useState(false);
  const activeProbes = useRef(new Set());
  const paths = useMemo(() => new Map(repoList.map(r => [r.id, r.path])), [repoList]);
  const livePaths = useRef(paths);
  useEffect(() => { livePaths.current = paths; }, [paths]);

  // 弹窗 1：扫描目录批量导入
  const [discoverOpen, setDiscoverOpen] = useState(false);
  const [discoverRootErr, setDiscoverRootErr] = useState('');
  const [discovering, setDiscovering] = useState(false);
  const [discoverScanned, setDiscoverScanned] = useState(
    () => discoveredList.length > 0,
  );
  const [discoverEmptyHint, setDiscoverEmptyHint] = useState('');
  const [discoverFilter, setDiscoverFilter] = useState('');
  const [hideExistingDiscovered, setHideExistingDiscovered] = useState(true);
  const [discoverSelectedPaths, setDiscoverSelectedPaths] = useState(() => new Set());
  const [discoverPresetProject, setDiscoverPresetProject] = useState('');
  const [discoverPresetSource, setDiscoverPresetSource] = useState('');
  const [discoverPresetTarget, setDiscoverPresetTarget] = useState('');
  const [importingRepos, setImportingRepos] = useState(false);
  const [importProgress, setImportProgress] = useState({ done: 0, total: 0 });
  const [discoverTopError, setDiscoverTopError] = useState('');
  const discoverRootInputRef = useRef(null);

  // 弹窗 2：添加 / 编辑微服务
  const [editorOpen, setEditorOpen] = useState(false);
  const [editingRepoId, setEditingRepoId] = useState('');
  const [editorBaseName, setEditorBaseName] = useState('');
  const [fPath, setFPath] = useState('');
  const [fName, setFName] = useState('');
  const [fProject, setFProject] = useState('');
  const [fSource, setFSource] = useState('');
  const [apiEnv,setApiEnv]=useState({});
  const [fTarget, setFTarget] = useState('');
  const [fieldErrors, setFieldErrors] = useState({});
  const [editorTopError, setEditorTopError] = useState('');
  const [editorSubmitting, setEditorSubmitting] = useState(false);
  const [probingEditorPath, setProbingEditorPath] = useState(false);
  const [editorProbeResult, setEditorProbeResult] = useState(null);
  const editorProbeSeqRef = useRef(0);
  const editorPathRef = useRef(null);
  const editorNameRef = useRef(null);
  const editorSourceRef = useRef(null);
  const editorTargetRef = useRef(null);
  const editorProbeBannerRef = useRef(null);

  // 弹窗 3：微服务详情与关联资产
  const [detailRepoId, setDetailRepoId] = useState('');

  // 弹窗 4：批量设置项目 / 数据源
  const [batchOpen, setBatchOpen] = useState(false);
  const [batchProjectMode, setBatchProjectMode] = useState('keep');
  const [batchSourceMode, setBatchSourceMode] = useState('keep');
  const [batchTargetMode, setBatchTargetMode] = useState('keep');
  const [batchProjectVal, setBatchProjectVal] = useState('');
  const [batchSourceVal, setBatchSourceVal] = useState('');
  const [batchTargetVal, setBatchTargetVal] = useState('');
  const [batchError, setBatchError] = useState('');
  const [batchSubmitting, setBatchSubmitting] = useState(false);
  const [batchProgress, setBatchProgress] = useState({ done: 0, total: 0 });

  // 数据源映射与按角色分组选项
  const sourceMap = useMemo(() => {
    const map = new Map();
    for (const s of sourceList) {
      if (s?.id) map.set(s.id, s);
    }
    return map;
  }, [sourceList]);

  const sourceSelectOptions = useMemo(
    () => buildRoleGroupedSourceOptions(sourceList, 'source'),
    [sourceList],
  );

  const targetSelectOptions = useMemo(
    () => buildRoleGroupedSourceOptions(sourceList, 'target'),
    [sourceList],
  );

  // 推荐默认双库（创建态一键填入）
  const recommendedPair = useMemo(() => {
    const firstSource = sourceList.find((s) => s.role === 'source') || null;
    const firstTarget = sourceList.find((s) => s.role === 'target') || null;
    if (firstSource && firstTarget && firstSource.id !== firstTarget.id) {
      return { source: firstSource, target: firstTarget };
    }
    return null;
  }, [sourceList]);

  // 已有规范化路径集合（用于防重判断）
  const existingPathMap = useMemo(() => {
    const map = new Map();
    for (const r of repoList) {
      const norm = normalizeRepoPath(r.path);
      if (norm && !map.has(norm)) {
        map.set(norm, r);
      }
    }
    return map;
  }, [repoList]);

  // 已有项目去重列表
  const distinctProjects = useMemo(() => {
    const set = new Set();
    for (const r of repoList) {
      const p = String(r.project || '').trim();
      if (p) set.add(p);
    }
    return Array.from(set);
  }, [repoList]);

  // 按微服务统计关联 SQL 用例与参数预设
  const caseCountByService = useMemo(() => {
    const map = new Map();
    for (const c of caseOptionList) {
      const svc = String(c?.service || '').trim();
      if (svc) {
        map.set(svc, (map.get(svc) || 0) + 1);
      }
    }
    return map;
  }, [caseOptionList]);

  const presetsByRepoId = useMemo(() => {
    const byScope = new Map();
    for (const p of presetList) {
      if (!p?.scope) continue;
      if (!byScope.has(p.scope)) byScope.set(p.scope, []);
      byScope.get(p.scope).push(p);
    }
    const map = new Map();
    for (const r of repoList) {
      const matched = [];
      const repoPresets = byScope.get(`repo:${r.id}`);
      if (repoPresets) {
        for (const p of repoPresets) {
          matched.push({ ...p, level: '微服务级' });
        }
      }
      if (r.project) {
        const projPresets = byScope.get(`project:${r.project}`);
        if (projPresets) {
          for (const p of projPresets) {
            matched.push({ ...p, level: '项目级' });
          }
        }
      }
      map.set(r.id, matched);
    }
    return map;
  }, [repoList, presetList]);

  // 数据源被删除时自动清理扫描/批量弹窗中的失效预设 ID
  useEffect(() => {
    if (discoverPresetSource && !sourceMap.has(discoverPresetSource)) {
      setDiscoverPresetSource('');
    }
    if (discoverPresetTarget && !sourceMap.has(discoverPresetTarget)) {
      setDiscoverPresetTarget('');
    }
    if (batchSourceVal && !sourceMap.has(batchSourceVal)) {
      setBatchSourceVal('');
    }
    if (batchTargetVal && !sourceMap.has(batchTargetVal)) {
      setBatchTargetVal('');
    }
  }, [
    sourceMap,
    discoverPresetSource,
    discoverPresetTarget,
    batchSourceVal,
    batchTargetVal,
  ]);

  const isRepoReady = useCallback(
    (r) =>
      Boolean(
        r?.source &&
          r?.target &&
          sourceMap.has(r.source) &&
          sourceMap.has(r.target) &&
          r.source !== r.target,
      ),
    [sourceMap],
  );

  // 统计概览
  const summaryCounts = useMemo(() => {
    let ready = 0;
    let unassignedProject = 0;
    for (const r of repoList) {
      if (isRepoReady(r)) ready += 1;
      if (!String(r.project || '').trim()) unassignedProject += 1;
    }
    return {
      total: repoList.length,
      ready,
      pending: repoList.length - ready,
      projectCount: distinctProjects.length,
      unassignedProject,
    };
  }, [repoList, isRepoReady, distinctProjects.length]);

  // 项目下拉筛选选项
  const projectFilterOptions = useMemo(() => {
    const opts = [
      {
        value: '__all__',
        label: `全部项目 (${summaryCounts.projectCount})`,
      },
      ...distinctProjects.map((p) => ({
        value: p,
        label: `项目 · ${p}`,
      })),
    ];
    if (summaryCounts.unassignedProject > 0) {
      opts.push({
        value: '__none__',
        label: `未归类项目 (${summaryCounts.unassignedProject})`,
      });
    }
    return opts;
  }, [distinctProjects, summaryCounts.projectCount, summaryCounts.unassignedProject]);

  // 当已有项目变化导致当前筛选项目不存在时复位
  useEffect(() => {
    if (
      projectFilter !== '__all__' &&
      projectFilter !== '__none__' &&
      !distinctProjects.includes(projectFilter)
    ) {
      setProjectFilter('__all__');
    }
    if (projectFilter === '__none__' && summaryCounts.unassignedProject === 0) {
      setProjectFilter('__all__');
    }
  }, [projectFilter, distinctProjects, summaryCounts.unassignedProject]);

  // 过滤后的微服务列表
  const filteredRepos = useMemo(() => {
    const kw = searchKeyword.trim().toLowerCase();
    return repoList.filter((r) => {
      const ready = isRepoReady(r);
      if (statusFilter === 'ready' && !ready) return false;
      if (statusFilter === 'pending' && ready) return false;

      const proj = String(r.project || '').trim();
      if (projectFilter === '__none__' && proj) return false;
      if (
        projectFilter !== '__all__' &&
        projectFilter !== '__none__' &&
        proj !== projectFilter
      ) {
        return false;
      }

      if (kw) {
        const src = sourceMap.get(r.source);
        const tgt = sourceMap.get(r.target);
        const hay = [
          r.name,
          proj || '默认项目',
          r.path,
          src?.name,
          tgt?.name,
        ]
          .filter(Boolean)
          .join(' ')
          .toLowerCase();
        if (!hay.includes(kw)) return false;
      }
      return true;
    });
  }, [repoList, statusFilter, projectFilter, searchKeyword, isRepoReady, sourceMap]);

  // 只保留筛选范围内的勾选。清除筛选后不恢复之前排除的行。
  useEffect(() => {
    const liveIds = new Set(filteredRepos.map(r => r.id));
    setSelectedIds((prev) => {
      if (prev.size === 0) return prev;
      let changed = false;
      const next = new Set();
      for (const id of prev) {
        if (liveIds.has(id)) next.add(id);
        else changed = true;
      }
      return changed ? next : prev;
    });
    if (detailRepoId && !paths.has(detailRepoId)) setDetailRepoId('');
  }, [filteredRepos, paths, detailRepoId]);

  // 新增/更新行高亮自动消退
  useEffect(() => {
    if (justAddedIds.size === 0) return undefined;
    const timer = window.setTimeout(() => setJustAddedIds(new Set()), 2800);
    return () => window.clearTimeout(timer);
  }, [justAddedIds]);

  // 编辑弹窗内探测反馈条滚入视口
  useEffect(() => {
    if (
      editorProbeResult &&
      editorProbeBannerRef.current &&
      typeof editorProbeBannerRef.current.scrollIntoView === 'function'
    ) {
      editorProbeBannerRef.current.scrollIntoView({
        behavior: 'smooth',
        block: 'nearest',
      });
    }
  }, [editorProbeResult]);

  // 过滤后重置页码并做分页切片
  useEffect(() => {
    setRepoPage(1);
  }, [statusFilter, projectFilter, searchKeyword]);

  const totalRepoPages = Math.max(
    1,
    Math.ceil(filteredRepos.length / repoPageSize),
  );
  const safeRepoPage = Math.min(repoPage, totalRepoPages);

  useEffect(() => {
    if (repoPage > totalRepoPages) {
      setRepoPage(totalRepoPages);
    }
  }, [repoPage, totalRepoPages]);

  const pagedRepos = useMemo(() => {
    if (filteredRepos.length <= 20 && safeRepoPage === 1) {
      return filteredRepos;
    }
    const start = (safeRepoPage - 1) * repoPageSize;
    return filteredRepos.slice(start, start + repoPageSize);
  }, [filteredRepos, safeRepoPage, repoPageSize]);

  // 同步外部 discovered 变化：仅在 discoveredList 变化时默认勾选新仓库；
  // existingPathMap 更新时只裁剪已变为已存在的路径，不覆写用户手动取消勾选的项
  const decoratedDiscovered = useMemo(
    () =>
      discoveredList.map((item) => {
        const norm = normalizeRepoPath(item.path);
        const exists = Boolean(norm && existingPathMap.has(norm));
        return { ...item, normPath: norm, exists };
      }),
    [discoveredList, existingPathMap],
  );

  const existingPathMapRef = useRef(existingPathMap);
  existingPathMapRef.current = existingPathMap;

  useEffect(() => {
    if (discoveredList.length > 0) {
      setDiscoverScanned(true);
    }
    const nextSelected = new Set();
    const curExisting = existingPathMapRef.current;
    for (const item of discoveredList) {
      const norm = normalizeRepoPath(item.path);
      if (norm && !curExisting.has(norm)) {
        nextSelected.add(item.path);
      }
    }
    setDiscoverSelectedPaths((prev) =>
      setsEqual(prev, nextSelected) ? prev : nextSelected,
    );
  }, [discoveredList]);

  useEffect(() => {
    setDiscoverSelectedPaths((prev) => {
      if (prev.size === 0) return prev;
      let changed = false;
      const next = new Set();
      for (const path of prev) {
        const norm = normalizeRepoPath(path);
        if (norm && !existingPathMap.has(norm)) {
          next.add(path);
        } else {
          changed = true;
        }
      }
      return changed ? next : prev;
    });
  }, [existingPathMap]);

  // 扫描结果中的统计与过滤
  const discoverNewItems = useMemo(
    () => decoratedDiscovered.filter((d) => !d.exists),
    [decoratedDiscovered],
  );

  const discoverExistingCount =
    decoratedDiscovered.length - discoverNewItems.length;

  const visibleDiscovered = useMemo(() => {
    const kw = discoverFilter.trim().toLowerCase();
    return decoratedDiscovered.filter((d) => {
      if (hideExistingDiscovered && d.exists) return false;
      if (kw && !`${d.name || ''} ${d.path || ''}`.toLowerCase().includes(kw)) {
        return false;
      }
      return true;
    });
  }, [decoratedDiscovered, hideExistingDiscovered, discoverFilter]);

  const visibleNewItems = useMemo(() => visibleDiscovered.filter(item => !item.exists), [visibleDiscovered]);
  useEffect(() => {
    const visiblePaths = new Set(visibleNewItems.map(item => item.path));
    setDiscoverSelectedPaths(prev => {
      const next = new Set([...prev].filter(path => visiblePaths.has(path)));
      return prev.size === next.size ? prev : next;
    });
  }, [visibleNewItems]);

  const discoverSelectedNewCount = useMemo(
    () =>
      visibleNewItems.reduce(
        (acc, item) => acc + (discoverSelectedPaths.has(item.path) ? 1 : 0),
        0,
      ),
    [visibleNewItems, discoverSelectedPaths],
  );

  const discoverSelectAllState =
    visibleNewItems.length > 0 &&
    discoverSelectedNewCount === visibleNewItems.length
      ? true
      : discoverSelectedNewCount > 0
        ? 'indeterminate'
        : false;

  const discoverPresetConflict = Boolean(
    discoverPresetSource &&
      discoverPresetTarget &&
      discoverPresetSource === discoverPresetTarget,
  );

  // 主表筛选结果全选态
  const visibleSelectedCount = useMemo(
    () =>
      filteredRepos.reduce(
        (acc, r) => acc + (selectedIds.has(r.id) ? 1 : 0),
        0,
      ),
    [filteredRepos, selectedIds],
  );

  const tableSelectAllState =
    filteredRepos.length > 0 && visibleSelectedCount === filteredRepos.length
      ? true
      : visibleSelectedCount > 0
        ? 'indeterminate'
        : false;

  const detailRepo = useMemo(
    () => repoList.find((r) => r.id === detailRepoId) || null,
    [repoList, detailRepoId],
  );

  // 高亮新加入/修改的行辅助方法
  const highlightRepos = useCallback((ids) => {
    const valid = (ids || []).filter(Boolean);
    if (valid.length > 0) {
      setJustAddedIds(new Set(valid));
    }
  }, []);

  // 复制本地路径
  const handleCopyPath = async (repo) => {
    const text = repo?.path || '';
    if (!text) return;
    const ok = await copyTextSafe(text);
    if (!mountedRef.current) return;
    if (ok) {
      setCopiedId(repo.id);
      if (copyTimerRef.current) window.clearTimeout(copyTimerRef.current);
      copyTimerRef.current = window.setTimeout(() => {
        if (mountedRef.current) {
          setCopiedId((cur) => (cur === repo.id ? '' : cur));
        }
      }, 1600);
    } else if (setNotice) {
      setNotice('复制失败，请手动选中路径复制。', 'warn');
    }
  };

  // 单行 / 详情页即时探测 Git 仓库状态
  const probeRepoStatus = useCallback(
    async (repo, { silent = false } = {}) => {
      if (!repo?.id || !repo.path || activeProbes.current.has(repo.id) ||
          livePaths.current.get(repo.id) !== repo.path) return;
      activeProbes.current.add(repo.id);
      setProbingRowIds((prev) => {
        const next = new Set(prev);
        next.add(repo.id);
        return next;
      });
      try {
        const res = await api('branches', { path: repo.path });
        if (!mountedRef.current || livePaths.current.get(repo.id) !== repo.path) return;
        const summary = { ...normalizeBranchProbe(res), path: repo.path };
        setGitProbeMap((prev) => ({ ...prev, [repo.id]: summary }));
        if (!silent && setNotice) {
          setNotice(
            `检测通过：「${repo.name}」${summary.hasCurrent ? `当前分支 ${summary.current}` : 'Detached HEAD'}（${summary.branchCount} 分支 / ${summary.tagCount} 标签）`,
            'success',
          );
        }
        return true;
      } catch (e) {
        if (!mountedRef.current || livePaths.current.get(repo.id) !== repo.path) return;
        const msg = e?.message || String(e);
        setGitProbeMap((prev) => ({
          ...prev,
          [repo.id]: { ok: false, error: msg, path: repo.path },
        }));
        if (!silent && setNotice) {
          setNotice(`「${repo.name}」Git 路径检测失败：${msg}`, 'warn');
        }
        return false;
      } finally {
        activeProbes.current.delete(repo.id);
        if (mountedRef.current) {
          setProbingRowIds((prev) => {
            const next = new Set(prev);
            next.delete(repo.id);
            return next;
          });
        }
      }
    },
    [setNotice],
  );

  // 全部检测仅由按钮触发。限制同时读取的本地仓库数量。
  const checkAll = async () => {
    if (checkingAll || activeProbes.current.size || !repoList.length) return;
    setCheckingAll(true);
    let cursor = 0;
    let passed = 0;
    let failed = 0;
    const worker = async () => {
      while (mountedRef.current && cursor < repoList.length) {
        const result = await probeRepoStatus(repoList[cursor++], { silent: true });
        if (result === true) passed++;
        if (result === false) failed++;
      }
    };
    try {
      await Promise.all(Array.from({ length: Math.min(3, repoList.length) }, worker));
      const skipped = repoList.length - passed - failed;
      if (mountedRef.current) setNotice?.(
        `Git 检测完成，正常 ${passed} 个，异常 ${failed} 个${skipped ? `，跳过 ${skipped} 个` : ''}`,
        failed || skipped ? 'warn' : 'success',
      );
    } finally {
      if (mountedRef.current) setCheckingAll(false);
    }
  };

  // ========================
  // 弹窗 1：扫描目录批量导入
  // ========================
  const openDiscoverModal = () => {
    setDiscoverRootErr('');
    setDiscoverTopError('');
    setDiscoverEmptyHint('');
    setDiscoverFilter('');
    setHideExistingDiscovered(true);
    setDiscoverOpen(true);
    if (discoverFocusTimerRef.current) {
      window.clearTimeout(discoverFocusTimerRef.current);
    }
    discoverFocusTimerRef.current = window.setTimeout(() => {
      discoverRootInputRef.current?.focus();
    }, 30);
  };

  const closeDiscoverModal = () => {
    if (discovering || importingRepos) return;
    setDiscoverOpen(false);
  };

  const handleDiscoverScan = async () => {
    if (discovering || importingRepos) return;
    const cleaned = stripWrappingQuotes(projectRoot);
    if (cleaned !== projectRoot && setProjectRoot) {
      setProjectRoot(cleaned);
    }
    if (!cleaned) {
      setDiscoverRootErr('请先填写服务器上的项目根目录或仓库路径');
      discoverRootInputRef.current?.focus();
      return;
    }

    setDiscoverRootErr('');
    setDiscoverTopError('');
    setDiscoverEmptyHint('');
    setDiscovering(true);
    try {
      const list = await api('discover', { path: cleaned });
      const normalizedList = Array.isArray(list) ? list : [];
      if (setDiscovered) {
        setDiscovered(normalizedList);
      }
      setDiscoverScanned(true);
      setDiscoverFilter('');
      setHideExistingDiscovered(true);

      if (!normalizedList.length) {
        if (lastScannedRootRef.current !== cleaned) {
          lastScannedRootRef.current = cleaned;
          setDiscoverPresetProject('');
        }
        setDiscoverEmptyHint(
          `在 ${cleaned}（递归深度 ≤ 5 层）未检测到包含 .git 的仓库目录，请核对路径。`,
        );
      } else {
        const rootChanged = lastScannedRootRef.current !== cleaned;
        lastScannedRootRef.current = cleaned;
        if (rootChanged || !discoverPresetProject.trim()) {
          const suggested = basenameOfPath(cleaned);
          setDiscoverPresetProject(suggested || '');
        }
      }
    } catch (e) {
      const msg = e?.message || String(e);
      setDiscoverRootErr(msg);
      if (setDiscovered) {
        setDiscovered([]);
      }
      setDiscoverScanned(false);
    } finally {
      setDiscovering(false);
    }
  };

  const toggleDiscoverItem = (path, checked) => {
    setDiscoverSelectedPaths((prev) => {
      const next = new Set(prev);
      if (checked) next.add(path);
      else next.delete(path);
      return next;
    });
  };

  const toggleDiscoverAll = (checked) => {
    if (checked) {
      setDiscoverSelectedPaths(new Set(visibleNewItems.map((d) => d.path)));
    } else {
      setDiscoverSelectedPaths(new Set());
    }
  };

  const handleImportDiscovered = async () => {
    if (importingRepos || discovering) return;
    if (discoverPresetConflict) return;
    const chosen = visibleNewItems.filter((d) =>
      discoverSelectedPaths.has(d.path),
    );
    if (!chosen.length) {
      setDiscoverTopError('请先勾选至少一个未导入的新仓库');
      return;
    }

    setDiscoverTopError('');
    setImportingRepos(true);
    setImportProgress({ done: 0, total: chosen.length });

    const beforeIds = new Set(repoList.map((r) => r.id));
    const importedPaths = new Set();
    let addedCount = 0;
    let lastMeta = null;
    const failedNames = [];

    try {
      const presetProject = discoverPresetProject.trim();
      for (let idx = 0; idx < chosen.length; idx += 1) {
        const item = chosen[idx];
        try {
          const payload = {
            id: '',
            name: item.name,
            project: presetProject || item.project || '',
            path: item.path,
            source: discoverPresetSource || '',
            target: discoverPresetTarget || '',
          };
          const resMeta = await onSave('repos', payload);
          if (resMeta) lastMeta = resMeta;
          addedCount += 1;
          importedPaths.add(item.path);
        } catch {
          failedNames.push(item.name || item.path);
        }
        setImportProgress({ done: idx + 1, total: chosen.length });
      }

      if (addedCount > 0) {
        const addedIds = [];
        if (Array.isArray(lastMeta?.repos)) {
          for (const r of lastMeta.repos) {
            if (!beforeIds.has(r.id)) addedIds.push(r.id);
          }
        }
        highlightRepos(addedIds);
      }

      if (failedNames.length === 0) {
        const appliedProject = discoverPresetProject.trim();
        if (setDiscovered) setDiscovered([]);
        setDiscoverScanned(false);
        setDiscoverSelectedPaths(new Set());
        setDiscoverPresetProject('');
        setDiscoverPresetSource('');
        setDiscoverPresetTarget('');
        lastScannedRootRef.current = '';
        setDiscoverOpen(false);
        setStatusFilter('all');
        if (setNotice) {
          setNotice(
            `已成功导入 ${addedCount} 个微服务${
              appliedProject ? `（所属项目：${appliedProject}）` : ''
            }`,
            'success',
          );
        }
      } else {
        setDiscoverSelectedPaths((prev) => {
          const next = new Set(prev);
          importedPaths.forEach((p) => next.delete(p));
          return next;
        });
        setDiscoverTopError(
          `已导入 ${addedCount} 个，但有 ${failedNames.length} 个失败（${failedNames.slice(0, 3).join('、')}${failedNames.length > 3 ? ' 等' : ''}），请检查后重试。`,
        );
      }
    } finally {
      setImportingRepos(false);
      setImportProgress({ done: 0, total: 0 });
    }
  };

  // ========================
  // 弹窗 2：添加 / 编辑微服务
  // ========================
  const openEditorModal = (repo = null, focusField = null) => {
    editorProbeSeqRef.current += 1;
    setEditingRepoId(repo?.id || '');
    setEditorBaseName(repo?.name || '');
    setFPath(repo?.path || '');
    setFName(repo?.name || '');
    setFProject(repo?.project || '');
    setFSource(repo?.source || '');
    setApiEnv(repo?.apiEnv || {});
    setFTarget(repo?.target || '');
    setFieldErrors({});
    setEditorTopError('');
    setEditorSubmitting(false);
    setProbingEditorPath(false);
    setEditorProbeResult(null);
    setEditorOpen(true);

    if (editorFocusTimerRef.current) {
      window.clearTimeout(editorFocusTimerRef.current);
    }
    editorFocusTimerRef.current = window.setTimeout(() => {
      if (focusField === 'source') {
        (editorSourceRef.current || document.getElementById('rsource'))?.focus?.();
      } else if (focusField === 'target') {
        (editorTargetRef.current || document.getElementById('rtarget'))?.focus?.();
      } else if (repo) {
        editorNameRef.current?.focus();
      } else {
        editorPathRef.current?.focus();
      }
    }, 30);
  };

  const closeEditorModal = () => {
    if (editorSubmitting || probingEditorPath) return;
    editorProbeSeqRef.current += 1;
    setEditorOpen(false);
  };

  const editorDuplicateRepo = useMemo(() => {
    const norm = normalizeRepoPath(fPath);
    if (!norm) return null;
    const found = existingPathMap.get(norm);
    if (found && found.id !== editingRepoId) return found;
    return null;
  }, [fPath, existingPathMap, editingRepoId]);

  const editorDbConflict = Boolean(fSource && fTarget && fSource === fTarget);
  const editorPathBasename = useMemo(() => basenameOfPath(fPath), [fPath]);
  const selectedSourceObj = sourceMap.get(fSource) || null;
  const selectedTargetObj = sourceMap.get(fTarget) || null;

  const handleCleanEditorPath = () => {
    const cleaned = stripWrappingQuotes(fPath);
    if (cleaned !== fPath) {
      setFPath(cleaned);
      if (setNotice) {
        setNotice('已自动去除路径首尾引号', 'info');
      }
    }
  };

  const handleProbeEditorPath = async () => {
    if (probingEditorPath || editorSubmitting) return;
    const cleaned = stripWrappingQuotes(fPath);
    if (cleaned !== fPath) setFPath(cleaned);
    if (!cleaned) {
      setFieldErrors((prev) => ({
        ...prev,
        path: '请先填写本地 Git 仓库路径再执行校验',
      }));
      editorPathRef.current?.focus();
      return;
    }

    const seq = ++editorProbeSeqRef.current;
    setEditorTopError('');
    setFieldErrors((prev) => ({ ...prev, path: '' }));
    setProbingEditorPath(true);
    setEditorProbeResult({ state: 'testing' });

    try {
      const res = await api('branches', { path: cleaned });
      if (editorProbeSeqRef.current !== seq) return;
      const summary = normalizeBranchProbe(res);
      let autoFilledName = '';
      if (!fName.trim()) {
        const base = basenameOfPath(cleaned);
        if (base) {
          setFName(base);
          setFieldErrors((prev) => ({ ...prev, name: '' }));
          autoFilledName = base;
        }
      }
      setEditorProbeResult({
        state: 'ok',
        ...summary,
        autoFilledName,
      });
      if (editingRepoId && livePaths.current.get(editingRepoId) === cleaned) {
        setGitProbeMap(prev => ({ ...prev, [editingRepoId]: { ...summary, path: cleaned } }));
      }
    } catch (e) {
      if (editorProbeSeqRef.current !== seq) return;
      const msg = e?.message || String(e);
      setEditorProbeResult({
        state: 'error',
        error: msg,
      });
      if (editingRepoId && livePaths.current.get(editingRepoId) === cleaned) {
        setGitProbeMap((prev) => ({
          [editingRepoId]: { ok: false, error: msg, path: cleaned },
          [editingRepoId]: { ok: false, error: msg },
        }));
      }
    } finally {
      if (editorProbeSeqRef.current === seq) {
        setProbingEditorPath(false);
      }
    }
  };

  const handleEditorSubmit = async () => {
    if (editorSubmitting || probingEditorPath) return;
    const cleanedPath = stripWrappingQuotes(fPath);
    if (cleanedPath !== fPath) setFPath(cleanedPath);
    const trimmedName = fName.trim();
    const trimmedProject = fProject.trim();

    const errs = {};
    if (!cleanedPath) errs.path = '请填写本地 Git 仓库路径';
    if (!trimmedName) errs.name = '请填写微服务名称';
    if (fSource && fTarget && fSource === fTarget) {
      errs.db = 'Oracle 源数据源与 GaussDB 目标数据源不能相同';
    }
    setFieldErrors(errs);
    if (Object.keys(errs).length > 0) {
      if (errs.path) editorPathRef.current?.focus();
      else if (errs.name) editorNameRef.current?.focus();
      return;
    }

    setEditorTopError('');
    setEditorSubmitting(true);
    const beforeIds = new Set(repoList.map((r) => r.id));
    const prevRepo = editingRepoId
      ? repoList.find((r) => r.id === editingRepoId) || null
      : null;

    try {
      const resMeta = await onSave('repos', {
        id: editingRepoId || '',
        name: trimmedName,
        project: trimmedProject,
        path: cleanedPath,
        source: fSource || '',
        target: fTarget || '', apiEnv,
      });
      if (editingRepoId) {
        if (
          prevRepo &&
          normalizeRepoPath(cleanedPath) !== normalizeRepoPath(prevRepo.path)
        ) {
          setGitProbeMap((prev) => {
            if (!(editingRepoId in prev)) return prev;
            const next = { ...prev };
            delete next[editingRepoId];
            return next;
          });
        }
        highlightRepos([editingRepoId]);
      } else if (Array.isArray(resMeta?.repos)) {
        const added = resMeta.repos.find((r) => !beforeIds.has(r.id));
        if (added?.id) highlightRepos([added.id]);
      }
      setEditorOpen(false);
      if (setNotice) {
        setNotice(
          editingRepoId
            ? `微服务「${trimmedName}」配置已更新`
            : `微服务「${trimmedName}」已添加`,
          'success',
        );
      }
    } catch (e) {
      setEditorTopError(e?.message || String(e));
    } finally {
      setEditorSubmitting(false);
    }
  };

  // ========================
  // 弹窗 4：批量设置项目 / 数据源
  // ========================
  const selectedRepos = useMemo(
    () => filteredRepos.filter(r => selectedIds.has(r.id)),
    [filteredRepos, selectedIds],
  );

  const batchPlan = useMemo(() => {
    if (!batchOpen) return [];
    const edits = [
      ['project', '所属项目', batchProjectMode, batchProjectVal.trim()],
      ['source', '源库', batchSourceMode, batchSourceVal],
      ['target', '目标库', batchTargetMode, batchTargetVal],
    ];
    const display = (field, value) => field === 'project'
      ? value || '默认项目'
      : value ? sourceMap.get(value)?.name || '已失效' : '未绑定';
    return selectedRepos.map(repo => {
      const { id, name, path, apiEnv } = repo;
      const item = { id, name, path, apiEnv };
      const changes = [];
      for (const [field, label, mode, value] of edits) {
        const before = repo[field] || '';
        const after = mode === 'clear' ? '' : mode === 'set' && value ? value : before;
        item[field] = after;
        if (before !== after) {
          changes.push({ label, from: display(field, before), to: display(field, after) });
        }
      }
      return { item, changes };
    });
  }, [batchOpen, selectedRepos, sourceMap, batchProjectMode, batchProjectVal,
    batchSourceMode, batchSourceVal, batchTargetMode, batchTargetVal]);
  const changedRepos = batchPlan.filter(row => row.changes.length);

  const openBatchConfigModal = () => {
    if (selectedRepos.length === 0) return;
    setBatchProjectMode('keep');
    setBatchSourceMode('keep');
    setBatchTargetMode('keep');
    setBatchProjectVal('');
    setBatchSourceVal('');
    setBatchTargetVal('');
    setBatchError('');
    setBatchSubmitting(false);
    setBatchProgress({ done: 0, total: 0 });
    setBatchOpen(true);
  };

  const closeBatchConfigModal = () => {
    if (batchSubmitting) return;
    setBatchOpen(false);
  };

  const handleBatchSubmit = async () => {
    if (batchSubmitting || selectedRepos.length === 0) return;
    if (
      batchProjectMode === 'keep' &&
      batchSourceMode === 'keep' &&
      batchTargetMode === 'keep'
    ) {
      setBatchError('请至少将一个配置项切换为「统一修改」或「清空」。');
      return;
    }
    if (batchProjectMode === 'set' && !batchProjectVal.trim()) {
      setBatchError('请填写要统一修改的项目名称；如需清空请切换为「清空」模式。');
      return;
    }
    if (batchSourceMode === 'set' && !batchSourceVal) {
      setBatchError('请选择要统一修改的 Oracle 源数据源；如需清空请切换为「清空」模式。');
      return;
    }
    if (batchTargetMode === 'set' && !batchTargetVal) {
      setBatchError('请选择要统一修改的 GaussDB 目标数据源；如需清空请切换为「清空」模式。');
      return;
    }
    if (
      batchSourceMode === 'set' &&
      batchTargetMode === 'set' &&
      batchSourceVal &&
      batchSourceVal === batchTargetVal
    ) {
      setBatchError('批量设置的 Oracle 源数据源与 GaussDB 目标数据源不能相同。');
      return;
    }

    const planned = changedRepos.map(row => row.item);
    if (!planned.length) {
      setBatchError('所选微服务的配置没有变化。');
      return;
    }
    const conflict = planned.find(item => item.source && item.source === item.target);
    if (conflict) {
      setBatchError(`微服务「${conflict.name}」修改后源库与目标库将变为同一个数据源，请调整配置或取消勾选该服务。`);
      return;
    }

    setBatchError('');
    setBatchSubmitting(true);
    setBatchProgress({ done: 0, total: planned.length });

    const updatedIds = [];
    const failedNames = [];
    try {
      for (let i = 0; i < planned.length; i += 1) {
        const item = planned[i];
        try {
          await onSave('repos', item);
          updatedIds.push(item.id);
        } catch {
          failedNames.push(item.name);
        }
        setBatchProgress({ done: i + 1, total: planned.length });
      }

      if (updatedIds.length > 0) {
        highlightRepos(updatedIds);
      }
      if (failedNames.length === 0) {
        setSelectedIds(new Set());
        setBatchOpen(false);
        if (setNotice) {
          setNotice(`已批量更新 ${updatedIds.length} 个微服务配置`, 'success');
        }
      } else {
        setBatchError(
          `已更新 ${updatedIds.length} 个，但有 ${failedNames.length} 个失败（${failedNames.join('、')}）。`,
        );
      }
    } finally {
      setBatchSubmitting(false);
      setBatchProgress({ done: 0, total: 0 });
    }
  };

  // ========================
  // 弹窗 5：安全感知型删除确认（单删 & 批量删）
  // ========================
  const requestDeleteRepos = async (targets) => {
    if (!targets || targets.length === 0) return;
    const isBatch = targets.length > 1;
    const totalCases = targets.reduce(
      (acc, r) => acc + (caseCountByService.get(r.name) || 0),
      0,
    );
    const repoScopedPresets = targets.reduce((acc, r) => {
      const matched = presetsByRepoId.get(r.id) || [];
      return acc + matched.filter((p) => p.level === '微服务级').length;
    }, 0);

    const impactParts = [];
    if (totalCases > 0) impactParts.push(`${totalCases} 条 SQL 测试用例`);
    if (repoScopedPresets > 0) {
      impactParts.push(`${repoScopedPresets} 项微服务级参数配置`);
    }

    const description = impactParts.length
      ? `影响说明：所选微服务当前关联 ${impactParts.join(' 与 ')}。移除后，已导入的 SQL 用例及历史执行报告仍会保留，参数配置可按需前往「参数配置」清理。`
      : '影响说明：当前无关联的 SQL 测试用例或微服务级参数配置，可安全移除。';

    const targetText = isBatch
      ? targets
          .slice(0, 8)
          .map((r) => `${r.name}${r.project ? ` · ${r.project}` : ''}`)
          .join('\n') +
        (targets.length > 8 ? `\n… 等共 ${targets.length} 个微服务` : '')
      : `${targets[0].name}${targets[0].project ? ` · ${targets[0].project}` : ''}${
          targets[0].path ? `\n${targets[0].path}` : ''
        }`;

    const deleted = await onDelete(
      'repos',
      isBatch ? targets.map((r) => r.id) : targets[0].id,
      {
        title: isBatch
          ? `确认批量移除 ${targets.length} 个微服务？`
          : '确认移除该微服务？',
        targetText,
        safetyNotice:
          '安全说明：仅从平台移除登记配置，不会删除磁盘上的本地 Git 仓库代码文件。',
        description,
        confirmText: '确认移除',
        cancelText: '取消',
        variant: 'danger',
        successMessage: isBatch
          ? `已批量移除 ${targets.length} 个微服务`
          : `已移除微服务「${targets[0].name}」`,
      },
    );

    if (deleted && isBatch) {
      setSelectedIds(new Set());
    }
  };

  const toggleRowSelection = (id, checked) => {
    setSelectedIds((prev) => {
      const next = new Set(prev);
      if (checked) next.add(id);
      else next.delete(id);
      return next;
    });
  };

  const toggleTableSelectAll = (checked) => {
    setSelectedIds((prev) => {
      const next = new Set(prev);
      for (const r of filteredRepos) {
        if (checked) next.add(r.id);
        else next.delete(r.id);
      }
      return next;
    });
  };

  const resetFilters = () => {
    setStatusFilter('all');
    setProjectFilter('__all__');
    setSearchKeyword('');
  };

  const goToPage = (nextPage) => {
    setDiscoverOpen(false);
    setEditorOpen(false);
    setDetailRepoId('');
    setBatchOpen(false);
    if (onNavigate) onNavigate(nextPage);
  };

  const renderBinding = (id, source) => {
    const ds = sourceMap.get(id);
    if (!ds) return <span className="text-xs text-red-700">{id ? '已失效' : '待绑定'}</span>;
    return (
      <span
        title={[source ? 'Oracle 源库' : 'GaussDB 目标库', ds.name, parseEndpointSummary(ds.url) || ds.url, ds.schema].filter(Boolean).join(' · ')}
        className={`max-w-full truncate rounded border px-1.5 py-0.5 text-xs ${source
          ? 'border-[#f6dc9c] bg-[#fff6e0] text-[#a16207]'
          : 'border-[#bce8e2] bg-[#e6f7f5] text-[#0f766e]'}`}
      >{ds.name}</span>
    );
  };

  const renderDetailDbCard = (repo, role) => {
    const isSource = role === 'source';
    const dsId = isSource ? repo.source : repo.target;
    const ds = dsId ? sourceMap.get(dsId) : null;
    const title = isSource ? 'Oracle 源数据源' : 'GaussDB 目标数据源';
    const dotCls = isSource ? 'bg-[#d97706]' : 'bg-[#006e68]';

    if (!ds) {
      return (
        <div className="rounded-[8px] border border-dashed border-[#cbd7e2] bg-[#fafcfd] p-3 flex flex-col justify-between min-h-[96px]">
          <div className="text-[11px] font-medium text-[#647b8f] flex items-center gap-1.5">
            <span className={`w-2 h-2 rounded-full ${dotCls}`} />
            <span>{title}</span>
          </div>
          <div className="mt-2 text-xs text-[#52687c]">
            {dsId ? '原绑定数据源已被删除，请重新选择' : '暂未绑定数据源'}
          </div>
          <button
            type="button"
            onClick={() => {
              setDetailRepoId('');
              openEditorModal(repo, role);
            }}
            className="ui-btn mt-1.5 border-0 bg-transparent p-0 text-left text-xs font-medium text-[#006e68] hover:underline cursor-pointer"
          >
            立即绑定 →
          </button>
        </div>
      );
    }

    const endpoint = parseEndpointSummary(ds.url);
    return (
      <div
        className={`rounded-[8px] border p-3 space-y-1 min-h-[96px] ${
          isSource
            ? 'border-[#f6dc9c] bg-[#fffcf2]'
            : 'border-[#bce8e2] bg-[#f4fbfa]'
        }`}
      >
        <div className="flex items-center justify-between gap-2">
          <div className="text-[11px] font-medium text-[#52687c] flex items-center gap-1.5">
            <span className={`w-2 h-2 rounded-full ${dotCls}`} />
            <span>{title}</span>
          </div>
          {onNavigate ? (
            <button
              type="button"
              onClick={() => goToPage('sources')}
              className="ui-btn border-0 bg-transparent p-0 text-[11px] font-medium text-[#006e68] hover:underline cursor-pointer"
            >
              管理 →
            </button>
          ) : null}
        </div>
        <div
          className="text-[13px] font-semibold text-[#132a3e] truncate"
          title={ds.name}
        >
          {ds.name}
        </div>
        {endpoint ? (
          <div
            className="font-mono text-[11px] text-[#52687c] truncate"
            title={ds.url}
          >
            {endpoint}
          </div>
        ) : null}
        {ds.schema ? (
          <div className="text-[11px] text-[#647b8f]">
            Schema: <code className="font-mono">{ds.schema}</code>
          </div>
        ) : null}
      </div>
    );
  };

  return (
    <>
      <div className="mb-3 flex flex-wrap items-center justify-between gap-3">
        <span className="text-xs text-slate-600">
          {summaryCounts.projectCount} 个项目 · 显示 {filteredRepos.length} / {repoList.length} 个微服务
        </span>
        <div className="flex flex-wrap items-center gap-2">
          <Button variant="outline" size="sm" onClick={checkAll} loading={checkingAll}
            disabled={checkingAll || probingRowIds.size > 0 || !repoList.length}>
            {checkingAll ? '检测中…' : `检测全部 (${repoList.length})`}
          </Button>
            <Button
              variant="outline"
              size="sm"
              onClick={() => openEditorModal(null)}
            >
              <Plus className="h-3.5 w-3.5" />
              <span>手动添加</span>
            </Button>
            <Button
              variant="primary"
              size="sm"
              onClick={openDiscoverModal}
            >
              <FolderSearch className="h-3.5 w-3.5" />
              <span>扫描目录导入</span>
            </Button>
          </div>
        </div>

      <div className="card">
        <div className="flex flex-wrap items-center justify-between gap-3 pb-3">
          <div className="flex flex-wrap items-center gap-2.5">
            <Segmented
              size="sm"
              aria-label="按双库绑定状态筛选"
              value={statusFilter}
              onChange={setStatusFilter}
              options={[
                { value: 'all', label: `全部 (${summaryCounts.total})` },
                { value: 'ready', label: `双库就绪 (${summaryCounts.ready})` },
                { value: 'pending', label: `待绑定 (${summaryCounts.pending})` },
              ]}
            />

            <div className="w-44">
              <Select
                id="repoProjectFilter"
                size="sm"
                aria-label="按所属项目筛选"
                value={projectFilter}
                onChange={setProjectFilter}
                options={projectFilterOptions}
                searchable={projectFilterOptions.length >= 8}
              />
            </div>
          </div>

          <div className="w-full sm:w-72">
            <SearchInput
              id="repoSearch"
              size="sm"
              value={searchKeyword}
              onChange={(e) => setSearchKeyword(e.target.value)}
              placeholder="搜索微服务名、项目、路径或数据源…"
            />
          </div>
        </div>

        {/* 多选批量操作条 */}
        {selectedIds.size > 0 ? (
          <div className="mb-3 rounded-lg bg-blue-50 px-3.5 py-2 flex flex-wrap items-center justify-between gap-2">
            <div className="flex items-center gap-2 text-xs font-medium text-blue-800">
              <Layers className="h-4 w-4 text-blue-600 shrink-0" />
              <span>已选择 {selectedIds.size} 个微服务</span>
            </div>
            <div className="flex flex-wrap items-center gap-2">
              <Button
                variant="primary"
                size="xs"
                onClick={openBatchConfigModal}
              >
                <SlidersHorizontal className="h-3.5 w-3.5" />
                <span>批量设置项目 / 数据源</span>
              </Button>
              <Button
                variant="danger-outline"
                size="xs"
                loading={busyKey.startsWith('delete:repos:')}
                disabled={busyKey.startsWith('delete:repos:')}
                onClick={() => requestDeleteRepos(selectedRepos)}
              >
                {!busyKey.startsWith('delete:repos:') ? (
                  <Trash2 className="h-3.5 w-3.5" />
                ) : null}
                <span>批量移除</span>
              </Button>
              <Button
                variant="ghost"
                size="xs"
                onClick={() => setSelectedIds(new Set())}
              >
                取消选择
              </Button>
            </div>
          </div>
        ) : null}

        {/* 微服务列表表格（5 列紧凑自适应 + 极窄屏右侧吸附操作列） */}
        <div className="table-wrap">
          <table className="table-fixed w-full min-w-[680px] border-separate border-spacing-0">
            <colgroup>
              <col className="w-[34px]" />
              <col className="w-[20%]" />
              <col className="w-[26%]" />
              <col />
              <col className="w-[160px]" />
            </colgroup>
            <thead>
              <tr>
                <th className="!px-1.5 text-center">
                  <div className="flex items-center justify-center">
                    <Checkbox
                      id="repos-select-all"
                      aria-label="全选当前筛选结果（含所有分页）"
                      checked={tableSelectAllState}
                      disabled={filteredRepos.length === 0}
                      onCheckedChange={toggleTableSelectAll}
                    />
                  </div>
                </th>
                <th className="!px-2">微服务 / 项目</th>
                <th className="!px-2">本地 Git 路径 / 状态</th>
                <th className="!px-2 truncate" title="迁移双库（Oracle → GaussDB）">
                  迁移双库 (Oracle→GaussDB)
                </th>
                <th className="sticky right-0 z-[4] bg-[#f7fafc] !px-2 text-right shadow-[-6px_0_10px_-8px_rgba(15,34,52,0.18)]">
                  操作
                </th>
              </tr>
            </thead>
            <tbody>
              {pagedRepos.length ? (
                pagedRepos.map((x) => {
                  const ready = isRepoReady(x);
                  const isNew = justAddedIds.has(x.id);
                  const isCopied = copiedId === x.id;
                  const deleting = busyKey === `delete:repos:${x.id}`;
                  const probing = probingRowIds.has(x.id);
                  const probe = gitProbeMap[x.id]?.path === x.path ? gitProbeMap[x.id] : null;
                  const caseCount = caseCountByService.get(x.name) || 0;
                  const repoPresets = presetsByRepoId.get(x.id) || [];
                  const displayPath = formatMiddlePath(x.path, 34);

                  return (
                    <tr
                      key={x.id}
                      className={`group${isNew ? ' row-just-added' : ''}${selectedIds.has(x.id) ? ' bg-blue-50' : ''}`}
                    >
                      <td className="!px-1.5 text-center">
                        <div className="flex items-center justify-center">
                          <Checkbox
                            id={`repo-select-${x.id}`}
                            aria-label={`选择微服务 ${x.name}`}
                            checked={selectedIds.has(x.id)}
                            onCheckedChange={(checked) =>
                              toggleRowSelection(x.id, checked)
                            }
                          />
                        </div>
                      </td>

                      <td className="!px-2">
                        <div className="flex items-center gap-1.5 min-w-0">
                          <span
                            className={`flex h-7 w-7 shrink-0 items-center justify-center rounded-lg border ${
                              ready
                                ? 'bg-[#e6f7f5] text-[#0f766e] border-[#bce8e2]'
                                : 'bg-[#fff6e0] text-[#b45309] border-[#f6dc9c]'
                            }`}
                          >
                            <FolderGit2 className="h-3.5 w-3.5" />
                          </span>
                          <div className="min-w-0 flex-1">
                            <div
                              className="font-semibold text-[#132a3e] truncate"
                              title={x.name}
                            >
                              {x.name}
                            </div>
                            <div className="mt-1 flex flex-wrap items-center gap-1 min-w-0">
                              {x.project ? (
                                <span
                                  className="inline-flex items-center rounded border border-[#d5e2ec] bg-[#f0f5f9] px-1.5 py-0.5 text-[11px] font-medium text-[#365773] leading-none max-w-full truncate"
                                  title={x.project}
                                >
                                  {x.project}
                                </span>
                              ) : (
                                <span className="inline-flex items-center rounded border border-[#e2ebf1] bg-[#f8fafc] px-1.5 py-0.5 text-[11px] text-[#52687c] leading-none">
                                  未归类
                                </span>
                              )}
                              {caseCount > 0 || repoPresets.length > 0 ? (
                                <button
                                  type="button"
                                  onClick={() => setDetailRepoId(x.id)}
                                  title="点击查看关联 SQL 用例与参数预设"
                                  className="ui-btn inline-flex items-center gap-0.5 rounded-full border border-[#bce3dd] bg-[#eefaf8] hover:bg-[#ddf4f0] px-1.5 py-0.5 text-[11px] font-medium text-[#0b6b5c] leading-none cursor-pointer transition-colors shrink-0"
                                >
                                  <span>
                                    {caseCount > 0 ? `${caseCount} 用例` : ''}
                                    {caseCount > 0 && repoPresets.length > 0
                                      ? ' · '
                                      : ''}
                                    {repoPresets.length > 0
                                      ? `${repoPresets.length} 预设`
                                      : ''}
                                  </span>
                                  <ChevronRight className="h-2.5 w-2.5 shrink-0" />
                                </button>
                              ) : null}
                            </div>
                          </div>
                        </div>
                      </td>

                      <td className="!px-2">
                        <div className="flex items-center gap-1 min-w-0">
                          <code
                            className="font-mono text-[12px] text-[#1e3a4f] truncate min-w-0"
                            title={x.path || ''}
                          >
                            {displayPath}
                          </code>
                          {x.path ? (
                            <button
                              type="button"
                              aria-label={`复制路径 ${x.path}`}
                              title={isCopied ? '已复制完整路径' : '复制完整路径'}
                              onClick={() => handleCopyPath(x)}
                              className={`ui-btn inline-flex items-center justify-center rounded border-0 bg-transparent p-0.5 text-[11px] transition-all cursor-pointer shrink-0 ${
                                isCopied
                                  ? 'bg-[#e6f7f2] text-[#0b6b5c] opacity-100'
                                  : 'text-[#647b8f] opacity-0 group-hover:opacity-100 focus:opacity-100 hover:bg-[#e8eff4] hover:text-[#132a3e]'
                              }`}
                            >
                              {isCopied ? (
                                <Check className="h-3.5 w-3.5" />
                              ) : (
                                <Copy className="h-3.5 w-3.5" />
                              )}
                            </button>
                          ) : null}
                        </div>

                        <div className="mt-1">
                          {probing ? (
                            <span className="inline-flex items-center gap-1 rounded-full border border-[#d8e3ec] bg-[#f7fafc] px-2 py-0.5 text-[11px] text-[#52687c]">
                              <Loader2 className="h-3 w-3 animate-spin" />
                              <span>检测中…</span>
                            </span>
                          ) : probe?.ok ? (
                            <button type="button" disabled={checkingAll} onClick={() => probeRepoStatus(x)}
                              aria-label={`刷新 ${x.name} 的 Git 状态`}
                              className="inline-flex items-center gap-1 border-0 bg-transparent p-0 text-xs text-blue-700 max-w-full cursor-pointer"
                              title={`${probe.hasCurrent ? `当前分支 ${probe.current}` : 'Detached HEAD'}，共 ${probe.branchCount} 个分支 / ${probe.tagCount} 个标签`}
                            >
                              <GitBranch className="h-3 w-3 shrink-0" />
                              <span className="truncate">
                                {probe.hasCurrent ? probe.current : 'Detached HEAD'}
                              </span>
                              <RefreshCw size={12} className="shrink-0" />
                            </button>
                          ) : probe && !probe.ok ? (
                            <button
                              type="button"
                              disabled={checkingAll}
                              onClick={() => probeRepoStatus(x)}
                              title={`${probe.error || '路径不可达'}（点击重试）`}
                              className="ui-btn inline-flex items-center gap-1 rounded-full border border-[#f5c6c4] bg-[#fef1f0] hover:bg-[#fde2e0] px-2 py-0.5 text-[11px] text-[#b91c1c] cursor-pointer transition-colors"
                            >
                              <AlertCircle className="h-3 w-3 shrink-0" />
                              <span>路径不可达 · 重试</span>
                            </button>
                          ) : (
                            <button
                              type="button"
                              disabled={checkingAll}
                              onClick={() => probeRepoStatus(x)}
                              className="ui-btn inline-flex items-center gap-1 rounded-full border border-[#d8e3ec] bg-[#f7fafc] hover:bg-[#edf3f8] px-2 py-0.5 text-[11px] text-[#52687c] cursor-pointer transition-colors"
                            >
                              <GitBranch className="h-3 w-3 shrink-0" />
                              <span>检测 Git 状态</span>
                            </button>
                          )}
                        </div>
                      </td>

                      <td className="!px-2">
                        <div className="flex flex-wrap gap-1 items-center text-slate-500">
                          {renderBinding(x.source, true)}
                          <span>→</span>
                          {renderBinding(x.target, false)}
                        </div>
                      </td>

                      <td
                        className={`cell-actions sticky right-0 z-[1] bg-white group-hover:bg-[#f7fbfc] !px-2 text-right shadow-[-6px_0_10px_-8px_rgba(15,34,52,0.14)]${
                          isNew ? ' row-just-added' : ''
                        }`}
                      >
                        <div className="inline-flex items-center justify-end gap-1">
                          <Button variant="ghost" size="xs" className="px-1.5 text-blue-700"
                            onClick={() => setDetailRepoId(x.id)}>详情</Button>
                          <Button variant="ghost" size="xs" className="px-1.5 text-blue-700"
                            onClick={() => openEditorModal(x)}>编辑</Button>
                          <Button variant="ghost" size="xs" className="px-1.5 text-red-700"
                            loading={deleting} onClick={() => requestDeleteRepos([x])}>移除</Button>
                        </div>
                      </td>
                    </tr>
                  );
                })
              ) : (
                <tr>
                  <td colSpan={5} className="py-12 text-center">
                    <div className="mx-auto mb-2.5 flex h-11 w-11 items-center justify-center rounded-xl bg-[#eef4f8] text-[#5d7487]">
                      <FolderGit2 className="h-5 w-5" />
                    </div>
                    <div className="text-[13px] font-medium text-[#2a455a]">
                      {repoList.length
                        ? '未找到匹配的微服务'
                        : '尚未配置任何微服务仓库'}
                    </div>
                    <div className="mt-1 text-xs text-[#647b8f]">
                      {repoList.length
                        ? '可切换双库绑定状态、更换所属项目或清空搜索关键词。'
                        : '点击「扫描目录导入」自动批量发现本地 Git 仓库，或点击「手动添加」逐个配置。'}
                    </div>
                    <div className="mt-3.5 flex flex-wrap items-center justify-center gap-2">
                      {repoList.length ? (
                        <Button variant="outline" size="sm" onClick={resetFilters}>
                          清空筛选条件
                        </Button>
                      ) : (
                        <>
                          <Button
                            variant="primary"
                            size="sm"
                            onClick={openDiscoverModal}
                          >
                            <FolderSearch className="h-3.5 w-3.5" />
                            <span>扫描目录导入</span>
                          </Button>
                          <Button
                            variant="outline"
                            size="sm"
                            onClick={() => openEditorModal(null)}
                          >
                            <Plus className="h-3.5 w-3.5" />
                            <span>手动添加</span>
                          </Button>
                          {sourceList.length === 0 && onNavigate ? (
                            <Button
                              variant="ghost"
                              size="sm"
                              onClick={() => goToPage('sources')}
                            >
                              <span>先去配置数据源</span>
                              <ArrowRight className="h-3.5 w-3.5" />
                            </Button>
                          ) : null}
                        </>
                      )}
                    </div>
                  </td>
                </tr>
              )}
            </tbody>
          </table>
        </div>

        {/* 分页条（超过 20 个微服务时自动启用） */}
        {filteredRepos.length > 20 ? (
          <div className="mt-3 flex flex-wrap items-center justify-between gap-2 text-xs text-[#52687c]">
            <div className="font-mono tabular-nums">
              显示第 {(safeRepoPage - 1) * repoPageSize + 1}–
              {Math.min(safeRepoPage * repoPageSize, filteredRepos.length)} 条，共{' '}
              {filteredRepos.length} 条
            </div>
            <div className="flex items-center gap-2">
              <select
                aria-label="每页显示条数"
                value={repoPageSize}
                onChange={(e) => {
                  setRepoPageSize(Number(e.target.value));
                  setRepoPage(1);
                }}
                className="ui-native-reset px-2 py-1 rounded-[6px] border border-[#cbd7e2] bg-white text-xs text-[#132a3e] cursor-pointer"
              >
                <option value={20}>20 条/页</option>
                <option value={50}>50 条/页</option>
                <option value={100}>100 条/页</option>
              </select>
              <div className="inline-flex items-center gap-1">
                <Button
                  variant="outline"
                  size="xs"
                  disabled={safeRepoPage <= 1}
                  onClick={() => setRepoPage((p) => Math.max(1, p - 1))}
                >
                  上一页
                </Button>
                <span className="px-2 font-mono tabular-nums">
                  {safeRepoPage} / {totalRepoPages}
                </span>
                <Button
                  variant="outline"
                  size="xs"
                  disabled={safeRepoPage >= totalRepoPages}
                  onClick={() =>
                    setRepoPage((p) => Math.min(totalRepoPages, p + 1))
                  }
                >
                  下一页
                </Button>
              </div>
            </div>
          </div>
        ) : null}

        {/* 底部跨页引导 */}
        {onNavigate ? (
          <div className="mt-3.5 flex flex-wrap items-center justify-between gap-2 text-xs text-[#647b8f]">
            <span>
              提示：完成微服务与 Oracle / GaussDB 双库绑定后，即可前往「Git 变更分析」自动扫描并提取 MyBatis SQL 变更。
            </span>
            <button
              type="button"
              onClick={() => goToPage('scan')}
              className="ui-btn inline-flex items-center gap-1 border-0 bg-transparent p-0 font-medium text-[#006e68] hover:text-[#00524d] hover:underline cursor-pointer"
            >
              <span>前往 Git 变更分析</span>
              <ArrowRight className="h-3.5 w-3.5" />
            </button>
          </div>
        ) : null}
      </div>

      {/* 弹窗 1：扫描目录并批量导入 Git 仓库（780px） */}
      <ModalDialog
        open={discoverOpen}
        onClose={closeDiscoverModal}
        title="扫描目录并批量导入 Git 仓库"
        titleIcon={
          <span className="flex h-6 w-6 items-center justify-center rounded-md bg-[#e6f7f5] text-[#006e68]">
            <FolderSearch className="h-3.5 w-3.5" />
          </span>
        }
        size="lg"
        className="w-[min(780px,94vw)]"
        fullscreenable={false}
        closable={!discovering && !importingRepos}
        error={discoverTopError}
        footer={
          <div className="flex w-full flex-wrap items-center justify-between gap-2">
            <div className="text-xs text-[#52687c]">
              {importingRepos ? (
                <span className="inline-flex items-center gap-1.5 text-[#006e68] font-medium">
                  <Loader2 className="h-3.5 w-3.5 animate-spin" />
                  <span>
                    正在导入 {importProgress.done} / {importProgress.total}…
                  </span>
                </span>
              ) : !discoverScanned ? (
                <span>请输入父目录并点击「开始扫描」</span>
              ) : discoverSelectedNewCount === 0 ? (
                <span>
                  {decoratedDiscovered.length > 0 && discoverNewItems.length === 0
                    ? '发现的仓库均已导入，无需重复添加'
                    : '尚未勾选要导入的新仓库'}
                </span>
              ) : (
                <span>
                  已选 <strong className="text-[#006e68]">{discoverSelectedNewCount}</strong>{' '}
                  个新仓库，导入时将自动应用下方统一预设
                </span>
              )}
            </div>

            <div className="flex items-center gap-2">
              <Button
                variant="outline"
                size="sm"
                disabled={discovering || importingRepos}
                onClick={closeDiscoverModal}
              >
                取消
              </Button>
              <Button
                variant="primary"
                size="sm"
                loading={importingRepos}
                disabled={
                  discovering ||
                  importingRepos ||
                  discoverSelectedNewCount === 0 ||
                  discoverPresetConflict
                }
                onClick={handleImportDiscovered}
              >
                {!importingRepos ? <FolderPlus className="h-3.5 w-3.5" /> : null}
                <span>
                  {importingRepos
                    ? `导入中 (${importProgress.done}/${importProgress.total})`
                    : `导入所选 (${discoverSelectedNewCount})`}
                </span>
              </Button>
            </div>
          </div>
        }
      >
        {discoverOpen ? (
          <div className="space-y-4">
          {/* 目录路径输入 */}
          <div className="space-y-1.5">
            <label
              htmlFor="repo-root-path"
              className="m-0 flex items-center gap-1 text-xs font-medium text-[#3b556a]"
            >
              <span className="text-[#dc2626]">*</span>
              <span>服务器上的项目根目录或单个仓库路径</span>
            </label>
            <div className="flex items-center gap-2">
              <div className="flex-1 min-w-0">
                <Input
                  ref={discoverRootInputRef}
                  id="repo-root-path"
                  mono
                  allowClear
                  error={Boolean(discoverRootErr)}
                  disabled={discovering || importingRepos}
                  value={projectRoot}
                  onChange={(e) => {
                    setProjectRoot?.(e.target.value);
                    if (discoverRootErr) setDiscoverRootErr('');
                  }}
                  onBlur={() => {
                    const cleaned = stripWrappingQuotes(projectRoot);
                    if (cleaned !== projectRoot) setProjectRoot?.(cleaned);
                  }}
                  placeholder="例如 /opt/repos 或 D:\workspace\core-banking（最多递归 5 层）"
                  onKeyDown={(e) => {
                    if (e.key === 'Enter' && !discovering && !importingRepos) {
                      handleDiscoverScan();
                    }
                  }}
                />
              </div>
              <Button
                variant="primary"
                size="md"
                loading={discovering}
                disabled={discovering || importingRepos}
                onClick={handleDiscoverScan}
                className="shrink-0"
              >
                {!discovering ? <FolderSearch className="h-3.5 w-3.5" /> : null}
                <span>{discovering ? '扫描中…' : '开始扫描'}</span>
              </Button>
            </div>
            {discoverRootErr ? (
              <p role="alert" className="m-0 text-xs text-[#dc2626]">
                {discoverRootErr}
              </p>
            ) : (
              <p className="m-0 text-[11px] text-[#647b8f]">
              最多递归 5 层，每次最多返回 100 个 Git 仓库。默认只显示未导入的仓库。
              </p>
            )}
          </div>

          {decoratedDiscovered.length > 0 ? (
            <>
              {decoratedDiscovered.length >= 100 ? (
                <div className="flex items-start gap-2 rounded-[7px] border border-[#f4dca0] bg-[#fffbeb] px-3 py-2 text-xs text-[#925808]">
                  <AlertTriangle className="h-4 w-4 shrink-0 mt-0.5 text-[#d97706]" />
                  <span>
                    已达单次扫描上限（100 个 Git 仓库），如仍有未列出的仓库，请缩小父目录范围后重新扫描。
                  </span>
                </div>
              ) : null}

              {/* 扫描结果清单 */}
              <div className="rounded-[8px] border border-[#dce5ed] bg-white overflow-hidden">
                <div className="flex flex-wrap items-center justify-between gap-2 px-3.5 py-2.5 bg-[#f4f8fa] border-b border-[#e2ebf1]">
                  <div className="flex flex-wrap items-center gap-2">
                    <Checkbox
                      id="discover-select-all"
                      checked={discoverSelectAllState}
                      disabled={visibleNewItems.length === 0 || importingRepos}
                      onCheckedChange={toggleDiscoverAll}
                      label={
                        <span className="text-xs">
                          发现 <strong>{decoratedDiscovered.length}</strong> 个 · 可新增{' '}
                          <strong className="text-[#006e68]">
                            {discoverNewItems.length}
                          </strong>{' '}
                          · 已导入{' '}
                          <span className="text-[#52687c]">
                            {discoverExistingCount}
                          </span>
                        </span>
                      }
                    />
                  </div>

                  <div className="flex flex-wrap items-center gap-2.5">
                    {discoverExistingCount > 0 ? (
                      <Checkbox
                        id="discover-hide-existing"
                        checked={hideExistingDiscovered}
                        onCheckedChange={setHideExistingDiscovered}
                        label={<span className="text-xs font-normal text-[#4b6478]">只看未导入</span>}
                      />
                    ) : null}
                    <div className="w-44">
                      <SearchInput
                        id="discover-filter"
                        size="sm"
                        value={discoverFilter}
                        onChange={(e) => setDiscoverFilter(e.target.value)}
                        placeholder="过滤仓库名或路径…"
                      />
                    </div>
                  </div>
                </div>

                <div className="divide-y divide-[#edf2f6] max-h-56 overflow-y-auto">
                  {visibleDiscovered.length ? (
                    visibleDiscovered.map((item, idx) => {
                      const isChecked =
                        !item.exists && discoverSelectedPaths.has(item.path);
                      return (
                        <div
                          key={`${item.path}-${idx}`}
                          className={`px-3.5 py-2.5 transition-colors ${
                            item.exists
                              ? 'bg-[#fafcfd] opacity-65'
                              : 'hover:bg-[#f7fbfc]'
                          }`}
                        >
                          <Checkbox
                            id={`discover-repo-${idx}`}
                            checked={isChecked}
                            disabled={item.exists || importingRepos}
                            onCheckedChange={(checked) =>
                              toggleDiscoverItem(item.path, checked)
                            }
                            label={
                              <span className="inline-flex flex-wrap items-center gap-2">
                                <span
                                  className={
                                    item.exists ? 'text-[#5b7184]' : 'text-[#132a3e]'
                                  }
                                >
                                  {item.name}
                                </span>
                                {item.exists ? (
                                  <span className="inline-flex items-center rounded-full border border-[#d5e2ec] bg-[#edf2f6] px-2 py-0.5 text-[11px] font-normal text-[#5b7184] leading-none">
                                    已导入
                                  </span>
                                ) : (
                                  <span className="inline-flex items-center rounded-full border border-[#bce8e2] bg-[#e6f7f5] px-2 py-0.5 text-[11px] font-medium text-[#0b6b5c] leading-none">
                                    新仓库
                                  </span>
                                )}
                              </span>
                            }
                            description={
                              <span className="font-mono break-all">
                                {item.path}
                              </span>
                            }
                            className="w-full"
                          />
                        </div>
                      );
                    })
                  ) : (
                    <div className="py-6 text-center text-xs text-[#647b8f]">
                      {hideExistingDiscovered && !discoverNewItems.length ? '全部仓库已导入，可取消「只看未导入」查看。' : '没有符合当前过滤条件的仓库'}
                    </div>
                  )}
                </div>
              </div>

              {/* 导入时统一预设 */}
              <div className="rounded-[8px] border border-[#d6e2ec] bg-[#fafcfd] p-3.5 space-y-3">
                <div className="flex flex-wrap items-center justify-between gap-2">
                  <div className="flex items-center gap-1.5">
                    <Sparkles className="h-3.5 w-3.5 text-[#006e68]" />
                    <span className="text-xs font-semibold text-[#1d3f57]">
                      导入时统一预设（可选，避免导入后逐个编辑）
                    </span>
                  </div>
                  <span className="text-[11px] text-[#647b8f]">
                    仅应用于本次新导入的仓库
                  </span>
                </div>

                <div className="grid grid-cols-1 sm:grid-cols-3 gap-3">
                  <FormField label="统一所属项目" htmlFor="disc-preset-project">
                    <Input
                      id="disc-preset-project"
                      size="sm"
                      allowClear
                      disabled={importingRepos}
                      value={discoverPresetProject}
                      onChange={(e) => setDiscoverPresetProject(e.target.value)}
                      placeholder="留空则归入默认项目"
                    />
                    {distinctProjects.length > 0 ? (
                      <div className="flex flex-wrap items-center gap-1 pt-1">
                        {distinctProjects.slice(0, 5).map((p) => (
                          <button
                            key={p}
                            type="button"
                            disabled={importingRepos}
                            onClick={() => setDiscoverPresetProject(p)}
                            className="ui-btn rounded border border-[#d5e2ec] bg-white px-1.5 py-0.5 text-[11px] text-[#455e72] hover:bg-[#e6f7f5] hover:border-[#9fd4cc] hover:text-[#005c57] cursor-pointer transition-colors"
                          >
                            {p}
                          </button>
                        ))}
                      </div>
                    ) : null}
                  </FormField>

                  <FormField label="默认 Oracle 源库" htmlFor="disc-preset-source">
                    <Select
                      id="disc-preset-source"
                      size="sm"
                      disabled={importingRepos}
                      value={discoverPresetSource}
                      onChange={setDiscoverPresetSource}
                      options={sourceSelectOptions}
                      searchable
                      allowClear
                      placeholder="暂不绑定"
                    />
                  </FormField>

                  <FormField label="默认 GaussDB 目标库" htmlFor="disc-preset-target">
                    <Select
                      id="disc-preset-target"
                      size="sm"
                      disabled={importingRepos}
                      value={discoverPresetTarget}
                      onChange={setDiscoverPresetTarget}
                      options={targetSelectOptions}
                      searchable
                      allowClear
                      placeholder="暂不绑定"
                    />
                  </FormField>
                </div>

                {discoverPresetConflict ? (
                  <p
                    role="alert"
                    className="m-0 flex items-center gap-1.5 text-xs text-[#dc2626]"
                  >
                    <AlertCircle className="h-3.5 w-3.5 shrink-0" />
                    <span>默认源库与目标库不能为同一个数据源，请重新选择。</span>
                  </p>
                ) : null}
              </div>
            </>
          ) : (
            <div className="rounded-[8px] border border-dashed border-[#cfdbe5] bg-[#fafcfd] py-8 px-4 text-center">
              <div className="mx-auto mb-2 flex h-10 w-10 items-center justify-center rounded-xl bg-[#eef4f8] text-[#5d7487]">
                <FolderSearch className="h-5 w-5" />
              </div>
              <div className="text-[13px] font-medium text-[#2a455a]">
                {discoverEmptyHint
                  ? '该目录下未发现 Git 仓库'
                  : '输入父目录路径并点击「开始扫描」'}
              </div>
              <div className="mt-1 text-xs text-[#647b8f]">
                {discoverEmptyHint ||
                  '自动递归查找包含 .git 的微服务仓库，已导入的仓库将自动识别并灰显防重。'}
              </div>
            </div>
          )}
        </div>
        ) : null}
      </ModalDialog>

      {/* 弹窗 2：添加 / 编辑微服务（620px 规范化弹窗） */}
      <ModalDialog
        open={editorOpen}
        onClose={closeEditorModal}
        title={
          editingRepoId
            ? `编辑微服务 · ${editorBaseName || fName}`
            : '添加微服务'
        }
        titleIcon={
          <span className="flex h-6 w-6 items-center justify-center rounded-md bg-[#e6f7f5] text-[#006e68]">
            <FolderGit2 className="h-3.5 w-3.5" />
          </span>
        }
        size="md"
        className="w-[min(620px,94vw)]"
        fullscreenable={false}
        closable={!editorSubmitting && !probingEditorPath}
        error={editorTopError}
        footer={
          <div className="flex w-full flex-wrap items-center justify-between gap-2">
            <Button
              variant="outline"
              size="sm"
              loading={probingEditorPath}
              disabled={editorSubmitting || probingEditorPath}
              className="border-[#b7ddd8] bg-[#eefaf8] text-[#005e59] hover:bg-[#ddf4f0] hover:border-[#8cc8bf] hover:text-[#004f4b]"
              onClick={handleProbeEditorPath}
            >
              {!probingEditorPath ? <GitBranch className="h-3.5 w-3.5" /> : null}
              <span>{probingEditorPath ? '校验中…' : '校验仓库路径'}</span>
            </Button>

            <div className="flex items-center gap-2">
              <Button
                variant="outline"
                size="sm"
                disabled={editorSubmitting || probingEditorPath}
                onClick={closeEditorModal}
              >
                取消
              </Button>
              <Button
                variant="primary"
                size="sm"
                loading={editorSubmitting}
                disabled={
                  editorSubmitting || probingEditorPath || editorDbConflict
                }
                onClick={handleEditorSubmit}
              >
                {!editorSubmitting ? <Save className="h-3.5 w-3.5" /> : null}
                <span>
                  {editorSubmitting
                    ? '保存中…'
                    : editingRepoId
                      ? '保存修改'
                      : '添加微服务'}
                </span>
              </Button>
            </div>
          </div>
        }
      >
        {editorOpen ? (
          <div className="space-y-5">
          {/* 分组 1：仓库路径与项目归属 */}
          <div className="space-y-3.5">
            <div className="flex items-center justify-between">
              <span className="text-xs font-semibold text-[#52687c]">
                1. 仓库路径与项目归属
              </span>
              <span className="text-[11px] text-[#52687c]">
                带 <span className="text-[#dc2626]">*</span> 为必填项
              </span>
            </div>

            <div className="space-y-1.5">
              <div className="flex items-center justify-between gap-2">
                <label
                  htmlFor="rpath"
                  className="m-0 flex items-center gap-1 text-xs font-medium text-[#3b556a]"
                >
                  <span className="text-[#dc2626]">*</span>
                  <span>本地 Git 仓库路径</span>
                </label>
                <span className="text-[11px] text-[#52687c]">
                  粘贴带引号路径将自动清洗
                </span>
              </div>
              <Input
                ref={editorPathRef}
                id="rpath"
                mono
                allowClear
                error={Boolean(fieldErrors.path)}
                disabled={editorSubmitting || probingEditorPath}
                value={fPath}
                onChange={(e) => {
                  setFPath(e.target.value);
                  setEditorProbeResult(null);
                  editorProbeSeqRef.current += 1;
                  if (fieldErrors.path) {
                    setFieldErrors((prev) => ({ ...prev, path: '' }));
                  }
                }}
                onBlur={handleCleanEditorPath}
                placeholder="例如 D:\workspace\acct-service 或 /opt/repos/acct-service"
              />
              {fieldErrors.path ? (
                <p role="alert" className="m-0 text-xs text-[#dc2626]">
                  {fieldErrors.path}
                </p>
              ) : null}
              {editorDuplicateRepo ? (
                <p className="m-0 flex items-center gap-1.5 text-xs text-[#b45309]">
                  <AlertTriangle className="h-3.5 w-3.5 shrink-0" />
                  <span>
                    该路径与已存在的微服务「{editorDuplicateRepo.name}」重复，请核对是否重复添加。
                  </span>
                </p>
              ) : null}
            </div>

            <div className="grid grid-cols-1 sm:grid-cols-2 gap-3.5">
              <div className="space-y-1.5">
                <div className="flex items-center justify-between gap-2">
                  <label
                    htmlFor="rname"
                    className="m-0 flex items-center gap-1 text-xs font-medium text-[#3b556a]"
                  >
                    <span className="text-[#dc2626]">*</span>
                    <span>微服务名称</span>
                  </label>
                  {editorPathBasename && !fName.trim() ? (
                    <button
                      type="button"
                      disabled={editorSubmitting || probingEditorPath}
                      onClick={() => {
                        setFName(editorPathBasename);
                        setFieldErrors((prev) => ({ ...prev, name: '' }));
                      }}
                      className="ui-btn border-0 bg-transparent p-0 text-[11px] font-medium text-[#006e68] hover:underline cursor-pointer"
                    >
                      填入「{editorPathBasename}」
                    </button>
                  ) : null}
                </div>
                <Input
                  ref={editorNameRef}
                  id="rname"
                  allowClear
                  error={Boolean(fieldErrors.name)}
                  disabled={editorSubmitting || probingEditorPath}
                  value={fName}
                  onChange={(e) => {
                    setFName(e.target.value);
                    if (fieldErrors.name) {
                      setFieldErrors((prev) => ({ ...prev, name: '' }));
                    }
                  }}
                  placeholder="例如 acct-service"
                />
                {fieldErrors.name ? (
                  <p role="alert" className="m-0 text-xs text-[#dc2626]">
                    {fieldErrors.name}
                  </p>
                ) : null}
              </div>

              <div className="space-y-1.5">
                <label
                  htmlFor="rproject"
                  className="m-0 block text-xs font-medium text-[#3b556a]"
                >
                  所属项目
                </label>
                <Input
                  id="rproject"
                  allowClear
                  disabled={editorSubmitting || probingEditorPath}
                  value={fProject}
                  onChange={(e) => setFProject(e.target.value)}
                  placeholder="例如 核心账务系统（可选）"
                />
                {distinctProjects.length > 0 ? (
                  <div className="flex flex-wrap items-center gap-1 pt-0.5">
                    <span className="text-[11px] text-[#52687c] mr-0.5">
                      已有项目：
                    </span>
                    {distinctProjects.slice(0, 6).map((p) => (
                      <button
                        key={p}
                        type="button"
                        disabled={editorSubmitting || probingEditorPath}
                        onClick={() => setFProject(p)}
                        className="ui-btn rounded border border-[#d5e2ec] bg-[#f4f8fb] px-1.5 py-0.5 text-[11px] text-[#455e72] hover:bg-[#e6f7f5] hover:border-[#9fd4cc] hover:text-[#005c57] cursor-pointer transition-colors"
                      >
                        {p}
                      </button>
                    ))}
                  </div>
                ) : null}
              </div>
            </div>
          </div>

          <div className="border-t border-[#edf2f6]" />

          {/* 分组 2：迁移双库绑定 */}
          <div className="space-y-3.5">
            <div className="flex items-center justify-between gap-2">
              <span className="text-xs font-semibold text-[#52687c]">
                2. 迁移双库绑定（Oracle → GaussDB）
              </span>
              {onNavigate ? (
                <button
                  type="button"
                  disabled={editorSubmitting || probingEditorPath}
                  onClick={() => goToPage('sources')}
                  className="ui-btn border-0 bg-transparent p-0 text-xs font-medium text-[#006e68] hover:underline cursor-pointer disabled:opacity-50"
                >
                  数据源未列出？去管理 →
                </button>
              ) : null}
            </div>

            {!editingRepoId &&
            recommendedPair &&
            !fSource &&
            !fTarget ? (
              <div className="rounded-[7px] border border-[#bce8e2] bg-[#eefaf8] px-3 py-2 flex flex-wrap items-center justify-between gap-2 text-xs text-[#0b5c55]">
                <span className="flex items-center gap-1.5 min-w-0">
                  <Sparkles className="h-3.5 w-3.5 text-[#006e68] shrink-0" />
                  <span className="truncate">
                    推荐双库：{recommendedPair.source.name} →{' '}
                    {recommendedPair.target.name}
                  </span>
                </span>
                <button
                  type="button"
                  disabled={editorSubmitting || probingEditorPath}
                  onClick={() => {
                    setFSource(recommendedPair.source.id);
                    setFTarget(recommendedPair.target.id);
                    setFieldErrors((prev) => ({ ...prev, db: '' }));
                  }}
                  className="ui-btn rounded border border-[#9fd4cc] bg-white px-2 py-0.5 text-xs font-medium text-[#005c57] hover:bg-[#ddf4f0] cursor-pointer shrink-0"
                >
                  一键填入
                </button>
              </div>
            ) : null}

            <div className="grid grid-cols-1 sm:grid-cols-2 gap-3.5">
              <div className="space-y-1.5">
                <label
                  htmlFor="rsource"
                  className="m-0 flex items-center gap-1.5 text-xs font-medium text-[#3b556a]"
                >
                  <span className="w-2 h-2 rounded-full bg-[#d97706]" />
                  <span>Oracle 源数据源</span>
                </label>
                <Select
                  ref={editorSourceRef}
                  id="rsource"
                  value={fSource}
                  disabled={editorSubmitting || probingEditorPath}
                  onChange={(val) => {
                    setFSource(val);
                    setFieldErrors((prev) => ({ ...prev, db: '' }));
                  }}
                  options={sourceSelectOptions}
                  searchable
                  allowClear
                  placeholder="请选择 Oracle 源数据源"
                />
                {selectedSourceObj ? (
                  <p className="m-0 font-mono text-[11px] text-[#647b8f] truncate">
                    {parseEndpointSummary(selectedSourceObj.url)}
                    {selectedSourceObj.schema
                      ? ` · Schema: ${selectedSourceObj.schema}`
                      : ''}
                  </p>
                ) : fSource ? (
                  <p className="m-0 text-[11px] text-[#dc2626]">
                    原绑定数据源已不存在，请重新选择或清空
                  </p>
                ) : null}
              </div>

              <div className="space-y-1.5">
                <label
                  htmlFor="rtarget"
                  className="m-0 flex items-center gap-1.5 text-xs font-medium text-[#3b556a]"
                >
                  <span className="w-2 h-2 rounded-full bg-[#006e68]" />
                  <span>GaussDB 目标数据源</span>
                </label>
                <Select
                  ref={editorTargetRef}
                  id="rtarget"
                  value={fTarget}
                  disabled={editorSubmitting || probingEditorPath}
                  onChange={(val) => {
                    setFTarget(val);
                    setFieldErrors((prev) => ({ ...prev, db: '' }));
                  }}
                  options={targetSelectOptions}
                  searchable
                  allowClear
                  placeholder="请选择 GaussDB 目标数据源"
                />
                {selectedTargetObj ? (
                  <p className="m-0 font-mono text-[11px] text-[#647b8f] truncate">
                    {parseEndpointSummary(selectedTargetObj.url)}
                    {selectedTargetObj.schema
                      ? ` · Schema: ${selectedTargetObj.schema}`
                      : ''}
                  </p>
                ) : fTarget ? (
                  <p className="m-0 text-[11px] text-[#dc2626]">
                    原绑定数据源已不存在，请重新选择或清空
                  </p>
                ) : null}
              </div>
            </div>

              <details className="mt-3 rounded-lg border border-slate-200 p-3">
                <summary className="cursor-pointer text-sm text-blue-700">接口测试地址与服务前缀（可选）</summary>
                {['oracleBase', 'gaussBase', 'prefix'].map((key, i) => (
                  <label key={key} className="mt-2 block text-xs text-slate-600">
                    {['原系统地址', '迁移后地址', '服务前缀'][i]}
                    <Input value={apiEnv[key] || ''} disabled={editorSubmitting || probingEditorPath}
                      placeholder={i === 2 ? '/account' : 'https://test.example.com'}
                      onChange={e => setApiEnv({ ...apiEnv, [key]: e.target.value })} />
                  </label>
                ))}
              </details>
            {editorDbConflict || fieldErrors.db ? (
              <div
                role="alert"
                className="rounded-[7px] border border-[#f5c2bf] bg-[#fef2f2] px-3 py-2 text-xs text-[#b91c1c] flex items-center gap-1.5"
              >
                <AlertCircle className="h-3.5 w-3.5 shrink-0" />
                <span>
                  {fieldErrors.db ||
                    'Oracle 源数据源与 GaussDB 目标数据源不能相同，请更换其中一个。'}
                </span>
              </div>
            ) : null}
          </div>

          {/* 路径探测反馈条 */}
          {editorProbeResult ? (
            <div
              ref={editorProbeBannerRef}
              className={
                editorProbeResult.state === 'ok'
                  ? 'rounded-[8px] border border-[#a7f3d0] bg-[#ecfdf5] px-3.5 py-2.5 text-xs text-[#065f46] space-y-1'
                  : editorProbeResult.state === 'error'
                    ? 'rounded-[8px] border border-[#f5c2bf] bg-[#fef2f2] px-3.5 py-2.5 text-xs text-[#b91c1c] space-y-1'
                    : 'rounded-[8px] border border-[#cde0ec] bg-[#f4f8fb] px-3.5 py-2.5 text-xs text-[#3b556a] flex items-center gap-2'
              }
            >
              {editorProbeResult.state === 'testing' ? (
                <>
                  <Loader2 className="h-3.5 w-3.5 animate-spin text-[#006e68]" />
                  <span>正在检测本地目录与 Git 仓库分支信息…</span>
                </>
              ) : editorProbeResult.state === 'ok' ? (
                <>
                  <div className="font-semibold flex items-center gap-1.5">
                    <CheckCircle2 className="h-3.5 w-3.5 text-[#059669] shrink-0" />
                    <span>
                      有效 Git 仓库 ·{' '}
                      {editorProbeResult.hasCurrent ? (
                        <>
                          当前分支{' '}
                          <code className="rounded bg-white/80 px-1 py-0.5 font-mono">
                            {editorProbeResult.current}
                          </code>
                        </>
                      ) : (
                        <code className="rounded bg-white/80 px-1 py-0.5 font-mono">
                          Detached HEAD
                        </code>
                      )}{' '}
                      · 共 {editorProbeResult.branchCount} 分支 /{' '}
                      {editorProbeResult.tagCount} 标签
                      {editorProbeResult.autoFilledName
                        ? ` · 已自动填入名称「${editorProbeResult.autoFilledName}」`
                        : ''}
                    </span>
                  </div>
                  <div className="text-[#047857]">
                    后续可在「Git 变更分析」中直接读取该仓库的分支与提交历史。
                  </div>
                </>
              ) : (
                <>
                  <div className="font-semibold flex items-center gap-1.5">
                    <AlertCircle className="h-3.5 w-3.5 shrink-0" />
                    <span>路径校验失败：{editorProbeResult.error}</span>
                  </div>
                  <div className="text-[#991b1b]">
                    排查建议：请确认该路径在运行本平台的机器上真实存在，且目录下包含{' '}
                    <code className="font-mono">.git</code> 元数据。
                  </div>
                </>
              )}
            </div>
          ) : null}
        </div>
        ) : null}
      </ModalDialog>

      {/* 弹窗 3：微服务详情与关联关系（640px） */}
      <ModalDialog
        open={Boolean(detailRepo)}
        onClose={() => setDetailRepoId('')}
        title="微服务详情与关联关系"
        titleIcon={
          <span className="flex h-6 w-6 items-center justify-center rounded-md bg-[#e6f7f5] text-[#006e68]">
            <FolderGit2 className="h-3.5 w-3.5" />
          </span>
        }
        size="md"
        className="w-[min(640px,94vw)]"
        fullscreenable={false}
        footer={
          detailRepo ? (
            <div className="flex w-full flex-wrap items-center justify-between gap-2">
              {onNavigate ? (
                <Button
                  variant="outline"
                  size="sm"
                  className="border-[#b7ddd8] bg-[#eefaf8] text-[#005e59] hover:bg-[#ddf4f0]"
                  onClick={() => goToPage('scan')}
                >
                  <GitCompareArrows className="h-3.5 w-3.5" />
                  <span>去 Git 变更分析</span>
                </Button>
              ) : (
                <span />
              )}

              <div className="flex items-center gap-2">
                <Button
                  variant="outline"
                  size="sm"
                  onClick={() => {
                    const target = detailRepo;
                    setDetailRepoId('');
                    openEditorModal(target);
                  }}
                >
                  <Pencil className="h-3.5 w-3.5" />
                  <span>编辑配置</span>
                </Button>
                <Button
                  variant="primary"
                  size="sm"
                  onClick={() => setDetailRepoId('')}
                >
                  关闭
                </Button>
              </div>
            </div>
          ) : null
        }
      >
        {detailRepo
          ? (() => {
              const ready = isRepoReady(detailRepo);
            const probe = gitProbeMap[detailRepo.id]?.path === detailRepo.path ? gitProbeMap[detailRepo.id] : null;
              const probing = probingRowIds.has(detailRepo.id);
              const caseCount = caseCountByService.get(detailRepo.name) || 0;
              const matchedPresets = presetsByRepoId.get(detailRepo.id) || [];
              const isCopied = copiedId === detailRepo.id;

              return (
                <div className="space-y-4">
                  {/* 基础概览卡 */}
                  <div className="rounded-[8px] border border-[#dce6ee] bg-[#fafcfd] p-3.5 space-y-2.5">
                    <div className="flex flex-wrap items-center justify-between gap-2">
                      <div className="flex items-center gap-2.5 min-w-0">
                        <span
                          className={`flex h-9 w-9 shrink-0 items-center justify-center rounded-lg border ${
                            ready
                              ? 'bg-[#e6f7f5] text-[#0f766e] border-[#bce8e2]'
                              : 'bg-[#fff6e0] text-[#b45309] border-[#f6dc9c]'
                          }`}
                        >
                          <FolderGit2 className="h-4 w-4" />
                        </span>
                        <div className="min-w-0">
                          <div className="text-[15px] font-bold text-[#132a3e] truncate">
                            {detailRepo.name}
                          </div>
                          <div className="text-xs text-[#5d7487]">
                            所属项目：{detailRepo.project || '默认项目'} · 更新于{' '}
                            {formatCreatedAt(detailRepo.createdAt)}
                          </div>
                        </div>
                      </div>
                      <span
                        className={`inline-flex items-center rounded-full px-2.5 py-0.5 text-xs font-medium border ${
                          ready
                            ? 'border-[#bce8e2] bg-[#e6f7f5] text-[#0b6b5c]'
                            : 'border-[#f6dc9c] bg-[#fff6e0] text-[#92400e]'
                        }`}
                      >
                        {ready ? '双库已就绪' : '待完善双库绑定'}
                      </span>
                    </div>

                    <div className="flex items-center justify-between gap-2 rounded-[6px] border border-[#e2ebf1] bg-white px-2.5 py-1.5">
                      <code className="font-mono text-xs text-[#1e3a4f] break-all">
                        {detailRepo.path}
                      </code>
                      <button
                        type="button"
                        onClick={() => handleCopyPath(detailRepo)}
                        className="ui-btn inline-flex items-center gap-1 rounded border-0 bg-transparent px-2 py-0.5 text-xs text-[#006e68] hover:bg-[#eefaf8] cursor-pointer shrink-0"
                      >
                        {isCopied ? (
                          <>
                            <Check className="h-3 w-3" />
                            <span>已复制</span>
                          </>
                        ) : (
                          <>
                            <Copy className="h-3 w-3" />
                            <span>复制</span>
                          </>
                        )}
                      </button>
                    </div>
                  </div>

                  {/* Git 仓库状态卡 */}
                  {probing ? (
                    <div className="rounded-[8px] border border-[#dce6ee] bg-[#f8fbfd] p-3.5 flex items-center gap-2 text-xs text-[#52687c]">
                      <Loader2 className="h-3.5 w-3.5 animate-spin text-[#006e68]" />
                      <span>正在探测本地 Git 分支与标签…</span>
                    </div>
                  ) : probe?.ok ? (
                    <div className="rounded-[8px] border border-[#dce6ee] bg-[#f8fbfd] p-3.5 space-y-2">
                      <div className="flex flex-wrap items-center justify-between gap-2">
                        <span className="text-xs font-semibold text-[#132a3e] flex items-center gap-1.5">
                          <GitBranch className="h-3.5 w-3.5 text-[#006e68]" />
                          <span>Git 仓库状态</span>
                        </span>
                        <div className="flex items-center gap-2">
                          <span className="inline-flex items-center rounded-full border border-[#bce8e2] bg-[#e6f7f5] px-2 py-0.5 text-[11px] font-medium text-[#0b6b5c]">
                            路径有效 · {probe.branchCount} 分支 / {probe.tagCount} 标签
                          </span>
                          <button
                            type="button"
                      disabled={checkingAll}
                            onClick={() => probeRepoStatus(detailRepo)}
                            className="ui-btn inline-flex items-center gap-1 rounded border-0 bg-transparent px-1.5 py-0.5 text-[11px] text-[#52687c] hover:bg-[#e8eff4] hover:text-[#132a3e] cursor-pointer"
                            title="重新检测"
                          >
                            <RefreshCw className="h-3 w-3" />
                          </button>
                        </div>
                      </div>
                      {probe.preview?.length > 0 ? (
                        <div className="flex flex-wrap items-center gap-1.5">
                          {probe.preview.map((item, i) => {
                            const entry =
                              typeof item === 'string'
                                ? { name: item, isTag: false, isCurrent: i === 0 }
                                : item;
                            return (
                              <span
                                key={`${entry.isTag ? 'tag' : 'branch'}-${entry.name}-${i}`}
                                className={`px-2 py-0.5 rounded font-mono text-[11px] border ${
                                  entry.isCurrent
                                    ? 'border-[#9fd4cc] bg-[#e6f7f5] text-[#005c57] font-semibold'
                                    : 'border-[#d5e2ec] bg-white text-[#4b6478]'
                                }`}
                              >
                                {entry.isTag ? `[Tag] ${entry.name}` : entry.name}
                                {entry.isCurrent ? '（当前）' : ''}
                              </span>
                            );
                          })}
                        </div>
                      ) : null}
                    </div>
                  ) : (
                  <div className={`rounded-lg border p-3 flex flex-wrap items-center justify-between gap-2 ${probe ? 'border-red-200 bg-red-50 text-red-700' : 'border-slate-200 bg-slate-50 text-slate-700'}`}>
                    <div className="text-xs min-w-0 flex-1">
                        <div className="font-semibold">
                          {probe ? '路径校验异常' : '尚未检测 Git 分支状态'}
                        </div>
                        <div className="mt-0.5 break-words">
                          {probe?.error || '点击右侧按钮探测本地 Git 分支与标签'}
                        </div>
                      </div>
                      <Button
                        variant="outline"
                        size="xs"
                      disabled={checkingAll}
                        onClick={() => probeRepoStatus(detailRepo)}
                      >
                        <RefreshCw className="h-3 w-3" />
                        <span>立即检测</span>
                      </Button>
                    </div>
                  )}

                  {/* 迁移双库映射 */}
                  <div className="space-y-2">
                    <div className="text-xs font-semibold text-[#52687c]">
                      迁移双库映射
                    </div>
                    <div className="grid grid-cols-1 sm:grid-cols-2 gap-3">
                      {renderDetailDbCard(detailRepo, 'source')}
                      {renderDetailDbCard(detailRepo, 'target')}
                    </div>
                  </div>

                  {/* 关联平台资产 */}
                  <div className="space-y-2">
                    <div className="text-xs font-semibold text-[#52687c]">
                      关联平台资产
                    </div>
                    <div className="grid grid-cols-1 sm:grid-cols-2 gap-3">
                      <div className="rounded-[8px] border border-[#e2ebf1] bg-white p-3 flex items-center justify-between gap-2">
                        <div>
                          <div className="text-xs text-[#647b8f]">
                            关联 SQL 测试用例
                          </div>
                          <div className="text-lg font-bold text-[#132a3e] mt-0.5 tabular-nums">
                            {caseCount}{' '}
                            <span className="text-xs font-normal text-[#647b8f]">
                              条
                            </span>
                          </div>
                        </div>
                        {onOpenServiceCases || onNavigate ? (
                          <button
                            type="button"
                            onClick={() => {
                              const svc = detailRepo.name;
                              setDetailRepoId('');
                              if (onOpenServiceCases) {
                                onOpenServiceCases(svc);
                              } else if (onNavigate) {
                                onNavigate('cases');
                              }
                            }}
                            className="ui-btn border-0 bg-transparent p-0 text-xs font-medium text-[#006e68] hover:underline cursor-pointer"
                          >
                            查看用例 →
                          </button>
                        ) : null}
                      </div>

                      <div className="rounded-[8px] border border-[#e2ebf1] bg-white p-3 flex items-center justify-between gap-2">
                        <div>
                          <div className="text-xs text-[#647b8f]">
                            关联参数配置预设
                          </div>
                          <div className="text-lg font-bold text-[#132a3e] mt-0.5 tabular-nums">
                            {matchedPresets.length}{' '}
                            <span className="text-xs font-normal text-[#647b8f]">
                              项
                            </span>
                          </div>
                          {matchedPresets.length > 0 ? (
                            <div className="mt-0.5 text-[11px] text-[#647b8f]">
                              含 {[...new Set(matchedPresets.map((p) => p.level))].join(' / ')}
                            </div>
                          ) : null}
                        </div>
                        {onNavigate ? (
                          <button
                            type="button"
                            onClick={() => goToPage('preset')}
                            className="ui-btn border-0 bg-transparent p-0 text-xs font-medium text-[#006e68] hover:underline cursor-pointer"
                          >
                            管理预设 →
                          </button>
                        ) : null}
                      </div>
                    </div>
                  </div>
                </div>
              );
            })()
          : null}
      </ModalDialog>

      {/* 弹窗 4：批量设置项目 / 数据源（580px） */}
      <ModalDialog
        open={batchOpen}
        onClose={closeBatchConfigModal}
        title={`批量设置项目与数据源（${selectedRepos.length} 个微服务）`}
        titleIcon={
          <span className="flex h-6 w-6 items-center justify-center rounded-md bg-[#e6f7f5] text-[#006e68]">
            <SlidersHorizontal className="h-3.5 w-3.5" />
          </span>
        }
        size="md"
        className="w-[min(580px,94vw)]"
        fullscreenable={false}
        closable={!batchSubmitting}
        error={batchError}
        footer={
          <div className="flex w-full flex-wrap items-center justify-between gap-2">
            <div className="text-xs text-[#52687c]">
              {batchSubmitting ? (
                <span className="inline-flex items-center gap-1.5 text-[#006e68] font-medium">
                  <Loader2 className="h-3.5 w-3.5 animate-spin" />
                  <span>
                    正在更新 {batchProgress.done} / {batchProgress.total}…
                  </span>
                </span>
              ) : (
                <span>将修改 {changedRepos.length} 项，{batchPlan.length - changedRepos.length} 项不变</span>
              )}
            </div>
            <div className="flex items-center gap-2">
              <Button
                variant="outline"
                size="sm"
                disabled={batchSubmitting}
                onClick={closeBatchConfigModal}
              >
                取消
              </Button>
              <Button
                variant="primary"
                size="sm"
                loading={batchSubmitting}
                disabled={batchSubmitting || selectedRepos.length === 0}
                onClick={handleBatchSubmit}
              >
                {!batchSubmitting ? <Save className="h-3.5 w-3.5" /> : null}
                <span>
                  {batchSubmitting
                    ? '应用中…'
                  : `应用到 ${changedRepos.length || selectedRepos.length} 个微服务`}
                </span>
              </Button>
            </div>
          </div>
        }
      >
        {batchOpen ? (
          <div className="space-y-4">
          {/* 字段 1：所属项目 */}
          <div className="rounded-[8px] border border-[#e2ebf1] p-3.5 space-y-2.5">
            <div className="flex flex-wrap items-center justify-between gap-2">
              <span className="text-xs font-semibold text-[#132a3e]">
                所属项目
              </span>
              <Segmented
                size="sm"
                aria-label="批量修改所属项目模式"
                disabled={batchSubmitting}
                value={batchProjectMode}
                onChange={(v) => {
                  setBatchProjectMode(v);
                  setBatchError('');
                }}
                options={BATCH_MODE_OPTIONS}
              />
            </div>
            {batchProjectMode === 'set' ? (
              <div className="space-y-1.5">
                <Input
                  id="batch-project-input"
                  size="sm"
                  allowClear
                  disabled={batchSubmitting}
                  value={batchProjectVal}
                  onChange={(e) => setBatchProjectVal(e.target.value)}
                  placeholder="输入或点选目标项目名称"
                />
                {distinctProjects.length > 0 ? (
                  <div className="flex flex-wrap items-center gap-1">
                    {distinctProjects.slice(0, 6).map((p) => (
                      <button
                        key={p}
                        type="button"
                        disabled={batchSubmitting}
                        onClick={() => setBatchProjectVal(p)}
                        className="ui-btn rounded border border-[#d5e2ec] bg-[#f4f8fb] px-1.5 py-0.5 text-[11px] text-[#455e72] hover:bg-[#e6f7f5] hover:border-[#9fd4cc] hover:text-[#005c57] cursor-pointer"
                      >
                        {p}
                      </button>
                    ))}
                  </div>
                ) : null}
              </div>
            ) : null}
          </div>

          {/* 字段 2：Oracle 源数据源 */}
          <div className="rounded-[8px] border border-[#e2ebf1] p-3.5 space-y-2.5">
            <div className="flex flex-wrap items-center justify-between gap-2">
              <span className="text-xs font-semibold text-[#132a3e] flex items-center gap-1.5">
                <span className="w-2 h-2 rounded-full bg-[#d97706]" />
                <span>Oracle 源数据源</span>
              </span>
              <Segmented
                size="sm"
                aria-label="批量修改 Oracle 源库模式"
                disabled={batchSubmitting}
                value={batchSourceMode}
                onChange={(v) => {
                  setBatchSourceMode(v);
                  setBatchError('');
                }}
                options={BATCH_MODE_OPTIONS}
              />
            </div>
            {batchSourceMode === 'set' ? (
              <Select
                id="batch-source-select"
                size="sm"
                disabled={batchSubmitting}
                value={batchSourceVal}
                onChange={(v) => {
                  setBatchSourceVal(v);
                  setBatchError('');
                }}
                options={sourceSelectOptions}
                searchable
                allowClear
                placeholder="请选择要统一绑定的 Oracle 源数据源"
              />
            ) : null}
          </div>

          {/* 字段 3：GaussDB 目标数据源 */}
          <div className="rounded-[8px] border border-[#e2ebf1] p-3.5 space-y-2.5">
            <div className="flex flex-wrap items-center justify-between gap-2">
              <span className="text-xs font-semibold text-[#132a3e] flex items-center gap-1.5">
                <span className="w-2 h-2 rounded-full bg-[#006e68]" />
                <span>GaussDB 目标数据源</span>
              </span>
              <Segmented
                size="sm"
                aria-label="批量修改 GaussDB 目标库模式"
                disabled={batchSubmitting}
                value={batchTargetMode}
                onChange={(v) => {
                  setBatchTargetMode(v);
                  setBatchError('');
                }}
                options={BATCH_MODE_OPTIONS}
              />
            </div>
            {batchTargetMode === 'set' ? (
              <Select
                id="batch-target-select"
                size="sm"
                disabled={batchSubmitting}
                value={batchTargetVal}
                onChange={(v) => {
                  setBatchTargetVal(v);
                  setBatchError('');
                }}
                options={targetSelectOptions}
                searchable
                allowClear
                placeholder="请选择要统一绑定的 GaussDB 目标数据源"
              />
            ) : null}
          </div>
              <details className="rounded-lg border border-blue-100 bg-blue-50/50 px-3 py-2 text-xs">
                <summary className="cursor-pointer text-blue-700">变更预览 · 已选 {batchPlan.length} 个微服务</summary>
                <div className="mt-2 max-h-56 overflow-auto">
                  {batchPlan.map(({ item, changes }) => (
                    <div key={item.id} className="border-t border-blue-100 py-2 break-all">
                      <strong>{item.name}</strong>
                      {!changes.length && <span className="ml-2 text-slate-500">保持不变</span>}
                      {changes.map(change => (
                        <div key={change.label}>{change.label}　{change.from} → <span className="text-blue-700">{change.to}</span></div>
                      ))}
                    </div>
                  ))}
                </div>
              </details>
        </div>
        ) : null}
      </ModalDialog>
    </>
  );
}

export default React.memo(ReposPage);
