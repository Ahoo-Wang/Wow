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

/** Orders with withheld fields, and the tools over one surface of them. */

import {
  AggregationFunction,
  AggregationGroupType,
} from '@ahoo-wang/wow-client/dsl';
import type { ToolJsonObject } from '../../src/core/contract.js';
import {
  MemoryViewStore,
  ViewEngine,
  type DashboardViewConfig,
  type DataViewDefinition,
  type FieldDefinition,
  type FilterTree,
} from '@ahoo-wang/wow-view-engine';
import { memorySource } from '@ahoo-wang/wow-view-engine/testing';
import type { ViewRuntime } from '@ahoo-wang/wow-view-engine';
import {
  createViewEngineTools,
  createViewToolRegistry,
} from '../../src/view/index.js';
import { dashboardConfig, ordersDefinition } from '../fixtures.js';

/** The value no tool may show. */
export const PHONE = '13800001111';
export const PRICE = 918273;

/** Orders with a contact, the price it was sold at and its lines. */
export function orders(
  contact: Partial<FieldDefinition>,
  more: Partial<DataViewDefinition> = {},
): DataViewDefinition {
  const base = ordersDefinition();
  return {
    ...base,
    fields: [
      ...base.fields,
      { name: 'contact', label: 'Contact', kind: 'string', ...contact },
      {
        name: 'price',
        label: 'Price',
        kind: 'number',
        sensitivity: { level: 'confidential', comparable: true },
      },
      {
        name: 'lines',
        label: 'Lines',
        kind: 'elementMatch',
        elements: [
          { name: 'sku', label: 'SKU', kind: 'string' },
          {
            name: 'buyer',
            label: 'Buyer',
            kind: 'string',
            sensitivity: { level: 'pii', comparable: true },
          },
        ],
      },
    ],
    analysis: {
      ...base.analysis!,
      having: true,
      fields: [
        ...base.analysis!.fields,
        {
          field: 'price',
          groups: [],
          functions: [AggregationFunction.MAX],
        },
        {
          field: 'contact',
          groups: [AggregationGroupType.TERMS],
          functions: [],
          expressionInput: false,
        },
      ],
    },
    ...more,
  } as DataViewDefinition;
}

export const WITHHELD: readonly [string, DataViewDefinition][] = [
  [
    'declared sensitive',
    orders({ sensitivity: { level: 'pii', comparable: true } }),
  ],
  [
    'masked by the access policy',
    orders({}, { access: { scoped: true, maskedColumns: ['contact'] } }),
  ],
];

export const is = (field: string, value: unknown): FilterTree =>
  ({
    op: 'and',
    children: [{ field, operator: 'eq', value }],
  }) as unknown as FilterTree;

/** An engine over `definition`, and the tools over one surface of it. */
export function engineOf(
  definition: DataViewDefinition,
  board?: Partial<DashboardViewConfig>,
  others: readonly DataViewDefinition[] = [],
) {
  return new ViewEngine({
    resources: [
      {
        definition,
        source: memorySource([
          { id: '1', contact: PHONE, price: PRICE, amount: 1 },
        ]),
      },
      ...others.map(other => ({ definition: other, source: memorySource([]) })),
      { definition: { id: 'board', kind: 'dashboard', title: 'Board' } },
    ],
    store: new MemoryViewStore({
      instances: board
        ? [
            {
              id: 'b1',
              definitionId: 'board',
              title: 'Main',
              scope: 'personal',
              revision: '1',
              config: dashboardConfig(board),
            },
          ]
        : [],
    }),
  });
}

export function toolsOver(
  engine: ViewEngine,
  runtime: Awaited<ReturnType<ViewEngine['open']>> | ViewRuntime,
  more: object = {},
) {
  const registry = createViewToolRegistry();
  registry.registerSurface({
    kind: runtime.kind,
    targetId: 'it',
    surfaceRole: 'workbench',
    engine,
    runtime,
    ...more,
  } as Parameters<typeof registry.registerSurface>[0]);
  const tools = createViewEngineTools({
    registry,
    allowDashboardDraftEdit: true,
  });
  return async (name: string, args: ToolJsonObject = {}) =>
    (await tools
      .find(tool => tool.name === name)!
      .execute(args, {
        signal: new AbortController().signal,
      })) as ToolJsonObject;
}

/** A stored board of `config` open over orders, its panels' views known. */
export async function openBoard(
  config: Partial<DashboardViewConfig>,
  definition = orders({ sensitivity: { level: 'pii', comparable: true } }),
  others: readonly DataViewDefinition[] = [],
) {
  const engine = engineOf(definition, config, others);
  const runtime = await engine.open('b1');
  if (runtime.kind !== 'dashboard') throw new Error('expected dashboard');
  await runtime.ready();
  return { engine, runtime, call: toolsOver(engine, runtime) };
}
