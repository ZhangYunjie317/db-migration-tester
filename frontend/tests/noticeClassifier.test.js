import test from 'node:test';
import assert from 'node:assert/strict';
import {
  NOTICE_TONES,
  NOTICE_VARIANTS,
  enqueueNotice,
  extractErrorCodeFromMessage,
  inferNoticeMeta,
  normalizeNoticeTone,
} from '../src/utils/noticeClassifier.js';

test('noticeClassifier: 准确推导四色语义并兼容 warning / boolean', () => {
  assert.equal(normalizeNoticeTone(null, '用例已保存'), NOTICE_TONES.SUCCESS);
  assert.equal(normalizeNoticeTone(null, '数据已刷新'), NOTICE_TONES.SUCCESS);
  assert.equal(normalizeNoticeTone(null, '任务已提交，可以切换页面。'), NOTICE_TONES.SUCCESS);
  assert.equal(normalizeNoticeTone(null, '执行已结束，请到结果与报告查看。'), NOTICE_TONES.INFO);
  assert.equal(normalizeNoticeTone('warning', '已请求取消任务'), NOTICE_TONES.WARN);
  assert.equal(normalizeNoticeTone(null, '选中用例含未保存修改，请先保存或放弃修改'), NOTICE_TONES.WARN);
  assert.equal(normalizeNoticeTone(null, '该目录下未发现 Git 仓库，请核对路径。'), NOTICE_TONES.WARN);
  assert.equal(normalizeNoticeTone(true, '任意文案'), NOTICE_TONES.ERROR);
  assert.equal(normalizeNoticeTone(null, 'GaussDB 执行失败：ORA-00942 表或视图不存在'), NOTICE_TONES.ERROR);
  assert.equal(normalizeNoticeTone(null, 'HTTP 500 服务内部异常'), NOTICE_TONES.ERROR);
});

test('noticeClassifier: 轻重双轨分流与数据库/HTTP 错误码自动提取', () => {
  const pill = inferNoticeMeta('用例已保存');
  assert.equal(pill.tone, NOTICE_TONES.SUCCESS);
  assert.equal(pill.variant, NOTICE_VARIANTS.PILL);
  assert.equal(pill.title, '');
  assert.equal(pill.durationMs, 3200);

  const infoPill = inferNoticeMeta('执行已结束，请到结果与报告查看。');
  assert.equal(infoPill.tone, NOTICE_TONES.INFO);
  assert.equal(infoPill.variant, NOTICE_VARIANTS.PILL);
  assert.equal(infoPill.durationMs, 3800);

  const longSuccess = inferNoticeMeta(
    'Oracle 19c (19.3.0.0.0) 与 GaussDB 505.2 双库连接测试通过，耗时 42 ms，已加载驱动 ojdbc8-19.24.0.0.jar',
  );
  assert.equal(longSuccess.tone, NOTICE_TONES.SUCCESS);
  assert.equal(longSuccess.variant, NOTICE_VARIANTS.CARD);
  assert.equal(longSuccess.title, '操作完成');
  assert.equal(longSuccess.durationMs, 4600);

  const warnCard = inferNoticeMeta('选中用例含未保存修改，请先保存或放弃修改', { tone: 'warn' });
  assert.equal(warnCard.variant, NOTICE_VARIANTS.CARD);
  assert.equal(warnCard.title, '状态提醒');
  assert.equal(warnCard.durationMs, 5600);

  const oraError = inferNoticeMeta('执行失败：ORA-00942 table or view does not exist');
  assert.equal(oraError.tone, NOTICE_TONES.ERROR);
  assert.equal(oraError.variant, NOTICE_VARIANTS.CARD);
  assert.equal(oraError.title, '操作失败 · ORA-00942');
  assert.equal(oraError.durationMs, 8500);
  assert.equal(extractErrorCodeFromMessage(oraError.message), 'ORA-00942');

  const sqlStateError = inferNoticeMeta('查询异常 (SQLState: 42P01)');
  assert.equal(extractErrorCodeFromMessage(sqlStateError.message), 'SQLState 42P01');
  assert.equal(sqlStateError.title, '操作失败 · SQLState 42P01');

  const stickyError = inferNoticeMeta('无法连接服务，请检查 JAR 是否运行。', {
    tone: 'error',
    title: '服务连接异常',
    sticky: true,
  });
  assert.equal(stickyError.variant, NOTICE_VARIANTS.CARD);
  assert.equal(stickyError.title, '服务连接异常');
  assert.equal(stickyError.durationMs, 0);
});

test('noticeClassifier: 队列优先级保护与按文案/key 去重刷新', () => {
  const errCard = {
    id: 1,
    key: '',
    ...inferNoticeMeta('执行失败：ORA-00942 table or view does not exist'),
    createdAt: 100,
    updatedAt: 100,
  };
  let queue = enqueueNotice([], errCard, 3);
  queue = enqueueNotice(queue, { id: 2, key: '', ...inferNoticeMeta('已复制 1'), createdAt: 101, updatedAt: 101 }, 3);
  queue = enqueueNotice(queue, { id: 3, key: '', ...inferNoticeMeta('已复制 2'), createdAt: 102, updatedAt: 102 }, 3);
  queue = enqueueNotice(queue, { id: 4, key: '', ...inferNoticeMeta('已复制 3'), createdAt: 103, updatedAt: 103 }, 3);

  assert.equal(queue.length, 3);
  assert.deepEqual(queue.map((item) => item.id), [4, 3, 1]);

  // 同文案刷新保留原 id 并置顶
  queue = enqueueNotice(
    queue,
    { id: 5, key: '', ...inferNoticeMeta('执行失败：ORA-00942 table or view does not exist'), createdAt: 200, updatedAt: 200 },
    3,
  );
  assert.equal(queue.length, 3);
  assert.equal(queue[0].id, 1);
  assert.equal(queue[0].updatedAt, 200);

  // 同 key 去重更新文案
  queue = enqueueNotice(
    queue,
    { id: 6, key: 'service-unreachable', ...inferNoticeMeta('无法连接服务', { tone: 'error', sticky: true }), createdAt: 300, updatedAt: 300 },
    3,
  );
  queue = enqueueNotice(
    queue,
    { id: 7, key: 'service-unreachable', ...inferNoticeMeta('无法连接服务（重试中）', { tone: 'error', sticky: true }), createdAt: 400, updatedAt: 400 },
    3,
  );
  assert.equal(queue[0].id, 6);
  assert.equal(queue[0].message, '无法连接服务（重试中）');
});
