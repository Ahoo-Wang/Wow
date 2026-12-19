/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *      http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

/**
 * What goes back to the model is masked the same on every path: a
 * sensitive value inside an array or a nested object is masked as one at
 * the top is, and an own `__proto__` key travels as an ordinary key.
 */

import { describe, expect, it } from 'vitest';
import type { ToolJsonObject } from '@ahoo-wang/wow-client/dsl';
import type { FieldDefinition } from '../../src/index.js';
import { stableFingerprint } from '../../src/tool-registry/security.js';
import {
  REDACTED_VALUE,
  redactObjectFields,
  redactRecordCells,
} from '../../src/tools/redact.js';
import { resolveJsonText, toToolJson } from '../../src/tools/text.js';

const FIELDS = new Map<string, FieldDefinition>([
  [
    'items.cost',
    {
      name: 'items.cost',
      label: 'Cost',
      kind: 'number',
      sensitivity: { level: 'confidential' },
    } as FieldDefinition,
  ],
]);

const ROW = {
  id: 'o1',
  items: [
    { sku: 'a', cost: 12, apiToken: 'tok-1' },
    { sku: 'b', cost: 7, nested: [{ password: 'pw-2' }] },
  ],
  meta: { region: 'CN', secret: { pin: '1234' } },
  tags: ['x', 'y'],
};

const LEAKS = ['tok-1', 'pw-2', '1234', 12, 7];

function leaks(value: unknown): unknown[] {
  const text = JSON.stringify(value);
  return LEAKS.filter(leak =>
    typeof leak === 'string' ? text.includes(leak) : text.includes(`:${leak}`),
  );
}

describe('a record’s sensitive values are masked inside arrays and nested objects', () => {
  it.each([
    ['redactObjectFields', () => redactObjectFields(ROW, FIELDS)],
    ['redactRecordCells', () => redactRecordCells(ROW, FIELDS)],
  ])('%s masks them at any depth', (_n, redact) => {
    const out = redact() as {
      items: { sku: string; cost: unknown; apiToken?: unknown }[];
      meta: { region: string; secret: unknown };
      tags: string[];
    };
    expect(leaks(out)).toEqual([]);
    expect(out.items[0]).toEqual({
      sku: 'a',
      cost: REDACTED_VALUE,
      apiToken: REDACTED_VALUE,
    });
    expect(out.items[1].sku).toBe('b');
    expect(out.meta).toEqual({ region: 'CN', secret: REDACTED_VALUE });
    expect(out.tags).toEqual(['x', 'y']);
  });

  it('keeps an own __proto__ key as an ordinary key and sets no prototype', () => {
    const row = JSON.parse(
      '{"__proto__": {"password": "pw"}, "id": "o1"}',
    ) as Record<string, unknown>;
    const out = redactObjectFields(row, FIELDS);
    expect(Object.keys(out)).toEqual(['__proto__', 'id']);
    expect(Object.getPrototypeOf(out)).toBe(Object.prototype);
    expect(JSON.stringify(out)).toBe(
      `{"__proto__":{"password":"${REDACTED_VALUE}"},"id":"o1"}`,
    );
  });
});

describe('an own __proto__ key travels as an ordinary key', () => {
  const value = JSON.parse('{"__proto__": {"a": 1}, "b": 2}') as Record<
    string,
    unknown
  >;

  it.each([
    ['toToolJson', () => toToolJson(value)],
    ['resolveJsonText', () => resolveJsonText(value as ToolJsonObject, k => k)],
  ])('%s keeps it', (_n, copy) => {
    const out = copy() as Record<string, unknown>;
    expect(Object.keys(out)).toEqual(['__proto__', 'b']);
    expect(Object.getPrototypeOf(out)).toBe(Object.prototype);
    expect(JSON.stringify(out)).toBe('{"__proto__":{"a":1},"b":2}');
  });

  it('stableFingerprint tells apart two values that differ only under __proto__', () => {
    const other = JSON.parse('{"__proto__": {"a": 2}, "b": 2}') as unknown;
    expect(stableFingerprint(value)).not.toBe(stableFingerprint(other));
    expect(stableFingerprint(value)).toBe('{"__proto__":{"a":1},"b":2}');
  });
});
