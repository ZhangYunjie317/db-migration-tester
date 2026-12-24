import test from 'node:test';
import assert from 'node:assert/strict';
import { parseExact, prettyJson, formatCell } from '../src/utils/jsonExact.js';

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
