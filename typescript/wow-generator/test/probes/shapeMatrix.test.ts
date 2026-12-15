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
 * Part two of the shape matrix (#7613, #7706): every started row's Manifest
 * from `test/fixtures/shape-matrix.json` (kept in lockstep with `edge/http`'s
 * `ShapeMatrixTest`) is run through the TypeScript generator and compiled with
 * `tsc --strict`. Every accepted shape must generate clean, compiling types,
 * and the Java nullable reference rows (#7706) must type every Java reference
 * as optional nullable (`T | null`, `@NotNull` included) and every creator
 * primitive as required non-null (`number`).
 */

import { readFileSync } from 'node:fs';
import { describe, expect, it } from 'vitest';
import { generateCompiling } from '../support/probes';

const FIXTURE: Record<string, Record<string, unknown>> = JSON.parse(
  readFileSync(
    new URL('../fixtures/shape-matrix.json', import.meta.url),
    'utf8',
  ),
);

/** Rows with known TypeScript generator differences, keyed by row name and issue: none. */
const KNOWN: Record<string, { issue: number; reason: string }> = {};

describe('shape matrix TypeScript generator column (#7613)', () => {
  it('known differences table names only rows in the fixture', () => {
    for (const key of Object.keys(KNOWN)) {
      expect(FIXTURE).toHaveProperty(key);
    }
  });

  for (const [rowKey, manifest] of Object.entries(FIXTURE)) {
    it(`generates compiling TypeScript for shape row: ${rowKey}`, async () => {
      const { read } = await generateCompiling(manifest);
      const types = read('shape/types.ts');
      expect(types.length).toBeGreaterThan(0);
    }, 60000);
  }

  it('types Java references as optional nullable (including @NotNull) and primitives as required non-null (#7706)', async () => {
    const manifest = FIXTURE['java-nullable-reference-added'];
    expect(manifest).toBeDefined();
    const { read } = await generateCompiling(
      manifest,
      `import { ShapeClient, type WalletState, type UpdateWallet } from './out/index.js';
declare const client: ShapeClient;

// All Java references (unmarked String, @NotNull String, boxed Integer) are optional and accept null.
const minimalCmd: UpdateWallet = { count: 1 };
const nullRefsCmd: UpdateWallet = { count: 1, note: null, tag: null, marked: null, boxed: null };
const filledCmd: UpdateWallet = { count: 1, note: 'plain', tag: 't', marked: 'm', boxed: 7 };
await client.wallet.commands.updateWallet('w-1', minimalCmd);
await client.wallet.commands.updateWallet('w-1', nullRefsCmd);
await client.wallet.commands.updateWallet('w-1', filledCmd);

// @ts-expect-error Java primitive count is required
const missingPrimitiveCmd: UpdateWallet = { note: 'plain' };
// @ts-expect-error Java primitive count cannot be null
const nullPrimitiveCmd: UpdateWallet = { count: null };

// State record holds the same nullability contract, including @Sensitive Java reference.
const minimalState: WalletState = { count: 3 };
const nullRefsState: WalletState = { count: 3, note: null, marked: null, boxed: null, card: null };
const filledState: WalletState = { count: 3, note: 'plain', marked: 'm', boxed: 7, card: '***' };
// @ts-expect-error Java primitive count on state is required
const missingPrimitiveState: WalletState = { note: 'plain' };
// @ts-expect-error Java primitive count on state cannot be null
const nullPrimitiveState: WalletState = { count: null };

void [
  missingPrimitiveCmd,
  nullPrimitiveCmd,
  minimalState,
  nullRefsState,
  filledState,
  missingPrimitiveState,
  nullPrimitiveState,
];`,
    );
    const types = read('shape/types.ts');
    expect(types).toContain('count: number;');
    expect(types).toContain('note?: string | null;');
    expect(types).toContain('marked?: string | null;');
    expect(types).toContain('boxed?: number | null;');
    expect(types).toContain('tag?: string | null;');
    expect(types).toContain('card?: string | null;');
  }, 60000);

  it('types an added Java primitive as required non-null on the command body (#7706)', async () => {
    const manifest = FIXTURE['java-primitive-added'];
    expect(manifest).toBeDefined();
    const { read } = await generateCompiling(
      manifest,
      `import { ShapeClient, type UpdateWallet } from './out/index.js';
declare const client: ShapeClient;

const ok: UpdateWallet = { count: 1, extra: 2 };
const withNullNote: UpdateWallet = { count: 1, extra: 2, note: null };
await client.wallet.commands.updateWallet('w-1', ok);
await client.wallet.commands.updateWallet('w-1', withNullNote);

// @ts-expect-error added Java primitive extra is required
const missingExtra: UpdateWallet = { count: 1 };
// @ts-expect-error added Java primitive extra cannot be null
const nullExtra: UpdateWallet = { count: 1, extra: null };

void [missingExtra, nullExtra];`,
    );
    const types = read('shape/types.ts');
    expect(types).toContain('count: number;');
    expect(types).toContain('extra: number;');
    expect(types).toContain('note?: string | null;');
  }, 60000);
});
