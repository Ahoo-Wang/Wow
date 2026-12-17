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

import { describe, expect, it } from 'vitest';
import {
  computeStableFingerprint,
  isSensitiveFieldName,
  redactSensitiveValues,
} from '../../src/tools/index.js';

describe('isSensitiveFieldName', () => {
  it('matches sensitive field names across camelCase, snake_case, and nested paths', () => {
    expect(isSensitiveFieldName('password')).toBe(true);
    expect(isSensitiveFieldName('userPassword')).toBe(true);
    expect(isSensitiveFieldName('client_secret')).toBe(true);
    expect(isSensitiveFieldName('connection.apiKey')).toBe(true);
    expect(isSensitiveFieldName('items[0].private_key')).toBe(true);
    expect(isSensitiveFieldName('headers.authorization')).toBe(true);
    expect(isSensitiveFieldName('accessToken')).toBe(true);
    expect(isSensitiveFieldName('credentials')).toBe(true);
  });

  it('does not flag ordinary business field names', () => {
    expect(isSensitiveFieldName('username')).toBe(false);
    expect(isSensitiveFieldName('displayName')).toBe(false);
    expect(isSensitiveFieldName('connection.host')).toBe(false);
    expect(isSensitiveFieldName('items[0].quantity')).toBe(false);
    expect(isSensitiveFieldName('')).toBe(false);
  });
});

describe('redactSensitiveValues', () => {
  it('recursively redacts sensitive nested object and array fields with default placeholder', () => {
    const input = {
      name: 'billing',
      password: 'plain-password',
      emptyToken: '',
      nullSecret: null,
      count: 3,
      active: true,
      nested: {
        apiKey: 'sk-1234',
        host: 'api.example.com',
        items: [
          { label: 'primary', privateKey: 'pem-body' },
          { label: 'secondary', value: 42 },
        ],
      },
    };

    expect(redactSensitiveValues(input)).toEqual({
      name: 'billing',
      password: '[REDACTED]',
      emptyToken: null,
      nullSecret: null,
      count: 3,
      active: true,
      nested: {
        apiKey: '[REDACTED]',
        host: 'api.example.com',
        items: [
          { label: 'primary', privateKey: '[REDACTED]' },
          { label: 'secondary', value: 42 },
        ],
      },
    });
  });

  it('supports custom sensitivePaths wildcards and custom placeholders', () => {
    const input = {
      config: {
        endpoint: 'https://example.com',
        customKey: 'hidden-value',
      },
      headers: [{ value: 'secret-header' }, { value: '' }],
    };

    expect(
      redactSensitiveValues(input, {
        sensitivePaths: ['config.customKey', 'headers.*.value'],
        placeholder: '***',
      }),
    ).toEqual({
      config: {
        endpoint: 'https://example.com',
        customKey: '***',
      },
      headers: [{ value: '***' }, { value: null }],
    });

    expect(
      redactSensitiveValues(
        { password: 'secret', ok: 'yes' },
        { placeholder: null },
      ),
    ).toEqual({
      password: null,
      ok: 'yes',
    });
  });

  it('normalizes special JS values and guards against cycles, depth limits, and prototype keys', () => {
    const circular: Record<string, unknown> = { name: 'loop' };
    circular.self = circular;
    expect(redactSensitiveValues(circular)).toEqual({
      name: 'loop',
      self: '[circular]',
    });

    const withProto = JSON.parse(
      '{"__proto__":{"polluted":true},"safe":"ok"}',
    ) as Record<string, unknown>;
    expect(redactSensitiveValues(withProto)).toEqual({ safe: 'ok' });

    const created = new Date('2026-01-02T03:04:05.000Z');
    expect(
      redactSensitiveValues({
        created,
        invalidDate: new Date('not-a-date'),
        big: 9007199254740993n,
        nan: Number.NaN,
        inf: Number.POSITIVE_INFINITY,
        sym: Symbol('tag'),
        fn: () => 'ignored',
        undef: undefined,
      }),
    ).toEqual({
      created: '2026-01-02T03:04:05.000Z',
      invalidDate: null,
      big: '9007199254740993',
      nan: null,
      inf: null,
      sym: 'Symbol(tag)',
      fn: null,
    });

    let deep: Record<string, unknown> = { leaf: 'ok' };
    for (let i = 0; i < 26; i += 1) {
      deep = { child: deep };
    }
    expect(JSON.stringify(redactSensitiveValues(deep))).toContain(
      '[depth_limit]',
    );
  });
});

describe('computeStableFingerprint', () => {
  it('produces deterministic 8-char hex FNV-1a hashes independent of object key order', () => {
    const first = computeStableFingerprint({
      b: 1,
      a: { y: true, x: [1, 2, { d: 'v', c: null }] },
      skipped: undefined,
    });
    const second = computeStableFingerprint({
      a: { x: [1, 2, { c: null, d: 'v' }], y: true },
      b: 1,
    });

    expect(first).toMatch(/^[0-9a-f]{8}$/);
    expect(first).toBe(second);
    expect(computeStableFingerprint({ a: 1 })).not.toBe(
      computeStableFingerprint({ a: 2 }),
    );
    // Standard 32-bit FNV-1a empty-input offset basis for undefined -> ''.
    expect(computeStableFingerprint(undefined)).toBe('811c9dc5');
  });

  it('distinguishes Dates and handles BigInt and circular references safely', () => {
    const d1 = computeStableFingerprint({
      at: new Date('2026-01-01T00:00:00.000Z'),
    });
    const d2 = computeStableFingerprint({
      at: new Date('2026-01-02T00:00:00.000Z'),
    });
    const invalidDate = computeStableFingerprint({ at: new Date('invalid') });
    expect(d1).not.toBe(d2);
    expect(invalidDate).toBe(computeStableFingerprint({ at: null }));

    expect(computeStableFingerprint({ id: 42n })).toBe(
      computeStableFingerprint({ id: '42' }),
    );

    const cyclic: Record<string, unknown> = { name: 'a' };
    cyclic.self = cyclic;
    expect(computeStableFingerprint(cyclic)).toMatch(/^[0-9a-f]{8}$/);
  });
});
