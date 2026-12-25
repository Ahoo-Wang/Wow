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
 * What is withheld is judged under every name the source gives it: the name a
 * field had before its descriptor came, the name of a column asked beside a
 * metric, and one the definition names nowhere.
 */

import {
  AggregationFunction,
  AggregationGroupType,
  AggregationMetricType,
  FilterOperator,
} from '@ahoo-wang/wow-client/dsl';
import {
  MemoryViewStore,
  ViewEngine,
  type AnalysisViewConfig,
  type DashboardViewConfig,
  type DataViewConfig,
  type DataViewDefinition,
  type RecordData,
  type RecordViewRuntime,
  type ViewSource,
} from '@ahoo-wang/wow-view-engine';
import { describe, expect, it, vi } from 'vitest';
import type { ToolJsonObject } from '../../src/core/contract.js';
import {
  createViewEngineTools,
  createViewToolRegistry,
  projectForAssistant,
} from '../../src/view/index.js';
import { REDACTED_VALUE } from '../../src/view/redact.js';
import type { SurfaceToolBinding } from '../../src/view/types.js';
import {
  withheldAnalysisAliases,
  withheldMetricConditions,
  withheldOrUnnamed,
  withheldSafeError,
} from '../../src/view/withheldConditions.js';
import {
  safeListedTitle,
  safeViewTitle,
} from '../../src/view/withheldTitles.js';
import {
  analysisConfig,
  dashboardConfig,
  deferred,
  ordersDefinition,
  recordConfig,
  testEnvironment,
  testSource,
} from '../fixtures.js';
import {
  describedField,
  ordersDescriptor,
  read,
} from '../fixtures/descriptor.js';
import { engineOf, toolsOver } from './withheldOrdersFixture.js';

const pii = { level: 'pii', comparable: true } as const;
const label = (value: string, says: string) => [{ value, label: says }];

/** Orders whose `buyer`, `rate`, `unit` and the `serial` of an item are withheld. */
function orders(
  config: DataViewConfig,
  more: Partial<DataViewDefinition> = {},
): DataViewDefinition {
  const base = ordersDefinition();
  return {
    ...base,
    fields: [
      ...base.fields.map(field =>
        field.name === 'amount'
          ? {
              ...field,
              numeric: { type: 'money', scale: 2, currencyField: 'unit' },
            }
          : field,
      ),
      {
        name: 'buyer',
        label: 'Buyer',
        kind: 'enum',
        options: label('A', 'Ada'),
        sensitivity: pii,
      },
      { name: 'rate', label: 'Rate', kind: 'number', sensitivity: pii },
      { name: 'unit', label: 'Unit', kind: 'string', sensitivity: pii },
      { name: 'place', label: 'Place', kind: 'string' },
      {
        name: 'stage',
        label: 'Stage',
        kind: 'enum',
        options: label('A', 'First'),
      },
      {
        name: 'fee',
        label: 'Fee',
        kind: 'number',
        numeric: { type: 'money', scale: 2, currencyField: 'feeUnit' },
      },
      {
        name: 'tip',
        label: 'Tip',
        kind: 'number',
        // Written as its author says, in no currency a record holds.
        numberFormat: { maximumFractionDigits: 0 },
        numeric: { type: 'money', scale: 2, currencyField: 'unit' },
      },
      { name: 'ship.city', label: 'City', kind: 'string' },
      {
        name: 'items',
        label: 'Items',
        kind: 'array',
        elements: [
          { name: 'sku', label: 'SKU', kind: 'string' },
          {
            name: 'serial',
            label: 'Serial',
            kind: 'string',
            sensitivity: pii,
          },
        ],
      },
    ],
    record: { rowKey: 'id', paging: 'paged', layouts: ['table', 'kanban'] },
    analysis: {
      count: true,
      expressions: true,
      fields: [
        ...['warehouse', 'buyer'].map(field => ({
          field,
          groups: [AggregationGroupType.TERMS],
          functions: [],
        })),
        ...['amount', 'rate', 'fee', 'tip'].map(field => ({
          field,
          groups: [AggregationGroupType.HISTOGRAM],
          functions: [AggregationFunction.SUM],
        })),
        {
          field: 'unit',
          groups: [],
          functions: [],
          any: true,
          distinctCount: true,
        },
      ],
    },
    views: [{ id: 'asked', title: 'Asked', config }],
    ...more,
  } as DataViewDefinition;
}

/** The source's words: `buyer` is `customer` there, `amount` `price`, `stage` `phase`. */
const RENAMED = () => {
  const said = ordersDescriptor();
  return read({
    ...said,
    fields: [
      ...said.fields.filter(({ path }) => path !== 'amount'),
      { ...describedField('customer'), aliases: ['buyer'] },
      { ...describedField('price'), aliases: ['amount'] },
      { ...describedField('phase', { sensitivity: pii }), aliases: ['stage'] },
    ],
  });
};

/**
 * The view of `definition` and a board with a panel that `shows` it, answered
 * by `first`, and the tools over both. The source has not described itself by
 * then, unless `described` says so.
 */
async function answered(
  definition: DataViewDefinition,
  first: Partial<ViewSource>,
  shows: object = { instanceId: 'system:orders:asked' },
  described = deferred<ReturnType<typeof read>>(),
) {
  const { environment, advance } = testEnvironment();
  let now = testSource(first);
  const engine = new ViewEngine({
    environment,
    resources: [
      {
        definition,
        source: testSource({
          describe: () => described.promise,
          paged: ((...asked) => now.paged(...asked)) as ViewSource['paged'],
          aggregate: ((...asked) =>
            now.aggregate(...asked)) as ViewSource['aggregate'],
        }),
      },
      {
        definition: {
          id: 'board',
          kind: 'dashboard',
          title: 'Board',
          views: [
            {
              id: 'main',
              title: 'Main',
              config: dashboardConfig({
                fields: [
                  { name: 'who', label: 'Who', kind: 'enum' },
                ] as DashboardViewConfig['fields'],
                panels: [
                  {
                    id: 'p0',
                    kind: 'view',
                    ...shows,
                    bindings: [{ dashboardField: 'who', panelField: 'buyer' }],
                    click: { kind: 'filter', filter: 'who' },
                    layout: { x: 0, y: 0, w: 6, h: 4 },
                  },
                ] as DashboardViewConfig['panels'],
              }),
            },
          ],
        },
      },
    ],
    store: new MemoryViewStore(),
  });
  // No view waits for its source's words past their deadline.
  const pastDeadline = async <T>(opening: Promise<T>): Promise<T> => {
    let open = false;
    void opening.then(() => (open = true));
    await vi.waitFor(() => {
      advance(10_000);
      expect(open).toBe(true);
    });
    return opening;
  };
  const board = await pastDeadline(engine.open('system:board:main'));
  if (board.kind !== 'dashboard') throw new Error('expected dashboard');
  await pastDeadline(board.ready());
  const alone = await pastDeadline(engine.open('system:orders:asked'));
  if (alone.kind === 'dashboard') throw new Error('expected a data view');
  const runtimes = [alone, board.panelRuntime('p0')!] as const;
  const all = (status: string) =>
    Promise.all(
      runtimes.map(runtime =>
        expect
          .poll(() => {
            advance(10_000);
            return runtime.getSnapshot().query.status;
          })
          .toBe(status),
      ),
    );
  await all('success');
  const registry = createViewToolRegistry();
  const binding = {
    kind: alone.kind,
    targetId: 'view',
    surfaceRole: 'workbench',
    engine,
    runtime: alone,
  } as SurfaceToolBinding;
  registry.registerSurface(binding);
  registry.registerSurface({
    kind: 'dashboard',
    targetId: 'board',
    surfaceRole: 'workbench',
    engine,
    runtime: board,
  } as Parameters<typeof registry.registerSurface>[0]);
  const tools = createViewEngineTools({ registry, profile: 'full' });
  const call = async (name: string, args: ToolJsonObject = {}) =>
    (await tools
      .find(each => each.name === name)!
      .execute(args, {
        signal: new AbortController().signal,
      })) as ToolJsonObject;
  const inspect = (targetId: string, more: ToolJsonObject = {}) =>
    call('view_inspect', { targetId, rowLimit: 50, ...more });
  /** The answer as the view and as the board's panel tells it. */
  const shown = async () =>
    [
      await inspect('view'),
      (await inspect('board', { panelId: 'p0' })).panelDetail as ToolJsonObject,
    ] as const;
  return {
    runtime: alone,
    binding,
    call,
    shown,
    /** What the tools say of the answer, in the view and on the board. */
    told: async () => ({
      seen: await shown(),
      summary: (
        (await inspect('board', { include: ['panels', 'data'] }))
          .panels as readonly ToolJsonObject[]
      )[0].dataSummary as ToolJsonObject,
      file: await call('view_explore', {
        targetId: 'view',
        action: 'export_csv',
      }),
    }),
    /** The source describes itself, by other names. */
    rename: async () => {
      described.resolve(RENAMED());
      await Promise.all(
        runtimes.map(runtime =>
          expect
            .poll(() => runtime.definition.narrowing?.renamed)
            .toMatchObject({ buyer: 'customer', amount: 'price' }),
        ),
      );
    },
    /** The definition no longer names `name`, which the answer on hand does. */
    drop: (name: string) => {
      for (const runtime of runtimes) {
        const { definition } = runtime;
        const fields = definition.fields.filter(field => field.name !== name);
        Object.defineProperty(runtime, 'definition', {
          value: { ...definition, fields },
        });
      }
    },
    /** Asks `patch` next, of a source that does as `next` does. */
    ask: async (
      patch: Partial<DataViewConfig>,
      status: string,
      next: () => Promise<never>,
    ) => {
      now = testSource({ paged: next, aggregate: next });
      for (const runtime of runtimes) {
        runtime.edit(patch as never);
        runtime.apply();
      }
      await all(status);
    },
  };
}

/** Whether the next question is still out, or was refused. */
const LEFT = [
  ['loading', () => new Promise<never>(() => {})],
  ['error', () => Promise.reject(new Error('down'))],
] as const;

const rowsOf = (...rows: RecordData[]): Partial<ViewSource> => ({
  aggregate: () => Promise.resolve({ rows }) as never,
});
const pageOf = (...list: RecordData[]): Partial<ViewSource> => ({
  paged: () => Promise.resolve({ total: list.length, exact: true, list }),
});
const by = (field: string, alias = 'g'): Partial<AnalysisViewConfig> => ({
  groups: [{ alias, field, type: AggregationGroupType.TERMS }],
  chart: {
    type: 'bar',
    cartesian: { x: alias, series: [{ metric: 'orders' }] },
  },
});
const sumOf = (field: string, alias: string) => ({
  alias,
  type: AggregationMetricType.NUMERIC,
  function: AggregationFunction.SUM,
  expression: { type: 'field', field },
});

describe('a field its source has renamed since the answer', () => {
  it('keeps its group withheld once another question is asked', async () => {
    const { ask, call, rename, told } = await answered(
      orders(analysisConfig(by('buyer'))),
      rowsOf({ g: 'A', orders: 2 }),
    );
    await rename();
    expect((await call('view_inspect', { targetId: 'board' })).filters).toEqual(
      [expect.objectContaining({ withheld: 'is wired to a sensitive field' })],
    );
    const press = () =>
      call('dashboard_control', {
        targetId: 'board',
        action: 'cross_filter',
        panelId: 'p0',
        row: { g: 'A' },
      });
    for (const [status, next] of LEFT) {
      await ask(by('warehouse', 'w'), status, next);
      const answer = await told();
      for (const { result } of answer.seen)
        expect(result).toMatchObject({ rows: [{ g: REDACTED_VALUE }] });
      expect(JSON.stringify(answer)).not.toMatch(/Ada|"A"/);
      expect(
        await call('view_explore', {
          targetId: 'view',
          action: 'drill_records',
          row: { g: REDACTED_VALUE },
        }),
      ).toMatchObject({ code: 'forbidden' });
      expect(await press()).toMatchObject({ code: 'forbidden' });
    }
    // The answer names the field as it is now, and the board's wire as it was.
    const { aggregate } = rowsOf({ g: 'A', orders: 2 });
    await ask(by('customer'), 'success', aggregate as never);
    expect(await press()).toMatchObject({ code: 'forbidden' });
    const setUp = (dimension: string) =>
      call('dashboard_control', {
        targetId: 'board',
        action: 'update_panel',
        panelId: 'p0',
        panelSpec: {
          click: {
            kind: 'dashboard',
            instanceId: 'system:board:main',
            values: { who: { dimension } },
          },
        },
      });
    for (const name of ['buyer', 'customer', 'g'])
      expect(await setUp(name)).toMatchObject({ code: 'forbidden' });
  });

  it('lists no values for a filter wired to it in a panel the board owns', async () => {
    const described = deferred<ReturnType<typeof read>>();
    described.resolve(RENAMED());
    const config = analysisConfig(by('warehouse'));
    const { call } = await answered(
      orders(config),
      rowsOf({ g: 'CN', orders: 2 }),
      { owned: { definitionId: 'orders', config } },
      described,
    );
    const { filters } = await call('view_inspect', { targetId: 'board' });
    expect(JSON.stringify(filters)).not.toContain('Ada');
    expect(
      await call('field_lookup_values', { targetId: 'board', field: 'who' }),
    ).toMatchObject({ code: 'forbidden' });
  });

  it('keeps the currency of its amounts withheld', async () => {
    const { ask, rename, told } = await answered(
      orders(
        analysisConfig({
          ...by('warehouse'),
          metrics: [sumOf('amount', 'total')],
          chart: {
            type: 'bar',
            cartesian: { x: 'g', series: [{ metric: 'total' }] },
          },
        } as never),
      ),
      rowsOf({
        g: 'CN',
        total: 1,
        total__currency: 'CNY',
        total__currencies: 1,
        total__currencyMissing: 0,
      }),
    );
    const { file } = await told();
    expect(JSON.stringify(file.preview)).not.toMatch(/CN¥|CNY/);
    await rename();
    for (const [status, next] of LEFT) {
      await ask(
        { ...by('warehouse', 'w'), metrics: analysisConfig().metrics },
        status,
        next,
      );
      expect((await told()).file.preview).toEqual(file.preview);
    }
  });

  it('keeps a kanban by it closed once a table is asked', async () => {
    const { ask, rename, shown } = await answered(
      orders(
        recordConfig({ layout: 'kanban', kanban: { lane: 'stage' } } as never),
      ),
      pageOf({ id: 'o-1', stage: 'A' }),
    );
    for (const { rows } of await shown())
      expect(rows).toMatchObject({ returnedCount: 1 });
    await rename();
    for (const [status, next] of LEFT) {
      await ask({ layout: 'table' }, status, next);
      for (const each of await shown())
        expect(each).toMatchObject({
          query: { kanban: { lanes: [] } },
          rows: { items: [] },
        });
    }
  });

  it('is masked in a record that names it as it was', async () => {
    const { rename, told } = await answered(
      orders(recordConfig()),
      pageOf({ id: 'o-1', buyer: 'A', amount: 3 }),
    );
    await rename();
    const cells = { id: 'o-1', buyer: REDACTED_VALUE, amount: 3 };
    const { seen, summary } = await told();
    for (const { rows } of seen)
      expect(rows).toMatchObject({ items: [{ cells }] });
    expect(summary.sampleRows).toEqual([cells]);
  });
});

describe('a name the definition does not know', () => {
  const RECORD = {
    id: 'o-1',
    customer: 'Ada',
    // Named: beside an amount, above a field, and inside one that names no part.
    fee: 3,
    feeUnit: 'CNY',
    ship: { city: 'Oslo', receiver: 'Ada' },
    place: { hall: 'H1' },
    items: [{ sku: 's', serial: 'Ada', maker: 'Ada' }],
  };
  const SHOWN = {
    id: 'o-1',
    customer: REDACTED_VALUE,
    fee: 3,
    feeUnit: 'CNY',
    ship: { city: 'Oslo', receiver: REDACTED_VALUE },
    place: { hall: 'H1' },
    items: [{ sku: 's', serial: REDACTED_VALUE, maker: REDACTED_VALUE }],
  };

  it('is masked in the rows of a view and of a panel, and in an open record', async () => {
    const { binding, call, told } = await answered(
      orders(recordConfig()),
      pageOf(RECORD),
    );
    const { seen, summary } = await told();
    for (const { rows } of seen)
      expect(rows).toMatchObject({ items: [{ cells: SHOWN }] });
    expect(summary.sampleRows).toEqual([SHOWN]);
    Object.assign(binding, {
      detail: { openKey: 'o-1', status: 'success', record: RECORD },
    });
    const { detail } = await call('view_inspect', {
      targetId: 'view',
      include: ['detail'],
    });
    expect(detail).toMatchObject({ fields: SHOWN });
  });

  it('is withheld in the answer on hand once the definition drops it', async () => {
    const records = await answered(
      orders(
        recordConfig({
          table: { columns: [{ field: 'id' }, { field: 'place' }] },
        } as never),
      ),
      pageOf({ id: 'o-1', place: 'Oslo' }),
    );
    if (records.runtime.kind !== 'record') throw new Error('expected records');
    (records.runtime as RecordViewRuntime).select(['o-1']);
    const file = () =>
      records.call('view_explore', {
        targetId: 'view',
        action: 'export_csv',
        export: { scope: 'selected' },
      });
    expect((await file()).preview).toEqual([expect.anything(), 'o-1,Oslo']);
    records.drop('place');
    expect((await file()).preview).toEqual([
      expect.anything(),
      `o-1,${REDACTED_VALUE}`,
    ]);

    const lanes = await answered(
      orders(
        recordConfig({
          layout: 'kanban',
          kanban: { lane: 'stage' },
        } as never),
      ),
      pageOf({ id: 'o-1', stage: 'A' }),
    );
    lanes.drop('stage');
    for (const { rows } of await lanes.shown())
      expect(rows).toMatchObject({ items: [] });
  });

  it('is refused as masked where a group over it is drilled into', async () => {
    const { call, drop, shown } = await answered(
      orders(analysisConfig(by('warehouse'))),
      rowsOf({ g: 'CN', orders: 2 }),
    );
    const drill = (g: string) =>
      call('view_explore', {
        targetId: 'view',
        action: 'drill_records',
        row: { g },
      });
    expect(await drill('CN')).not.toMatchObject({ code: 'forbidden' });
    drop('warehouse');
    for (const { result } of await shown())
      expect(result).toMatchObject({ rows: [{ g: REDACTED_VALUE }] });
    expect(await drill(REDACTED_VALUE)).toMatchObject({ code: 'forbidden' });
  });

  it('is withheld where an analysis groups or sums by it', () => {
    const judged = withheldAnalysisAliases(
      orders(recordConfig()),
      analysisConfig({
        ...by('customer'),
        metrics: [sumOf('discount', 'd'), sumOf('amount', 'a')],
      } as never),
    );
    expect(['g', 'd', 'a'].map(judged)).toEqual([true, true, false]);
  });

  const isAda = (field: string, value = 'A') => ({
    op: 'and' as const,
    children: [{ field, operator: FilterOperator.IN, value: [value] }],
  });

  it('is withheld in the condition a metric counts under', async () => {
    const { call, runtime } = await answered(
      orders(analysisConfig(by('warehouse'))),
      rowsOf({ g: 'CN', orders: 2 }),
    );
    const metrics = ['customer', 'warehouse'].map(field => ({
      alias: field,
      type: AggregationMetricType.COUNT,
      filter: isAda(field),
    }));
    runtime.edit({ metrics } as never);
    const { question } = await call('view_inspect', { targetId: 'view' });
    expect(question).toMatchObject({
      metrics: [
        { filter: { children: [{ field: 'customer', withheld: true }] } },
        { filter: { children: [{ field: 'warehouse', value: ['A'] }] } },
      ],
    });
    // Sent back as it was told, it is the condition the view holds.
    expect(
      await call('view_query', {
        targetId: 'view',
        analysis: { metrics: (question as ToolJsonObject).metrics },
      }),
    ).toMatchObject({ code: 'validation_failed' });
    const unsaid = withheldMetricConditions(runtime.definition, {
      metrics,
    } as never);
    expect(metrics.map(unsaid)).toEqual([true, false]);
  });

  it('is sent back as it was told where nothing reads it', async () => {
    const { call, runtime } = await answered(
      orders(analysisConfig(by('warehouse'))),
      rowsOf({ g: 'CN', orders: 2 }),
    );
    // Left on a metric that counts under none.
    const metrics = [
      ...analysisConfig().metrics,
      {
        alias: 'half',
        type: AggregationMetricType.DERIVED,
        expression: { type: 'metric-ref', metric: 'orders' },
        filter: isAda('customer'),
      },
    ];
    runtime.edit({ metrics } as never);
    const { question } = await call('view_inspect', { targetId: 'view' });
    const told = (question as ToolJsonObject).metrics;
    expect(told).toMatchObject([
      {},
      { filter: { children: [{ field: 'customer', withheld: true }] } },
    ]);
    expect(
      await call('view_query', {
        targetId: 'view',
        analysis: { metrics: told },
      }),
    ).not.toMatchObject({ code: 'invalid_arguments' });
  });

  it('is said to have been taken off with the condition that held it', async () => {
    for (const config of [
      recordConfig({ filter: isAda('customer') }),
      analysisConfig({ ...by('warehouse'), filter: isAda('customer') }),
    ]) {
      const engine = engineOf(orders(recordConfig()));
      const runtime = engine.create('orders', {
        title: 'Asked',
        audience: 'personal',
        config,
      });
      const answer = await toolsOver(engine, runtime)('view_query', {
        clearFilter: true,
      });
      expect(answer.warnings).toEqual([
        expect.stringContaining('condition in force on customer was taken off'),
      ]);
    }
  });

  it('is told as a finding where a stored metric names none at all', async () => {
    const config = analysisConfig({
      ...by('warehouse'),
      metrics: [
        ...analysisConfig().metrics,
        {
          alias: 'lost',
          type: AggregationMetricType.NUMERIC,
          function: AggregationFunction.SUM,
          expression: { type: 'field' },
        },
      ],
      having: { metric: 'lost', operator: 'gt', value: 7 },
    } as never);
    const engine = engineOf(orders(recordConfig()));
    const runtime = engine.create('orders', {
      title: 'Asked',
      audience: 'personal',
      config,
    });
    const answer = await toolsOver(engine, runtime)('view_inspect');
    expect(JSON.stringify(answer)).toContain('analysis.field.unknown');
    expect(answer).toMatchObject({
      question: { having: { metric: 'lost', withheld: true } },
    });
  });

  it('is judged by what it lies in, and a part of a named field by the source', () => {
    const definition = orders(recordConfig());
    const withholds = withheldOrUnnamed({
      ...definition,
      narrowing: { version: '1', findings: [], withheld: ['place.card'] },
    });
    for (const path of ['place.card', 'place.card.no', 'buyer.name', 'other'])
      expect(withholds(path), path).toBe(true);
    for (const path of ['place', 'place.hall', 'ship', 'warehouse.row'])
      expect(withholds(path), path).toBe(false);
    expect(withheldOrUnnamed(definition)('place.card')).toBe(false);
  });

  it('is withheld where the name it had tells a secret and its name now does not', () => {
    const definition = orders(recordConfig());
    const withholds = withheldOrUnnamed({
      ...definition,
      narrowing: {
        version: '1',
        findings: [],
        renamed: { password: 'warehouse', region: 'warehouse' },
      },
    });
    expect(['password', 'region', 'warehouse'].map(withholds)).toEqual([
      true,
      false,
      false,
    ]);
  });

  it('is looked for once, however many rows hold it', () => {
    const definition = orders(recordConfig());
    const { fields } = definition;
    const read = vi.fn(() => fields);
    const withholds = withheldOrUnnamed(
      Object.defineProperty({ ...definition }, 'fields', { get: read }),
    );
    const paths = ['buyer', 'place.hall', 'customer'];
    const told = paths.map(withholds);
    const reads = read.mock.calls.length;
    expect(paths.map(withholds)).toEqual(told);
    expect(read).toHaveBeenCalledTimes(reads);
  });

  const openOn = (
    field: string,
    definition: DataViewDefinition,
    saved: object | null = {},
    value?: string,
  ) => {
    const applied = recordConfig({ filter: isAda(field, value) });
    return {
      definition,
      scopeFilter: null,
      getSnapshot: () => ({ saved, title: 'Ada', applied }),
    } as unknown as RecordViewRuntime;
  };

  it('is withheld in what a source says of a read under it', async () => {
    const reading = (field: string) =>
      withheldSafeError(() => Promise.reject(new Error('no Ada')), {
        view: openOn(field, orders(recordConfig())),
      });
    await expect(reading('customer')).resolves.toMatchObject({
      error: { code: 'failed' },
    });
    await expect(reading('warehouse')).rejects.toThrow('no Ada');
  });

  it('is judged withheld in a title where the definition withholds nothing', () => {
    const plain = ordersDefinition();
    const engine = { callerEpoch: 0 } as ViewEngine;
    const titled = (field: string) => {
      const saved = openOn(field, plain, {}, 'Ada');
      const { applied } = saved.getSnapshot();
      return [
        safeListedTitle('Ada', applied, plain, plain.title),
        safeViewTitle(saved, engine),
        safeViewTitle(openOn(field, plain, null, 'Ada'), engine),
      ];
    };
    expect(titled('customer')).toEqual(['Orders', 'Orders', 'Orders']);
    expect(titled('warehouse')).toEqual(['Ada', 'Ada', 'Ada']);
  });

  it('is judged withheld in the title of a view saved by it', () => {
    const definition = orders(recordConfig());
    const titled = (field: string, of = definition) => {
      const open = openOn(field, of);
      const { applied } = open.getSnapshot();
      const listed = safeListedTitle('Ada', applied, of, of.title);
      expect(safeViewTitle(open, {} as ViewEngine)).toBe(listed);
      return listed;
    };
    expect(titled('customer')).toBe('Orders');
    expect(titled('warehouse')).toBe('Ada');
    // Saved before the source renamed the field.
    const narrowing = {
      version: '1',
      findings: [],
      renamed: { buyer: 'customer' },
    };
    const renamed = {
      ...definition,
      fields: definition.fields.map(field =>
        field.name === 'buyer' ? { ...field, name: 'customer' } : field,
      ),
      narrowing,
    };
    expect(titled('buyer', renamed)).toBe('Orders');
  });
});

describe('a column asked beside a metric', () => {
  it('is judged by the metric it comes from, and by its currency', async () => {
    const { binding } = await answered(
      orders(
        analysisConfig({
          ...by('warehouse'),
          metrics: [
            sumOf('rate', 'rate_sum'),
            sumOf('fee', 'fees'),
            sumOf('tip', 'tips'),
            sumOf('amount', 'total'),
          ],
          chart: {
            type: 'bar',
            cartesian: { x: 'g', series: [{ metric: 'total' }] },
          },
        } as never),
      ),
      rowsOf({ g: 'CN' }),
    );
    const projected = projectForAssistant(binding);
    if (projected.kind !== 'analysis') throw new Error('expected analysis');
    const { withholdsAlias } = projected;
    for (const beside of [
      'rate_sum__cumulative',
      'rate_sum__share',
      'rate_sum__previousYear',
      'rate_sum__moving3',
      'rate_sum__rank',
      'rate_sum__records',
      'total__currency',
    ])
      expect(withholdsAlias(beside), beside).toBe(true);
    for (const beside of [
      'fees__share',
      'fees__currency',
      'tips__share',
      'fees',
      'total',
    ])
      expect(withholdsAlias(beside), beside).toBe(false);
  });
});

describe('a panel grouped by a number cut from a withheld field', () => {
  it('is given no press by a tool that carries its group off the board', async () => {
    const { call } = await answered(
      orders(
        analysisConfig({
          ...by('warehouse'),
          groups: [
            {
              alias: 'g',
              type: AggregationGroupType.HISTOGRAM,
              expression: { type: 'field', field: 'rate' },
              interval: 10,
            },
          ],
        } as never),
      ),
      rowsOf({ g: 10, orders: 2 }),
    );
    expect(
      await call('dashboard_control', {
        targetId: 'board',
        action: 'update_panel',
        panelId: 'p0',
        panelSpec: {
          click: { kind: 'view', instanceId: 'system:orders:asked' },
        },
      }),
    ).toMatchObject({ code: 'forbidden' });
  });
});
