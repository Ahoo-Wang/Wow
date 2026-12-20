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
 * A value a condition holds on a withheld field is masked wherever a tool
 * shows the condition: a filter's state and every summary alike.
 */

import { describe, expect, it } from 'vitest';
import {
  AggregationFunction,
  AggregationGroupType,
  type ToolJsonObject,
} from '@ahoo-wang/wow-client/dsl';
import {
  MemoryViewStore,
  ViewEngine,
  type AnalysisViewConfig,
  type DashboardField,
  type DashboardViewConfig,
  type DataViewDefinition,
  type FieldDefinition,
  type FilterTree,
} from '../../src/index.js';
import { memorySource } from '../../src/testing/index.js';
import type { ViewRuntime } from '../../src/runtime/index.js';
import {
  createViewEngineTools,
  createViewToolRegistry,
} from '../../src/tools/index.js';
import { REDACTED_VALUE } from '../../src/tools/redact.js';
import {
  analysisConfig,
  dashboardConfig,
  ordersDefinition,
  recordConfig,
} from '../fixtures.js';

/** The value no tool may show. */
const PHONE = '13800001111';
const PRICE = 918273;

/** Orders with a contact, the price it was sold at and its lines. */
function orders(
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

const WITHHELD: readonly [string, DataViewDefinition][] = [
  [
    'declared sensitive',
    orders({ sensitivity: { level: 'pii', comparable: true } }),
  ],
  [
    'masked by the access policy',
    orders({}, { access: { scoped: true, maskedColumns: ['contact'] } }),
  ],
];

const is = (field: string, value: unknown): FilterTree =>
  ({
    op: 'and',
    children: [{ field, operator: 'eq', value }],
  }) as unknown as FilterTree;

/** An engine over `definition`, and the tools over one surface of it. */
function engineOf(
  definition: DataViewDefinition,
  board?: Partial<DashboardViewConfig>,
) {
  return new ViewEngine({
    resources: [
      {
        definition,
        source: memorySource([
          { id: '1', contact: PHONE, price: PRICE, amount: 1 },
        ]),
      },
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

function toolsOver(
  engine: ViewEngine,
  runtime: Awaited<ReturnType<ViewEngine['open']>> | ViewRuntime,
) {
  const registry = createViewToolRegistry();
  registry.registerSurface({
    kind: runtime.kind,
    targetId: 'it',
    surfaceRole: 'workbench',
    engine,
    runtime,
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

describe.each(WITHHELD)('a condition on a field %s', (_how, definition) => {
  const open = (
    filter: FilterTree,
    scopeFilter?: FilterTree,
    title = `Orders · ${PHONE}`,
  ) => {
    const engine = engineOf(definition);
    const runtime = engine.create('orders', {
      title,
      audience: 'personal',
      config: recordConfig({ filter }),
      ...(scopeFilter ? { scopeFilter } : {}),
    });
    return { runtime, call: toolsOver(engine, runtime) };
  };

  it('is named without its value in a record view, its scope and the name it was opened under', async () => {
    const { call } = open(
      {
        op: 'or',
        children: [
          { field: 'contact', operator: 'eq', value: PHONE },
          {
            op: 'nor',
            children: [
              { field: 'contact', operator: 'in', value: [PHONE, 'x'] },
              { field: 'warehouse', operator: 'eq', value: 'CN' },
            ],
          },
        ],
      } as unknown as FilterTree,
      is('contact', PHONE),
    );
    const seen = await call('view_inspect', {
      include: ['fields', 'rows', 'schema'],
    });
    expect(JSON.stringify(seen)).not.toContain(PHONE);
    const query = seen.query as {
      appliedFilterSummary: string[];
      lockedScopeFilterSummary: string[];
    };
    expect(query.appliedFilterSummary.join()).toContain(
      `Contact is ${REDACTED_VALUE}`,
    );
    // What is not withheld is said as it was.
    expect(query.appliedFilterSummary.join()).toContain('CN');
    expect(query.lockedScopeFilterSummary).toEqual([
      `Contact is ${REDACTED_VALUE}`,
    ]);
    expect((seen.target as ToolJsonObject).title).toBe(definition.title);
  });

  it('holds no value to mask where it asks for none, and leaves the name of a view it does not narrow', async () => {
    const { call } = open(
      {
        op: 'and',
        children: [{ field: 'contact', operator: 'is-null' }],
      } as unknown as FilterTree,
      undefined,
      'Without a contact',
    );
    const seen = await call('view_inspect');
    expect(
      (seen.query as { appliedFilterSummary: string[] }).appliedFilterSummary,
    ).toEqual([expect.not.stringContaining(REDACTED_VALUE)]);
    expect((seen.target as ToolJsonObject).title).toBe('Without a contact');
  });

  it('is masked in an analysis: its filter and a metric’s own', async () => {
    const engine = engineOf(definition);
    const runtime = engine.create('orders', {
      title: 'Amounts',
      audience: 'personal',
      config: analysisConfig({
        filter: is('contact', PHONE),
        metrics: [
          { type: 'count', alias: 'theirs', filter: is('contact', PHONE) },
          { type: 'count', alias: 'cn', filter: is('warehouse', 'CN') },
        ],
      } as unknown as Partial<AnalysisViewConfig>),
    });
    const call = toolsOver(engine, runtime);
    const seen = await call('view_inspect');
    expect(JSON.stringify(seen)).not.toContain(PHONE);
    const metrics = (seen.question as ToolJsonObject)
      .metrics as ToolJsonObject[];
    expect(metrics[0]!.filter).toEqual({
      op: 'and',
      children: [{ field: 'contact', operator: 'eq', withheld: true }],
    });
    expect(metrics[1]!.filter).toEqual(is('warehouse', 'CN'));
    // Sent back as it was shown, it is refused, never run over a mask.
    const back = await call('view_query', { analysis: { metrics } });
    expect(back.ok).toBe(false);
  });

  it('is masked in a board’s filter, its answers and its fixed scope', async () => {
    const engine = engineOf(definition, {
      fields: [
        {
          name: 'who',
          label: 'Who',
          kind: 'string',
          default: [PHONE],
          required: true,
          options: [{ value: PHONE, label: `Li ${PHONE}` }],
        } as DashboardField,
        { name: 'where', label: 'Where', kind: 'string' } as DashboardField,
      ],
      fixed: is('who', PHONE),
      panels: [
        {
          id: 'p1',
          kind: 'view',
          instanceId: 'system:orders:all',
          bindings: [
            { dashboardField: 'who', panelField: 'contact' },
            { dashboardField: 'where', panelField: 'warehouse' },
          ],
          layout: { x: 0, y: 0, w: 6, h: 4 },
        },
      ],
    } as unknown as Partial<DashboardViewConfig>);
    const runtime = await engine.open('b1');
    if (runtime.kind !== 'dashboard') throw new Error('expected dashboard');
    await expect
      .poll(() => runtime.wiredFields('who').length, { timeout: 2_000 })
      .toBe(1);
    const call = toolsOver(engine, runtime);
    const answers = [
      await call('view_inspect', { panelId: 'p1', include: ['panels'] }),
      await call('dashboard_control', {
        action: 'set_filter',
        filterName: 'who',
        filterValue: [PHONE],
      }),
      await call('dashboard_control', { action: 'clear_filters' }),
    ];
    expect(answers.map(answer => answer.ok)).toEqual([true, true, true]);
    expect(JSON.stringify(answers)).not.toContain(PHONE);
    expect((answers[0]!.filters as ToolJsonObject[])[0]!.value).toBe(
      REDACTED_VALUE,
    );
    expect(answers[1]!.value).toBe(REDACTED_VALUE);
    expect((answers[2]!.filters as ToolJsonObject).who).toBe(REDACTED_VALUE);
    expect(answers[0]!.fixedScopeSummary).toEqual([`Who is ${REDACTED_VALUE}`]);
    // The mask itself is no value to set.
    expect(
      await call('dashboard_control', {
        action: 'set_filter',
        filterName: 'who',
        filterValue: [REDACTED_VALUE],
      }),
    ).toMatchObject({ ok: false, code: 'invalid_arguments' });
    expect(runtime.getSnapshot().filters.values.who).toEqual([PHONE]);
    // A filter that is not withheld is shown as it is.
    expect(
      (
        await call('dashboard_control', {
          action: 'set_filter',
          filterName: 'where',
          filterValue: ['CN'],
        })
      ).value,
    ).toEqual(['CN']);
  });
});

describe('a withheld condition inside another', () => {
  const definition = orders({});

  it('is masked in a predicate over an array’s elements, the others said', async () => {
    const engine = engineOf(definition);
    const runtime = engine.create('orders', {
      title: 'Orders',
      audience: 'personal',
      config: recordConfig({
        filter: {
          op: 'and',
          children: [
            {
              field: 'lines',
              operator: 'element-match',
              value: {
                op: 'and',
                children: [
                  { field: 'lines.buyer', operator: 'eq', value: PHONE },
                  { field: 'lines.sku', operator: 'eq', value: 'sku-7' },
                ],
              },
            },
          ],
        } as unknown as FilterTree,
      }),
    });
    const seen = await toolsOver(engine, runtime)('view_inspect');
    expect(JSON.stringify(seen)).not.toContain(PHONE);
    const [line] = (seen.query as { appliedFilterSummary: string[] })
      .appliedFilterSummary;
    expect(line).toContain(`Buyer is ${REDACTED_VALUE}`);
    expect(line).toContain('sku-7');
  });

  it('is masked in what an analysis keeps its groups by', async () => {
    const engine = engineOf(definition);
    const runtime = engine.create('orders', {
      title: 'Prices',
      audience: 'personal',
      config: analysisConfig({
        metrics: [
          { type: 'count', alias: 'n' },
          {
            type: 'numeric',
            alias: 'top',
            function: 'max',
            expression: { type: 'field', field: 'price' },
          },
        ],
        having: {
          type: 'and',
          operands: [
            { type: 'condition', metric: 'top', operator: 'gt', value: PRICE },
            { type: 'condition', metric: 'n', operator: 'gt', value: 41 },
          ],
        },
      } as unknown as Partial<AnalysisViewConfig>),
    });
    const seen = await toolsOver(engine, runtime)('view_inspect');
    expect(JSON.stringify(seen)).not.toContain(String(PRICE));
    expect((seen.question as ToolJsonObject).having).toMatchObject({
      operands: [
        { metric: 'top', operator: 'gt', withheld: true },
        { metric: 'n', operator: 'gt', value: 41 },
      ],
    });
  });
});
