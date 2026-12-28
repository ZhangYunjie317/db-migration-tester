import test from 'node:test';
import assert from 'node:assert/strict';
import {
  buildClientAlignment,
  buildTasksSnapshotKey,
  canonicalizeNumericString,
  cellsEqualForCompare,
  getBadgeVariant,
  hasColumnMetaWarning,
  isBuiltinDriver,
  joinMetaParts,
  normalizeCellForCompare,
  normalizeStoredHeaders,
  parseHeadersSafely,
  validateApiCaseInput,
} from '../src/utils/uiHelpers.js';

test('getBadgeVariant 正确映射已开启及状态徽章语义', () => {
  assert.equal(getBadgeVariant('空结果一致'), 'pass');
  assert.equal(getBadgeVariant('已确认通过'), 'pass');
  assert.equal(getBadgeVariant('待 DevAgent 补充'), 'warning');
  assert.equal(getBadgeVariant('已开启'), 'pass');
  assert.equal(getBadgeVariant('执行通过'), 'pass');
  assert.equal(getBadgeVariant('响应一致'), 'pass');
  assert.equal(getBadgeVariant('已完成'), 'pass');
  assert.equal(getBadgeVariant('已就绪'), 'pass');
  assert.equal(getBadgeVariant('未完成'), 'warning');
  assert.equal(getBadgeVariant('未就绪'), 'warning');
  assert.equal(getBadgeVariant('已停止'), 'warning');
  assert.equal(getBadgeVariant('已关闭'), '');
  assert.equal(getBadgeVariant('数据差异'), 'warning');
  assert.equal(getBadgeVariant('测试失败'), 'fail');
  assert.equal(getBadgeVariant('运行中'), 'running');
  assert.equal(getBadgeVariant('排队中'), 'queued');
  assert.equal(getBadgeVariant('取消中'), 'warning');
  assert.equal(getBadgeVariant('已中止'), 'warning');
  assert.equal(getBadgeVariant(null), '');
});

test('isBuiltinDriver 识别内置驱动（builtin:classpath 或 builtin- 前缀）', () => {
  assert.equal(
    isBuiltinDriver({ id: 'builtin-oracle-ojdbc8', file: 'builtin:classpath' }),
    true,
  );
  assert.equal(isBuiltinDriver({ id: 'builtin-custom', file: '' }), true);
  assert.equal(
    isBuiltinDriver({ id: 'drv-1', file: 'builtin:classpath' }),
    true,
  );
  assert.equal(isBuiltinDriver({ id: 'drv-2', file: 'custom.jar' }), false);
  assert.equal(isBuiltinDriver(null), false);
});

test('normalizeStoredHeaders 与 parseHeadersSafely 容错历史字符串 headers 且避免二次转义', () => {
  assert.deepEqual(normalizeStoredHeaders({ Authorization: 'Bearer x' }), {
    Authorization: 'Bearer x',
  });
  assert.deepEqual(
    normalizeStoredHeaders('{"Content-Type":"application/json"}'),
    { 'Content-Type': 'application/json' },
  );
  assert.deepEqual(
    normalizeStoredHeaders('"{\\"X-Trace\\":\\"123\\"}"'),
    { 'X-Trace': '123' },
  );
  assert.deepEqual(normalizeStoredHeaders('invalid-json'), {});
  assert.deepEqual(normalizeStoredHeaders('[]'), {});
  assert.deepEqual(normalizeStoredHeaders(null), {});

  assert.deepEqual(parseHeadersSafely(''), {});
  assert.deepEqual(parseHeadersSafely('{"X-Env":"uat"}'), { 'X-Env': 'uat' });
  assert.throws(() => parseHeadersSafely('[]'), /请求头必须是合法的 JSON 对象/);
  assert.throws(() => parseHeadersSafely('{bad'), /请求头必须是合法的 JSON 对象/);
});

test('validateApiCaseInput 校验方法、路径与服务地址必填项', () => {
  assert.deepEqual(
    validateApiCaseInput({
      method: 'post',
      path: ' /api/orders ',
      oracleBase: ' http://oracle:8080 ',
      gaussBase: '',
    }),
    {
      method: 'POST',
      path: '/api/orders',
      oracleBase: 'http://oracle:8080',
      gaussBase: '',
    },
  );
  assert.throws(
    () =>
      validateApiCaseInput({
        method: '',
        path: '/api/a',
        oracleBase: 'http://a',
        gaussBase: '',
      }),
    /HTTP 方法/,
  );
  assert.throws(
    () =>
      validateApiCaseInput({
        method: 'GET',
        path: '   ',
        oracleBase: 'http://a',
        gaussBase: '',
      }),
    /接口路径/,
  );
  assert.throws(
    () =>
      validateApiCaseInput({
        method: 'GET',
        path: '/api/a',
        oracleBase: '',
        gaussBase: '  ',
      }),
    /至少填写一个服务地址/,
  );
});

test('hasColumnMetaWarning 检出需复核与不兼容列元数据告警', () => {
  assert.equal(hasColumnMetaWarning([]), false);
  assert.equal(hasColumnMetaWarning(null), false);
  assert.equal(
    hasColumnMetaWarning([
      { column: 'ID', reason: '同类可比较，仍需核对取值范围' },
    ]),
    false,
  );
  assert.equal(
    hasColumnMetaWarning([
      { column: 'AMT', reason: '需复核：目标整数位或小数位减少' },
    ]),
    true,
  );
  assert.equal(
    hasColumnMetaWarning([
      { column: 'REMARK', reason: '不兼容：类型类别不同' },
    ]),
    true,
  );
  assert.equal(hasColumnMetaWarning(['不兼容：缺列']), true);
});

test('joinMetaParts 去除空字段避免孤立分隔符', () => {
  assert.equal(joinMetaParts('2026-04-01 10:00:00', ''), '2026-04-01 10:00:00');
  assert.equal(
    joinMetaParts('2026-04-01 10:00:00', 'orders-svc'),
    '2026-04-01 10:00:00 · orders-svc',
  );
  assert.equal(joinMetaParts('case.xml', null, undefined, '  '), 'case.xml');
});

test('buildTasksSnapshotKey 仅对核心字段生成稳定摘要', () => {
  const a = [
    {
      id: 't1',
      state: '运行中',
      count: 3,
      total: 10,
      found: 2,
      current: 'OrderMapper.xml',
      error: '',
      updated: '10:00:01',
    },
  ];
  const b = [
    {
      id: 't1',
      state: '运行中',
      count: 3,
      total: 10,
      found: 2,
      current: 'OrderMapper.xml',
      error: '',
      updated: '10:00:03',
    },
  ];
  const c = [
    {
      ...a[0],
      count: 4,
    },
  ];
  const d = [
    {
      ...a[0],
      empty: 2,
    },
  ];
  assert.equal(buildTasksSnapshotKey(a), buildTasksSnapshotKey(b));
  assert.notEqual(buildTasksSnapshotKey(a), buildTasksSnapshotKey(c));
  assert.notEqual(buildTasksSnapshotKey(a), buildTasksSnapshotKey(d));
  assert.equal(buildTasksSnapshotKey([]), '');
});

test('canonicalizeNumericString 与 cellsEqualForCompare 规范化高精度数值且不截断', () => {
  assert.equal(canonicalizeNumericString('150'), '150');
  assert.equal(canonicalizeNumericString('150.00'), '150');
  assert.equal(canonicalizeNumericString('+00150.000'), '150');
  assert.equal(canonicalizeNumericString('-0.00'), '0');
  assert.equal(canonicalizeNumericString('+0.0'), '0');
  assert.equal(canonicalizeNumericString('0'), '0');
  assert.equal(canonicalizeNumericString('.50'), '0.5');
  assert.equal(canonicalizeNumericString('150.'), '150');
  assert.equal(
    canonicalizeNumericString('12345678901234567890.10'),
    '12345678901234567890.1',
  );
  assert.equal(canonicalizeNumericString('abc'), 'abc');

  assert.equal(cellsEqualForCompare('150', '150.00'), true);
  assert.equal(cellsEqualForCompare(150, '150.00'), true);
  assert.equal(cellsEqualForCompare('-0.00', '0'), true);
  assert.equal(
    cellsEqualForCompare(
      '12345678901234567890.10',
      '12345678901234567890.1',
    ),
    true,
  );
  assert.equal(
    cellsEqualForCompare(
      { $type: 'decimal', value: '12345678901234567890.10' },
      { $type: 'decimal', value: '12345678901234567890.1' },
    ),
    true,
  );
  assert.equal(cellsEqualForCompare('150.01', '150.00'), false);
  assert.equal(cellsEqualForCompare('-150.00', '150.00'), false);
  assert.equal(cellsEqualForCompare(null, 'NULL'), false);
  assert.equal(cellsEqualForCompare(null, '', { emptyStringAsNull: false }), false);
  assert.equal(cellsEqualForCompare(null, '', { emptyStringAsNull: true }), true);
  assert.equal(normalizeCellForCompare(null), '\u0000NULL');
});

test('buildClientAlignment 按规范化数值与 emptyStringAsNull 对比 DML 行避免误报差异', () => {
  const oracle = {
    columns: [{ name: 'ID' }, { name: 'AMOUNT' }, { name: 'BIG_VAL' }, { name: 'REMARK' }],
    rows: [
      [1, '150', '12345678901234567890.10', null],
      [2, '-0.00', '150.01', 'ok'],
    ],
  };
  const gauss = {
    columns: [{ name: 'id' }, { name: 'amount' }, { name: 'big_val' }, { name: 'remark' }],
    rows: [
      ['1.00', '150.00', '12345678901234567890.1', ''],
      ['2', '0', '150.00', 'ok'],
    ],
  };

  const strictEmpty = buildClientAlignment(oracle, gauss, 'id', {
    emptyStringAsNull: false,
  });
  assert.equal(strictEmpty.keys, 'id');
  assert.equal(strictEmpty.diffs, 2);
  assert.deepEqual(strictEmpty.pairs[0].fields, [3]);
  assert.deepEqual(strictEmpty.pairs[1].fields, [2]);

  const oracleEmptyAsNull = buildClientAlignment(oracle, gauss, 'id', {
    emptyStringAsNull: true,
  });
  assert.equal(oracleEmptyAsNull.diffs, 1);
  assert.deepEqual(oracleEmptyAsNull.pairs[0].fields, []);
  assert.deepEqual(oracleEmptyAsNull.pairs[1].fields, [2]);
});

import { draftsFor, address } from '../src/utils/apiDrafts.js';

test('双环境地址保留前缀，扫描同一接口不重复生成', () => {
  const row={id:'q',endpoints:[{method:'GET',path:'/balance',params:{org:'001'}}]};
  const items=draftsFor([row,row],'https://a.example/','https://b.example','/account/',[]);
  assert.equal(items.length,1);
  assert.equal(address(items[0].oracleBase,items[0].path),'https://a.example/account/balance?org=001');
  assert.equal(items[0].caseId,'q');
  assert.equal(draftsFor([row],'https://a.example','https://b.example','account',items).length,0);
});
