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
 * The write-only mark of a property, as the Kotlin `SensitiveSchemas.writeOnly`
 * reads it, and the names of an object its parts mark (#9007).
 */

import { describe, expect, it } from 'vitest';
import type { JsonSchema } from '../../src/manifest/document';
import {
  declaredNames,
  isWriteOnly,
  writeOnlyNames,
} from '../../src/manifest/writeOnly';

const defs: Record<string, JsonSchema> = {
  'a.Pin': { type: 'string', writeOnly: true },
  'a.Plain': { type: 'string' },
  'a.Loop': { $ref: '#/$defs/a.Loop' },
  'a.Base': {
    type: 'object',
    properties: { x: { type: 'string', writeOnly: true }, y: {} },
  },
  'a.Cycle': {
    allOf: [{ $ref: '#/$defs/a.Cycle' }],
    properties: { c: { writeOnly: true } },
  },
};
const definitionOf = (key: string) => defs[key];
const secret = { type: 'string', writeOnly: true };

describe('isWriteOnly', () => {
  it.each([
    ['on itself', secret],
    ['on its $ref target', { $ref: '#/$defs/a.Pin' }],
    ['on a member of its allOf', { allOf: [{ type: 'string' }, secret] }],
    ['on the one alternative but null', { anyOf: [secret, { type: 'null' }] }],
    [
      'on every alternative but null',
      { oneOf: [secret, { $ref: '#/$defs/a.Pin' }, { type: ['null'] }] },
    ],
  ])('is marked %s', (_, schema) => {
    expect(isWriteOnly(schema, definitionOf)).toBe(true);
  });

  it.each([
    ['with no mark', { type: 'string' }],
    ['marked false', { type: 'string', writeOnly: false }],
    ['whose $ref target has none', { $ref: '#/$defs/a.Plain' }],
    ['whose alternatives disagree', { anyOf: [secret, { type: 'string' }] }],
    [
      'whose allOf member has alternatives that disagree',
      { allOf: [{ anyOf: [secret, { type: 'string' }] }] },
    ],
    ['that is null alone', { anyOf: [{ type: 'null' }] }],
    ['whose $ref loops', { $ref: '#/$defs/a.Loop' }],
    ['that is no object', true],
    ['that refers to a missing key', { $ref: '#/$defs/a.Missing' }],
  ])('is not marked %s', (_, schema) => {
    expect(isWriteOnly(schema, definitionOf)).toBe(false);
  });

  it('reads a type list naming something beside null as an alternative', () => {
    expect(
      isWriteOnly(
        { anyOf: [secret, { type: ['string', 'null'] }] },
        definitionOf,
      ),
    ).toBe(false);
  });
});

describe('writeOnlyNames and declaredNames', () => {
  it('read every part of an object: its properties, its allOf parts and its $ref, once around a loop', () => {
    const schema = {
      $ref: '#/$defs/a.Base',
      properties: { own: secret, kept: {} },
      allOf: [{ properties: { part: secret } }, { $ref: '#/$defs/a.Cycle' }],
    };
    expect([...writeOnlyNames(schema, definitionOf)].sort()).toEqual([
      'c',
      'own',
      'part',
      'x',
    ]);
    expect([...declaredNames(schema, definitionOf)].sort()).toEqual([
      'c',
      'kept',
      'own',
      'part',
      'x',
      'y',
    ]);
  });

  it('give nothing of a value that is no object', () => {
    expect(writeOnlyNames('x', definitionOf).size).toBe(0);
    expect(declaredNames(null, definitionOf).size).toBe(0);
  });
});
