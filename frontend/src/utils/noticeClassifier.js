/**
 * 轻重分层双轨全局通知语义推导器（参考 billDraftSimulator 方案 C）：
 * - 自动识别四色语义（success / info / warn / error），兼容既有 setNotice / pushToast 调用；
 * - 轻操作反馈（短单行 success / info）自动归为紧凑毛玻璃胶囊（pill）；
 * - 警告、报错、长回执、多行内容或含数据库/HTTP 错误码的消息自动升格为结构化通知卡（card），
 *   附带语义标题行、4px 左侧色条与一键复制能力。
 */

export const NOTICE_TONES = Object.freeze({
  SUCCESS: 'success',
  INFO: 'info',
  WARN: 'warn',
  ERROR: 'error',
});

export const NOTICE_VARIANTS = Object.freeze({
  PILL: 'pill',
  CARD: 'card',
});

const ERROR_PATTERN =
  /失败|错误|异常|拒绝|无法|不能|无效|未配置|超时|冲突|阻断|驳回|不允许|不存在|不合法|HTTP\s*[45]\d\d|\bORA-\d{4,5}\b|\bGAUSS-\d{4,5}\b|SQLState/i;

const WARN_PATTERN =
  /警告|告警|提醒|注意|受限|未保存|尚未|未找到|未发现|暂停|取消任务|安全停止|风险|降级|切勿|请先保存|请核对/;

const EXPLICIT_SUCCESS_COMPLETION_PATTERN =
  /已保存|已设置|已开启|已关闭|已启用|已禁用|已停用|已创建|已更新|已删除|已提交|已发送|已复制|已恢复|已切换|已绑定|已清空|已重置|已生成|已触发|已撤销|已确认|已导入|已导出|已清理|已刷新|已安装|已加载|已勾选|已开始下载|通过|成功|已完成/;

const DB_OR_HTTP_CODE_PATTERN =
  /\b(ORA-\d{4,5}|GAUSS-\d{4,5}|HTTP\s*[45]\d\d)\b|\bSQLState\s*[:=]?\s*(?=[0-9A-Z]*\d)([0-9A-Z]{5})\b/i;

function stripZeroFailureCounts(text) {
  return text
    .replace(/(^|[^\d])0\s*[条个项]?\s*失败/g, '$1')
    .replace(/失败\s*[:：]?\s*0\b/g, '');
}

const PILL_MAX_LENGTH = 44;

const DEFAULT_TITLES = Object.freeze({
  [NOTICE_TONES.SUCCESS]: '操作完成',
  [NOTICE_TONES.INFO]: '系统通知',
  [NOTICE_TONES.WARN]: '状态提醒',
  [NOTICE_TONES.ERROR]: '操作失败',
});

export function normalizeNoticeTone(rawTone, message = '') {
  if (rawTone === true) return NOTICE_TONES.ERROR;
  const explicit = String(rawTone ?? '').trim().toLowerCase();
  if (explicit === 'warning') return NOTICE_TONES.WARN;
  if (
    explicit === NOTICE_TONES.SUCCESS ||
    explicit === NOTICE_TONES.INFO ||
    explicit === NOTICE_TONES.WARN ||
    explicit === NOTICE_TONES.ERROR
  ) {
    return explicit;
  }

  const text = String(message ?? '').trim();
  const errorCheckText = stripZeroFailureCounts(text);
  if (ERROR_PATTERN.test(errorCheckText)) return NOTICE_TONES.ERROR;
  if (WARN_PATTERN.test(text)) return NOTICE_TONES.WARN;
  if (EXPLICIT_SUCCESS_COMPLETION_PATTERN.test(text)) return NOTICE_TONES.SUCCESS;
  return NOTICE_TONES.INFO;
}

export function extractErrorCodeFromMessage(message = '') {
  const match = String(message ?? '').match(DB_OR_HTTP_CODE_PATTERN);
  if (!match) return '';
  if (match[1]) {
    return match[1]
      .toUpperCase()
      .replace(/^HTTP\s*/i, 'HTTP ')
      .replace(/\s+/g, ' ');
  }
  if (match[2]) return `SQLState ${match[2].toUpperCase()}`;
  return '';
}

export function inferNoticeMeta(rawMessage, options = {}) {
  const message = String(rawMessage ?? '').trim();
  const tone = normalizeNoticeTone(options?.tone, message);
  const explicitVariant = String(options?.variant ?? '').trim().toLowerCase();
  const explicitTitle = String(options?.title ?? '').trim();
  const errorCode = extractErrorCodeFromMessage(message);

  let variant;
  if (
    explicitVariant === NOTICE_VARIANTS.PILL ||
    explicitVariant === NOTICE_VARIANTS.CARD
  ) {
    variant = explicitVariant;
  } else {
    const isImportantTone =
      tone === NOTICE_TONES.ERROR || tone === NOTICE_TONES.WARN;
    const isRichContent =
      Boolean(explicitTitle) ||
      options?.sticky === true ||
      message.length > PILL_MAX_LENGTH ||
      message.includes('\n') ||
      Boolean(errorCode);
    variant =
      isImportantTone || isRichContent
        ? NOTICE_VARIANTS.CARD
        : NOTICE_VARIANTS.PILL;
  }

  let title = explicitTitle;
  if (!title && variant === NOTICE_VARIANTS.CARD) {
    const baseTitle = DEFAULT_TITLES[tone] ?? DEFAULT_TITLES[NOTICE_TONES.INFO];
    title = errorCode ? `${baseTitle} · ${errorCode}` : baseTitle;
  }

  let durationMs;
  if (options?.sticky === true) {
    durationMs = 0;
  } else if (
    typeof options?.durationMs === 'number' &&
    Number.isFinite(options.durationMs) &&
    options.durationMs >= 0
  ) {
    durationMs = options.durationMs;
  } else if (variant === NOTICE_VARIANTS.PILL) {
    durationMs = tone === NOTICE_TONES.SUCCESS ? 3200 : 3800;
  } else if (tone === NOTICE_TONES.ERROR) {
    durationMs = 8500;
  } else if (tone === NOTICE_TONES.WARN) {
    durationMs = 5600;
  } else {
    durationMs = 4600;
  }

  return {
    message,
    tone,
    variant,
    title,
    durationMs,
  };
}

function noticeRetentionPriority(item) {
  if (!item) return 0;
  if (item.durationMs === 0) return 5; // sticky 常驻通知最高优先级
  if (item.tone === NOTICE_TONES.ERROR) return 4;
  if (item.tone === NOTICE_TONES.WARN) return 3;
  if (item.variant === NOTICE_VARIANTS.CARD) return 2;
  return 1;
}

/**
 * 通知队列入队与优先级保护裁剪：
 * - 同文案同语义（或同 key）去重并顶置刷新倒计时；
 * - 超出上限（默认 3 条）时优先淘汰最旧的最低优先级项（轻胶囊优先让位给报错/常驻/告警卡片），
 *   避免连续轻操作无声挤掉用户尚未阅读的报错或常驻提醒。
 */
export function enqueueNotice(prevList, nextItem, maxVisible = 3) {
  const list = Array.isArray(prevList) ? prevList : [];
  const existingIndex = list.findIndex((item) => {
    if (nextItem.key) {
      return item.key === nextItem.key;
    }
    return item.message === nextItem.message && item.tone === nextItem.tone;
  });

  let merged;
  if (existingIndex >= 0) {
    const existing = list[existingIndex];
    const refreshed = {
      ...existing,
      ...nextItem,
      id: existing.id,
      key: nextItem.key || existing.key || '',
      createdAt: existing.createdAt,
      updatedAt: nextItem.updatedAt,
    };
    merged = [refreshed, ...list.filter((_, idx) => idx !== existingIndex)];
  } else {
    merged = [nextItem, ...list];
  }

  if (merged.length <= maxVisible) {
    return merged;
  }

  const result = [...merged];
  while (result.length > maxVisible) {
    // 从尾部（最旧）起找最低优先级项淘汰；同时保护常驻（sticky）通知不被非常驻低优先级通知挤掉
    let evictIdx = result.length - 1;
    let lowestPriority = noticeRetentionPriority(result[evictIdx]);
    for (let i = result.length - 2; i >= 1; i -= 1) {
      const p = noticeRetentionPriority(result[i]);
      if (p < lowestPriority) {
        lowestPriority = p;
        evictIdx = i;
      }
    }
    if (
      result[evictIdx]?.durationMs === 0 &&
      result[0]?.durationMs !== 0
    ) {
      evictIdx = 0;
    }
    result.splice(evictIdx, 1);
  }
  return result;
}
