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
 * The filters of a view a tool writes into a board's panel are read as every
 * other filter the model writes: the same meaning, or refused and no panel.
 */

import { describe, expect, it } from 'vitest';
import {
  AggregationGroupType,
  FilterOperator,
} from '@ahoo-wang/wow-client/dsl';
import type { ToolJsonObject } from '../../src/core/contract.js';
import {
  MemoryViewStore,
  ViewEngine,
  emptyDashboardConfig,
  type DataViewDefinition,
} from '@ahoo-wang/wow-view-engine';
import { memorySource } from '@ahoo-wang/wow-view-engine/testing';
import {
  createViewEngineTools,
  createViewToolRegistry,
} from '../../src/view/index.js';
import { analysisConfig, ordersDefinition } from '../fixtures.js';

/** Orders whose items an analysis may count. */
function ordersWithItems(): DataViewDefinition {
  const base = ordersDefinition();
  return {
    ...base,
    fields: [
      ...base.fields,
      {
        name: 'items',
        label: 'Items',
        kind: 'array',
        elements: [{ name: 'sku', label: 'SKU', kind: 'string' }],
      },
    ],
    analysis: {
      ...base.analysis!,
      elements: [
        {
          path: 'items',
          aggregations: [
            {
              field: 'sku',
              groups: [AggregationGroupType.TERMS],
              functions: [],
              expressionInput: false,
            },
          ],
        },
      ],
    },
  };
}

async function setup() {
  const engine = new ViewEngine({
    resources: [
      { definition: ordersWithItems(), source: memorySource([]) },
      {
        definition: {
          id: 'board',
          kind: 'dashboard',
          title: 'Board',
          views: [
            { id: 'main', title: 'Main', config: emptyDashboardConfig() },
          ],
        },
      },
    ],
    store: new MemoryViewStore(),
  });
  const runtime = await engine.open('system:board:main');
  if (runtime.kind !== 'dashboard') throw new Error('expected dashboard');
  runtime.setBuilding(true);
  const registry = createViewToolRegistry();
  registry.registerSurface({
    kind: 'dashboard',
    targetId: 'board',
    surfaceRole: 'workbench',
    editable: true,
    engine,
    runtime,
  });
  const control = createViewEngineTools({
    registry,
    allowDashboardDraftEdit: true,
  }).find(tool => tool.name === 'dashboard_control')!;
  return {
    panels: () => runtime.getSnapshot().draft.panels,
    add: async (config: unknown) =>
      (await control.execute(
        {
          action: 'add_panel',
          panelSpec: {
            kind: 'view',
            owned: { definitionId: 'orders', config: config as ToolJsonObject },
          },
        },
        { signal: new AbortController().signal },
      )) as ToolJsonObject,
  };
}

const leaf = (operator: string, value?: unknown) => (field: string) => ({
  op: 'and',
  children: [
    {
      field,
      operator,
      ...(value === undefined ? {} : { value }),
    },
  ],
});

/** One filter, as the view's own and as a metric's. */
const PLACES = [
  {
    place: 'an analysis’s filter',
    field: 'warehouse',
    config: (filter: unknown) => ({ ...analysisConfig(), filter }),
    read: (config: Record<string, unknown>) => config.filter,
  },
  {
    place: 'a metric’s filter',
    field: 'warehouse',
    config: (filter: unknown) => ({
      ...analysisConfig(),
      metrics: [{ alias: 'count', type: 'count', filter }],
    }),
    read: (config: Record<string, unknown>) =>
      (config.metrics as { filter: unknown }[])[0].filter,
  },
  {
    place: 'an element’s filter',
    field: 'items.sku',
    config: (filter: unknown) => ({
      ...analysisConfig(),
      elements: [{ path: 'items', filter }],
      groups: [],
      metrics: [{ alias: 'count', type: 'count' }],
    }),
    read: (config: Record<string, unknown>) =>
      (config.elements as { filter: unknown }[])[0].filter,
  },
  {
    place: 'a metric’s filter on an element’s field',
    field: 'items.sku',
    config: (filter: unknown) => ({
      ...analysisConfig(),
      elements: [{ path: 'items' }],
      groups: [],
      metrics: [{ alias: 'count', type: 'count', filter }],
    }),
    read: (config: Record<string, unknown>) =>
      (config.metrics as { filter: unknown }[])[0].filter,
  },
];

describe.each(PLACES)('add_panel with an owned view: $place', row => {
  it.each([
    ['a condition with no value', leaf(FilterOperator.EQ)],
    ['an empty list', leaf(FilterOperator.IN, [])],
    ['an empty fragment', leaf(FilterOperator.CONTAINS, '')],
    [
      'a group giving its conditions two ways',
      { op: 'and', children: [], conditions: [] },
    ],
    [
      'a group whose op and logic differ',
      { op: 'or', logic: 'and', children: [] },
    ],
    ['its conditions under the wrong name', { op: 'and', conditions: [] }],
    ['an operator no group has', { op: 'xor', children: [] }],
    ['a field the data has not', () => leaf(FilterOperator.EQ, 1)('gone')],
    ['text', 'warehouse = CN'],
    ['a list', []],
  ])('adds no panel for %s', async (_, filter) => {
    const { add, panels } = await setup();
    const given = typeof filter === 'function' ? filter(row.field) : filter;
    expect(await add(row.config(given))).toMatchObject({
      ok: false,
      code: expect.stringMatching(/^(invalid_arguments|validation_failed)$/),
    });
    expect(panels()).toEqual([]);
  });

  it('reads a comparison with null as a test for no value', async () => {
    const { add, panels } = await setup();
    expect(
      await add(row.config(leaf(FilterOperator.EQ, null)(row.field))),
    ).toMatchObject({
      ok: true,
    });
    const [panel] = panels() as unknown as {
      owned: { config: Record<string, unknown> };
    }[];
    expect(row.read(panel.owned.config)).toMatchObject({
      children: [{ field: row.field, operator: FilterOperator.IS_NULL }],
    });
  });

  it('keeps a readable filter, and the rest of the view, as written', async () => {
    const { add, panels } = await setup();
    const config = row.config(leaf(FilterOperator.EQ, 'CN')(row.field));
    expect(await add(config)).toMatchObject({ ok: true });
    const [panel] = panels() as unknown as { owned: { config: unknown } }[];
    expect(panel.owned.config).toEqual(config);
  });
});

it('answers, and does not throw, where elements is no list', async () => {
  const { add } = await setup();
  for (const elements of ['x', {}])
    await expect(add({ ...analysisConfig(), elements })).resolves.toBeDefined();
});
