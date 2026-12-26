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
  computedNames,
  isComputed,
  isNullAlternative,
  requiredInputNames,
  schemaPartsOf,
  type ManifestSchemaObject,
} from '../src/index.js';

describe('manifestSchema shared walker (H5)', () => {
  const defs: Record<string, ManifestSchemaObject> = {
    'a.Computed': { type: 'string', readOnly: true },
    'a.Cycle': { $ref: '#/$defs/a.Cycle' },
    'a.Base': {
      type: 'object',
      properties: {
        id: { type: 'string', readOnly: true },
        kind: { type: 'string', readOnly: true },
        name: { type: 'string' },
      },
      required: ['id', 'kind', 'name'],
    },
    'a.Sub': {
      allOf: [
        { $ref: '#/$defs/a.Base' },
        {
          properties: {
            // EXISTING_PROPERTY discriminator: non-readOnly in subtype part
            kind: { const: 'sub' },
            nullableComputed: {
              anyOf: [{ $ref: '#/$defs/a.Computed' }, { type: 'null' }],
            },
            oneOfComputed: {
              oneOf: [{ type: 'string', readOnly: true }, { type: ['null'] }],
            },
            multiNonNull: {
              anyOf: [
                { type: 'string', readOnly: true },
                { type: 'integer' },
                { type: 'null' },
              ],
            },
          },
          required: [
            'kind',
            'nullableComputed',
            'oneOfComputed',
            'multiNonNull',
          ],
        },
      ],
    },
  };

  it('recognizes null alternatives', () => {
    expect(isNullAlternative({ type: 'null' })).toBe(true);
    expect(isNullAlternative({ type: ['null'] })).toBe(true);
    expect(isNullAlternative({ type: ['string', 'null'] })).toBe(false);
    expect(isNullAlternative({ type: [] })).toBe(false);
    expect(isNullAlternative(null)).toBe(false);
  });

  it('resolves isComputed across $ref, allOf, and single non-null anyOf/oneOf alternatives with cycle protection', () => {
    expect(isComputed({ readOnly: true }, defs)).toBe(true);
    expect(isComputed({ $ref: '#/$defs/a.Computed' }, defs)).toBe(true);
    expect(isComputed({ allOf: [{ $ref: '#/$defs/a.Computed' }] }, defs)).toBe(
      true,
    );
    expect(
      isComputed(
        { anyOf: [{ type: 'string', readOnly: true }, { type: 'null' }] },
        defs,
      ),
    ).toBe(true);
    expect(
      isComputed(
        { oneOf: [{ $ref: '#/$defs/a.Computed' }, { type: ['null'] }] },
        defs,
      ),
    ).toBe(true);
    expect(
      isComputed(
        { anyOf: [{ type: 'string', readOnly: true }, { type: 'integer' }] },
        defs,
      ),
    ).toBe(false);
    expect(isComputed({ $ref: '#/$defs/a.Cycle' }, defs)).toBe(false);
    expect(isComputed(null, defs)).toBe(false);
    // Function lookup form works identically
    expect(isComputed({ $ref: '#/$defs/a.Computed' }, key => defs[key])).toBe(
      true,
    );
  });

  it('collects schemaPartsOf, computedNames, and requiredInputNames while preserving EXISTING_PROPERTY discriminators', () => {
    const parts = schemaPartsOf({ $ref: '#/$defs/a.Sub' }, defs);
    expect(parts.length).toBeGreaterThanOrEqual(3);
    expect([...computedNames(parts, defs)].sort()).toEqual([
      'id',
      'nullableComputed',
      'oneOfComputed',
    ]);

    const required = new Set(
      parts.flatMap(part => requiredInputNames(part, parts, defs)),
    );
    expect([...required].sort()).toEqual(['kind', 'multiNonNull', 'name']);
    // Cycle-safe schemaPartsOf terminates
    expect(schemaPartsOf({ $ref: '#/$defs/a.Cycle' }, defs)).toHaveLength(2);
    expect(schemaPartsOf('not-an-object', defs)).toEqual([]);
  });
});
