import React, { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import {
  AlertCircle,
  AlertTriangle,
  ArrowRight,
  Check,
  CheckCircle2,
  ChevronRight,
  Copy,
  Database,
  Eye,
  Loader2,
  Pencil,
  PlugZap,
  Plus,
  Save,
  Sparkles,
  Trash2,
  Unplug,
  Wand2,
} from 'lucide-react';
import { api } from '../api/client';
import { copyTextSafe } from '../utils/clipboard';
import { isBuiltinDriver } from '../utils/uiHelpers';
import ModalDialog from '../components/ModalDialog';
import {
  Button,
  FormField,
  Input,
  PasswordInput,
  SearchInput,
  Segmented,
  Select,
} from '../components/ui';

const ROLE_OPTIONS = [
  { value: '', label: '未指定' },
  { value: 'source', label: 'Oracle / 源' },
  { value: 'target', label: 'GaussDB / 目标' },
];

const ORACLE_MODE_OPTIONS = [
  { value: 'service', label: 'Service Name' },
  { value: 'sid', label: 'SID' },
];

const DIALECT_META = {
  oracle: { label: 'Oracle', defaultPort: '1521' },
  opengauss: { label: 'openGauss / GaussDB', defaultPort: '26000' },
  postgresql: { label: 'PostgreSQL', defaultPort: '5432' },
  mysql: { label: 'MySQL', defaultPort: '3306' },
};

const SCHEMA_PATTERN = /^[A-Za-z_][A-Za-z0-9_$]{0,127}$/;
const PORT_DIGITS_PATTERN = /^\d+$/;
const IPV6_HOST_PATTERN = /^\[[0-9a-fA-F:.%]+\]$/;
const SIMPLE_HOST_PATTERN = /^[^:/?;\s@]+$/;
const DB_NAME_PATTERN = /^[^/?;\s&]+$/;

function formatClockTime(date = new Date()) {
  const pad = (n) => String(n).padStart(2, '0');
  return `${pad(date.getHours())}:${pad(date.getMinutes())}:${pad(date.getSeconds())}`;
}

function inferDialectFromDriver(driver) {
  if (!driver) return 'oracle';
  const hay = `${driver.id || ''} ${driver.name || ''} ${driver.class || ''}`.toLowerCase();
  if (hay.includes('opengauss') || hay.includes('gauss')) return 'opengauss';
  if (hay.includes('postgres')) return 'postgresql';
  if (hay.includes('mysql') || hay.includes('mariadb')) return 'mysql';
  return 'oracle';
}

function parseEndpointSummary(url) {
  if (!url) return '';
  const oraSvc = url.match(/jdbc:oracle:thin:@\/\/(\[[^\]]+\]|[^:/?;\s]+):(\d+)\/([^?;&\s]+)/i);
  if (oraSvc) return `${oraSvc[1]}:${oraSvc[2]} / ${oraSvc[3]}`;
  const oraSid = url.match(/jdbc:oracle:thin:@(\[[^\]]+\]|[^:/?;\s]+):(\d+):([^?;&\s]+)/i);
  if (oraSid) return `${oraSid[1]}:${oraSid[2]}:${oraSid[3]}`;
  const generic = url.match(/jdbc:[^:]+:\/\/([^/?;\s]+)\/([^?;\s]+)/i);
  if (generic) return `${generic[1]} / ${generic[2]}`;
  return url;
}

function parseJdbcToBuilder(url) {
  if (!url) return null;
  const trimmed = String(url).trim();
  let m = trimmed.match(
    /^jdbc:oracle:thin:@\/\/(\[[^\]]+\]|[^:/?;\s]+):(\d+)\/([^?;&\s]+)([?;].*)?$/i,
  );
  if (m) {
    return {
      dialect: 'oracle',
      host: m[1],
      port: m[2],
      db: m[3],
      mode: 'service',
      suffix: m[4] || '',
    };
  }
  m = trimmed.match(
    /^jdbc:oracle:thin:@(\[[^\]]+\]|[^:/?;\s]+):(\d+):([^?;&\s]+)([?;].*)?$/i,
  );
  if (m) {
    return {
      dialect: 'oracle',
      host: m[1],
      port: m[2],
      db: m[3],
      mode: 'sid',
      suffix: m[4] || '',
    };
  }
  m = trimmed.match(
    /^jdbc:(opengauss|postgresql|mysql):\/\/(\[[^\]]+\]|[^:/?;\s]+):(\d+)\/([^?;\s]+)([?;].*)?$/i,
  );
  if (m) {
    return {
      dialect: m[1].toLowerCase(),
      host: m[2],
      port: m[3],
      db: m[4],
      mode: 'service',
      suffix: m[5] || '',
    };
  }
  return null;
}

function getCaseRefCount(src) {
  const n = Number(src?.caseRefCount || 0);
  return Number.isFinite(n) && n > 0 ? Math.floor(n) : 0;
}

function buildTroubleshootingHints(errorText) {
  const err = String(errorText || '');
  const hints = [];
  if (/ORA-12514|ORA-12505|TNS/i.test(err)) {
    hints.push(
      'Service Name 与 SID 混淆：请确认目标是 Service Name（@//host:port/service）还是 SID（@host:port:sid），可在编辑弹窗中展开连接串生成器快速切换。',
    );
  }
  if (
    /refused|timed out|timeout|unreachable|No route|UnknownHost|Socket|Network Adapter could not establish the connection/i.test(
      err,
    )
  ) {
    hints.push(
      '网络或端口不可达：请检查目标数据库主机 IP、端口是否正确，以及本机到数据库的网络/防火墙策略。',
    );
  }
  if (/ORA-01017|password|authentication|Access denied|invalid username|28P01/i.test(err)) {
    hints.push(
      '账号或密码鉴权失败：请核对数据库用户名与密码；若是编辑历史数据源，重新输入正确密码将覆盖原密文。',
    );
  }
  if (/Schema|search_path|CURRENT_SCHEMA/i.test(err)) {
    hints.push(
      '默认 Schema 不可用：请确认所填 Schema 已存在且当前用户有访问权限，或先留空使用数据库默认 Schema。',
    );
  }
  if (/驱动不接受|Driver|No suitable driver|ClassNotFound/i.test(err)) {
    hints.push(
      '驱动与连接串协议不匹配：请检查所选 JDBC 驱动是否支持当前 URL 前缀，或前往「驱动管理」上传对应版本 JAR。',
    );
  }
  if (hints.length === 0) {
    hints.push(
      '请核对 JDBC URL 格式（主机、端口、库名/服务名）、账号密码以及默认 Schema 是否拼写正确。',
    );
    hints.push(
      '如为特定版本数据库或国产化数据库，请确认「驱动管理」中已安装兼容版本的 JDBC 驱动。',
    );
  }
  return hints;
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
      未指定
    </span>
  );
}

function renderRoleIcon(role) {
  const tone =
    role === 'source'
      ? 'bg-[#fff6e0] text-[#b45309] border border-[#f6dc9c]'
      : role === 'target'
        ? 'bg-[#e6f7f5] text-[#0f766e] border border-[#bce8e2]'
        : 'bg-[#edf3f8] text-[#4b6478] border border-[#d8e3ec]';
  return (
    <span
      className={`flex h-8 w-8 shrink-0 items-center justify-center rounded-lg ${tone}`}
    >
      <Database className="h-4 w-4" />
    </span>
  );
}

function renderRepoRolePills(roles) {
  return (
    <div className="flex flex-wrap items-center justify-end gap-1 shrink-0">
      {(roles || []).map((roleLabel) => {
        const isTarget = roleLabel.includes('目标') || roleLabel.includes('Gauss');
        return (
          <span
            key={roleLabel}
            className={
              isTarget
                ? 'rounded border border-[#bce8e2] bg-[#e6f7f5] px-1.5 py-0.5 text-[11px] font-medium text-[#0f766e] leading-none shrink-0'
                : 'rounded border border-[#f6dc9c] bg-[#fff6e0] px-1.5 py-0.5 text-[11px] font-medium text-[#a16207] leading-none shrink-0'
            }
          >
            {roleLabel}
          </span>
        );
      })}
    </div>
  );
}

export default function SourcesPage({
  sources,
  drivers,
  repos = [],
  busyKey,
  setNotice,
  onSave,
  onDelete,
  onNavigate,
}) {
  const sourceList = useMemo(() => sources || [], [sources]);
  const driverList = useMemo(() => drivers || [], [drivers]);
  const repoList = useMemo(() => repos || [], [repos]);

  // 列表筛选、搜索与微交互状态
  const [roleFilter, setRoleFilter] = useState('all');
  const [searchKeyword, setSearchKeyword] = useState('');
  const [copiedId, setCopiedId] = useState('');
  const [justAddedId, setJustAddedId] = useState('');

  // 连通测试会话状态（独立并发支持 + 保留每次测得的数据库版本/耗时/失败详情）
  const [testingIds, setTestingIds] = useState(() => new Set());
  const testingIdsRef = useRef(new Set());
  const testSeqRef = useRef(new Map());
  const [testingAll, setTestingAll] = useState(false);
  const [testStatuses, setTestStatuses] = useState(() => ({}));

  // 实时连接池状态（读取 /api/system/pools）
  const [poolMap, setPoolMap] = useState(() => ({}));
  const [evictingPoolId, setEvictingPoolId] = useState('');

  // 弹窗 1：新增 / 编辑 / 复制数据源
  const [editorOpen, setEditorOpen] = useState(false);
  const [editorMode, setEditorMode] = useState('create'); // 'create' | 'edit' | 'clone'
  const [editingId, setEditingId] = useState('');
  const [editorBaseName, setEditorBaseName] = useState('');
  const [fName, setFName] = useState('');
  const [fRole, setFRole] = useState('');
  const [fDriver, setFDriver] = useState('');
  const [fUrl, setFUrl] = useState('');
  const [fUser, setFUser] = useState('');
  const [fPassword, setFPassword] = useState('');
  const [fSchema, setFSchema] = useState('');
  const [fieldErrors, setFieldErrors] = useState({});
  const [editorTopError, setEditorTopError] = useState('');
  const [driverAutoHint, setDriverAutoHint] = useState('');
  const [urlFlashed, setUrlFlashed] = useState(false);
  const [editorSubmitting, setEditorSubmitting] = useState(false);
  const [draftTesting, setDraftTesting] = useState(false);
  const [draftTestResult, setDraftTestResult] = useState(null);
  const draftTestSeqRef = useRef(0);
  const driverAutoSelectedRef = useRef(true);
  const draftBannerRef = useRef(null);

  // 连接串可视化生成器状态
  const [builderOpen, setBuilderOpen] = useState(false);
  const [builderDialect, setBuilderDialect] = useState('oracle');
  const [bHost, setBHost] = useState('');
  const [bPort, setBPort] = useState('1521');
  const [bDb, setBDb] = useState('');
  const [bOracleMode, setBOracleMode] = useState('service');
  const [bSuffix, setBSuffix] = useState('');
  const [bSuffixDialect, setBSuffixDialect] = useState('');
  const [builderUnparsedNote, setBuilderUnparsedNote] = useState('');
  const [builderErr, setBuilderErr] = useState('');
  const [builderApplied, setBuilderApplied] = useState(false);
  const nameInputRef = useRef(null);

  // 弹窗 2：详情与引用关系
  const [detailSourceId, setDetailSourceId] = useState('');

  // 弹窗 3：连接失败诊断
  const [diagSourceId, setDiagSourceId] = useState('');

  // 弹窗 4：删除依赖拦截
  const [blockedSourceId, setBlockedSourceId] = useState('');

  const applyPoolSnapshot = useCallback((snap) => {
    if (!snap || !Array.isArray(snap.datasources)) return;
    const next = {};
    for (const item of snap.datasources) {
      if (item?.datasourceId) {
        next[item.datasourceId] = item;
      }
    }
    setPoolMap(next);
  }, []);

  // 拉取连接池快照（静默降级，不打扰用户）
  const fetchPoolSnapshot = useCallback(async () => {
    try {
      const snap = await api('system/pools');
      applyPoolSnapshot(snap);
    } catch {
      // 忽略监控接口临时失败
    }
  }, [applyPoolSnapshot]);

  useEffect(() => {
    fetchPoolSnapshot();
  }, [fetchPoolSnapshot, sourceList.length]);

  useEffect(() => {
    const handler = (evt) => {
      if (evt?.detail?.snapshot) {
        applyPoolSnapshot(evt.detail.snapshot);
      } else {
        fetchPoolSnapshot();
      }
    };
    window.addEventListener('dmt:pools-changed', handler);
    return () => window.removeEventListener('dmt:pools-changed', handler);
  }, [applyPoolSnapshot, fetchPoolSnapshot]);

  // 高亮行自动消退
  useEffect(() => {
    if (!justAddedId) return undefined;
    const timer = window.setTimeout(() => setJustAddedId(''), 2800);
    return () => window.clearTimeout(timer);
  }, [justAddedId]);

  // 内嵌草稿测试反馈条出现/更新时自动滚动至可见区，避免被弹窗底部折叠裁切
  useEffect(() => {
    if (
      draftTestResult &&
      draftBannerRef.current &&
      typeof draftBannerRef.current.scrollIntoView === 'function'
    ) {
      draftBannerRef.current.scrollIntoView({
        behavior: 'smooth',
        block: 'nearest',
      });
    }
  }, [draftTestResult]);

  // 数据源被删除时清理过期测试态并递增代次，避免在途响应回写
  useEffect(() => {
    const liveIds = new Set(sourceList.map((s) => s.id));
    for (const sid of Array.from(testSeqRef.current.keys())) {
      if (!liveIds.has(sid)) {
        testSeqRef.current.set(sid, (testSeqRef.current.get(sid) || 0) + 1);
      }
    }
    setTestStatuses((prev) => {
      let changed = false;
      const next = {};
      for (const [k, v] of Object.entries(prev)) {
        if (liveIds.has(k)) {
          next[k] = v;
        } else {
          changed = true;
        }
      }
      return changed ? next : prev;
    });
  }, [sourceList]);

  const driverMap = useMemo(() => {
    const map = new Map();
    for (const d of driverList) {
      if (d?.id) map.set(d.id, d);
    }
    return map;
  }, [driverList]);

  const driverOptions = useMemo(
    () =>
      driverList.map((d) => ({
        value: d.id,
        label: d.name,
        badge: isBuiltinDriver(d) ? '内置' : '自定义',
        badgeTone: isBuiltinDriver(d) ? 'brand' : 'neutral',
        description: d.class || undefined,
      })),
    [driverList],
  );

  // 每个数据源被哪些微服务引用
  const reposBySource = useMemo(() => {
    const map = new Map();
    for (const repo of repoList) {
      if (!repo) continue;
      const attach = (sid, roleLabel) => {
        if (!sid) return;
        if (!map.has(sid)) map.set(sid, []);
        const list = map.get(sid);
        const existing = list.find((item) => item.id === repo.id);
        if (existing) {
          if (!existing.roles.includes(roleLabel)) existing.roles.push(roleLabel);
        } else {
          list.push({
            id: repo.id,
            name: repo.name || repo.id,
            project: repo.project || '默认项目',
            roles: [roleLabel],
          });
        }
      };
      attach(repo.source, 'Oracle 源库');
      attach(repo.target, 'GaussDB 目标库');
    }
    return map;
  }, [repoList]);

  const counts = useMemo(() => {
    let source = 0;
    let target = 0;
    for (const s of sourceList) {
      if (s.role === 'source') source++;
      else if (s.role === 'target') target++;
    }
    return {
      all: sourceList.length,
      source,
      target,
      none: sourceList.length - source - target,
    };
  }, [sourceList]);

  const filteredSources = useMemo(() => {
    const kw = searchKeyword.trim().toLowerCase();
    return sourceList.filter((s) => {
      if (roleFilter === 'source' && s.role !== 'source') return false;
      if (roleFilter === 'target' && s.role !== 'target') return false;
      if (roleFilter === 'none' && s.role) return false;
      if (kw) {
        const drv = driverMap.get(s.driver);
        const hay = [
          s.name,
          s.url,
          s.user,
          s.schema,
          drv?.name,
          drv?.class,
        ]
          .filter(Boolean)
          .join(' ')
          .toLowerCase();
        if (!hay.includes(kw)) return false;
      }
      return true;
    });
  }, [sourceList, roleFilter, searchKeyword, driverMap]);

  const detailSource = useMemo(
    () => sourceList.find((s) => s.id === detailSourceId) || null,
    [sourceList, detailSourceId],
  );

  const diagSource = useMemo(
    () => sourceList.find((s) => s.id === diagSourceId) || null,
    [sourceList, diagSourceId],
  );

  const blockedSource = useMemo(
    () => sourceList.find((s) => s.id === blockedSourceId) || null,
    [sourceList, blockedSourceId],
  );

  const blockedRepoRefs = useMemo(
    () => (blockedSource ? reposBySource.get(blockedSource.id) || [] : []),
    [blockedSource, reposBySource],
  );

  const blockedCaseRefCount = blockedSource ? getCaseRefCount(blockedSource) : 0;

  useEffect(() => {
    if (
      blockedSourceId &&
      (!blockedSource || (blockedRepoRefs.length === 0 && blockedCaseRefCount === 0))
    ) {
      setBlockedSourceId('');
    }
  }, [blockedSourceId, blockedSource, blockedRepoRefs.length, blockedCaseRefCount]);

  const bumpSourceTestSeq = useCallback((sourceId) => {
    if (!sourceId) return 0;
    const next = (testSeqRef.current.get(sourceId) || 0) + 1;
    testSeqRef.current.set(sourceId, next);
    return next;
  }, []);

  const invalidateDraftTest = useCallback(() => {
    draftTestSeqRef.current += 1;
    setDraftTestResult(null);
  }, []);

  const findRecommendedDriverForRole = useCallback(
    (nextRole) => {
      if (nextRole === 'source') {
        return (
          driverList.find((d) => d.id === 'builtin-oracle-ojdbc8') ||
          driverList.find((d) =>
            String(d.class || '').toLowerCase().includes('oracle'),
          ) ||
          null
        );
      }
      if (nextRole === 'target') {
        return (
          driverList.find((d) => d.id === 'builtin-opengauss-jdbc') ||
          driverList.find((d) => {
            const cls = String(d.class || '').toLowerCase();
            return (
              cls.includes('opengauss') ||
              cls.includes('gauss') ||
              cls.includes('postgres')
            );
          }) ||
          null
        );
      }
      return null;
    },
    [driverList],
  );

  // 打开新增 / 编辑 / 复制弹窗
  const openEditorModal = (src = null, { clone = false } = {}) => {
    const mode = !src ? 'create' : clone ? 'clone' : 'edit';
    draftTestSeqRef.current += 1;
    driverAutoSelectedRef.current = mode === 'create';
    setEditorMode(mode);
    setEditingId(mode === 'edit' ? src.id : '');
    setEditorBaseName(src?.name || '');
    setFName(src ? (clone ? `${src.name} - 副本` : src.name) : '');
    setFRole(src?.role || '');
    setFDriver(src?.driver || '');
    setFUrl(src?.url || '');
    setFUser(src?.user || '');
    setFPassword('');
    setFSchema(src?.schema || '');
    setFieldErrors({});
    setEditorTopError('');
    setDriverAutoHint('');
    setUrlFlashed(false);
    setEditorSubmitting(false);
    setDraftTesting(false);
    setDraftTestResult(null);

    const rawUrl = String(src?.url || '').trim();
    const parsed = parseJdbcToBuilder(rawUrl);
    if (parsed) {
      setBuilderDialect(parsed.dialect);
      setBHost(parsed.host);
      setBPort(parsed.port);
      setBDb(parsed.db);
      setBOracleMode(parsed.mode);
      setBSuffix(parsed.suffix || '');
      setBSuffixDialect(parsed.dialect);
      setBuilderUnparsedNote('');
    } else {
      const drv = src?.driver ? driverMap.get(src.driver) : null;
      const dialect = inferDialectFromDriver(drv);
      setBuilderDialect(dialect);
      setBHost('');
      setBPort(DIALECT_META[dialect]?.defaultPort || '1521');
      setBDb('');
      setBOracleMode('service');
      setBSuffix('');
      setBSuffixDialect('');
      setBuilderUnparsedNote(
        rawUrl
          ? '当前连接串为自定义或复合格式（如多主机、TNS 描述符或省略端口），暂无法反向解析；点击「生成并填入」将覆盖上方连接串。'
          : '',
      );
    }
    setBuilderOpen(false);
    setBuilderErr('');
    setBuilderApplied(false);
    setEditorOpen(true);

    window.setTimeout(() => {
      nameInputRef.current?.focus();
    }, 30);
  };

  const closeEditorModal = () => {
    if (editorSubmitting || draftTesting) return;
    draftTestSeqRef.current += 1;
    setEditorOpen(false);
  };

  const handleRoleChangeInEditor = (nextRole) => {
    setFRole(nextRole);
    invalidateDraftTest();
    if (editorMode === 'create' && (!fDriver || driverAutoSelectedRef.current)) {
      const rec = findRecommendedDriverForRole(nextRole);
      if (rec) {
        setFDriver(rec.id);
        driverAutoSelectedRef.current = true;
        const dialect = inferDialectFromDriver(rec);
        setBuilderDialect(dialect);
        if (!bHost.trim()) {
          setBPort(DIALECT_META[dialect]?.defaultPort || '1521');
        }
        setFieldErrors((prev) => ({ ...prev, driver: '' }));
        setDriverAutoHint(
          `已根据「${nextRole === 'source' ? 'Oracle / 源' : 'GaussDB / 目标'}」角色自动推荐驱动：${rec.name}`,
        );
      } else {
        setDriverAutoHint('');
      }
    }
  };

  const handleDriverChangeInEditor = (nextDriverId) => {
    setFDriver(nextDriverId);
    driverAutoSelectedRef.current = !nextDriverId;
    setDriverAutoHint('');
    invalidateDraftTest();
    setFieldErrors((prev) => ({ ...prev, driver: '' }));
    const drv = driverMap.get(nextDriverId);
    if (drv) {
      const dialect = inferDialectFromDriver(drv);
      setBuilderDialect(dialect);
      if (!bHost.trim()) {
        setBPort(DIALECT_META[dialect]?.defaultPort || '1521');
      }
    }
  };

  const handleToggleBuilder = () => {
    const nextOpen = !builderOpen;
    if (nextOpen) {
      const rawUrl = fUrl.trim();
      const parsed = parseJdbcToBuilder(rawUrl);
      if (parsed) {
        setBuilderDialect(parsed.dialect);
        setBHost(parsed.host);
        setBPort(parsed.port);
        setBDb(parsed.db);
        setBOracleMode(parsed.mode);
        setBSuffix(parsed.suffix || '');
        setBSuffixDialect(parsed.dialect);
        setBuilderUnparsedNote('');
      } else if (rawUrl) {
        setBSuffix('');
        setBSuffixDialect('');
        setBuilderUnparsedNote(
          '当前连接串为自定义或复合格式（如多主机、TNS 描述符或省略端口），暂无法反向解析；点击「生成并填入」将覆盖上方连接串。',
        );
      } else {
        setBSuffix('');
        setBSuffixDialect('');
        setBuilderUnparsedNote('');
      }
      setBuilderErr('');
    }
    setBuilderOpen(nextOpen);
  };

  const handleDialectPick = (dialect) => {
    setBuilderDialect(dialect);
    setBPort(DIALECT_META[dialect]?.defaultPort || '1521');
    setBuilderErr('');
    setBuilderApplied(false);
  };

  const handleApplyBuilderUrl = () => {
    const host = bHost.trim();
    const portStr = bPort.trim();
    const db = bDb.trim();
    const hostValid =
      Boolean(host) &&
      (IPV6_HOST_PATTERN.test(host) || SIMPLE_HOST_PATTERN.test(host));
    if (!hostValid) {
      setBuilderErr(
        '主机地址格式无效：请填写域名、IPv4 或 [IPv6]（不可含空格或 : / ? ; @ 等符号）',
      );
      return;
    }
    const portNum = PORT_DIGITS_PATTERN.test(portStr) ? Number(portStr) : NaN;
    if (!Number.isInteger(portNum) || portNum < 1 || portNum > 65535) {
      setBuilderErr('端口须为 1–65535 之间的纯数字');
      return;
    }
    if (!db || !DB_NAME_PATTERN.test(db)) {
      setBuilderErr('服务名 / 数据库名不可为空，且不能包含空格或 / ? ; & 等保留字符');
      return;
    }

    const preservedSuffix =
      bSuffix && bSuffixDialect === builderDialect ? bSuffix : '';

    let built = '';
    if (builderDialect === 'oracle') {
      built =
        'jdbc:oracle:thin:@' +
        (bOracleMode === 'sid'
          ? `${host}:${portNum}:${db}`
          : `//${host}:${portNum}/${db}`) +
        preservedSuffix;
    } else if (builderDialect === 'opengauss') {
      built = `jdbc:opengauss://${host}:${portNum}/${db}${preservedSuffix}`;
    } else if (builderDialect === 'postgresql') {
      built = `jdbc:postgresql://${host}:${portNum}/${db}${preservedSuffix}`;
    } else {
      built = `jdbc:mysql://${host}:${portNum}/${db}${
        preservedSuffix || '?useUnicode=true&characterEncoding=utf8'
      }`;
    }
    setFUrl(built);
    setBuilderErr('');
    setBuilderUnparsedNote('');
    setFieldErrors((prev) => ({ ...prev, url: '' }));
    invalidateDraftTest();
    setUrlFlashed(false);
    window.setTimeout(() => setUrlFlashed(true), 10);
    setBuilderApplied(true);
    window.setTimeout(() => setBuilderApplied(false), 2400);
  };

  const validateEditorFields = ({ requireName = true } = {}) => {
    const errs = {};
    if (requireName && !fName.trim()) {
      errs.name = '请填写数据源名称';
    }
    if (!fDriver) {
      errs.driver = '请选择对应的 JDBC 驱动';
    } else if (!driverMap.has(fDriver)) {
      errs.driver = '所选驱动不存在或已被删除，请重新选择有效的 JDBC 驱动';
    }
    const trimmedUrl = fUrl.trim();
    if (!trimmedUrl) {
      errs.url = '请填写 JDBC URL';
    } else if (!trimmedUrl.startsWith('jdbc:')) {
      errs.url = 'JDBC URL 必须以 jdbc: 开头';
    }
    const trimmedSchema = fSchema.trim();
    if (trimmedSchema && !SCHEMA_PATTERN.test(trimmedSchema)) {
      errs.schema = 'Schema 仅支持普通标识符（字母、数字、下划线或 $，不加引号）';
    }
    setFieldErrors(errs);
    return Object.keys(errs).length === 0;
  };

  // 弹窗内保存前测试连接（支持未保存草稿 + 编辑态留空密码回退）
  const handleDraftTest = async () => {
    if (draftTesting || editorSubmitting) return;
    setEditorTopError('');
    if (!validateEditorFields({ requireName: false })) return;

    const seq = ++draftTestSeqRef.current;
    setDraftTesting(true);
    setDraftTestResult({ state: 'testing' });
    const startedAt = Date.now();
    try {
      const res = await api('testConnection', {
        id: editorMode === 'edit' ? editingId : '',
        driver: fDriver,
        url: fUrl.trim(),
        user: fUser,
        password: fPassword,
        schema: fSchema.trim(),
      });
      if (draftTestSeqRef.current !== seq) return;
      const latencyMs = res?.latencyMs ?? Math.max(1, Date.now() - startedAt);
      setDraftTestResult({
        state: 'ok',
        product: res?.product || 'Database',
        version: res?.version || '',
        latencyMs,
        at: formatClockTime(),
      });
    } catch (e) {
      if (draftTestSeqRef.current !== seq) return;
      const latencyMs = Math.max(1, Date.now() - startedAt);
      setDraftTestResult({
        state: 'error',
        error: e?.message || String(e),
        latencyMs,
        at: formatClockTime(),
      });
    } finally {
      if (draftTestSeqRef.current === seq) {
        setDraftTesting(false);
      }
    }
  };

  // 提交保存数据源
  const handleEditorSubmit = async () => {
    if (editorSubmitting || draftTesting) return;
    setEditorTopError('');
    if (!validateEditorFields({ requireName: true })) return;

    setEditorSubmitting(true);
    const prevIds = new Set(sourceList.map((s) => s.id));
    const payload = {
      id: editorMode === 'edit' ? editingId : '',
      name: fName.trim(),
      driver: fDriver,
      role: fRole,
      url: fUrl.trim(),
      schema: fSchema.trim(),
      user: fUser,
      password: fPassword,
    };

    try {
      const nextMeta = await onSave('sources', payload);
      draftTestSeqRef.current += 1;
      setEditorOpen(false);
      setEditorSubmitting(false);

      // 计算高亮行 ID
      let savedId = editingId;
      if (!savedId && Array.isArray(nextMeta?.sources)) {
        const added = nextMeta.sources.find((s) => !prevIds.has(s.id));
        savedId = added?.id || '';
      }
      if (savedId) {
        bumpSourceTestSeq(savedId);
        setJustAddedId(savedId);
        // 如果弹窗内刚测试通过，同步为当前行的最新连通态；否则重置旧测试态
        if (draftTestResult?.state === 'ok') {
          setTestStatuses((prev) => ({
            ...prev,
            [savedId]: {
              state: 'ok',
              product: draftTestResult.product,
              version: draftTestResult.version,
              latencyMs: draftTestResult.latencyMs,
              at: draftTestResult.at,
            },
          }));
        } else if (editorMode === 'edit') {
          setTestStatuses((prev) => {
            if (!prev[savedId]) return prev;
            const next = { ...prev };
            delete next[savedId];
            return next;
          });
        }
      }
      if (roleFilter !== 'all') {
        if (
          (roleFilter === 'source' && payload.role !== 'source') ||
          (roleFilter === 'target' && payload.role !== 'target') ||
          (roleFilter === 'none' && payload.role)
        ) {
          setRoleFilter('all');
        }
      }
      window.dispatchEvent(new CustomEvent('dmt:pools-changed'));
      if (setNotice) {
        setNotice(
          editorMode === 'edit'
            ? `已更新数据源「${payload.name}」`
            : `已新增数据源「${payload.name}」`,
          'success',
        );
      }
    } catch (e) {
      setEditorSubmitting(false);
      setEditorTopError(e?.message || String(e));
    }
  };

  // 单行并发连接测试
  const handleRowTest = async (
    src,
    { silentToast = false, skipPoolEvent = false } = {},
  ) => {
    if (!src?.id || testingIdsRef.current.has(src.id)) return null;
    testingIdsRef.current.add(src.id);
    const seq = bumpSourceTestSeq(src.id);
    setTestingIds(new Set(testingIdsRef.current));

    const startedAt = Date.now();
    try {
      const res = await api('testConnection', { id: src.id });
      if (testSeqRef.current.get(src.id) !== seq) return null;
      const latencyMs = res?.latencyMs ?? Math.max(1, Date.now() - startedAt);
      const status = {
        state: 'ok',
        product: res?.product || 'Database',
        version: res?.version || '',
        latencyMs,
        at: formatClockTime(),
      };
      setTestStatuses((prev) => ({ ...prev, [src.id]: status }));
      if (!skipPoolEvent) {
        window.dispatchEvent(new CustomEvent('dmt:pools-changed'));
      }
      if (!silentToast && setNotice) {
        setNotice(
          `连接成功：${src.name}（${status.product} ${status.version} · ${latencyMs}ms）`,
          'success',
        );
      }
      return true;
    } catch (e) {
      if (testSeqRef.current.get(src.id) !== seq) return null;
      const latencyMs = Math.max(1, Date.now() - startedAt);
      const errMsg = e?.message || String(e);
      setTestStatuses((prev) => ({
        ...prev,
        [src.id]: {
          state: 'error',
          error: errMsg,
          latencyMs,
          at: formatClockTime(),
        },
      }));
      if (!silentToast && setNotice) {
        setNotice(
          `连接失败：${src.name}（可点击红色诊断胶囊查看完整报错与建议）`,
          'error',
        );
      }
      return false;
    } finally {
      testingIdsRef.current.delete(src.id);
      setTestingIds(new Set(testingIdsRef.current));
    }
  };

  // 批量测试全部数据源
  const handleTestAll = async () => {
    if (testingAll || !sourceList.length) return;
    setTestingAll(true);
    try {
      const outcomes = await Promise.all(
        sourceList.map((src) =>
          handleRowTest(src, { silentToast: true, skipPoolEvent: true }),
        ),
      );
      const valid = outcomes.filter((v) => v !== null);
      const okCount = valid.filter(Boolean).length;
      const failCount = valid.length - okCount;
      if (setNotice && valid.length > 0) {
        if (failCount === 0) {
          setNotice(`全部 ${okCount} 个数据源连接测试通过。`, 'success');
        } else {
          setNotice(
            `巡检完成：${okCount} 个连通，${failCount} 个失败（点击红色诊断胶囊可查看详情）。`,
            'warn',
          );
        }
      }
    } finally {
      window.dispatchEvent(new CustomEvent('dmt:pools-changed'));
      setTestingAll(false);
    }
  };

  const handleCopyUrl = async (src) => {
    if (!src?.url) return;
    const copied = await copyTextSafe(src.url);
    if (copied) {
      setCopiedId(src.id);
      window.setTimeout(() => {
        setCopiedId((cur) => (cur === src.id ? '' : cur));
      }, 1600);
    } else if (setNotice) {
      setNotice('复制失败，请手动选中复制。', 'warn');
    }
  };

  const handleEvictPool = async (src) => {
    if (!src?.id || evictingPoolId) return;
    setEvictingPoolId(src.id);
    try {
      const snap = await api('system/pools/evict', { id: src.id });
      applyPoolSnapshot(snap);
      window.dispatchEvent(
        new CustomEvent('dmt:pools-changed', { detail: { snapshot: snap } }),
      );
      if (setNotice) {
        setNotice(`已释放「${src.name}」的空闲连接池。`, 'info');
      }
    } catch (e) {
      if (setNotice) {
        setNotice(e?.message || '释放连接池失败', 'error');
      }
    } finally {
      setEvictingPoolId('');
    }
  };

  const handleDeleteClick = (src) => {
    if (!src) return;
    const refs = reposBySource.get(src.id) || [];
    const caseRefs = getCaseRefCount(src);
    if (refs.length > 0 || caseRefs > 0) {
      setBlockedSourceId(src.id);
      return;
    }
    const roleLabel =
      src.role === 'source'
        ? 'Oracle / 源'
        : src.role === 'target'
          ? 'GaussDB / 目标'
          : '未指定角色';
    onDelete('sources', src.id, {
      title: '确认删除该数据源？',
      targetText: `${src.name} · ${roleLabel}\n${src.url}`,
      description:
        '删除后将从本地配置移除并释放关联连接池，不可恢复；历史执行记录将保留。当前无任何微服务或 SQL 用例引用此数据源。',
      confirmText: '确认删除',
      cancelText: '取消',
      variant: 'danger',
      successMessage: `已删除数据源「${src.name}」。`,
    });
  };

  const goToPage = (targetPage) => {
    setEditorOpen(false);
    setDetailSourceId('');
    setDiagSourceId('');
    setBlockedSourceId('');
    if (onNavigate) onNavigate(targetPage);
  };

  const editorTitle =
    editorMode === 'edit'
      ? `编辑数据源 · ${editorBaseName}`
      : editorMode === 'clone'
        ? `复制数据源 · 基于 ${editorBaseName}`
        : '新增数据源';

  return (
    <>
      <div className="card">
        {/* 卡片头部：标题 + 统计徽标 + 主操作 */}
        <div className="flex flex-wrap items-start justify-between gap-3 pb-4 border-b border-[#edf2f6]">
          <div className="min-w-0">
            <div className="flex flex-wrap items-center gap-2.5">
              <h2 className="m-0">已配置数据源</h2>
              <span className="inline-flex items-center rounded-full border border-[#d5e2ec] bg-[#f4f8fb] px-2.5 py-0.5 text-xs text-[#4b6478]">
                共 {counts.all} 个 · Oracle 源 {counts.source} · GaussDB 目标{' '}
                {counts.target}
                {counts.none > 0 ? ` · 未指定 ${counts.none}` : ''}
              </span>
            </div>
            <p className="mt-1.5 mb-0 text-xs text-[#5d7487]">
              维护迁移对拍所需的 Oracle 源库与 GaussDB 目标库连接配置；支持保存前实时连通测试、快速复制与微服务引用防误删。
            </p>
          </div>

          <div className="flex flex-wrap items-center gap-2 shrink-0">
            <Button
              variant="outline"
              size="sm"
              loading={testingAll}
              disabled={!sourceList.length || testingAll}
              onClick={handleTestAll}
            >
              {!testingAll ? <PlugZap className="h-3.5 w-3.5 text-[#006e68]" /> : null}
              <span>{testingAll ? '正在巡检…' : '测试全部'}</span>
            </Button>
            <Button
              variant="primary"
              size="sm"
              onClick={() => openEditorModal(null)}
            >
              <Plus className="h-3.5 w-3.5" />
              <span>新增数据源</span>
            </Button>
          </div>
        </div>

        {/* 筛选与搜索栏 */}
        <div className="flex flex-wrap items-center justify-between gap-3 py-3.5">
          <Segmented
            size="sm"
            aria-label="按迁移角色筛选"
            value={roleFilter}
            onChange={setRoleFilter}
            options={[
              { value: 'all', label: `全部 (${counts.all})` },
              { value: 'source', label: `Oracle 源 (${counts.source})` },
              { value: 'target', label: `GaussDB 目标 (${counts.target})` },
              { value: 'none', label: `未指定 (${counts.none})` },
            ]}
          />

          <div className="w-full sm:w-80">
            <SearchInput
              id="sourceSearch"
              size="sm"
              value={searchKeyword}
              onChange={(e) => setSearchKeyword(e.target.value)}
              placeholder="搜索名称、JDBC URL、用户或 Schema…"
            />
          </div>
        </div>

        {/* 数据源列表表格 */}
        <div className="table-wrap">
          <table className="table-fixed w-full min-w-[940px]">
            <thead>
              <tr>
                <th className="w-[19%] px-2">数据源 / 角色</th>
                <th className="w-[19%] px-2">JDBC 连接串</th>
                <th className="w-[10.5%] px-2">用户 / Schema</th>
                <th className="w-[12%] px-2">连通状态</th>
                <th className="w-[12%] px-2">关联引用</th>
                <th className="w-[27.5%] px-2 text-right">操作</th>
              </tr>
            </thead>
            <tbody>
              {filteredSources.length ? (
                filteredSources.map((x) => {
                  const drv = driverMap.get(x.driver);
                  const refs = reposBySource.get(x.id) || [];
                  const caseRefs = getCaseRefCount(x);
                  const hasRefs = refs.length > 0 || caseRefs > 0;
                  const status = testStatuses[x.id];
                  const pool = poolMap[x.id];
                  const testing = testingIds.has(x.id);
                  const deleting = busyKey === `delete:sources:${x.id}`;
                  const isCopied = copiedId === x.id;
                  const isNew = justAddedId === x.id;
                  const endpoint = parseEndpointSummary(x.url);
                  const refSummaryLabel =
                    refs.length > 0 && caseRefs > 0
                      ? `${refs.length} 个微服务 · ${caseRefs} 条用例`
                      : refs.length > 0
                        ? `${refs.length} 个微服务`
                        : `${caseRefs} 条用例`;
                  const blockedTitleParts = [];
                  if (refs.length > 0) blockedTitleParts.push(`${refs.length} 个微服务`);
                  if (caseRefs > 0) blockedTitleParts.push(`${caseRefs} 条 SQL 用例`);

                  return (
                    <tr
                      key={x.id}
                      className={`group${isNew ? ' row-just-added' : ''}`}
                    >
                      <td className="px-2">
                        <div className="flex items-center gap-2 min-w-0">
                          {renderRoleIcon(x.role)}
                          <div className="min-w-0 flex-1">
                            <div
                              className="font-medium text-[#132a3e] truncate"
                              title={x.name}
                            >
                              {x.name}
                            </div>
                            <div className="mt-0.5 flex items-center gap-1.5 min-w-0">
                              {renderRoleBadge(x.role)}
                              <span
                                className="text-[11px] text-[#647b8f] truncate"
                                title={drv ? `${drv.name} (${drv.class || ''})` : ''}
                              >
                                {drv ? drv.name : '未找到驱动'}
                              </span>
                            </div>
                          </div>
                        </div>
                      </td>

                      <td className="px-2">
                        <div className="flex items-center gap-1 max-w-full min-w-0">
                          <span
                            className="mon-mono text-xs font-medium text-[#1e3a4f] truncate min-w-0"
                            title={x.url}
                          >
                            {endpoint || x.url}
                          </span>
                          {x.url ? (
                            <button
                              type="button"
                              aria-label={`复制 ${x.name} 的 JDBC URL`}
                              title="复制完整 JDBC URL"
                              onClick={() => handleCopyUrl(x)}
                              className={`ui-btn inline-flex items-center gap-1 rounded border-0 bg-transparent px-1 py-0.5 text-[11px] transition-all cursor-pointer shrink-0 ${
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
                        {endpoint && endpoint !== x.url ? (
                          <div
                            className="mon-mono mt-0.5 text-[11px] text-[#738a9c] truncate"
                            title={x.url}
                          >
                            {x.url}
                          </div>
                        ) : null}
                      </td>

                      <td className="px-2 whitespace-nowrap">
                        <div
                          className="mon-mono text-xs text-[#1e3a4f] truncate"
                          title={x.user || ''}
                        >
                          {x.user || <span className="text-[#8fa3b3]">—</span>}
                        </div>
                        <div className="mt-0.5 truncate">
                          {x.schema ? (
                            <span
                              className="mon-mono inline-flex items-center rounded bg-[#f1f5f9] px-1.5 py-0.5 text-[11px] text-[#334e64] max-w-full truncate"
                              title={x.schema}
                            >
                              {x.schema}
                            </span>
                          ) : (
                            <span className="text-[11px] text-[#8fa3b3]">
                              数据库默认
                            </span>
                          )}
                        </div>
                      </td>

                      <td className="px-2 whitespace-nowrap">
                        {testing ? (
                          <span className="inline-flex items-center gap-1 rounded-full border border-[#bce3dd] bg-[#eefaf8] px-2 py-0.5 text-xs font-medium text-[#006e68] max-w-full truncate">
                            <Loader2 className="h-3 w-3 animate-spin shrink-0" />
                            <span className="truncate">测试中</span>
                          </span>
                        ) : status?.state === 'ok' ? (
                          <button
                            type="button"
                            onClick={() => setDetailSourceId(x.id)}
                            title={`${status.product} ${status.version} · 测试于 ${status.at}`}
                            className="ui-btn inline-flex items-center gap-1 rounded-full border border-[#b7e6da] bg-[#e6f7f2] px-2 py-0.5 text-xs font-medium text-[#0b6b5c] hover:bg-[#d4f2e9] transition-colors cursor-pointer max-w-full truncate"
                          >
                            <span className="h-1.5 w-1.5 rounded-full bg-[#10b981] shrink-0" />
                            <span className="truncate">
                              {status.product} · {status.latencyMs}ms
                            </span>
                          </button>
                        ) : status?.state === 'error' ? (
                          <button
                            type="button"
                            onClick={() => setDiagSourceId(x.id)}
                            title="点击查看完整报错与排查建议"
                            className="ui-btn inline-flex items-center gap-0.5 rounded-full border border-[#f5c6c4] bg-[#fef1f0] px-2 py-0.5 text-xs font-medium text-[#b91c1c] hover:bg-[#fde2e0] transition-colors cursor-pointer max-w-full truncate"
                          >
                            <span className="h-1.5 w-1.5 rounded-full bg-[#dc2626] shrink-0" />
                            <span className="truncate">失败 · 诊断</span>
                            <ChevronRight className="h-3 w-3 shrink-0" />
                          </button>
                        ) : (
                          <span className="inline-flex items-center gap-1.5 text-xs text-[#8095a6]">
                            <span className="h-1.5 w-1.5 rounded-full bg-[#cbd5e1]" />
                            <span>未测试</span>
                          </span>
                        )}
                        {pool?.initialized ? (
                          <div
                            className="mt-0.5 text-[11px] text-[#647b8f] mon-mono truncate"
                            title={`活跃 ${pool.activeConnections || 0} · 空闲 ${pool.idleConnections || 0} · 上限 ${pool.maxPoolSize || 0}`}
                          >
                            活跃 {pool.activeConnections || 0} / 空闲{' '}
                            {pool.idleConnections || 0}
                          </div>
                        ) : null}
                      </td>

                      <td className="px-2 whitespace-nowrap">
                        {hasRefs ? (
                          <div className="flex flex-col items-start gap-0.5 min-w-0">
                            <button
                              type="button"
                              onClick={() => setDetailSourceId(x.id)}
                              title={blockedTitleParts.join('，')}
                              className="ui-btn inline-flex items-center gap-0.5 rounded-full border border-[#bce3dd] bg-[#eefaf8] px-2 py-0.5 text-xs font-medium text-[#0b6b5c] hover:bg-[#ddf4f0] transition-colors cursor-pointer max-w-full truncate"
                            >
                              <span className="truncate">
                                {refs.length > 0
                                  ? `${refs.length} 个微服务`
                                  : `${caseRefs} 条用例`}
                              </span>
                              <ChevronRight className="h-3 w-3 shrink-0" />
                            </button>
                            {refs.length > 0 && caseRefs > 0 ? (
                              <span
                                className="pl-1 text-[11px] text-[#647b8f] truncate max-w-full"
                                title={`同时被 ${caseRefs} 条 SQL 用例引用`}
                              >
                                +{caseRefs} 条用例
                              </span>
                            ) : null}
                          </div>
                        ) : (
                          <span className="text-xs text-[#8095a6]">未引用</span>
                        )}
                      </td>

                      <td className="px-2 whitespace-nowrap text-right">
                        <div className="inline-flex items-center justify-end gap-1">
                          <Button
                            variant="outline"
                            size="xs"
                            className="px-1.5"
                            loading={testing}
                            onClick={() => handleRowTest(x)}
                          >
                            {!testing ? (
                              <PlugZap className="h-3.5 w-3.5 text-[#006e68]" />
                            ) : null}
                            <span>测试</span>
                          </Button>

                          <Button
                            variant="outline"
                            size="xs"
                            className="px-1.5"
                            title="详情与引用关系"
                            aria-label={`查看数据源 ${x.name} 详情`}
                            onClick={() => setDetailSourceId(x.id)}
                          >
                            <Eye className="h-3.5 w-3.5" />
                          </Button>

                          <Button
                            variant="outline"
                            size="xs"
                            className="px-1.5"
                            title="复制为新数据源"
                            aria-label={`复制数据源 ${x.name}`}
                            onClick={() => openEditorModal(x, { clone: true })}
                          >
                            <Copy className="h-3.5 w-3.5" />
                          </Button>

                          <Button
                            variant="outline"
                            size="xs"
                            className="px-1.5"
                            onClick={() => openEditorModal(x)}
                          >
                            <Pencil className="h-3.5 w-3.5" />
                            <span>编辑</span>
                          </Button>

                          {hasRefs ? (
                            <Button
                              variant="outline"
                              size="xs"
                              title={`正被 ${blockedTitleParts.join('、')} 引用，点击查看详情`}
                              className="px-1.5 border-[#e7c5a1] bg-[#fffaf2] text-[#9a5b00] hover:bg-[#fff2dc] hover:border-[#d9a46b] hover:text-[#7c4700]"
                              onClick={() => handleDeleteClick(x)}
                            >
                              <Trash2 className="h-3.5 w-3.5" />
                              <span>删除</span>
                            </Button>
                          ) : (
                            <Button
                              variant="danger-outline"
                              size="xs"
                              className="px-1.5"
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
                  <td colSpan={6} className="py-12 text-center">
                    <div className="mx-auto mb-2.5 flex h-11 w-11 items-center justify-center rounded-xl bg-[#eef4f8] text-[#5d7487]">
                      <Database className="h-5 w-5" />
                    </div>
                    <div className="text-[13px] font-medium text-[#2a455a]">
                      {sourceList.length
                        ? '未找到匹配的数据源'
                        : '尚未配置任何数据源'}
                    </div>
                    <div className="mt-1 text-xs text-[#647b8f]">
                      {sourceList.length
                        ? '可切换角色筛选、清空搜索关键词，或点击右上角新增数据源。'
                        : driverList.length
                          ? '平台已准备就绪，点击下方按钮即可快速创建并测试数据库连接。'
                          : '当前尚无可用 JDBC 驱动，请先前往「驱动管理」安装驱动后再配置数据源。'}
                    </div>
                    <div className="mt-3.5 flex items-center justify-center gap-2">
                      {sourceList.length ? (
                        <Button
                          variant="outline"
                          size="sm"
                          onClick={() => {
                            setRoleFilter('all');
                            setSearchKeyword('');
                          }}
                        >
                          清空筛选条件
                        </Button>
                      ) : driverList.length ? (
                        <Button
                          variant="primary"
                          size="sm"
                          onClick={() => openEditorModal(null)}
                        >
                          <Plus className="h-3.5 w-3.5" />
                          <span>新增第一个数据源</span>
                        </Button>
                      ) : (
                        <Button
                          variant="primary"
                          size="sm"
                          onClick={() => goToPage('drivers')}
                        >
                          <span>前往驱动管理</span>
                          <ArrowRight className="h-3.5 w-3.5" />
                        </Button>
                      )}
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
            <span>
              提示：配置好 Oracle 源库与 GaussDB 目标库后，可在「项目与微服务」中完成双库绑定。
            </span>
            <button
              type="button"
              onClick={() => goToPage('repos')}
              className="ui-btn inline-flex items-center gap-1 border-0 bg-transparent p-0 font-medium text-[#006e68] hover:text-[#00524d] hover:underline cursor-pointer"
            >
              <span>前往项目与微服务</span>
              <ArrowRight className="h-3.5 w-3.5" />
            </button>
          </div>
        ) : null}
      </div>

      {/* 弹窗 1：新增 / 编辑 / 复制数据源（620px 规范化弹窗） */}
      <ModalDialog
        open={editorOpen}
        onClose={closeEditorModal}
        title={editorTitle}
        titleIcon={
          <span className="flex h-6 w-6 items-center justify-center rounded-md bg-[#e6f7f5] text-[#006e68]">
            <Database className="h-3.5 w-3.5" />
          </span>
        }
        size="md"
        className="w-[min(620px,94vw)]"
        fullscreenable={false}
        closable={!editorSubmitting && !draftTesting}
        error={editorTopError}
        footer={
          <div className="flex w-full flex-wrap items-center justify-between gap-2">
            <Button
              variant="outline"
              size="sm"
              loading={draftTesting}
              disabled={editorSubmitting || draftTesting}
              className="border-[#b7ddd8] bg-[#eefaf8] text-[#005e59] hover:bg-[#ddf4f0] hover:border-[#8cc8bf] hover:text-[#004f4b]"
              onClick={handleDraftTest}
            >
              {!draftTesting ? <PlugZap className="h-3.5 w-3.5" /> : null}
              <span>{draftTesting ? '测试中…' : '测试连接'}</span>
            </Button>

            <div className="flex items-center gap-2">
              <Button
                variant="outline"
                size="sm"
                disabled={editorSubmitting || draftTesting}
                onClick={closeEditorModal}
              >
                取消
              </Button>
              <Button
                variant="primary"
                size="sm"
                loading={editorSubmitting}
                disabled={editorSubmitting || draftTesting}
                onClick={handleEditorSubmit}
              >
                {!editorSubmitting ? <Save className="h-3.5 w-3.5" /> : null}
                <span>
                  {editorSubmitting
                    ? '保存中…'
                    : editorMode === 'edit'
                      ? '保存修改'
                      : '保存数据源'}
                </span>
              </Button>
            </div>
          </div>
        }
      >
        <div className="space-y-5">
          {/* 分组 1：基础信息与连接 */}
          <div className="space-y-3.5">
            <div className="flex items-center justify-between">
              <span className="text-xs font-semibold text-[#52687c]">
                1. 基础信息与连接
              </span>
              <span className="text-[11px] text-[#748b9e]">
                带 <span className="text-[#dc2626]">*</span> 为必填项
              </span>
            </div>

            <div className="grid grid-cols-1 sm:grid-cols-2 gap-3.5">
              <FormField
                label="数据源名称"
                htmlFor="sname"
                required
                error={fieldErrors.name}
              >
                <Input
                  ref={nameInputRef}
                  id="sname"
                  value={fName}
                  error={Boolean(fieldErrors.name)}
                  disabled={editorSubmitting || draftTesting}
                  onChange={(e) => {
                    setFName(e.target.value);
                    if (fieldErrors.name) {
                      setFieldErrors((prev) => ({ ...prev, name: '' }));
                    }
                  }}
                  placeholder="例如 Oracle-SIT-账务主库"
                  allowClear
                />
              </FormField>

              <FormField label="迁移角色">
                <div id="srole">
                  <Segmented
                    aria-label="迁移角色"
                    value={fRole}
                    disabled={editorSubmitting || draftTesting}
                    onChange={handleRoleChangeInEditor}
                    fullWidth
                    options={ROLE_OPTIONS}
                  />
                </div>
              </FormField>

              <div className="sm:col-span-2 space-y-1.5">
                <div className="flex items-center justify-between gap-2">
                  <label
                    htmlFor="sdriver"
                    className="m-0 flex items-center gap-1 text-xs font-medium text-[#3b556a]"
                  >
                    <span className="text-[#dc2626]">*</span>
                    <span>JDBC 驱动</span>
                  </label>
                  {onNavigate ? (
                    <button
                      type="button"
                      disabled={editorSubmitting || draftTesting}
                      onClick={() => goToPage('drivers')}
                      className="ui-btn border-0 bg-transparent p-0 text-xs font-medium text-[#006e68] hover:underline cursor-pointer disabled:opacity-50"
                    >
                      驱动未列出？去上传 →
                    </button>
                  ) : null}
                </div>
                <Select
                  id="sdriver"
                  value={fDriver}
                  disabled={editorSubmitting || draftTesting}
                  onChange={handleDriverChangeInEditor}
                  options={driverOptions}
                  searchable
                  allowClear
                  placeholder="请选择 JDBC 驱动"
                  className={
                    fieldErrors.driver
                      ? 'border-[#dc2626] bg-[#fff8f8]'
                      : undefined
                  }
                />
                {driverAutoHint ? (
                  <p className="m-0 flex items-center gap-1 text-xs text-[#0f766e]">
                    <Sparkles className="h-3.5 w-3.5 shrink-0" />
                    <span>{driverAutoHint}</span>
                  </p>
                ) : null}
                {fieldErrors.driver ? (
                  <p className="m-0 text-xs text-[#dc2626] leading-snug">
                    {fieldErrors.driver}
                  </p>
                ) : null}
              </div>

              <FormField
                label="JDBC URL"
                htmlFor="surl"
                required
                error={fieldErrors.url}
                className="sm:col-span-2"
              >
                <Input
                  id="surl"
                  mono
                  allowClear
                  value={fUrl}
                  error={Boolean(fieldErrors.url)}
                  disabled={editorSubmitting || draftTesting}
                  className={urlFlashed ? 'url-field-flash' : undefined}
                  onChange={(e) => {
                    setFUrl(e.target.value);
                    invalidateDraftTest();
                    if (fieldErrors.url) {
                      setFieldErrors((prev) => ({ ...prev, url: '' }));
                    }
                  }}
                  placeholder="jdbc:oracle:thin:@//host:1521/service 或 jdbc:opengauss://host:26000/db"
                />
              </FormField>
            </div>

            {/* 多数据库双向 JDBC 连接串生成器 */}
            <div className="rounded-[8px] border border-[#d6e2ec] bg-[#fafcfd] overflow-hidden">
              <button
                type="button"
                disabled={editorSubmitting || draftTesting}
                aria-expanded={builderOpen}
                onClick={handleToggleBuilder}
                className="ui-btn flex w-full items-center justify-between gap-2 border-0 bg-transparent px-3.5 py-2.5 text-left text-xs font-semibold text-[#1d3f57] hover:bg-[#eef4f8] transition-colors cursor-pointer disabled:opacity-60"
              >
                <span className="flex items-center gap-2 min-w-0">
                  <ChevronRight
                    className={`h-3.5 w-3.5 shrink-0 text-[#5d7487] transition-transform duration-150 ${
                      builderOpen ? 'rotate-90' : ''
                    }`}
                  />
                  <span>可视化生成 / 解析 JDBC 连接串</span>
                  <span className="rounded-full border border-[#bce8e2] bg-[#e6f7f5] px-2 py-0.5 text-[11px] font-medium text-[#0f766e]">
                    {DIALECT_META[builderDialect]?.label || 'Oracle'}
                  </span>
                </span>
                <span className="text-[11px] font-normal text-[#647b8f] shrink-0">
                  支持双向解析
                </span>
              </button>

              {builderOpen ? (
                <div className="border-t border-[#e5edf3] bg-white px-3.5 py-3 space-y-3">
                  {builderUnparsedNote ? (
                    <div className="rounded-md border border-[#f4dca0] bg-[#fffbeb] px-2.5 py-1.5 text-[11px] text-[#925808] leading-relaxed">
                      {builderUnparsedNote}
                    </div>
                  ) : null}

                  <div className="flex flex-wrap items-center gap-1.5">
                    <span className="text-[11px] text-[#647b8f] mr-0.5">
                      模板：
                    </span>
                    {Object.entries(DIALECT_META).map(([key, meta]) => {
                      const active = builderDialect === key;
                      return (
                        <button
                          key={key}
                          type="button"
                          disabled={editorSubmitting || draftTesting}
                          onClick={() => handleDialectPick(key)}
                          className={`ui-btn rounded-full border px-2.5 py-0.5 text-[11px] font-medium transition-colors cursor-pointer disabled:opacity-60 ${
                            active
                              ? 'border-[#006e68] bg-[#e6f7f5] text-[#005e59]'
                              : 'border-[#d6e2ec] bg-[#f4f8fb] text-[#455e72] hover:border-[#9fb4c7]'
                          }`}
                        >
                          {meta.label}
                        </button>
                      );
                    })}
                  </div>

                  <div className="grid grid-cols-1 sm:grid-cols-2 gap-3">
                    <FormField label="主机地址" htmlFor="odbhost">
                      <Input
                        id="odbhost"
                        size="sm"
                        mono
                        allowClear
                        disabled={editorSubmitting || draftTesting}
                        value={bHost}
                        onChange={(e) => {
                          setBHost(e.target.value);
                          if (builderErr) setBuilderErr('');
                        }}
                        placeholder="例如 10.20.1.18 或 [::1]"
                      />
                    </FormField>

                    <FormField label="端口" htmlFor="odbport">
                      <Input
                        id="odbport"
                        size="sm"
                        mono
                        disabled={editorSubmitting || draftTesting}
                        value={bPort}
                        onChange={(e) => {
                          setBPort(e.target.value);
                          if (builderErr) setBuilderErr('');
                        }}
                        placeholder={
                          DIALECT_META[builderDialect]?.defaultPort || '1521'
                        }
                      />
                    </FormField>

                    <FormField
                      label={
                        builderDialect === 'oracle' ? '服务名或 SID' : '数据库名'
                      }
                      htmlFor="odbname"
                    >
                      <Input
                        id="odbname"
                        size="sm"
                        mono
                        allowClear
                        disabled={editorSubmitting || draftTesting}
                        value={bDb}
                        onChange={(e) => {
                          setBDb(e.target.value);
                          if (builderErr) setBuilderErr('');
                        }}
                        placeholder={
                          builderDialect === 'oracle'
                            ? '例如 ORCLPDB1 或 ORCL'
                            : '例如 acct_db'
                        }
                      />
                    </FormField>

                    {builderDialect === 'oracle' ? (
                      <FormField label="Oracle 连接方式">
                        <div id="odbmode">
                          <Segmented
                            size="sm"
                            aria-label="Oracle 连接方式"
                            disabled={editorSubmitting || draftTesting}
                            value={bOracleMode}
                            onChange={setBOracleMode}
                            fullWidth
                            options={ORACLE_MODE_OPTIONS}
                          />
                        </div>
                      </FormField>
                    ) : null}
                  </div>

                  {bSuffix && bSuffixDialect === builderDialect ? (
                    <div className="rounded-md border border-[#d6e8e4] bg-[#f4fbfa] px-2.5 py-1.5 text-[11px] text-[#256f62] break-all">
                      生成时将保留原连接参数：
                      <code className="mon-mono">{bSuffix}</code>
                    </div>
                  ) : null}

                  {builderErr ? (
                    <div className="rounded-md border border-[#f5c2bf] bg-[#fef2f2] px-2.5 py-1.5 text-xs text-[#b91c1c]">
                      {builderErr}
                    </div>
                  ) : null}

                  <div className="flex flex-wrap items-center justify-between gap-2">
                    <Button
                      variant="outline"
                      size="xs"
                      disabled={editorSubmitting || draftTesting}
                      className="border-[#b7ddd8] bg-[#eefaf8] text-[#005e59] hover:bg-[#ddf4f0]"
                      onClick={handleApplyBuilderUrl}
                    >
                      <Wand2 className="h-3.5 w-3.5" />
                      <span>生成并填入 JDBC URL</span>
                    </Button>
                    {builderApplied ? (
                      <span className="inline-flex items-center gap-1 text-xs font-medium text-[#0b6b5c]">
                        <Check className="h-3.5 w-3.5" />
                        <span>已更新到上方连接串</span>
                      </span>
                    ) : null}
                  </div>
                </div>
              ) : null}
            </div>
          </div>

          <hr className="border-t border-[#edf2f6]" />

          {/* 分组 2：认证与会话设置 */}
          <div className="space-y-3.5">
            <div className="text-xs font-semibold text-[#52687c]">
              2. 认证与会话设置
            </div>

            <div className="grid grid-cols-1 sm:grid-cols-2 gap-3.5">
              <FormField label="数据库用户" htmlFor="suser">
                <Input
                  id="suser"
                  mono
                  allowClear
                  value={fUser}
                  disabled={editorSubmitting || draftTesting}
                  onChange={(e) => {
                    setFUser(e.target.value);
                    invalidateDraftTest();
                  }}
                  placeholder="例如 app_user"
                />
              </FormField>

              <div className="space-y-1.5">
                <div className="flex items-center justify-between gap-1.5">
                  <label
                    htmlFor="spass"
                    className="m-0 text-xs font-medium text-[#3b556a]"
                  >
                    数据库密码
                  </label>
                  {editorMode === 'edit' ? (
                    <span className="rounded-full border border-[#bce8e2] bg-[#e6f7f5] px-2 py-0.5 text-[11px] font-medium text-[#0f766e] leading-none">
                      已加密存储
                    </span>
                  ) : null}
                </div>
                <PasswordInput
                  id="spass"
                  value={fPassword}
                  disabled={editorSubmitting || draftTesting}
                  onChange={(e) => {
                    setFPassword(e.target.value);
                    invalidateDraftTest();
                  }}
                  placeholder={
                    editorMode === 'edit'
                      ? '留空保留原密码，输入新密码将覆盖'
                      : editorMode === 'clone'
                        ? '出于安全考虑请重新输入密码'
                        : '请输入数据库密码（可选）'
                  }
                />
              </div>

              <FormField
                label="默认 Schema（可选）"
                htmlFor="sschema"
                error={fieldErrors.schema}
                hint="填写普通名称，不加引号。SQL 中已显式带 Schema 前缀的表名仍按原 SQL 执行。"
                className="sm:col-span-2"
              >
                <Input
                  id="sschema"
                  mono
                  maxLength={128}
                  allowClear
                  value={fSchema}
                  error={Boolean(fieldErrors.schema)}
                  disabled={editorSubmitting || draftTesting}
                  onChange={(e) => {
                    setFSchema(e.target.value);
                    invalidateDraftTest();
                    if (fieldErrors.schema) {
                      setFieldErrors((prev) => ({ ...prev, schema: '' }));
                    }
                  }}
                  placeholder="留空则使用数据库默认值"
                />
              </FormField>
            </div>
          </div>

          {/* 弹窗内嵌：保存前测试连接反馈条 */}
          {draftTestResult ? (
            <div ref={draftBannerRef}>
              {draftTestResult.state === 'testing' ? (
                <div className="flex items-center gap-2 rounded-[8px] border border-[#cde0db] bg-[#f4fbfa] px-3.5 py-2.5 text-xs text-[#0f5c57]">
                  <Loader2 className="h-3.5 w-3.5 animate-spin shrink-0" />
                  <span>正在使用当前表单配置建立测试连接…</span>
                </div>
              ) : draftTestResult.state === 'ok' ? (
                <div className="rounded-[8px] border border-[#b7e6da] bg-[#ecfdf8] px-3.5 py-2.5 text-xs text-[#0b6b5c]">
                  <div className="flex items-center gap-1.5 font-semibold">
                    <CheckCircle2 className="h-4 w-4 shrink-0" />
                    <span>
                      连接测试通过 · {draftTestResult.product}{' '}
                      {draftTestResult.version}（耗时 {draftTestResult.latencyMs}ms）
                    </span>
                  </div>
                  <div className="mt-1 pl-5 text-[#256f62]">
                    {fSchema.trim()
                      ? `默认 Schema「${fSchema.trim()}」校验通过，可以直接保存。`
                      : '使用数据库默认 Schema，可以直接保存。'}
                  </div>
                </div>
              ) : (
                <div className="rounded-[8px] border border-[#f5c6c4] bg-[#fef2f2] px-3.5 py-2.5 text-xs text-[#b91c1c]">
                  <div className="flex items-center gap-1.5 font-semibold">
                    <AlertCircle className="h-4 w-4 shrink-0" />
                    <span>连接失败（耗时 {draftTestResult.latencyMs}ms）</span>
                  </div>
                  <div className="mon-mono mt-1 pl-5 break-all text-[#991b1b]">
                    {draftTestResult.error}
                  </div>
                  <div className="mt-1 pl-5 text-[#7f1d1d]">
                    建议：{buildTroubleshootingHints(draftTestResult.error)[0]}
                  </div>
                </div>
              )}
            </div>
          ) : null}
        </div>
      </ModalDialog>

      {/* 弹窗 2：数据源详情与引用关系（580px） */}
      <ModalDialog
        open={Boolean(detailSource)}
        onClose={() => setDetailSourceId('')}
        title="数据源详情与引用关系"
        titleIcon={
          <span className="flex h-6 w-6 items-center justify-center rounded-md bg-[#e6f7f5] text-[#006e68]">
            <Eye className="h-3.5 w-3.5" />
          </span>
        }
        size="md"
        className="w-[min(580px,94vw)]"
        fullscreenable={false}
        footer={
          detailSource ? (
            <div className="flex w-full items-center justify-between gap-2">
              <Button
                variant="outline"
                size="sm"
                onClick={() => {
                  const target = detailSource;
                  setDetailSourceId('');
                  openEditorModal(target);
                }}
              >
                <Pencil className="h-3.5 w-3.5" />
                <span>编辑配置</span>
              </Button>
              <Button
                variant="outline"
                size="sm"
                onClick={() => setDetailSourceId('')}
              >
                关闭
              </Button>
            </div>
          ) : null
        }
      >
        {detailSource ? (
          (() => {
            const drv = driverMap.get(detailSource.driver);
            const refs = reposBySource.get(detailSource.id) || [];
            const status = testStatuses[detailSource.id];
            const pool = poolMap[detailSource.id];
            const testing = testingIds.has(detailSource.id);
            const evicting = evictingPoolId === detailSource.id;

            return (
              <div className="space-y-4">
                {/* 头部概览 */}
                <div className="flex items-center gap-3 rounded-[8px] border border-[#e2ebf1] bg-[#f8fbfd] p-3.5">
                  {renderRoleIcon(detailSource.role)}
                  <div className="min-w-0 flex-1">
                    <div className="flex flex-wrap items-center gap-2">
                      <span className="text-sm font-semibold text-[#132a3e] break-all">
                        {detailSource.name}
                      </span>
                      {renderRoleBadge(detailSource.role)}
                    </div>
                    <div className="mt-0.5 text-xs text-[#647b8f]">
                      ID: <code className="mon-mono">{detailSource.id}</code>
                    </div>
                  </div>
                  <Button
                    variant="outline"
                    size="xs"
                    loading={testing}
                    className="border-[#b7ddd8] bg-[#eefaf8] text-[#005e59] hover:bg-[#ddf4f0]"
                    onClick={() => handleRowTest(detailSource)}
                  >
                    {!testing ? <PlugZap className="h-3.5 w-3.5" /> : null}
                    <span>{testing ? '测试中…' : '立即测试'}</span>
                  </Button>
                </div>

                {/* JDBC URL */}
                <div className="rounded-[8px] border border-[#e5edf3] p-3 space-y-2 text-xs">
                  <div className="flex items-center justify-between gap-2">
                    <span className="font-semibold text-[#52687c]">
                      JDBC 连接串
                    </span>
                    <button
                      type="button"
                      onClick={() => handleCopyUrl(detailSource)}
                      className="ui-btn border-0 bg-transparent p-0 text-xs font-medium text-[#006e68] hover:underline cursor-pointer"
                    >
                      {copiedId === detailSource.id ? '✓ 已复制' : '复制 URL'}
                    </button>
                  </div>
                  <div className="mon-mono break-all rounded bg-[#f4f8fa] px-2.5 py-1.5 text-[#1e3a4f]">
                    {detailSource.url}
                  </div>
                </div>

                {/* 驱动与账号信息 */}
                <div className="grid grid-cols-1 sm:grid-cols-2 gap-2.5 text-xs">
                  <div className="rounded-[8px] border border-[#e5edf3] p-3">
                    <div className="text-[#647b8f]">绑定驱动</div>
                    <div className="mt-1 font-medium text-[#132a3e] break-all">
                      {drv?.name || '未知驱动'}
                    </div>
                    {drv?.class ? (
                      <div className="mon-mono mt-0.5 text-[11px] text-[#647b8f] break-all">
                        {drv.class}
                      </div>
                    ) : null}
                  </div>
                  <div className="rounded-[8px] border border-[#e5edf3] p-3">
                    <div className="text-[#647b8f]">用户 / 默认 Schema</div>
                    <div className="mon-mono mt-1 font-medium text-[#132a3e]">
                      {detailSource.user || '—'}
                    </div>
                    <div className="mon-mono mt-0.5 text-[11px] text-[#647b8f]">
                      Schema: {detailSource.schema || '数据库默认'}
                    </div>
                  </div>
                </div>

                {/* 最近一次连通测试记录 */}
                {status ? (
                  status.state === 'ok' ? (
                    <div className="rounded-[8px] border border-[#b7e6da] bg-[#ecfdf8] px-3 py-2.5 text-xs text-[#0b6b5c]">
                      <div className="flex items-center justify-between gap-2 font-semibold">
                        <span>
                          ✓ 最近连通测试通过 · {status.product} {status.version}
                        </span>
                        <span className="mon-mono shrink-0">
                          {status.latencyMs}ms · {status.at}
                        </span>
                      </div>
                    </div>
                  ) : (
                    <div className="rounded-[8px] border border-[#f5c6c4] bg-[#fef2f2] px-3 py-2.5 text-xs text-[#b91c1c] space-y-1">
                      <div className="flex items-center justify-between gap-2 font-semibold">
                        <span>✕ 最近测试失败</span>
                        <button
                          type="button"
                          onClick={() => {
                            const id = detailSource.id;
                            setDetailSourceId('');
                            setDiagSourceId(id);
                          }}
                          className="ui-btn border-0 bg-transparent p-0 text-xs font-medium text-[#991b1b] underline cursor-pointer"
                        >
                          查看诊断建议
                        </button>
                      </div>
                      <div className="mon-mono break-all text-[#991b1b]">
                        {status.error}
                      </div>
                    </div>
                  )
                ) : null}

                {/* 运行连接池状态 */}
                <div className="rounded-[8px] border border-[#e5edf3] p-3 text-xs">
                  <div className="flex items-center justify-between gap-2">
                    <span className="font-semibold text-[#52687c]">
                      运行连接池状态
                    </span>
                    {pool?.initialized ? (
                      <Button
                        variant="danger-outline"
                        size="xs"
                        loading={evicting}
                        onClick={() => handleEvictPool(detailSource)}
                      >
                        {!evicting ? <Unplug className="h-3 w-3" /> : null}
                        <span>{evicting ? '释放中…' : '释放空闲池'}</span>
                      </Button>
                    ) : (
                      <span className="rounded-full bg-[#f1f5f9] px-2 py-0.5 text-[11px] text-[#647b8f]">
                        未激活 · 按需懒加载
                      </span>
                    )}
                  </div>
                  <div className="mon-mono mt-1.5 text-[#2b485e]">
                    {pool?.initialized
                      ? `活跃 ${pool.activeConnections || 0} · 空闲 ${pool.idleConnections || 0} · 已建 ${pool.totalConnections || 0} / 上限 ${pool.maxPoolSize || 0}`
                      : '当前未占用任何物理连接，首次执行 SQL 或测试连接时将自动按需建池。'}
                  </div>
                </div>

                {/* 关联微服务 */}
                <div className="rounded-[8px] border border-[#e5edf3] p-3 text-xs">
                  <div className="flex items-center justify-between gap-2 mb-2">
                    <span className="font-semibold text-[#52687c]">
                      关联微服务（{refs.length}）
                    </span>
                    {onNavigate ? (
                      <button
                        type="button"
                        onClick={() => goToPage('repos')}
                        className="ui-btn border-0 bg-transparent p-0 text-xs font-medium text-[#006e68] hover:underline cursor-pointer"
                      >
                        前往管理 →
                      </button>
                    ) : null}
                  </div>
                  {refs.length > 0 ? (
                    <div className="space-y-1.5">
                      {refs.map((r) => (
                        <div
                          key={r.id}
                          className="flex items-center justify-between gap-2 rounded-md border border-[#e8eff4] bg-[#f7fafc] px-2.5 py-1.5"
                        >
                          <div className="min-w-0 truncate">
                            <strong className="text-[#132a3e]">{r.name}</strong>
                            <span className="text-[#647b8f]">
                              {' '}
                              · {r.project}
                            </span>
                          </div>
                          {renderRepoRolePills(r.roles)}
                        </div>
                      ))}
                    </div>
                  ) : (
                    <div className="text-[#8095a6]">
                      当前没有任何微服务引用此数据源。
                    </div>
                  )}
                </div>

                {/* 关联 SQL 用例 */}
                {(() => {
                  const caseRefs = getCaseRefCount(detailSource);
                  return (
                    <div className="rounded-[8px] border border-[#e5edf3] p-3 text-xs">
                      <div className="flex items-center justify-between gap-2">
                        <span className="font-semibold text-[#52687c]">
                          关联 SQL 用例（{caseRefs}）
                        </span>
                        {onNavigate && caseRefs > 0 ? (
                          <button
                            type="button"
                            onClick={() => goToPage('cases')}
                            className="ui-btn border-0 bg-transparent p-0 text-xs font-medium text-[#006e68] hover:underline cursor-pointer"
                          >
                            前往 SQL 用例 →
                          </button>
                        ) : null}
                      </div>
                      <div className="mt-1.5 text-[#5d7487]">
                        {caseRefs > 0
                          ? `当前共有 ${caseRefs} 条 SQL 测试用例显式绑定了此数据源作为源库或目标库。`
                          : '当前没有任何 SQL 测试用例显式引用此数据源。'}
                      </div>
                    </div>
                  );
                })()}
              </div>
            );
          })()
        ) : null}
      </ModalDialog>

      {/* 弹窗 3：连接失败诊断弹窗（540px） */}
      <ModalDialog
        open={Boolean(diagSource)}
        onClose={() => setDiagSourceId('')}
        title="连接失败诊断"
        titleIcon={
          <span className="flex h-6 w-6 items-center justify-center rounded-md bg-[#feeceb] text-[#dc2626]">
            <AlertCircle className="h-3.5 w-3.5" />
          </span>
        }
        size="md"
        className="w-[min(540px,94vw)]"
        fullscreenable={false}
        footer={
          diagSource ? (
            <div className="flex w-full flex-wrap items-center justify-between gap-2">
              <Button
                variant="outline"
                size="sm"
                loading={testingIds.has(diagSource.id)}
                className="border-[#b7ddd8] bg-[#eefaf8] text-[#005e59] hover:bg-[#ddf4f0]"
                onClick={() => handleRowTest(diagSource)}
              >
                {!testingIds.has(diagSource.id) ? (
                  <PlugZap className="h-3.5 w-3.5" />
                ) : null}
                <span>重新测试</span>
              </Button>
              <div className="flex items-center gap-2">
                <Button
                  variant="outline"
                  size="sm"
                  onClick={() => setDiagSourceId('')}
                >
                  关闭
                </Button>
                <Button
                  variant="primary"
                  size="sm"
                  onClick={() => {
                    const target = diagSource;
                    setDiagSourceId('');
                    openEditorModal(target);
                  }}
                >
                  <Pencil className="h-3.5 w-3.5" />
                  <span>去编辑配置</span>
                </Button>
              </div>
            </div>
          ) : null
        }
      >
        {diagSource ? (
          (() => {
            const st = testStatuses[diagSource.id];
            const errText = st?.error || '未知连接错误';
            const hints = buildTroubleshootingHints(errText);

            return (
              <div className="space-y-4">
                <div className="rounded-[8px] border border-[#e5edf3] bg-[#f8fbfd] p-3 text-xs space-y-1">
                  <div className="flex flex-wrap items-center justify-between gap-2">
                    <strong className="text-sm text-[#132a3e]">
                      {diagSource.name}
                    </strong>
                    {st ? (
                      <span className="text-[#647b8f]">
                        测试于 {st.at} · 耗时 {st.latencyMs}ms
                      </span>
                    ) : null}
                  </div>
                  <div className="mon-mono break-all text-[#4b6478]">
                    {diagSource.url}
                  </div>
                </div>

                {st?.state === 'ok' ? (
                  <div className="rounded-[8px] border border-[#b7e6da] bg-[#ecfdf8] p-3.5 text-xs text-[#0b6b5c]">
                    <div className="font-semibold">
                      ✓ 重试连接已恢复正常！
                    </div>
                    <div className="mt-1">
                      {st.product} {st.version} · 响应耗时 {st.latencyMs}ms
                    </div>
                  </div>
                ) : (
                  <>
                    <div className="space-y-2">
                      <div className="flex items-center justify-between text-xs">
                        <span className="font-semibold text-[#991b1b]">
                          数据库返回异常
                        </span>
                        <button
                          type="button"
                          onClick={async () => {
                            const ok = await copyTextSafe(errText);
                            if (setNotice) {
                              setNotice(
                                ok
                                  ? '已复制完整错误信息'
                                  : '复制失败，请手动选中复制',
                                ok ? 'info' : 'warn',
                              );
                            }
                          }}
                          className="ui-btn border-0 bg-transparent p-0 text-xs font-medium text-[#006e68] hover:underline cursor-pointer"
                        >
                          复制错误信息
                        </button>
                      </div>
                      <pre className="mon-mono m-0 max-h-40 overflow-auto whitespace-pre-wrap break-all rounded-[8px] border border-[#f5c6c4] bg-[#fef2f2] p-3 text-xs text-[#991b1b]">
                        {errText}
                      </pre>
                    </div>

                    <div className="rounded-[8px] border border-[#e2ebf1] bg-[#fafcfd] p-3.5 text-xs space-y-1.5">
                      <div className="font-semibold text-[#132a3e]">
                        常见排查建议
                      </div>
                      <ul className="m-0 list-disc pl-4 space-y-1 text-[#455e72] leading-relaxed">
                        {hints.map((h, i) => (
                          <li key={i}>{h}</li>
                        ))}
                      </ul>
                    </div>
                  </>
                )}
              </div>
            );
          })()
        ) : null}
      </ModalDialog>

      {/* 弹窗 4：删除依赖拦截弹窗（520px，对标驱动管理页） */}
      <ModalDialog
        open={Boolean(
          blockedSource &&
            (blockedRepoRefs.length > 0 || blockedCaseRefCount > 0),
        )}
        onClose={() => setBlockedSourceId('')}
        title="无法删除：数据源正被引用"
        titleIcon={
          <span className="flex h-6 w-6 items-center justify-center rounded-md bg-[#fef3c7] text-[#b45309]">
            <AlertTriangle className="h-3.5 w-3.5" />
          </span>
        }
        size="md"
        className="w-[min(520px,94vw)]"
        fullscreenable={false}
        footer={
          <>
            <Button
              variant="outline"
              size="sm"
              onClick={() => setBlockedSourceId('')}
            >
              我知道了
            </Button>
            {onNavigate && blockedCaseRefCount > 0 ? (
              <Button
                variant={blockedRepoRefs.length > 0 ? 'outline' : 'primary'}
                size="sm"
                onClick={() => goToPage('cases')}
              >
                <span>前往 SQL 用例调整</span>
                <ArrowRight className="h-3.5 w-3.5" />
              </Button>
            ) : null}
            {onNavigate && blockedRepoRefs.length > 0 ? (
              <Button
                variant="primary"
                size="sm"
                onClick={() => goToPage('repos')}
              >
                <span>前往项目与微服务解绑</span>
                <ArrowRight className="h-3.5 w-3.5" />
              </Button>
            ) : null}
          </>
        }
      >
        {blockedSource ? (
          <div className="space-y-3.5">
            <p className="m-0 text-[13px] text-[#3b556a] leading-relaxed">
              数据源{' '}
              <strong className="text-[#132a3e]">
                「{blockedSource.name}」
              </strong>{' '}
              当前仍被以下关联资源引用，删除会导致对应的回归与对拍任务失败：
            </p>

            {blockedRepoRefs.length > 0 ? (
              <div className="space-y-1.5">
                <div className="text-xs font-semibold text-[#52687c]">
                  关联微服务（{blockedRepoRefs.length}）
                </div>
                <div className="space-y-1.5 max-h-56 overflow-y-auto">
                  {blockedRepoRefs.map((r) => (
                    <div
                      key={r.id}
                      className="flex items-center justify-between gap-2 rounded-[8px] border border-[#e5edf3] bg-[#f8fbfd] px-3 py-2 text-xs"
                    >
                      <div className="min-w-0 truncate">
                        <strong className="text-[#132a3e]">{r.name}</strong>
                        <span className="text-[#647b8f]"> · {r.project}</span>
                      </div>
                      {renderRepoRolePills(r.roles)}
                    </div>
                  ))}
                </div>
              </div>
            ) : null}

            {blockedCaseRefCount > 0 ? (
              <div className="rounded-[8px] border border-[#dce6ee] bg-[#f4f8fa] px-3 py-2.5 text-xs text-[#2d4c63]">
                共有 <strong>{blockedCaseRefCount} 条 SQL 用例</strong>{' '}
                将此数据源配置为源库或目标库，请先在「SQL 测试用例」中更换数据源或删除相关用例。
              </div>
            ) : null}

            <p className="m-0 text-xs text-[#647b8f]">
              请先解除上述绑定引用，再回来删除此数据源。
            </p>
          </div>
        ) : null}
      </ModalDialog>
    </>
  );
}
