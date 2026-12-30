import { isPlainJsonObject, parseExact } from './jsonExact';
import { isSelectSql } from './sqlHelpers';

export function casePayload(caseItem, fields, draft, commit = false) {
  const id = caseItem?.id || '';
  let params;
  try {
    params = parseExact(fields.paramsText);
    if (!isPlainJsonObject(params)) {
      throw new Error();
    }
  } catch {
    throw new Error(
      '绑定参数需填写 JSON 对象，例如 {"id":10}。无参数时填 {}。',
    );
  }
  const numericTolerance = (fields.numericTolerance || '').trim();
  if (
    numericTolerance &&
    !/^(?:\d+(?:\.\d+)?|\.\d+)(?:[eE][+-]?\d+)?$/.test(numericTolerance)
  ) {
    throw new Error('数值误差容忍度需填写非负数字，例如 0.0001');
  }
  if (draft && fields.baseVersion && caseItem.updatedAt !== fields.baseVersion) {
    throw new Error('用例已被其他操作更新，请复制当前编辑内容并放弃草稿，核对最新参数后重试');
  }
  const unchanged = Boolean(id && !draft);
  const saved = { ...caseItem };
  delete saved.lastRun;
  return {
    ...saved,
    id,
    expectedVersion: fields.baseVersion,
    name: fields.name.trim(),
    source: fields.source,
    target: fields.target,
    oldScript: fields.oldScript,
    newScript: fields.newScript,
    params,
    keys: (fields.keys || '').trim(),
    oldVerify: fields.oldVerify,
    newVerify: fields.newVerify,
    strictColumnNames: Boolean(fields.strictColumnNames),
    emptyStringAsNull: Boolean(fields.emptyStringAsNull),
    ignoreMidnightTime: Boolean(fields.ignoreMidnightTime),
    ignoreColumns: (fields.ignoreColumns || '').trim(),
    numericTolerance,
    commit,
    status: unchanged ? caseItem.status : '人工填写',
    pending: unchanged ? Boolean(caseItem.pending) : false,
    origin: unchanged ? caseItem.origin : '人工填写',
  };
}

export function mapperName(item) {
  const file = item.path?.split(/[\\/]/).pop();
  return file || item.name?.match(/([^.\/]+Mapper)\./)?.[1] || '手工用例';
}

export function previewCase(item, mode, sources) {
  if (['已忽略', '原 SQL 异常', '业务未使用', '已确认通过'].includes(item.review))
    return item.review;
  if (!item.oldScript?.trim() || !item.newScript?.trim()) return '缺少一侧 SQL';
  if (!item.source || !item.target || item.source === item.target ||
      ![item.source, item.target].every(id => sources.some(s => s.id === id)))
    return '请检查双库绑定';
  if (mode === 'read' && (!isSelectSql(item.oldScript) || !isSelectSql(item.newScript)))
    return '仅查询模式下写入或未知类型将跳过';
  return item.pending || item.status?.startsWith('历史参数') ? '参数待验证，验证失败将跳过' : '';
}

export function locateSqlError(run, fields) {
  const error = run?.error || '';
  const side = /迁移后 SQL 执行失败|GaussDB/i.test(run?.status) ? 'newScript'
    : /原 SQL 执行失败|Oracle/i.test(run?.status) ? 'oldScript' : null;
  if (!side) return null;
  const sql = fields[side] || '';
  const column = error.match(/column\s+"([^"]+)"\s+does not exist|ORA-00904:\s*"([^"]+)"/i);
  const token = column?.[1] || column?.[2];
  if (token) {
    const matches = [...sql.matchAll(/[\w$#]+/g)].filter(m => m[0].toLowerCase() === token.toLowerCase());
    if (matches.length === 1) return { side, start: matches[0].index, length: token.length };
  }
  const position = Number(error.match(/(?:Position|位置)\s*[:：]\s*(\d+)/i)?.[1]);
  if (position > 0 && position <= sql.length && sql === run[side === 'oldScript' ? 'old' : 'new'])
    return { side, start: position - 1, length: 1 };
  return null;
}
