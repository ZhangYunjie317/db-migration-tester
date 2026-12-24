import test from 'node:test';
import assert from 'node:assert/strict';
import { isSelectSql } from '../src/utils/sqlHelpers.js';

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
