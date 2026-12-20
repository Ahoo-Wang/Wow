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

/** A filter the model writes compiles to the same meaning or is refused. */

import { describe, expect, it, vi } from 'vitest';
import type { ToolJsonObject } from '@ahoo-wang/wow-client/dsl';
import { MemoryViewStore, ViewEngine } from '../../src/index.js';
import type { RecordViewRuntime } from '../../src/runtime/index.js';
import { memorySource } from '../../src/testing/index.js';
import {
  createViewEngineTools,
  createViewToolRegistry,
} from '../../src/tools/index.js';
import { ordersDefinition } from '../fixtures.js';

async function setup() {
  const engine = new ViewEngine({
    resources: [
      {
        definition: ordersDefinition(),
        source: memorySource([
          { id: 'o1', status: 'CANCELLED', amount: 1 },
          { id: 'o2', status: 'PAID', amount: 2 },
          { id: 'o3', status: 'NEW', amount: 3 },
        ]),
      },
    ],
    store: new MemoryViewStore(),
  });
  const runtime = (await engine.open('system:orders:all')) as RecordViewRuntime;
  runtime.apply();
  await vi.waitFor(() =>
    expect(runtime.getSnapshot().result?.data.kind).toBe('record'),
  );
  const registry = createViewToolRegistry();
  registry.registerSurface({
    kind: 'record',
    targetId: 'rec',
    surfaceRole: 'workbench',
    engine,
    runtime,
  });
  const query = createViewEngineTools({ registry }).find(
    tool => tool.name === 'view_query',
  )!;
  const run = async (filter: ToolJsonObject) =>
    (await query.execute(
      { targetId: 'rec', filter },
      { signal: new AbortController().signal },
    )) as ToolJsonObject;
  return { runtime, run };
}

const CANCELLED = { field: 'status', operator: 'eq', value: 'CANCELLED' };

describe('#9912 a filter group keeps its operator', () => {
  it.each([
    ['children', { op: 'nor', children: [CANCELLED] }],
    [
      'operands',
      {
        op: 'nor',
        operands: [{ op: 'eq', field: 'status', value: 'CANCELLED' }],
      },
    ],
    ['conditions', { op: 'nor', conditions: [CANCELLED] }],
    ['an upper-case operator', { op: 'NOR', children: [CANCELLED] }],
  ])('keeps a top-level nor given as %s', async (_n, filter) => {
    const { runtime, run } = await setup();
    const out = await run(filter as ToolJsonObject);
    expect(out.ok).toBe(true);
    expect(runtime.getSnapshot().draft.filter.op).toBe('nor');
    await vi.waitFor(() => {
      const data = runtime.getSnapshot().result?.data;
      const ids =
        data?.kind === 'record' ? data.view.rows.map(row => row.key) : [];
      expect(ids).toEqual(['o2', 'o3']);
    });
  });

  it('keeps or', async () => {
    const { runtime, run } = await setup();
    await run({ op: 'or', children: [CANCELLED] });
    expect(runtime.getSnapshot().draft.filter.op).toBe('or');
  });

  it.each([['xor'], ['not'], [7]])(
    'refuses a group operator %j, and leaves the filter as it was',
    async op => {
      const { runtime, run } = await setup();
      const before = runtime.getSnapshot().draft.filter;
      const out = await run({ op, children: [CANCELLED] } as ToolJsonObject);
      expect(out.code).toBe('invalid_arguments');
      expect(runtime.getSnapshot().draft.filter).toEqual(before);
    },
  );
});
