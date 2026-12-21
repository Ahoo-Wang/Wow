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

/** A credential is withheld by its name, however and wherever the name is written. */

import { describe, expect, it } from 'vitest';
import { REDACTED_VALUE, redactToolValue } from '../../src/client/redact.js';
import { isSensitiveKey } from '../../src/core/sensitiveKey.js';

describe('isSensitiveKey', () => {
  it.each([
    'passWord',
    'pass_word',
    'passPhrase',
    'pass-phrase',
    'passCode',
    'pass_code',
    'dbPassCode',
    'PASS_CODE',
    'api__key',
    'api:key',
    'private__key',
    'passCODE',
    'PassWORD',
    'PASSWORDhash',
    'SECRETkey',
    'dbPASSWORDold',
    'APIToken',
    'proxyAuthorisation',
  ])('names a credential: %s', key => {
    expect(isSensitiveKey(key)).toBe(true);
  });

  it.each([
    'bypassCode',
    'compassWord',
    'compass_word',
    'passCount',
    'boardingPass',
    'inputTokens',
    'TOKEN_COUNT',
    'TOKENCount',
    'MAXTokens',
    'secretary',
    'keyCode',
    'capital',
  ])('names none: %s', key => {
    expect(isSensitiveKey(key)).toBe(false);
  });
});

describe('redactToolValue', () => {
  it.each([
    [
      'an entry under its name',
      { headers: [{ name: 'Authorization', value: 'Bearer x' }] },
      { headers: [{ name: 'Authorization', value: REDACTED_VALUE }] },
    ],
    [
      'an entry under its key',
      { key: 'apiKey', value: { a: 1 } },
      { key: 'apiKey', value: REDACTED_VALUE },
    ],
    [
      'an entry whose name has a space',
      [{ name: 'API Key', value: 'sk-live' }],
      [{ name: 'API Key', value: REDACTED_VALUE }],
    ],
    [
      'a change of a credential',
      { field: 'password', oldValue: 'a', newValue: 'b' },
      { field: 'password', oldValue: REDACTED_VALUE, newValue: REDACTED_VALUE },
    ],
    [
      'JSON inside a JSON string, and JSON too deep to look through',
      [
        JSON.stringify([JSON.stringify({ token: 'x' })]),
        '['.repeat(2000) + ']'.repeat(2000),
      ],
      [REDACTED_VALUE, REDACTED_VALUE],
    ],
    [
      'a map written as pairs',
      [
        ['password', 'hunter2'],
        ['city', 'Rome'],
      ],
      [
        ['password', REDACTED_VALUE],
        ['city', 'Rome'],
      ],
    ],
    [
      'a string holding JSON',
      { raw: ' {"user":{"password":"hunter2"}}' },
      { raw: REDACTED_VALUE },
    ],
  ])('withholds %s', (_what, value, shown) => {
    expect(redactToolValue(value as never)).toEqual(shown);
  });

  it.each([
    ['an entry of another name', { name: 'city', value: 'Rome' }],
    [
      'a breakdown one of whose groups reads like a credential',
      [
        { name: 'AUTHORIZATION', value: 1234 },
        { key: 'CONFIDENTIAL', value: 42 },
        { field: 'password', value: true },
      ],
    ],
    [
      'the same as pairs',
      [
        ['CONFIDENTIAL', 12],
        ['PUBLIC', 3],
      ],
    ],
    ['two words side by side', ['token', 'abc']],
    ['JSON text with a yes-or-no only', '{"isConfidential":true,"n":5}'],
    [
      'what stands beside a text too long to be a name',
      { name: `TOKEN${'A'.repeat(40_000)}`, value: 'x' },
    ],
    ['JSON with nothing to withhold', { raw: '{"id":12345678901234567890}' }],
    ['text that only starts like JSON', { raw: '{password} is a placeholder' }],
    ['an entry with no value', { name: 'password', value: null }],
  ])('shows %s as it is', (_what, value) => {
    expect(redactToolValue(value as never)).toEqual(value);
  });

  it('stops at MAX_REDACT_DEPTH and breaks circular references without overflowing the stack', () => {
    let deep: Record<string, unknown> = { secret: 'hidden' };
    for (let i = 0; i < 40; i += 1) {
      deep = { child: deep };
    }
    const redactedDeep = redactToolValue(deep as never);
    let cursor: unknown = redactedDeep;
    for (let i = 0; i <= 24; i += 1) {
      cursor = (cursor as Record<string, unknown>).child;
    }
    expect(cursor).toBe('[depth_limit]');

    const cyclic: Record<string, unknown> = {
      name: 'ok',
      password: 'top-secret',
    };
    cyclic.self = cyclic;
    const cyclicList: unknown[] = ['ok'];
    cyclicList.push(cyclicList);
    cyclic.list = cyclicList;

    expect(redactToolValue(cyclic as never)).toEqual({
      name: 'ok',
      password: REDACTED_VALUE,
      self: '[circular]',
      list: ['ok', '[circular]'],
    });
  });
});
