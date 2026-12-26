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
 * Holds `@ahoo-wang/wow-generator` to every golden dialect fragment under
 * `compiler/manifest-tools/src/test/resources/dialect/golden` (#10368):
 * every golden either compiles under `tsc --strict` with the expected generated
 * TypeScript shape, or is refused with an exact listed error phrase.
 */

import { readdirSync, readFileSync } from 'node:fs';
import { describe, expect, it } from 'vitest';
import { generateCompiling, generateFailing } from '../support/probes';

const GOLDEN_DIR = new URL(
  '../../../../compiler/manifest-tools/src/test/resources/dialect/golden/',
  import.meta.url,
);

const GOLDENS: [string, Record<string, unknown>][] = readdirSync(GOLDEN_DIR)
  .filter(name => name.endsWith('.json'))
  .sort()
  .map(name => [
    name.replace(/\.json$/, ''),
    JSON.parse(readFileSync(new URL(name, GOLDEN_DIR), 'utf8')),
  ]);

/** Golden fragments the TypeScript generator intentionally refuses, mapped to an expected phrase. */
const EXPECTED_REFUSALS: Record<string, string> = {};

/** Expected TypeScript fragments per golden so silent mistyping fails immediately. */
const EXPECTED_SNIPPETS: Record<string, string[]> = {
  CsAccess: ['export interface Note {', 'r: string;', 'w?: string;'],
  CsBean: ['export interface OrderState {', 'a: string;', 'b: number;'],
  CsBounds: [
    'aboveZero: number;',
    'attrs: Record<string, string>;',
    'belowZero: number;',
    'code: string;',
    'count: number;',
    'tags: string[];',
  ],
  CsComputed: ['count: number;', 'readonly doubled: number;'],
  CsContainer: [
    'beans: CsBean[];',
    'counts: Record<string, number>;',
    'ints: number[];',
  ],
  CsDeclared: ['slot: number | string;'],
  CsEnum: ["letter: 'A' | 'B';"],
  CsIgnoral: ['a: string;'],
  CsInclusion: ['a?: string | null;'],
  CsKeyed: ['entries: Record<string, number>;'],
  CsOpenObject: ['a: string;', '[key: string]: unknown;'],
  CsReading: ['export interface Noted {', 'name: string;'],
  CsReference: ['atomic?: string | null;', 'optional?: string | null;'],
  CsRename: ['foo_bar: string;', 'x: string;'],
  CsSealedUnion: ["kind: 'CsCircle';", "kind: 'CsSquare';"],
  CsSearched: ['body: string;', 'code: string;'],
  CsTree: ['node: unknown;'],
  CsTupleUnion: ["['CsPawn',", "['CsRook',"],
  CsUnwrapped: ['own: string;', 'p_a: string;', 'p_b: number;'],
  CsWords: ['label?: string;', "priority?: 'LOW' | 'HIGH';"],
  OrderState: [
    'export interface OrderState {',
    'email?: string | null;',
    'total: string;',
  ],
};

function manifestOf(defs: Record<string, unknown>) {
  const isPlan = 'shop.plan' in defs;
  const aggregate = isPlan ? 'plan' : 'order';
  const stateKey = isPlan ? 'shop.plan' : 'shop.order';
  const commands =
    'shop.plan.Note' in defs
      ? [
          {
            name: 'Note',
            aliases: [],
            schema: '#/$defs/shop.plan.Note',
            creation: 'none',
            routes: [{ method: 'POST', path: '/shop/plan/{id}/note' }],
          },
        ]
      : [];
  const events =
    'shop.plan.Noted' in defs
      ? [{ name: 'Noted', schema: '#/$defs/shop.plan.Noted' }]
      : [];
  return {
    format: 1,
    contexts: [
      {
        name: 'shop',
        aggregates: [
          {
            name: aggregate,
            state: { schema: `#/$defs/${stateKey}` },
            snapshot: { enabled: true },
            commands,
            events,
            queries: [],
          },
        ],
        subscriptions: [],
        published: [],
        errors: [],
      },
    ],
    $defs: defs,
  };
}

describe('the golden dialect fragments in wow-generator', () => {
  it('cover every listed snippet and expected refusal', () => {
    const names = GOLDENS.map(([name]) => name);
    expect(names.length).toBeGreaterThanOrEqual(21);
    expect(Object.keys(EXPECTED_SNIPPETS).sort()).toEqual(names);
    for (const key of Object.keys(EXPECTED_REFUSALS)) {
      expect(names).toContain(key);
    }
  });

  for (const [name, defs] of GOLDENS) {
    it(`reads ${name} as written or refuses it cleanly`, async () => {
      const spec = manifestOf(defs);
      const refusal = EXPECTED_REFUSALS[name];
      if (refusal !== undefined) {
        const error = await generateFailing(spec);
        expect(error).toContain(refusal);
        return;
      }
      const generated = await generateCompiling(spec);
      const files = [
        'shop/types.ts',
        'shop/order/aggregate.ts',
        'shop/plan/aggregate.ts',
      ]
        .map(path => {
          try {
            return generated.read(path);
          } catch {
            return '';
          }
        })
        .join('\n');
      for (const snippet of EXPECTED_SNIPPETS[name] ?? []) {
        expect(files, `${name} should contain ${snippet}`).toContain(snippet);
      }
    }, 60000);
  }
});
