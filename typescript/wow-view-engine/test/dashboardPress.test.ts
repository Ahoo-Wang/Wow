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
 * A press on a panel's group in the runtime (D22 I): cross-filtering sets
 * the board's filter from the panel pressed — every other wired panel runs
 * under it, the panel pressed does not and marks the group, a second press
 * clears it, a value set from the bar is nobody's press — and a custom
 * destination works out where it goes, carrying the group.
 */

import {
  AggregationDateUnit,
  AggregationGroupType,
  FilterOperator,
} from '@ahoo-wang/wow-client/dsl';
import { describe, expect, it, vi } from 'vitest';
import {
  MemoryViewStore,
  ViewEngine,
  type DashboardValueSource,
  type DashboardPanel,
  type DashboardViewConfig,
  type DataViewDefinition,
  type FieldDefinition,
  type ViewInstance,
} from '../src/index.js';
import {
  builtinFieldKindRegistry,
  validateFilter,
} from '../src/filter/index.js';
import { AUTO_APPLY_DELAY_MS } from '../src/runtime/autoApply.js';
import { DashboardViewRuntime } from '../src/runtime/dashboardRuntime.js';
import { withHandedFilter } from '../src/runtime/navigation.js';
import {
  analysisConfig,
  dashboardConfig,
  nextTask,
  ordersDefinition,
  overviewDefinition,
  recordConfig,
  testEnvironment,
  testSource,
  resourcesOf,
} from './fixtures.js';

const DAY = Date.UTC(2026, 8, 22);

function orders(): DataViewDefinition {
  const base = ordersDefinition();
  return {
    ...base,
    fields: [
      ...base.fields,
      { name: 'createdAt', label: 'Created', kind: 'datetime' },
      { name: 'tags', label: 'Tags', kind: 'array' },
    ],
    analysis: {
      count: true,
      fields: [
        ...(base.analysis?.fields ?? []),
        {
          field: 'createdAt',
          groups: [AggregationGroupType.DATE_HISTOGRAM],
          functions: [],
          dateUnits: [AggregationDateUnit.DAY, AggregationDateUnit.MONTH],
        },
        {
          field: 'tags',
          groups: [AggregationGroupType.TERMS],
          functions: [],
        },
      ],
    },
  };
}

const views: ViewInstance[] = [
  {
    id: 'by-warehouse',
    definitionId: 'orders',
    title: 'By warehouse',
    scope: 'shared',
    revision: '1',
    config: analysisConfig(),
  },
  {
    id: 'by-day',
    definitionId: 'orders',
    title: 'By day',
    scope: 'shared',
    revision: '1',
    config: analysisConfig({
      groups: [
        {
          alias: 'createdAt',
          field: 'createdAt',
          type: AggregationGroupType.DATE_HISTOGRAM,
          unit: AggregationDateUnit.DAY,
        },
      ],
      chart: {
        type: 'bar',
        cartesian: { x: 'createdAt', series: [{ metric: 'orders' }] },
      },
    }),
  },
  {
    id: 'by-month',
    definitionId: 'orders',
    title: 'By month',
    scope: 'shared',
    revision: '1',
    config: analysisConfig({
      groups: [
        {
          alias: 'createdAt',
          field: 'createdAt',
          type: AggregationGroupType.DATE_HISTOGRAM,
          unit: AggregationDateUnit.MONTH,
        },
      ],
      chart: {
        type: 'bar',
        cartesian: { x: 'createdAt', series: [{ metric: 'orders' }] },
      },
    }),
  },
  {
    id: 'by-month-and-day',
    definitionId: 'orders',
    title: 'By month and day',
    scope: 'shared',
    revision: '1',
    config: analysisConfig({
      groups: [
        {
          alias: 'createdMonth',
          field: 'createdAt',
          type: AggregationGroupType.DATE_HISTOGRAM,
          unit: AggregationDateUnit.MONTH,
        },
        {
          alias: 'createdDay',
          field: 'createdAt',
          type: AggregationGroupType.DATE_HISTOGRAM,
          unit: AggregationDateUnit.DAY,
        },
      ],
      chart: {
        type: 'bar',
        cartesian: { x: 'createdDay', series: [{ metric: 'orders' }] },
      },
    }),
  },
  {
    id: 'by-tag',
    definitionId: 'orders',
    title: 'By tag',
    scope: 'shared',
    revision: '1',
    config: analysisConfig({
      groups: [
        { alias: 'tags', field: 'tags', type: AggregationGroupType.TERMS },
      ],
      chart: {
        type: 'bar',
        cartesian: { x: 'tags', series: [{ metric: 'orders' }] },
      },
    }),
  },
  {
    id: 'list',
    definitionId: 'orders',
    title: 'Order list',
    scope: 'shared',
    revision: '1',
    config: recordConfig(),
  },
  // The board a press opens (D23 Q17): an area, a period, and a stage
  // that starts at its default.
  {
    id: 'regional',
    definitionId: 'overview',
    title: 'Regional',
    scope: 'shared',
    revision: '1',
    config: dashboardConfig({
      fields: [
        { name: 'area', label: 'Area', kind: 'string' },
        { name: 'period', label: 'Period', kind: 'datetime' },
        { name: 'day', label: 'Day', kind: 'datetime', oneDay: true },
        { name: 'stage', label: 'Stage', kind: 'string', default: ['OPEN'] },
        {
          name: 'depot',
          label: 'Depot',
          kind: 'enum',
          options: [{ value: 'CN', label: 'China' }],
        },
      ],
      // Two tabs: a press may name the one it opens on (D39).
      tabs: [
        { id: 'summary', title: 'Summary' },
        { id: 'detail', title: 'Detail' },
      ],
      panels: [],
    }),
  },
];

function view(
  id: string,
  instanceId: string,
  extra: Partial<DashboardPanel> = {},
  x = 0,
): DashboardPanel {
  return {
    id,
    kind: 'view',
    instanceId,
    bindings: [
      { dashboardField: 'region', panelField: 'warehouse' },
      { dashboardField: 'created', panelField: 'createdAt' },
    ],
    layout: { x, y: 0, w: 8, h: 4 },
    ...extra,
  } as DashboardPanel;
}

function board(...panels: DashboardPanel[]): DashboardViewConfig {
  return dashboardConfig({
    fields: [
      { name: 'region', label: 'Region', kind: 'string' },
      { name: 'created', label: 'Created', kind: 'datetime' },
    ],
    panels: panels.length
      ? panels
      : [
          view('chart', 'by-warehouse', {
            click: { kind: 'filter', filter: 'region' },
          }),
          view('trend', 'by-day', {
            click: { kind: 'filter', filter: 'created' },
          }),
          view('list', 'list', {}, 16),
        ],
  });
}

async function harness(
  config: DashboardViewConfig = board(),
  elsewhere?: DataViewDefinition,
) {
  const clock = testEnvironment();
  const source = testSource({
    aggregate: vi.fn(query =>
      Promise.resolve({
        rows:
          query.groupBy?.[0]?.alias === 'createdAt'
            ? [{ createdAt: DAY, orders: 4 }]
            : [
                { warehouse: 'CN', orders: 2 },
                { warehouse: 'EU', orders: 1 },
              ],
      }),
    ),
  });
  const store = new MemoryViewStore({
    instances: elsewhere
      ? [
          ...views,
          {
            id: 'elsewhere',
            definitionId: elsewhere.id,
            title: 'Elsewhere',
            scope: 'shared',
            revision: '1',
            config: recordConfig(),
          },
        ]
      : views,
  });
  const engine = new ViewEngine({
    resources: resourcesOf(
      [orders(), overviewDefinition(), ...(elsewhere ? [elsewhere] : [])],
      () => source,
    ),
    store,
    environment: clock.environment,
  });
  const saved = await store.create(
    { definitionId: 'overview', title: 'Board', scope: 'shared', config },
    { requestId: 'board' },
  );
  const runtime = await engine.open(saved.id);
  await nextTask();
  if (!(runtime instanceof DashboardViewRuntime))
    throw new Error('expected a dashboard');
  const panel = (id: string) => {
    const found = runtime.getSnapshot().panels.find(entry => entry.id === id);
    if (!found) throw new Error(`no panel ${id}`);
    return found;
  };
  return {
    runtime,
    clock,
    store,
    boardId: saved.id,
    panel,
    scope: (id: string) =>
      JSON.stringify(panel(id).runtime?.scopeFilter ?? null),
  };
}

describe('cross-filtering (D22 I)', () => {
  it('sets the filter from the panel pressed: the others run under it, the panel pressed does not', async () => {
    const { runtime, clock, scope } = await harness();

    const outcome = runtime.crossFilter('chart', { warehouse: 'CN' });
    expect(outcome.kind).toBe('set');
    expect(runtime.getSnapshot().filters).toEqual({
      values: { region: ['CN'] },
      from: { region: 'chart' },
    });
    clock.advance(AUTO_APPLY_DELAY_MS);
    expect(scope('list')).toContain('"CN"');
    expect(scope('trend')).toContain('"CN"');
    // The panel pressed keeps every group, and marks the one pressed.
    expect(scope('chart')).not.toContain('"CN"');
    expect(runtime.pressed('chart', { warehouse: 'CN' })).toBe(true);
    expect(runtime.pressed('chart', { warehouse: 'EU' })).toBe(false);
    expect(runtime.getSnapshot().dirty).toBe(false);
  });

  it('clears on a second press of the same group, and moves on a press of another', async () => {
    const { runtime } = await harness();

    runtime.crossFilter('chart', { warehouse: 'CN' });
    expect(runtime.crossFilter('chart', { warehouse: 'EU' }).kind).toBe('set');
    expect(runtime.getSnapshot().filters.values.region).toEqual(['EU']);
    expect(runtime.crossFilter('chart', { warehouse: 'EU' }).kind).toBe(
      'cleared',
    );
    expect(runtime.getSnapshot().filters).toEqual({ values: {} });
  });

  it('takes a date bucket as the window it spans', async () => {
    const { runtime } = await harness();

    expect(runtime.crossFilter('trend', { createdAt: DAY }).kind).toBe('set');
    const held = runtime.getSnapshot().filters;
    expect(held.from).toEqual({ created: 'trend' });
    expect(held.values.created).toMatchObject({
      type: 'absolute',
      from: new Date(DAY).toISOString(),
    });
    expect(runtime.pressed('trend', { createdAt: DAY })).toBe(true);
  });

  it('forgets where the value came from once it is set from the bar', async () => {
    const { runtime, clock, scope } = await harness();

    runtime.crossFilter('chart', { warehouse: 'CN' });
    runtime.setFilterValue('region', ['CN']);
    expect(runtime.getSnapshot().filters.from).toBeUndefined();
    clock.advance(AUTO_APPLY_DELAY_MS);
    expect(scope('chart')).toContain('"CN"');
    expect(runtime.pressed('chart', { warehouse: 'CN' })).toBe(false);
  });

  it('changes nothing for the group of records without a value, or a panel that sets no filter', async () => {
    const { runtime } = await harness();

    expect(runtime.crossFilter('chart', { warehouse: null }).kind).toBe(
      'no-value',
    );
    expect(runtime.crossFilter('list', { warehouse: 'CN' }).kind).toBe('none');
    expect(runtime.crossFilter('nope', { warehouse: 'CN' }).kind).toBe('none');
    expect(runtime.getSnapshot().filters).toEqual({ values: {} });
  });

  it('fills an address with nothing for the records without a value, a list’s too', async () => {
    const { runtime } = await harness(
      board(
        view('tags', 'by-tag', { click: { kind: 'url', url: '/t/{{tags}}' } }),
      ),
    );
    const url = async (tags: string | null) =>
      runtime.destination('tags', { tags });

    expect(await url(null)).toEqual({ to: { kind: 'url', url: '/t/' } });
    expect(await url('new')).toEqual({ to: { kind: 'url', url: '/t/new' } });
  });

  it('holds each panel’s click in force, and none where admission warned', async () => {
    const { panel } = await harness(
      board(
        view('chart', 'by-warehouse', {
          click: { kind: 'filter', filter: 'region' },
        }),
        view('odd', 'by-warehouse', {
          click: { kind: 'filter', filter: 'gone' },
        }),
      ),
    );
    expect(panel('chart').click).toEqual({ kind: 'filter', filter: 'region' });
    expect(panel('chart').clickFinding).toBeNull();
    expect(panel('odd').click).toBeNull();
    expect(panel('odd').issues.map(found => found.code)).toContain(
      'dashboard.click.filter-unknown',
    );
    // The state carries why, with the click it set aside (A-11).
    expect(panel('odd').clickFinding?.code).toBe(
      'dashboard.click.filter-unknown',
    );
  });
});

describe('a custom destination (D22 I)', () => {
  it('fills a page’s address with the group pressed', async () => {
    const { runtime } = await harness(
      board(
        view('chart', 'by-warehouse', {
          click: { kind: 'url', url: '/warehouses/{{warehouse}}' },
        }),
      ),
    );
    expect(await runtime.destination('chart', { warehouse: 'CN' })).toEqual({
      to: { kind: 'url', url: '/warehouses/CN' },
    });
    // A press that sets no destination goes nowhere.
    expect(runtime.crossFilter('chart', { warehouse: 'CN' }).kind).toBe('none');
  });

  /**
   * A-11: which click is in force is the panel state's to say. A press used
   * to read the click off the config and judge it again, so a URL admission
   * had warned of — a field the panel does not group by — still opened,
   * with the placeholder left empty, while the panel said it would not.
   */
  it('falls back to the menu, saying why, on a click the panel state set aside', async () => {
    const { runtime, panel } = await harness(
      board(
        view('chart', 'by-warehouse', {
          click: { kind: 'url', url: '/customers/{{customer}}' },
        }),
      ),
    );
    expect(panel('chart').click).toBeNull();

    const fell = await runtime.destination('chart', { warehouse: 'CN' });
    expect(fell && 'fallback' in fell && fell.fallback.code).toBe(
      'dashboard.click.url-unknown-field',
    );
    // Nor does a press on a panel with no click set go anywhere.
    const plain = await harness(board(view('chart', 'by-warehouse')));
    expect(
      await plain.runtime.destination('chart', { warehouse: 'CN' }),
    ).toBeNull();
  });

  it('opens another view under the group, on the fields its data has too', async () => {
    const { runtime } = await harness(
      board(
        view('chart', 'by-warehouse', {
          click: { kind: 'view', instanceId: 'list' },
        }),
      ),
    );
    expect(await runtime.destination('chart', { warehouse: 'CN' })).toEqual({
      to: {
        kind: 'view',
        definitionId: 'orders',
        instanceId: 'list',
        scopeFilter: null,
        filter: {
          op: 'and',
          children: [
            { field: 'warehouse', operator: FilterOperator.EQ, value: 'CN' },
          ],
        },
        from: expect.objectContaining({ title: 'Board' }),
      },
    });
  });

  it('takes what the panel takes off the board (D26 Q30): the page’s hold as the scope, the reader’s value among its own', async () => {
    const { runtime, clock } = await harness(
      board(
        view('chart', 'by-warehouse', {
          click: { kind: 'view', instanceId: 'list' },
        }),
      ),
    );
    runtime.holdFilters({ values: { region: ['CN'] } });
    const held = await runtime.destination('chart', { warehouse: 'CN' });
    expect(held && 'to' in held && held.to).toMatchObject({
      kind: 'view',
      scopeFilter: {
        op: 'and',
        children: [
          { field: 'warehouse', operator: FilterOperator.IN, value: ['CN'] },
        ],
      },
      filter: {
        op: 'and',
        children: [
          { field: 'warehouse', operator: FilterOperator.EQ, value: 'CN' },
        ],
      },
    });

    runtime.holdFilters(null);
    runtime.setFilterValue('region', ['EU']);
    clock.advance(AUTO_APPLY_DELAY_MS);
    const own = await runtime.destination('chart', { warehouse: 'EU' });
    expect(own && 'to' in own && own.to).toMatchObject({
      kind: 'view',
      scopeFilter: null,
      filter: {
        op: 'and',
        children: [
          { field: 'warehouse', operator: FilterOperator.IN, value: ['EU'] },
          { field: 'warehouse', operator: FilterOperator.EQ, value: 'EU' },
        ],
      },
    });
  });

  it('goes nowhere from a group no condition can say: the records without a date', async () => {
    const { runtime } = await harness(
      board(
        view('trend', 'by-day', {
          click: { kind: 'view', instanceId: 'list' },
        }),
      ),
    );
    expect(await runtime.destination('trend', { createdAt: null })).toBeNull();
    expect(
      await runtime.destination('trend', { createdAt: DAY }),
    ).toHaveProperty('to.kind', 'view');
  });

  it('hands two filters on one field and the group pressed on it, which the view takes, each of them (#10512)', async () => {
    const base = board(
      view('trend', 'by-day', {
        click: { kind: 'view', instanceId: 'list' },
        bindings: [
          { dashboardField: 'created', panelField: 'createdAt' },
          { dashboardField: 'recent', panelField: 'createdAt' },
        ],
      }),
    );
    const { runtime, clock } = await harness({
      ...base,
      fields: [
        ...base.fields,
        { name: 'recent', label: 'Recent', kind: 'datetime' },
      ],
    });
    // Holds the day pressed whole, and stays: the reader set it.
    const september = {
      type: 'absolute',
      from: '2026-09-01T00:00:00.000Z',
      to: '2026-09-30T23:59:59.999Z',
    };
    const recent = {
      type: 'relative',
      amount: 30,
      unit: 'day',
      direction: 'past',
    };
    runtime.setFilterValue('created', september);
    runtime.setFilterValue('recent', recent);
    clock.advance(AUTO_APPLY_DELAY_MS);

    const went = await runtime.destination('trend', { createdAt: DAY });
    if (!went || !('to' in went) || went.to.kind !== 'view')
      throw new Error('expected a view');
    const { filter } = withHandedFilter(recordConfig(), went.to.filter);

    expect(
      validateFilter(orders().fields, filter, builtinFieldKindRegistry),
    ).toEqual([]);
    const on = (value: unknown) => ({
      field: 'createdAt',
      operator: FilterOperator.BETWEEN,
      value,
    });
    expect(filter).toEqual({
      op: 'and',
      children: [
        on(september),
        { op: 'and', children: [on(recent)] },
        {
          op: 'and',
          children: [
            on(expect.objectContaining({ from: new Date(DAY).toISOString() })),
          ],
        },
      ],
    });
  });

  /**
   * The view a click opens may be over another dataset, whose field takes
   * less than the panel's (#10512).
   */
  it.each([
    [
      'by the IN a field cut to it takes',
      { kind: 'string', operators: [FilterOperator.IN] },
      { operator: FilterOperator.IN, value: ['CN'] },
      [],
    ],
    [
      'as it is where the field takes it in no way, for the view to say so',
      { kind: 'enum', options: [{ value: 'EU', label: 'EU' }] },
      { operator: FilterOperator.EQ, value: 'CN' },
      ['filter.value.unknown-option'],
    ],
  ])(
    'hands the group pressed %s',
    async (_how, warehouse, condition, refused) => {
      const fields = orders().fields.map((field): FieldDefinition =>
        field.name === 'warehouse' ? { ...field, ...warehouse } : field,
      );
      const { runtime } = await harness(
        board(
          view('chart', 'by-warehouse', {
            click: { kind: 'view', instanceId: 'elsewhere' },
          }),
        ),
        { ...orders(), id: 'elsewhere', fields },
      );
      const went = await runtime.destination('chart', { warehouse: 'CN' });
      if (!went || !('to' in went) || went.to.kind !== 'view')
        throw new Error('expected a view');
      expect(went.to.filter).toEqual({
        op: 'and',
        children: [{ field: 'warehouse', ...condition }],
      });
      expect(
        validateFilter(fields, went.to.filter!, builtinFieldKindRegistry).map(
          found => found.code,
        ),
      ).toEqual(refused);
    },
  );

  it('refuses a view that is gone, or a dashboard, and says why', async () => {
    const gone = await harness(
      board(
        view('chart', 'by-warehouse', {
          click: { kind: 'view', instanceId: 'gone' },
        }),
      ),
    );
    const refused = await gone.runtime.destination('chart', {
      warehouse: 'CN',
    });
    expect(refused && 'refused' in refused && refused.refused.code).toBe(
      'dashboard.click.destination-unavailable',
    );

    const { runtime, boardId } = await harness(
      board(
        view('chart', 'by-warehouse', {
          click: { kind: 'view', instanceId: 'board-self' },
        }),
      ),
    );
    runtime.setBuilding(true);
    runtime.setPanelClick('chart', { kind: 'view', instanceId: boardId });
    runtime.apply();
    await nextTask();
    const board2 = await runtime.destination('chart', { warehouse: 'CN' });
    expect(board2 && 'refused' in board2 && board2.refused.code).toBe(
      'dashboard.click.destination-unsupported',
    );
    expect(await runtime.destination('nope', { warehouse: 'CN' })).toBeNull();
  });
});

describe('a press that opens another board (D23 Q17)', () => {
  const toRegional = (
    values: Record<string, DashboardValueSource>,
  ): Partial<DashboardPanel> => ({
    click: { kind: 'dashboard', instanceId: 'regional', values },
  });

  it('opens it with each mapped filter set from the group, the rest at their defaults', async () => {
    const { runtime } = await harness(
      board(
        view(
          'chart',
          'by-warehouse',
          toRegional({ area: { dimension: 'warehouse' } }),
        ),
        view(
          'trend',
          'by-day',
          toRegional({ period: { dimension: 'createdAt' } }),
          8,
        ),
      ),
    );
    expect(await runtime.destination('chart', { warehouse: 'CN' })).toEqual({
      to: {
        kind: 'dashboard',
        definitionId: 'overview',
        instanceId: 'regional',
        filters: { values: { stage: ['OPEN'], area: ['CN'] } },
      },
    });
    const trend = await runtime.destination('trend', { createdAt: DAY });
    expect(trend && 'to' in trend && trend.to).toMatchObject({
      kind: 'dashboard',
      filters: {
        values: {
          period: { type: 'absolute', from: new Date(DAY).toISOString() },
        },
      },
    });
    // The records without a value leave the filter at its default.
    expect(await runtime.destination('chart', { warehouse: null })).toEqual({
      to: expect.objectContaining({
        filters: { values: { stage: ['OPEN'] } },
      }),
    });
    // Nothing of it is written into this board.
    expect(runtime.getSnapshot().dirty).toBe(false);
  });

  it.each<[string, string, Record<string, DashboardValueSource>]>([
    // A text filter holds no empty string: it reads as nothing typed.
    ['the empty string', '', { area: { dimension: 'warehouse' } }],
    [
      'the empty string, over a filter with a default',
      '',
      { stage: { dimension: 'warehouse' } },
    ],
    [
      'a value the filter does not list',
      'EU',
      { depot: { dimension: 'warehouse' } },
    ],
    [
      'a value one of two filters does not take',
      'EU',
      {
        area: { dimension: 'warehouse' },
        depot: { dimension: 'warehouse' },
      },
    ],
  ])(
    'opens nothing, naming what was pressed, where a filter does not take %s (#10511)',
    async (_what, warehouse, values) => {
      const { runtime } = await harness(
        board(view('chart', 'by-warehouse', toRegional(values))),
      );
      const pressed = await runtime.destination('chart', { warehouse });
      expect(pressed).toEqual({
        refused: expect.objectContaining({
          code: 'dashboard.click.scope-not-carried',
          params: { fields: 'Warehouse' },
        }),
      });
      // What the filters do take opens it, under that value.
      const taken = await runtime.destination('chart', { warehouse: 'CN' });
      expect(taken && 'to' in taken && taken.to).toMatchObject({
        filters: {
          values: Object.fromEntries(
            Object.keys(values).map(name => [name, ['CN']]),
          ),
        },
      });
    },
  );

  it('opens it on the tab the click names while the board has it (D39)', async () => {
    const onTab = (tab: string): Partial<DashboardPanel> => ({
      click: { kind: 'dashboard', instanceId: 'regional', values: {}, tab },
    });
    const { runtime } = await harness(
      board(
        view('chart', 'by-warehouse', onTab('detail')),
        view('gone', 'by-warehouse', onTab('removed'), 8),
      ),
    );
    const named = await runtime.destination('chart', { warehouse: 'CN' });
    expect(named && 'to' in named && named.to).toMatchObject({
      kind: 'dashboard',
      tab: 'detail',
    });
    // A tab the board no longer has: where its reader last read it.
    const gone = await runtime.destination('gone', { warehouse: 'CN' });
    expect(gone && 'to' in gone && gone.to).not.toHaveProperty('tab');
    expect(gone && 'to' in gone && gone.to).toMatchObject({
      kind: 'dashboard',
    });
  });

  it('reads the board only when pressed or asked for, never as this board opens', async () => {
    const store = new MemoryViewStore({ instances: views });
    const get = vi.spyOn(store, 'get');
    const engine = new ViewEngine({
      resources: resourcesOf([orders(), overviewDefinition()], () =>
        testSource(),
      ),
      store,
    });
    const saved = await store.create(
      {
        definitionId: 'overview',
        title: 'Board',
        scope: 'shared',
        config: board(
          view(
            'chart',
            'by-warehouse',
            toRegional({ area: { dimension: 'warehouse' } }),
          ),
        ),
      },
      { requestId: 'board' },
    );
    const runtime = await engine.open(saved.id);
    await nextTask();
    if (!(runtime instanceof DashboardViewRuntime))
      throw new Error('expected a dashboard');
    expect(get.mock.calls.map(([id]) => id)).not.toContain('regional');

    const read = await runtime.destinationDashboard('regional');
    expect(read?.title).toBe('Regional');
    expect(read?.config.columns).toBe(24);
    expect(get.mock.calls.filter(([id]) => id === 'regional')).toHaveLength(1);
    // Neither a view nor a board that is gone is a board to open.
    expect(await runtime.destinationDashboard('list')).toBeNull();
    expect(await runtime.destinationDashboard('nope')).toBeNull();
  });

  it('falls back to the follow-up menu on a mapping gone stale, and warns from then on', async () => {
    const { runtime, panel } = await harness(
      board(
        view(
          'chart',
          'by-warehouse',
          toRegional({ zone: { dimension: 'warehouse' } }),
        ),
      ),
    );
    expect(panel('chart').click).toMatchObject({ kind: 'dashboard' });
    const fell = await runtime.destination('chart', { warehouse: 'CN' });
    expect(fell && 'fallback' in fell && fell.fallback.code).toBe(
      'dashboard.click.board-filter-unknown',
    );
    await nextTask();
    expect(panel('chart').click).toBeNull();
    expect(panel('chart').issues.map(found => found.code)).toContain(
      'dashboard.click.board-filter-unknown',
    );
  });

  it('falls back when the board is gone, or the dimension is', async () => {
    const gone = await harness(
      board(
        view('chart', 'by-warehouse', {
          click: {
            kind: 'dashboard',
            instanceId: 'nope',
            values: { area: { dimension: 'warehouse' } },
          },
        }),
      ),
    );
    const fell = await gone.runtime.destination('chart', { warehouse: 'CN' });
    expect(fell && 'fallback' in fell && fell.fallback.code).toBe(
      'dashboard.click.board-gone',
    );

    // A dimension the panel no longer groups by is known without the board.
    const { panel } = await harness(
      board(
        view(
          'chart',
          'by-warehouse',
          toRegional({ area: { dimension: 'status' } }),
        ),
      ),
    );
    expect(panel('chart').click).toBeNull();
    expect(panel('chart').issues.map(found => found.code)).toContain(
      'dashboard.click.board-dimension-unknown',
    );
  });
});

describe('a mapping from one of this board’s filters (D23 Q17, 2026-09-23)', () => {
  const fromOwn = (
    values: Record<string, DashboardValueSource>,
  ): Partial<DashboardPanel> => ({
    click: { kind: 'dashboard', instanceId: 'regional', values },
  });

  it('carries what this board’s filter holds at the press, not the group', async () => {
    const { runtime } = await harness(
      board(
        view(
          'chart',
          'by-warehouse',
          fromOwn({
            area: { filter: 'region' },
            period: { filter: 'created' },
          }),
        ),
      ),
    );
    const window = { type: 'absolute', from: '2026-09-01', to: '2026-09-30' };
    runtime.setFilterValue('region', ['EU']);
    runtime.setFilterValue('created', window);
    const went = await runtime.destination('chart', { warehouse: 'CN' });
    expect(went && 'to' in went && went.to).toMatchObject({
      kind: 'dashboard',
      filters: { values: { area: ['EU'], period: window, stage: ['OPEN'] } },
    });
  });

  it('sends nothing for a filter left blank, and the target keeps its default', async () => {
    const { runtime } = await harness(
      board(
        view('chart', 'by-warehouse', fromOwn({ stage: { filter: 'region' } })),
      ),
    );
    const went = await runtime.destination('chart', { warehouse: 'CN' });
    expect(went && 'to' in went && went.to).toMatchObject({
      filters: { values: { stage: ['OPEN'] } },
    });
  });

  it('sends nothing the target filter refuses: several values into one that takes one', async () => {
    const config = board(
      view('chart', 'by-warehouse', fromOwn({ area: { filter: 'region' } })),
    );
    const { runtime } = await harness({
      ...config,
      fields: config.fields.map(field =>
        field.name === 'region' ? { ...field, multiple: true } : field,
      ),
    });
    expect(runtime.setFilterValue('region', ['CN', 'EU'])).toEqual([]);
    const went = await runtime.destination('chart', { warehouse: 'CN' });
    expect(went && 'to' in went && went.to).toMatchObject({
      filters: { values: { stage: ['OPEN'] } },
    });
    expect(
      went && 'to' in went && went.to.kind === 'dashboard'
        ? went.to.filters.values.area
        : 'none',
    ).toBeUndefined();
  });

  it('warns of a filter this board no longer has, and a press falls back to the menu', async () => {
    const { runtime, panel } = await harness(
      board(
        view('chart', 'by-warehouse', fromOwn({ area: { filter: 'gone' } })),
      ),
    );
    expect(panel('chart').click).toBeNull();
    expect(panel('chart').issues.map(found => found.code)).toContain(
      'dashboard.click.board-source-unknown',
    );
    // Were the click pressed anyway, it falls back rather than open.
    const fell = await runtime.destination('chart', { warehouse: 'CN' });
    expect(fell && 'fallback' in fell && fell.fallback.code).toBe(
      'dashboard.click.board-source-unknown',
    );
  });

  it('hands a one-day filter’s closed day onto a target board’s date filter (#10107)', async () => {
    const base = board(
      view('chart', 'by-warehouse', fromOwn({ period: { filter: 'created' } })),
    );
    const { runtime } = await harness({
      ...base,
      fields: base.fields.map(field =>
        field.name === 'created'
          ? {
              ...field,
              oneDay: true,
              default: { type: 'absolute', from: '2026-09-21' },
            }
          : field,
      ),
    });
    // Default held in runtime state is already closed.
    expect(runtime.getSnapshot().filters.values.created).toEqual({
      type: 'absolute',
      from: '2026-09-21',
      to: '2026-09-21',
    });
    // Address value written without `to` is also closed before reaching another board.
    expect(
      runtime.setFilters({
        values: { created: { type: 'absolute', from: '2026-09-22' } },
      }),
    ).toEqual([]);
    const went = await runtime.destination('chart', { warehouse: 'CN' });
    expect(went && 'to' in went && went.to).toMatchObject({
      kind: 'dashboard',
      filters: {
        values: {
          period: { type: 'absolute', from: '2026-09-22', to: '2026-09-22' },
        },
      },
    });
  });

  it('fills a URL template’s date bucket on the panel’s clock rather than UTC (#10105)', async () => {
    const store = new MemoryViewStore({ instances: views });
    const engine = new ViewEngine({
      resources: resourcesOf([orders(), overviewDefinition()], () =>
        testSource({
          aggregate: async () => ({
            rows: [{ createdAt: '2026-01-10', orders: 5 }],
          }),
        }),
      ),
      store,
      environment: {
        ...testEnvironment().environment,
        timeZone: 'Asia/Shanghai',
      },
    });
    const saved = await store.create(
      {
        definitionId: 'overview',
        title: 'Zoned URL',
        scope: 'shared',
        config: board(
          view('by-day-panel', 'by-day', {
            click: {
              kind: 'url',
              url: 'https://example.com/day?at={{createdAt}}',
            },
          }),
        ),
      },
      { requestId: 'zoned-url' },
    );
    const runtime = await engine.open(saved.id);
    await nextTask();
    if (!(runtime instanceof DashboardViewRuntime))
      throw new Error('expected a dashboard');
    await runtime.ready();
    runtime.apply();
    await nextTask();
    const went = await runtime.destination('by-day-panel', {
      createdAt: '2026-01-10',
    });
    expect(went && 'to' in went && went.to).toEqual({
      kind: 'url',
      url: 'https://example.com/day?at=2026-01-09T16%3A00%3A00.000Z',
    });
  });

  it('hands a day bucket to another board’s one-day filter as that calendar day, and refuses a month bucket (#10620)', async () => {
    const store = new MemoryViewStore({ instances: views });
    const engine = new ViewEngine({
      resources: resourcesOf([orders(), overviewDefinition()], () =>
        testSource({
          aggregate: async () => ({
            rows: [{ createdAt: '2026-09-22', orders: 5 }],
          }),
        }),
      ),
      store,
      environment: {
        ...testEnvironment().environment,
        timeZone: 'Asia/Shanghai',
      },
    });
    const toDay = {
      kind: 'dashboard' as const,
      instanceId: 'regional',
      values: { day: { dimension: 'createdAt' } },
    };
    const saved = await store.create(
      {
        definitionId: 'overview',
        title: 'One-day mapping',
        scope: 'shared',
        config: board(
          view('by-day-panel', 'by-day', { click: toDay }),
          view('by-month-panel', 'by-month', { click: toDay }, 8),
        ),
      },
      { requestId: 'one-day-mapping' },
    );
    const runtime = await engine.open(saved.id);
    await nextTask();
    if (!(runtime instanceof DashboardViewRuntime))
      throw new Error('expected a dashboard');
    await runtime.ready();
    runtime.apply();
    await nextTask();
    // A day bucket in the board's zone opens that calendar day (no timeZone).
    expect(
      await runtime.destination('by-day-panel', {
        createdAt: Date.parse('2026-09-21T16:00:00.000Z'),
      }),
    ).toEqual({
      to: {
        kind: 'dashboard',
        definitionId: 'overview',
        instanceId: 'regional',
        filters: {
          values: {
            stage: ['OPEN'],
            day: { type: 'absolute', from: '2026-09-22', to: '2026-09-22' },
          },
        },
      },
    });
    // A month bucket mapped to a one-day filter warns and falls back to the menu.
    expect(
      await runtime.destination('by-month-panel', { createdAt: '2026-09-01' }),
    ).toEqual({
      fallback: expect.objectContaining({
        code: 'dashboard.click.board-filter-mismatch',
      }),
    });
  });

  it('cross-filters a one-day filter on the same board from a day bucket (#10620)', async () => {
    const base = board(
      view('trend', 'by-day', { click: { kind: 'filter', filter: 'created' } }),
    );
    const { runtime } = await harness({
      ...base,
      fields: base.fields.map(field =>
        field.name === 'created' ? { ...field, oneDay: true } : field,
      ),
    });
    expect(runtime.crossFilter('trend', { createdAt: DAY }).kind).toBe('set');
    expect(runtime.getSnapshot().filters.values.created).toEqual({
      type: 'absolute',
      from: '2026-09-22',
      to: '2026-09-22',
    });
    expect(runtime.pressed('trend', { createdAt: DAY })).toBe(true);
    expect(runtime.crossFilter('trend', { createdAt: DAY }).kind).toBe(
      'cleared',
    );
    // Brushing a span never offers a one-day filter.
    expect(runtime.spanFilters('trend')).toEqual([]);
  });

  it('refuses a press when board time grouping widens a day panel to months over a one-day filter (#10620)', async () => {
    const base = board(
      view('trend', 'by-day', {
        click: {
          kind: 'dashboard',
          instanceId: 'regional',
          values: { day: { dimension: 'createdAt' } },
        },
      }),
    );
    const { runtime, clock } = await harness({
      ...base,
      timeGrouping: {
        units: [AggregationDateUnit.DAY, AggregationDateUnit.MONTH],
        default: AggregationDateUnit.DAY,
      },
    });
    runtime.setFilters({ values: {}, unit: AggregationDateUnit.MONTH });
    clock.advance(AUTO_APPLY_DELAY_MS);
    await nextTask();
    expect(
      await runtime.destination('trend', { createdAt: '2026-09-01' }),
    ).toEqual({
      refused: expect.objectContaining({
        code: 'dashboard.click.scope-not-carried',
        params: { fields: 'Created' },
      }),
    });
  });

  it('picks the day bucket over an earlier month bucket on the same field for a one-day filter (#10620)', async () => {
    const { runtime } = await harness(
      board(
        view('trend', 'by-month-and-day', {
          click: {
            kind: 'dashboard',
            instanceId: 'regional',
            values: { day: { dimension: 'createdAt' } },
          },
        }),
      ),
    );
    expect(
      await runtime.destination('trend', {
        createdMonth: '2026-09-01',
        createdDay: DAY,
      }),
    ).toEqual({
      to: {
        kind: 'dashboard',
        definitionId: 'overview',
        instanceId: 'regional',
        filters: {
          values: {
            stage: ['OPEN'],
            day: { type: 'absolute', from: '2026-09-22', to: '2026-09-22' },
          },
        },
      },
    });
  });
});
