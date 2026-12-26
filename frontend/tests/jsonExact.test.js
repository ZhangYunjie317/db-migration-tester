import test from 'node:test';
import assert from 'node:assert/strict';
import { parseExact, prettyJson, formatCell, toExactNumber } from '../src/utils/jsonExact.js';

const numbers = ['9007199254740993', '0.123456789012345678', '12345678901234.5678',
  '1e-400', '1e309', '-12345678901234.5678', '-4.200E+20', '1.00000000000000001'];

for (const legacy of [false, true]) {
  test(legacy ? '旧浏览器十进制包装' : '原生 JSON 数值保真', () => {
    const original = JSON.rawJSON;
    try {
      if (legacy) JSON.rawJSON = undefined;
      for (const n of numbers) {
        const text = '{"rows":[[' + n + ',"' + n + '",12]],"note":"\\"1e309\\""}';
        const value = parseExact(text);
        const saved = JSON.stringify(value);
        if (typeof JSON.rawJSON === 'function') assert.equal(saved, text);
        else assert.deepEqual(value.rows[0][0], { $type: 'decimal', value: n });
        const reopened = parseExact(prettyJson(parseExact(saved)));
        assert.equal(formatCell(reopened.rows[0][0]), n);
        assert.equal(reopened.rows[0][1], n);
        assert.equal(reopened.rows[0][2], 12);
        assert.equal(reopened.note, '"1e309"');
      }
      assert.throws(() => parseExact('[1e99999999]'), RangeError);
      assert.throws(() => parseExact('[01.2]'), SyntaxError);
    } finally {
      JSON.rawJSON = original;
    }
  });
}

test('toExactNumber 安全转换 JSON.rawJSON、decimal 包装与 null 原型对象', () => {
  const parsed = parseExact('{"avgMs":105.6,"hitRate":0.0,"zero":0,"bad":"abc"}');
  assert.equal(toExactNumber(parsed.avgMs, 0), 105.6);
  assert.equal(toExactNumber(parsed.hitRate, NaN), 0);
  assert.equal(toExactNumber(parsed.zero, -1), 0);
  assert.equal(toExactNumber(parsed.bad, 42), 42);
  assert.equal(toExactNumber({ $type: 'decimal', value: '175.33' }, 0), 175.33);
  assert.equal(toExactNumber(Object.create(null), 7), 7);
  assert.equal(toExactNumber(null, 9), 9);
  assert.equal(toExactNumber(undefined, NaN), NaN);
});
