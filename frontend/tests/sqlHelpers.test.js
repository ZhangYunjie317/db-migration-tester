import test from 'node:test';
import assert from 'node:assert/strict';
import { buildLatestRunMap, isSelectSql } from '../src/utils/sqlHelpers.js';

test('isSelectSql 识别普通 SELECT 与带注释/标签的 SELECT', () => {
  assert.equal(isSelectSql('SELECT * FROM users'), true);
  assert.equal(
    isSelectSql('  <script>/* lead */ -- comment\n <!-- xml --> select id from t</script>'),
    true,
  );
  assert.equal(isSelectSql('INSERT INTO t VALUES (1)'), false);
  assert.equal(isSelectSql('UPDATE t SET a = 1'), false);
  assert.equal(isSelectSql('DELETE FROM t WHERE id = 1'), false);
  assert.equal(isSelectSql(''), false);
  assert.equal(isSelectSql(null), false);
});

test('isSelectSql 支持只读 WITH CTE 并拒绝含写操作的 CTE', () => {
  assert.equal(
    isSelectSql('WITH cte AS (SELECT id FROM t) SELECT * FROM cte'),
    true,
  );
  assert.equal(
    isSelectSql(
      `<script>
        /* header */
        WITH cte AS (
          SELECT 'DELETE' AS op, 'UPDATE''s' AS note FROM dual -- insert hint
        )
        SELECT * FROM cte
      </script>`,
    ),
    true,
  );
  assert.equal(
    isSelectSql('WITH cte AS (SELECT 1) UPDATE t SET a = 1'),
    false,
  );
  assert.equal(
    isSelectSql('WITH cte AS (DELETE FROM t RETURNING id) SELECT * FROM cte'),
    false,
  );
  assert.equal(
    isSelectSql('WITH cte AS (SELECT 1) INSERT INTO t SELECT * FROM cte'),
    false,
  );
  assert.equal(
    isSelectSql('WITH cte AS (SELECT 1) MERGE INTO t USING cte ON (1=1) WHEN MATCHED THEN UPDATE SET a=1'),
    false,
  );
});

test('buildLatestRunMap 在单次遍历中构建最新执行映射并跳过复测记录', () => {
  assert.equal(buildLatestRunMap(null).size, 0);
  assert.equal(buildLatestRunMap([]).size, 0);

  const runsChronological = [
    { id: 'r1', caseId: 'c1', status: '失败', time: '2026-04-01 10:00:00' },
    { id: 'r2', caseId: 'c2', status: '测试通过', time: '2026-04-01 10:01:00' },
    { id: 'r3', caseId: 'c1', status: '测试通过', time: '2026-04-01 10:02:00' },
    { id: 'r4', caseId: 'c1', status: '复测通过', retryOf: 'r1', time: '2026-04-01 10:05:00' },
    { id: 'r5', status: '无用例ID' },
  ];
  const map1 = buildLatestRunMap(runsChronological);
  assert.equal(map1.size, 2);
  assert.equal(map1.get('c1')?.id, 'r3');
  assert.equal(map1.get('c2')?.id, 'r2');

  const runsNewestFirst = [
    { id: 'r3', caseId: 'c1', status: '测试通过', time: '2026-04-01 10:02:00' },
    { id: 'r1', caseId: 'c1', status: '失败', time: '2026-04-01 10:00:00' },
  ];
  const map2 = buildLatestRunMap(runsNewestFirst);
  assert.equal(map2.get('c1')?.id, 'r3');
});
