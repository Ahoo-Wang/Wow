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

/*
 * A filter the model writes may say what Wow answers anyway: only what is not
 * deleted. Where the view declares no deletion field, the assistant's view
 * tools drop such a condition, so they too read where Wow reads one: at the
 * root and down its AND chain, by a copy of their own of the rule the engine
 * keeps in its `model/deletionScope.ts`. These hold the copy to the engine:
 * what a view shows is what the engine's source answers the filter as given.
 */

import {
  DeletionState,
  FilterOperator,
  type FilterExpression,
} from '@ahoo-wang/wow-client/dsl';
import {
  MemoryViewStore,
  ViewEngine,
  type RecordViewRuntime,
} from '@ahoo-wang/wow-view-engine';
import { memorySource } from '@ahoo-wang/wow-view-engine/testing';
import { describe, expect, it, vi } from 'vitest';
import type { ToolJsonObject } from '../../src/core/contract.js';
import {
  createViewEngineTools,
  createViewToolRegistry,
} from '../../src/view/index.js';
import { ordersDefinition } from '../fixtures.js';

const ORDERS = [
  { id: 'o1', status: 'PAID', deleted: false },
  { id: 'o2', status: 'NEW', deleted: false },
  { id: 'o3', status: 'PAID', deleted: true },
];

/** The orders a record view shows once the assistant applied `filter`; its refusal otherwise. */
async function viewed(filter: FilterExpression): Promise<unknown> {
  const engine = new ViewEngine({
    resources: [
      { definition: ordersDefinition(), source: memorySource(ORDERS) },
    ],
    store: new MemoryViewStore(),
  });
  const runtime = (await engine.open('system:orders:all')) as RecordViewRuntime;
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
  const answer = (await query.execute(
    { targetId: 'rec', filter: filter as unknown as ToolJsonObject },
    { signal: new AbortController().signal },
  )) as ToolJsonObject;
  if (answer.ok !== true) return answer.code;
  await vi.waitFor(() =>
    expect(runtime.getSnapshot().result?.data.kind).toBe('record'),
  );
  const data = runtime.getSnapshot().result?.data;
  return data?.kind === 'record' ? data.view.rows.map(row => row.key) : [];
}

const answered = async (filter: FilterExpression) =>
  (await memorySource(ORDERS).paged({ filter })).list.map(
    row => (row as { id: string }).id,
  );

const paid: FilterExpression = {
  op: FilterOperator.EQ,
  field: 'status',
  value: 'PAID',
};
const active: FilterExpression = {
  op: FilterOperator.DELETION,
  state: DeletionState.ACTIVE,
};
const and = (...operands: FilterExpression[]): FilterExpression => ({
  op: FilterOperator.AND,
  operands,
});
const or = (...operands: FilterExpression[]): FilterExpression => ({
  op: FilterOperator.OR,
  operands,
});

describe('a condition on what is not deleted, over a view that declares no deletion field', () => {
  it.each<[string, FilterExpression, string[]]>([
    ['at the root', active, ['o1', 'o2']],
    ['in the root AND', and(paid, active), ['o1']],
    ['down the AND chain', and(paid, and(active)), ['o1']],
  ])('is what Wow answers anyway %s', async (_where, filter, orders) => {
    expect(await answered(filter)).toEqual(orders);
    expect(await viewed(filter)).toEqual(orders);
  });

  it.each<[string, FilterExpression]>([
    ['under OR', or(paid, active)],
    ['under OR inside the AND chain', and(or(paid, active))],
    ['under NOR', { op: FilterOperator.NOR, operands: [active] }],
  ])('is kept, and so refused, %s', async (_where, filter) => {
    expect(await viewed(filter)).toBe('validation_failed');
  });
});
