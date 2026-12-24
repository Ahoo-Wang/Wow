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

import { describe, expect, it, vi } from 'vitest';
import {
  type QueryModelDescriptor,
  AggregationFunction,
  AggregationGroupType,
  FilterOperator,
  SortDirection,
  AggregationMetricType,
  AggregationExpressionType,
  AggregationExpressionOperator,
  SearchMode,
} from '@ahoo-wang/wow-client/dsl';
import {
  builtinFieldKindRegistry,
  defaultRecordConfig,
  MemoryViewStore,
  ViewEngine,
  type AnalysisViewConfig,
  type DashboardFilters,
  type DashboardPanel,
  type DashboardViewConfig,
  type DataViewDefinition,
  type ViewInstance,
} from '../src/index.js';
import { recordProjection } from '../src/record/compile.js';
import {
  narrowDefinition,
  withCanonicalNames,
} from '../src/capabilities/index.js';
import { withCanonicalPanelFields } from '../src/dashboard/panelFieldNames.js';
import { DashboardViewRuntime } from '../src/runtime/dashboardRuntime.js';
import { DataViewRuntime } from '../src/runtime/viewRuntime.js';
import { canonicalBoard } from '../src/runtime/dashboard/canonical.js';
import type { PanelView } from '../src/runtime/dashboard/children.js';
import { DESCRIBE_DEADLINE_MS } from '../src/capabilities/cache.js';
import {
  analysisConfig,
  dashboardConfig,
  deferred,
  nextTask,
  ordersDefinition,
  overviewDefinition,
  recordConfig,
  testEnvironment,
  testSource,
  resourcesOf,
} from './fixtures.js';
import {
  describedField,
  ordersDescriptor,
  read,
} from './fixtures/descriptor.js';

/**
 * Orders whose `amount` the service renamed to `total`: it lists `total`,
 * with `amount` as an alias (#3519).
 */
function renamedDescriptor(): QueryModelDescriptor {
  const base = ordersDescriptor();
  return {
    ...base,
    fields: base.fields.map(field =>
      field.path === 'amount'
        ? { ...describedField('total'), aliases: ['amount'] }
        : field,
    ),
  };
}

describe('a field the definition names by an alias', () => {
  it('is renamed to the path, with everything that names it, and noted', () => {
    const declared: DataViewDefinition = {
      ...ordersDefinition(),
      fieldGroups: [{ id: 'money', label: 'Money', fields: ['amount'] }],
      access: {
        scoped: true,
        maskedColumns: ['amount'],
        joinMasks: [{ source: 'wms.w', columns: ['amount'] }],
      },
    };
    const { definition, findings } = narrowDefinition(
      declared,
      renamedDescriptor(),
      builtinFieldKindRegistry,
    );

    expect(definition.fields.map(field => field.name)).toEqual([
      'id',
      'warehouse',
      'status',
      'total',
    ]);
    expect(definition.fields[3].label).toBe('Amount');
    expect(definition.fieldGroups?.[0].fields).toEqual(['total']);
    expect(definition.access).toEqual({
      scoped: true,
      maskedColumns: ['total'],
      joinMasks: [{ source: 'wms.w', columns: ['total'] }],
    });
    expect(definition.analysis?.fields.map(entry => entry.field)).toEqual([
      'warehouse',
      'total',
    ]);
    expect(definition.views?.[0].config).toMatchObject({
      table: { columns: [{ field: 'id' }, { field: 'total' }] },
    });
    expect(definition.narrowing?.renamed).toEqual({ amount: 'total' });
    expect(findings).toEqual([
      {
        code: 'capability.field.alias',
        severity: 'note',
        path: ['fields', 3],
        params: { field: 'amount', path: 'total' },
      },
    ]);
    // A page asks for what the source answers by.
    expect(
      recordProjection(
        definition,
        withCanonicalNames(recordConfig(), { amount: 'total' }),
      ).include,
    ).toContain('total');
  });

  it('reads a config saved under the alias under the path', () => {
    const renamed = { amount: 'total' };
    const record = withCanonicalNames(
      recordConfig({
        filter: {
          op: 'and',
          children: [
            {
              op: 'or',
              children: [
                { field: 'amount', operator: FilterOperator.GT, value: 10 },
              ],
            },
          ],
        },
        sort: [{ field: 'amount', direction: SortDirection.DESC }],
        summaries: [{ field: 'amount', function: AggregationFunction.SUM }],
        card: { title: 'id', fields: ['amount'], image: 'amount' },
      }),
      renamed,
    );
    expect(record).toMatchObject({
      filter: {
        children: [
          {
            children: [
              { field: 'total', operator: FilterOperator.GT, value: 10 },
            ],
          },
        ],
      },
      sort: [{ field: 'total', direction: SortDirection.DESC }],
      summaries: [{ field: 'total', function: AggregationFunction.SUM }],
      table: { columns: [{ field: 'id' }, { field: 'total' }] },
      card: { title: 'id', fields: ['total'], image: 'total' },
    });

    const analysis = withCanonicalNames(
      analysisConfig({
        groups: [
          {
            alias: 'a',
            field: 'amount',
            type: AggregationGroupType.HISTOGRAM,
            interval: 10,
          },
        ],
        metrics: [
          {
            alias: 'sum',
            type: AggregationMetricType.NUMERIC,
            function: AggregationFunction.SUM,
            expression: {
              type: AggregationExpressionType.BINARY,
              operator: AggregationExpressionOperator.ADD,
              left: { type: AggregationExpressionType.FIELD, field: 'amount' },
              right: { type: AggregationExpressionType.CONSTANT, value: 1 },
            },
            filter: {
              op: 'and',
              children: [
                { field: 'amount', operator: FilterOperator.GT, value: 0 },
              ],
            },
          },
          { alias: 'any', type: AggregationMetricType.ANY, field: 'amount' },
        ],
      }),
      renamed,
    );
    expect(analysis).toMatchObject({
      groups: [{ field: 'total' }],
      metrics: [
        {
          expression: { left: { field: 'total' } },
          filter: { children: [{ field: 'total' }] },
        },
        { field: 'total' },
      ],
    });
    // Nothing to rename: the same config back.
    const plain = recordConfig({
      table: { columns: [{ field: 'id' }] },
      card: { title: 'id', fields: [] },
    });
    expect(withCanonicalNames(plain, renamed)).toBe(plain);
    expect(withCanonicalNames(plain, {})).toBe(plain);
  });

  it('opens a view saved under the alias under the path, not dirty, and asks by it', async () => {
    const saved: ViewInstance = {
      id: 'by-amount',
      definitionId: 'orders',
      title: 'By amount',
      scope: 'personal',
      revision: '1',
      config: recordConfig({
        sort: [{ field: 'amount', direction: SortDirection.DESC }],
      }),
    };
    const descriptor = renamedDescriptor();
    const paged = vi.fn(() =>
      Promise.resolve({ total: 0, exact: true, list: [] }),
    );
    const engine = new ViewEngine({
      resources: resourcesOf([ordersDefinition()], () =>
        testSource({
          paged,
          describe: () => Promise.resolve(read(descriptor)),
        }),
      ),
      store: new MemoryViewStore({ instances: [saved] }),
    });

    const runtime = await engine.open('by-amount');
    await nextTask();

    const state = runtime.getSnapshot();
    expect(state.issues).toEqual([]);
    expect(state.dirty).toBe(false);
    expect(paged).toHaveBeenCalledWith(
      expect.objectContaining({
        sort: [
          { field: 'total', direction: SortDirection.DESC },
          { field: 'id', direction: SortDirection.DESC },
        ],
      }),
      { signal: expect.any(AbortSignal) },
    );
  });

  it('reloads a view another writer saved under the alias under the path, as opening reads it (#9067)', async () => {
    const byPath: ViewInstance = {
      id: 'by-amount',
      definitionId: 'orders',
      title: 'By amount',
      scope: 'personal',
      revision: '1',
      config: recordConfig(),
    };
    const descriptor = renamedDescriptor();
    const engine = new ViewEngine({
      resources: resourcesOf([ordersDefinition()], () =>
        testSource({ describe: () => Promise.resolve(read(descriptor)) }),
      ),
      store: new MemoryViewStore({ instances: [byPath] }),
    });
    const runtime = await engine.open('by-amount');
    await nextTask();
    if (!(runtime instanceof DataViewRuntime))
      throw new Error('expected a data view');

    // What 「重新载入」 hands it: a revision sorted by the alias.
    runtime.adoptSaved({
      ...byPath,
      revision: '2',
      config: recordConfig({
        sort: [{ field: 'amount', direction: SortDirection.DESC }],
      }),
    });

    const state = runtime.getSnapshot();
    expect(state.issues).toEqual([]);
    expect(state.dirty).toBe(false);
    expect(state.draft).toMatchObject({
      sort: [{ field: 'total', direction: SortDirection.DESC }],
    });
    expect(state.saved?.config).toEqual(state.draft);
  });

  it('keeps an open aliased view clean when its baseline moves elsewhere (#9131)', async () => {
    const byAlias: ViewInstance = {
      id: 'by-amount',
      definitionId: 'orders',
      title: 'By amount',
      scope: 'personal',
      revision: '1',
      config: recordConfig({
        sort: [{ field: 'amount', direction: SortDirection.DESC }],
      }),
    };
    const descriptor = renamedDescriptor();
    const engine = new ViewEngine({
      resources: resourcesOf([ordersDefinition()], () =>
        testSource({ describe: () => Promise.resolve(read(descriptor)) }),
      ),
      store: new MemoryViewStore({ instances: [byAlias] }),
    });
    const runtime = await engine.open('by-amount');
    await nextTask();
    expect(runtime.getSnapshot().dirty).toBe(false);

    // Renaming from the list moves the baseline while the stored config still
    // holds the alias: reading it through `readSaved` keeps the view clean.
    await engine.rename('by-amount', 'Renamed');
    const renamed = runtime.getSnapshot();
    expect(renamed.title).toBe('Renamed');
    expect(renamed.dirty).toBe(false);
    expect(renamed.saved?.config).toMatchObject({
      sort: [{ field: 'total', direction: SortDirection.DESC }],
    });

    // Reverting after an edit puts back the canonical config, which admits.
    runtime.edit({ pageSize: 50 });
    expect(runtime.getSnapshot().dirty).toBe(true);
    runtime.revert();
    expect(runtime.getSnapshot().dirty).toBe(false);
    expect(runtime.getSnapshot().issues).toEqual([]);
    expect(runtime.getSnapshot().draft).toMatchObject({
      sort: [{ field: 'total', direction: SortDirection.DESC }],
    });
  });

  it('renames an open view when a new version starts naming a field by its path', async () => {
    const saved: ViewInstance = {
      id: 'by-amount',
      definitionId: 'orders',
      title: 'By amount',
      scope: 'personal',
      revision: '1',
      config: recordConfig({
        sort: [{ field: 'amount', direction: SortDirection.DESC }],
      }),
    };
    const describe = vi
      .fn()
      .mockResolvedValueOnce(read(ordersDescriptor()))
      .mockResolvedValueOnce(
        read({ ...renamedDescriptor(), version: 'sha256:orders-2' }),
      );
    const clock = testEnvironment();
    const engine = new ViewEngine({
      resources: resourcesOf([ordersDefinition()], () =>
        testSource({ describe }),
      ),
      store: new MemoryViewStore({ instances: [saved] }),
      environment: clock.environment,
    });
    const runtime = await engine.open('by-amount');
    await nextTask();

    clock.advance(5 * 60 * 1000);
    runtime.refresh();
    await nextTask();

    const state = runtime.getSnapshot();
    expect(state.draft).toMatchObject({
      sort: [{ field: 'total', direction: SortDirection.DESC }],
    });
    expect(state.applied).toMatchObject({
      sort: [{ field: 'total', direction: SortDirection.DESC }],
    });
    expect(state.saved?.config).toMatchObject({
      sort: [{ field: 'total', direction: SortDirection.DESC }],
    });
    expect(state.dirty).toBe(false);
  });

  it('leaves a held config that is no config of its kind unrenamed when a late descriptor renames, for admission (#9068)', async () => {
    const saved: ViewInstance = {
      id: 'broken',
      definitionId: 'orders',
      title: 'Broken',
      scope: 'personal',
      revision: '1',
      config: {
        ...recordConfig({
          sort: [{ field: 'amount', direction: SortDirection.DESC }],
        }),
        table: 'oops',
      } as unknown as ViewInstance['config'],
    };
    const late = deferred<ReturnType<typeof read>>();
    const clock = testEnvironment();
    const engine = new ViewEngine({
      resources: resourcesOf([ordersDefinition()], () =>
        testSource({ describe: () => late.promise }),
      ),
      store: new MemoryViewStore({ instances: [saved] }),
      environment: clock.environment,
    });
    // Past the deadline the view opens on the definition as declared; the
    // descriptor that lands later renames `amount` to `total`.
    const opening = engine.open('broken');
    await nextTask();
    clock.advance(DESCRIBE_DEADLINE_MS + 1);
    const runtime = await opening;
    if (!(runtime instanceof DataViewRuntime))
      throw new Error('expected a data view');
    late.resolve(read(renamedDescriptor()));
    await nextTask();

    // Refused in admission's words, held as it was stored — not a refusal
    // of the definition carrying a TypeError's text.
    const codes = runtime.getSnapshot().issues.map(found => found.code);
    expect(codes).toContain('record.table.invalid');
    expect(codes).not.toContain('view.definition.invalid');
    expect(runtime.getSnapshot().draft).toEqual(saved.config);

    // A repaired revision taken whole is then read under the path and
    // admitted.
    runtime.adoptSaved({ ...saved, revision: '2', config: recordConfig() });
    expect(runtime.getSnapshot().issues).toEqual([]);
  });

  it('matches a search field and an element field by an alias too', () => {
    const declared = ordersDefinition({
      fields: [
        ...ordersDefinition().fields,
        {
          name: 'items',
          label: 'Items',
          kind: 'elementMatch',
          elements: [{ name: 'code', label: 'Code', kind: 'string' }],
        },
        {
          name: 'q',
          label: 'Search',
          kind: 'search',
          searchFields: ['amount'],
        },
      ],
      analysis: {
        count: true,
        fields: [],
        elements: [
          {
            path: 'items',
            aggregations: [
              {
                field: 'code',
                groups: [AggregationGroupType.TERMS],
                functions: [AggregationFunction.SUM],
              },
            ],
          },
        ],
      },
    });
    const base = renamedDescriptor();
    const descriptor: QueryModelDescriptor = {
      ...base,
      fields: [
        ...base.fields,
        describedField('items'),
        {
          ...describedField('items.sku', { scope: 'items' }),
          aliases: ['items.code'],
        },
      ],
      elements: [{ path: 'items', filter: true, aggregate: true }],
      record: {
        ...base.record,
        search: { modes: [SearchMode.TERMS] as never, fields: ['total'] },
      },
    };
    const { definition } = narrowDefinition(
      declared,
      descriptor,
      builtinFieldKindRegistry,
    );

    const items = definition.fields.find(field => field.name === 'items');
    expect(items?.elements?.[0].name).toBe('sku');
    expect(
      definition.fields.find(field => field.name === 'q')?.searchFields,
    ).toEqual(['total']);
    expect(definition.analysis?.elements?.[0].aggregations[0].field).toBe(
      'sku',
    );
    expect(definition.narrowing?.renamed).toEqual({
      amount: 'total',
      'items.code': 'items.sku',
    });
  });
});

describe('a definition whose record defaults name a field by an alias', () => {
  it('starts a view under the path', () => {
    const declared = ordersDefinition({
      record: {
        rowKey: 'id',
        paging: 'paged',
        layouts: ['table', 'card'],
        defaults: {
          filter: {
            op: 'and',
            children: [
              { field: 'amount', operator: FilterOperator.GT, value: 0 },
            ],
          },
          sort: [{ field: 'amount', direction: SortDirection.DESC }],
          summaries: [{ field: 'amount', function: AggregationFunction.SUM }],
          table: { columns: [{ field: 'id' }, { field: 'amount' }] },
          card: { title: 'id', fields: ['amount'] },
        },
      },
    });
    const { definition } = narrowDefinition(
      declared,
      renamedDescriptor(),
      builtinFieldKindRegistry,
    );

    expect(definition.record?.defaults).toEqual({
      filter: {
        op: 'and',
        children: [{ field: 'total', operator: FilterOperator.GT, value: 0 }],
      },
      sort: [{ field: 'total', direction: SortDirection.DESC }],
      summaries: [{ field: 'total', function: AggregationFunction.SUM }],
      table: { columns: [{ field: 'id' }, { field: 'total' }] },
      card: { title: 'id', fields: ['total'] },
    });
    expect(defaultRecordConfig(definition)).toMatchObject({
      sort: [{ field: 'total', direction: SortDirection.DESC }],
      table: { columns: [{ field: 'id' }, { field: 'total' }] },
    });
  });

  it('keeps defaults that name no alias as they are', () => {
    const defaults = { pageSize: 50, sort: [] };
    const declared = ordersDefinition({
      record: {
        rowKey: 'id',
        paging: 'paged',
        layouts: ['table'],
        defaults,
      },
    });
    const { definition } = narrowDefinition(
      declared,
      renamedDescriptor(),
      builtinFieldKindRegistry,
    );
    expect(definition.record?.defaults).toBe(defaults);
  });
});

describe('a board that names a panel field by an alias', () => {
  const renamed = { amount: 'total' };

  /** A board saved beside a list of orders, opened over renamed orders. */
  async function openBoard(
    board: DashboardViewConfig,
    filters?: DashboardFilters,
  ): Promise<DashboardViewRuntime> {
    const list: ViewInstance = {
      id: 'orders-list',
      definitionId: 'orders',
      title: 'Orders',
      scope: 'shared',
      revision: '1',
      config: recordConfig({
        sort: [{ field: 'amount', direction: SortDirection.DESC }],
      }),
    };
    const descriptor = renamedDescriptor();
    const store = new MemoryViewStore({ instances: [list] });
    const engine = new ViewEngine({
      resources: resourcesOf([ordersDefinition(), overviewDefinition()], () =>
        testSource({ describe: () => Promise.resolve(read(descriptor)) }),
      ),
      store,
    });
    const saved = await store.create(
      {
        definitionId: 'overview',
        title: 'Board',
        scope: 'shared',
        config: board,
      },
      { requestId: 'board' },
    );
    const runtime = await engine.open(saved.id, filters ? { filters } : {});
    await nextTask();
    if (!(runtime instanceof DashboardViewRuntime))
      throw new Error('expected a dashboard');
    return runtime;
  }

  it('reads every name it gives the field under the path', () => {
    const panel = {
      id: 'a',
      kind: 'view',
      instanceId: 'orders-list',
      layout: { x: 0, y: 0, w: 8, h: 4 },
      bindings: [
        { dashboardField: 'min', panelField: 'amount' },
        { dashboardField: 'region', panelField: 'warehouse', auto: true },
        { dashboardField: 'broken' },
        'not a binding',
      ],
      click: {
        kind: 'url',
        url: '/orders?amount={{ amount }}&w={{warehouse}}',
      },
    } as unknown as DashboardPanel;
    const toDashboard = {
      ...panel,
      id: 'b',
      click: {
        kind: 'dashboard',
        instanceId: 'other',
        values: {
          size: { dimension: 'amount' },
          region: { filter: 'region' },
          odd: 'not a source',
        },
      },
    } as unknown as DashboardPanel;
    const owned = {
      id: 'c',
      kind: 'view',
      owned: { definitionId: 'orders', config: analysisConfig() },
      layout: { x: 8, y: 0, w: 8, h: 4 },
      bindings: [],
    } as unknown as DashboardPanel;
    const heading = {
      id: 'h',
      kind: 'heading',
      content: 'Orders',
      layout: { x: 0, y: 4, w: 24, h: 1 },
    } as DashboardPanel;
    const config = dashboardConfig({
      panels: [heading, panel, toDashboard, owned],
    });
    const ownedView = vi.fn((view: ReturnType<typeof analysisConfig>) => ({
      ...view,
      title: 'renamed',
    }));

    const next = withCanonicalPanelFields(config, () => renamed, ownedView);

    expect(next.panels[0]).toBe(heading);
    expect(next.panels[1]).toMatchObject({
      bindings: [
        { dashboardField: 'min', panelField: 'total' },
        { dashboardField: 'region', panelField: 'warehouse', auto: true },
        { dashboardField: 'broken' },
        'not a binding',
      ],
      click: { url: '/orders?amount={{ total }}&w={{warehouse}}' },
    });
    expect(next.panels[2]).toMatchObject({
      click: {
        values: {
          size: { dimension: 'total' },
          region: { filter: 'region' },
          odd: 'not a source',
        },
      },
    });
    expect(ownedView).toHaveBeenCalledWith(analysisConfig(), renamed);
    expect(next.panels[3]).toMatchObject({
      owned: { config: { title: 'renamed' } },
    });
    // The config itself back when nothing is renamed, or not known yet.
    const plain = dashboardConfig({ panels: [heading, toDashboard] });
    expect(withCanonicalPanelFields(plain, () => ({}), ownedView)).toBe(plain);
    expect(withCanonicalPanelFields(config, () => null, ownedView)).toBe(
      config,
    );
    expect(
      withCanonicalPanelFields(
        dashboardConfig({ panels: [heading] }),
        () => renamed,
        ownedView,
      ).panels[0],
    ).toBe(heading);
  });

  it('opens clean, narrows its panels through the path and is saved under it', async () => {
    const board = dashboardConfig({
      fields: [{ name: 'min', label: 'Min', kind: 'number' }],
      panels: [
        {
          id: 'list',
          kind: 'view',
          instanceId: 'orders-list',
          bindings: [{ dashboardField: 'min', panelField: 'amount' }],
          layout: { x: 0, y: 0, w: 12, h: 4 },
        },
        {
          id: 'owned',
          kind: 'view',
          owned: {
            definitionId: 'orders',
            config: analysisConfig({
              metrics: [
                {
                  alias: 'sum',
                  type: AggregationMetricType.NUMERIC,
                  function: AggregationFunction.SUM,
                  expression: {
                    type: AggregationExpressionType.FIELD,
                    field: 'amount',
                  },
                },
              ],
            }),
          },
          bindings: [{ dashboardField: 'min', panelField: 'amount' }],
          layout: { x: 12, y: 0, w: 12, h: 4 },
        },
      ],
    });
    const runtime = await openBoard(board, { values: { min: [10] } });

    const state = runtime.getSnapshot();
    expect(state.issues).toEqual([]);
    expect(state.dirty).toBe(false);
    for (const config of [state.draft, state.applied, state.saved?.config])
      expect(config).toMatchObject({
        panels: [
          { bindings: [{ dashboardField: 'min', panelField: 'total' }] },
          {
            bindings: [{ dashboardField: 'min', panelField: 'total' }],
            owned: {
              config: {
                metrics: [
                  {
                    expression: {
                      type: AggregationExpressionType.FIELD,
                      field: 'total',
                    },
                  },
                ],
              },
            },
          },
        ],
      });

    for (const panel of runtime.getSnapshot().panels)
      expect(panel.runtime?.scopeFilter).toMatchObject({
        children: [
          {
            children: [
              { field: 'total', operator: FilterOperator.IN, value: [10] },
            ],
          },
        ],
      });
  });

  it('leaves a view it owns that is no config as it is, for admission', () => {
    const broken = { kind: 'analysis' } as unknown as AnalysisViewConfig;
    const config = dashboardConfig({
      panels: [
        {
          id: 'owned',
          kind: 'view',
          owned: { definitionId: 'orders', config: broken },
          bindings: [{ dashboardField: 'min', panelField: 'amount' }],
          layout: { x: 0, y: 0, w: 12, h: 4 },
        },
      ],
    });
    const read = canonicalBoard(
      () =>
        ({ definition: { narrowing: { renamed } } }) as unknown as PanelView,
      {},
    );
    expect(read(config).panels[0]).toMatchObject({
      owned: { config: broken },
      bindings: [{ panelField: 'total' }],
    });
  });

  it('renames nested names below a renamed array in panel bindings and clicks (#10666)', () => {
    const panel = {
      id: 'a',
      kind: 'view',
      instanceId: 'orders-list',
      layout: { x: 0, y: 0, w: 8, h: 4 },
      bindings: [{ dashboardField: 'sku', panelField: 'lines.sku' }],
      click: {
        kind: 'url',
        url: '/orders?sku={{ lines.sku }}',
      },
    } as unknown as DashboardPanel;
    const config = dashboardConfig({ panels: [panel] });
    const next = withCanonicalPanelFields(
      config,
      () => ({ lines: 'items' }),
      view => view,
    );
    expect(next.panels[0]).toMatchObject({
      bindings: [{ dashboardField: 'sku', panelField: 'items.sku' }],
      click: { url: '/orders?sku={{ items.sku }}' },
    });
  });
});

describe('renamed fields across every config and definition member (#10666)', () => {
  it('renames kanban.lane, elementMatch predicates, expanded element filters, and names below renamed arrays', () => {
    const renamed = {
      state: 'status',
      lines: 'items',
      'items.code': 'items.sku',
    };
    const eqA1 = {
      field: 'lines.code',
      operator: FilterOperator.EQ,
      value: 'A1',
    };
    const eqSku = {
      field: 'items.sku',
      operator: FilterOperator.EQ,
      value: 'A1',
    };
    const record = withCanonicalNames(
      recordConfig({
        layout: 'kanban',
        kanban: { lane: 'state', hidden: ['cancelled'] },
        filter: {
          op: 'and',
          children: [
            {
              field: 'lines',
              operator: FilterOperator.ELEMENT_MATCH,
              value: { op: 'and', children: [eqA1] },
            },
          ],
        },
      }),
      renamed,
    );
    expect(record.kanban).toEqual({ lane: 'status', hidden: ['cancelled'] });
    expect(record.filter).toEqual({
      op: 'and',
      children: [
        {
          field: 'items',
          operator: FilterOperator.ELEMENT_MATCH,
          value: { op: 'and', children: [eqSku] },
        },
      ],
    });

    const analysis = withCanonicalNames(
      analysisConfig({
        elements: [{ path: 'lines', filter: { op: 'and', children: [eqA1] } }],
        groups: [
          {
            alias: 'sku',
            type: AggregationGroupType.TERMS,
            field: 'lines.code',
          },
        ],
        metrics: [
          {
            alias: 'cnt',
            type: AggregationMetricType.COUNT,
            filter: {
              op: 'and',
              children: [
                {
                  field: 'lines.sku',
                  operator: FilterOperator.EQ,
                  value: 'A1',
                },
              ],
            },
          },
        ],
      }),
      renamed,
    );
    expect(analysis.elements).toEqual([
      { path: 'items', filter: { op: 'and', children: [eqSku] } },
    ]);
    expect(analysis.groups[0]).toMatchObject({ field: 'items.sku' });
    expect(analysis.metrics[0]).toMatchObject({
      filter: { children: [{ field: 'items.sku' }] },
    });
  });

  it('renames record.rowName, record.defaults.kanban.lane, and names below a renamed object', () => {
    const declared = ordersDefinition({
      fields: [
        ...ordersDefinition().fields,
        {
          name: 'oldShipping.city',
          label: 'City',
          kind: 'string',
          sortable: true,
        },
      ],
      record: {
        rowKey: 'id',
        rowName: 'oldShipping.city',
        paging: 'paged',
        layouts: ['table', 'kanban'],
        defaults: { kanban: { lane: 'amount' } },
      },
    });
    const base = renamedDescriptor();
    const descriptor: QueryModelDescriptor = {
      ...base,
      fields: [
        ...base.fields,
        { ...describedField('shipping'), aliases: ['oldShipping'] },
        describedField('shipping.city'),
      ],
    };
    const { definition, findings } = narrowDefinition(
      declared,
      descriptor,
      builtinFieldKindRegistry,
    );

    const city = definition.fields.find(
      field => field.name === 'shipping.city',
    );
    expect(city).toBeDefined();
    expect(city?.sortable).toBe(true);
    expect(city?.operators).toBeUndefined();
    expect(definition.record?.rowName).toBe('shipping.city');
    expect(definition.record?.defaults?.kanban).toEqual({ lane: 'total' });
    expect(definition.narrowing?.renamed).toEqual({
      amount: 'total',
      'oldShipping.city': 'shipping.city',
    });
    expect(findings.map(found => found.code)).toEqual([
      'capability.field.alias',
      'capability.field.alias',
    ]);
  });

  it('renames a nested element path by its full path and writes it back relative', () => {
    const declared = ordersDefinition({
      fields: [
        ...ordersDefinition().fields,
        {
          name: 'orders',
          label: 'Orders',
          kind: 'elementMatch',
          elements: [
            {
              name: 'lines',
              label: 'Lines',
              kind: 'elementMatch',
              elements: [{ name: 'code', label: 'Code', kind: 'string' }],
            },
          ],
        },
      ],
      analysis: {
        count: true,
        fields: [],
        elements: [
          { path: 'orders', aggregations: [] },
          {
            path: 'lines',
            aggregations: [
              {
                field: 'code',
                groups: [AggregationGroupType.TERMS],
                functions: [],
              },
            ],
          },
        ],
      },
    });
    const base = ordersDescriptor();
    const descriptor: QueryModelDescriptor = {
      ...base,
      fields: [
        ...base.fields,
        describedField('orders'),
        {
          ...describedField('orders.items', { scope: 'orders' }),
          aliases: ['orders.lines'],
        },
        {
          ...describedField('orders.items.sku', { scope: 'orders.items' }),
          aliases: ['orders.items.code'],
        },
      ],
      elements: [
        { path: 'orders', filter: true, aggregate: true },
        { path: 'orders.items', filter: true, aggregate: true },
      ],
    };
    const { definition } = narrowDefinition(
      declared,
      descriptor,
      builtinFieldKindRegistry,
    );
    expect(definition.analysis?.elements).toEqual([
      { path: 'orders', aggregations: [] },
      {
        path: 'items',
        aggregations: [
          { field: 'sku', groups: [AggregationGroupType.TERMS], functions: [] },
        ],
      },
    ]);

    const config = withCanonicalNames(
      analysisConfig({
        elements: [
          { path: 'orders' },
          {
            path: 'lines',
            filter: {
              op: 'and',
              children: [
                {
                  field: 'orders.lines.code',
                  operator: FilterOperator.EQ,
                  value: 'X',
                },
              ],
            },
          },
        ],
        groups: [
          {
            alias: 'sku',
            type: AggregationGroupType.TERMS,
            field: 'orders.lines.code',
          },
        ],
      }),
      definition.narrowing?.renamed ?? {},
    );
    expect(config.elements).toEqual([
      { path: 'orders' },
      {
        path: 'items',
        filter: {
          op: 'and',
          children: [
            {
              field: 'orders.items.sku',
              operator: FilterOperator.EQ,
              value: 'X',
            },
          ],
        },
      },
    ]);
    expect(config.groups[0]).toMatchObject({ field: 'orders.items.sku' });
  });

  it('opens a kanban by a renamed lane and an element match on a renamed field, runs them, and stays clean', async () => {
    const declared = ordersDefinition({
      fields: [
        ...ordersDefinition().fields.map(field =>
          field.name === 'status'
            ? {
                ...field,
                name: 'state',
                kind: 'enum' as const,
                options: [
                  { value: 'open', label: 'Open' },
                  { value: 'closed', label: 'Closed' },
                ],
              }
            : field,
        ),
        {
          name: 'lines',
          label: 'Lines',
          kind: 'elementMatch',
          elements: [{ name: 'sku', label: 'SKU', kind: 'string' }],
        },
      ],
      record: { rowKey: 'id', paging: 'paged', layouts: ['table', 'kanban'] },
    });
    const base = ordersDescriptor();
    const descriptor: QueryModelDescriptor = {
      ...base,
      fields: [
        ...base.fields.map(field =>
          field.path === 'status' ? { ...field, aliases: ['state'] } : field,
        ),
        { ...describedField('items'), aliases: ['lines'] },
        describedField('items.sku', { scope: 'items' }),
      ],
      elements: [{ path: 'items', filter: true, aggregate: true }],
    };
    const instances: ViewInstance[] = [
      {
        id: 'by-lane',
        definitionId: 'orders',
        title: 'By lane',
        scope: 'personal',
        revision: '1',
        config: recordConfig({
          layout: 'kanban',
          kanban: { lane: 'state' },
          table: { columns: [{ field: 'id' }, { field: 'state' }] },
        }),
      },
      {
        id: 'by-line',
        definitionId: 'orders',
        title: 'By line',
        scope: 'personal',
        revision: '1',
        config: recordConfig({
          filter: {
            op: 'and',
            children: [
              {
                field: 'lines',
                operator: FilterOperator.ELEMENT_MATCH,
                value: {
                  op: 'and',
                  children: [
                    {
                      field: 'lines.sku',
                      operator: FilterOperator.EQ,
                      value: 'SKU-1',
                    },
                  ],
                },
              },
            ],
          },
        }),
      },
    ];
    const paged = vi.fn(() =>
      Promise.resolve({ total: 0, exact: true, list: [] }),
    );
    const engine = new ViewEngine({
      resources: resourcesOf([declared], () =>
        testSource({
          paged,
          describe: () => Promise.resolve(read(descriptor)),
        }),
      ),
      store: new MemoryViewStore({ instances }),
    });

    const kanbanRuntime = await engine.open('by-lane');
    await nextTask();
    const kanbanState = kanbanRuntime.getSnapshot();
    expect(kanbanState.issues).toEqual([]);
    expect(kanbanState.dirty).toBe(false);
    expect(kanbanState.draft).toMatchObject({ kanban: { lane: 'status' } });
    expect(paged).toHaveBeenCalledWith(
      expect.objectContaining({
        filter: expect.objectContaining({
          field: 'status',
          op: FilterOperator.IN,
          values: ['open'],
        }),
      }),
      { signal: expect.any(AbortSignal) },
    );

    paged.mockClear();
    const elementRuntime = await engine.open('by-line');
    await nextTask();
    const elementState = elementRuntime.getSnapshot();
    expect(elementState.issues).toEqual([]);
    expect(elementState.dirty).toBe(false);
    expect(paged).toHaveBeenCalledWith(
      expect.objectContaining({
        filter: {
          field: 'items',
          op: FilterOperator.ELEMENT_MATCH,
          predicate: { field: 'sku', op: FilterOperator.EQ, value: 'SKU-1' },
        },
      }),
      { signal: expect.any(AbortSignal) },
    );
  });

  it('picks the longest renamed prefix, respects segment boundaries, and resolves renamed dynamic patterns', () => {
    const config = withCanonicalNames(
      recordConfig({
        table: {
          columns: [
            { field: 'a.b.c' },
            { field: 'a.d' },
            { field: 'lineItems.sku' },
            { field: 'toString' },
          ],
        },
      }),
      { a: 'x', 'a.b': 'y', line: 'item' },
    );
    expect(config.table.columns.map(column => column.field)).toEqual([
      'y.c',
      'x.d',
      'lineItems.sku',
      'toString',
    ]);

    const declared = ordersDefinition({
      fields: [
        ...ordersDefinition().fields,
        { name: 'oldTags.color', label: 'Color', kind: 'string' },
      ],
    });
    const base = ordersDescriptor();
    const descriptor: QueryModelDescriptor = {
      ...base,
      fields: [
        ...base.fields,
        { ...describedField('tags'), aliases: ['oldTags'] },
      ],
      dynamic: [
        {
          pattern: 'tags.{key}',
          types: ['string' as never],
          kind: 'scalar' as never,
          nullable: false,
          filter: { operators: [FilterOperator.EQ] },
          sort: { paged: false, cursor: false },
        },
      ],
    };
    const { definition } = narrowDefinition(
      declared,
      descriptor,
      builtinFieldKindRegistry,
    );
    expect(definition.fields.map(field => field.name)).toContain('tags.color');
    expect(definition.narrowing?.renamed).toEqual({
      'oldTags.color': 'tags.color',
    });
  });
});
