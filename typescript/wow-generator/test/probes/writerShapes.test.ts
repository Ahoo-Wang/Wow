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
 * The shapes the Manifest's writer gives a schema, which the generator types
 * whole (#7512, #10484), from a Manifest the writer completed and the texts
 * Wow's JSON writes of a value of each (`compiler/manifest-tools`'s
 * `WriterShapesTest`): a class's own properties flattened with its
 * `@JsonUnwrapped` member, a recursive subtype with its discriminator in its
 * own canonical definition, and a `WRAPPER_ARRAY` type's arrays of
 * `prefixItems`. Each type compiles against a value of its shape, and the
 * exact numbers in one are read as their text.
 */

import { readFileSync, writeFileSync } from 'node:fs';
import { join } from 'node:path';
import { afterAll, describe, expect, it } from 'vitest';
import {
  BUNDLER_OPTIONS,
  COMMAND_RESULT_JSON,
  removeDirectories,
  runGenerated,
  typeCheck,
} from '../support/generation';
import { generateCompiling, sharedGeneration } from '../support/probes';

const directories: string[] = [];
afterAll(() => removeDirectories(directories));

const MANIFEST = JSON.parse(
  readFileSync(
    new URL(
      '../../../../compiler/manifest-tools/src/test/resources/writer-shapes/manifest.json',
      import.meta.url,
    ),
    'utf8',
  ),
);

/** What Wow's JSON writes of a state of the board and of its command, as texts: a number past 2^53 stays whole. */
const SAMPLES: { state: string; body: string } = JSON.parse(
  readFileSync(
    new URL(
      '../../../../compiler/manifest-tools/src/test/resources/writer-shapes/samples.json',
      import.meta.url,
    ),
    'utf8',
  ),
);

const LONG = '9007199254740993';

const generation = sharedGeneration(async () => {
  const generated = await generateCompiling(
    MANIFEST,
    `import { ShapesClient, type BoardState, type MoveHome, type ShapePayment, type ShapeTree } from './out/index.js';
declare const shapes: ShapesClient;
// Every named type has one canonical definition, even when referenced once.
const statePayment: BoardState['payment'] = ['ShapePayment$Cash', { note: 'ok' }];
void statePayment;
// The command's own property beside its unwrapped home's: it takes, and needs, both.
const body: MoveHome = { sku: 's-1', home_street: 'Main St', home_zip: '100' };
await shapes.board.commands.moveHome('b1', body);
// @ts-expect-error its own property is required too
const homeOnly: MoveHome = { home_street: 'Main St', home_zip: '100' };
// A node names its type, and a tree narrows by it to the leaf's exact size.
const tree: ShapeTree = { type: 'node', size: 1, children: [{ type: 'leaf', size: '${LONG}' }] };
const sizeOf = (value: ShapeTree): string => (value.type === 'leaf' ? value.size : String(value.size + 1));
// @ts-expect-error a node without its type is no tree
const untyped: ShapeTree = { size: 1, children: [] };
// A payment is its type id and its value, and narrows by the id.
const payment: ShapePayment = ['ShapePayment$Card', { amountMinor: '${LONG}' }];
const amountOf = (value: ShapePayment): string => (value[0] === 'ShapePayment$Card' ? value[1].amountMinor : value[1].note);
void [homeOnly, tree, sizeOf, untyped, payment, amountOf];`,
  );
  directories.push(generated.dir);
  return generated;
});

describe("the shapes the Manifest's writer writes", () => {
  it('are typed whole: flattened unwrapped properties, inline subtype discriminator, prefixItems', async () => {
    const types = (await generation()).read('shapes/types.ts');
    expect(types).toContain(
      `export interface MoveHome {\n  home_street: string;\n  home_zip: string;\n  sku: string;\n}`,
    );
    expect(types).toContain(
      `export interface Node {\n  children: ShapeTree[];\n  size: number;\n  type: 'node';\n}`,
    );
    expect(types).toContain(
      `export type Card = ['ShapePayment$Card', { amountMinor: string; }, ...unknown[]];`,
    );
    expect(types).toContain('export type ShapePayment = Card | Cash;');
  }, 60000);

  it("read and send what Wow's JSON writes, its exact numbers whole, as values of their types", async () => {
    const { output } = await generation();
    const printed = runGenerated(
      output,
      `globalThis.fetch = async (url, init) => {
  requests.push({ url: String(url), body: init?.body ?? null });
  const answer = String(url).endsWith('/state')
    ? '{"version":1,"state":' + ${JSON.stringify(SAMPLES.state)} + '}'
    : ${JSON.stringify(COMMAND_RESULT_JSON)};
  return new Response(answer, { headers: { 'Content-Type': 'application/json' } });
};
const fetcher = new Fetcher({ baseURL: 'http://shapes', headers: {} });
const { ShapesClient } = await import('./shapes/index.js');
const shapes = new ShapesClient({ fetcher });
const state = (await shapes.board.state.get('b1')).state;
await shapes.board.commands.moveHome('b1', { sku: 's-1', home_street: 'Main St', home_zip: '100' });
console.log(JSON.stringify({ state, sent: requests.filter(r => r.body).map(r => r.body) }));`,
    );
    const { state, sent } = JSON.parse(printed);
    expect(state.tree.children[0]).toEqual({ type: 'leaf', size: LONG });
    expect(state.payment).toEqual(['ShapePayment$Card', { amountMinor: LONG }]);
    // The body sent is the one Wow's JSON writes of the command, and reads.
    expect(JSON.parse(sent[0])).toEqual(JSON.parse(SAMPLES.body));
    writeFileSync(
      join(output, 'value.ts'),
      `import type { BoardState } from './index.js';\nexport const state: BoardState = ${JSON.stringify(state)};\n`,
    );
    expect(typeCheck(output, BUNDLER_OPTIONS)).toEqual([]);
  }, 60000);
});
