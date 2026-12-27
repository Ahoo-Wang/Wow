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
 * Once its source has described itself, a tool takes a field by the name its
 * definition declares as well as by the one the source gives it.
 */

import {
  AggregationDateUnit,
  AggregationFunction,
  AggregationGroupType,
  AggregationMetricType,
  FilterOperator,
  SensitivityLevel,
} from '@ahoo-wang/wow-client/dsl';
import {
  MemoryViewStore,
  ViewEngine,
  emptyDashboardConfig,
  type AnalysisViewConfig,
  type DataViewDefinition,
  type FieldSensitivity,
  type FilterTree,
  type RecordViewConfig,
} from '@ahoo-wang/wow-view-engine';
import { describe, expect, it, vi } from 'vitest';
import type { ToolJsonObject } from '../../src/core/contract.js';
import {
  createViewEngineTools,
  createViewToolRegistry,
} from '../../src/view/index.js';
import { underCurrentNames } from '../../src/view/definitionFields.js';
import { analysisConfig, ordersDefinition, testSource } from '../fixtures.js';
import {
  describedField,
  ordersDescriptor,
  read,
} from '../fixtures/descriptor.js';
import { engineOf } from './withheldOrdersFixture.js';

const terms = (field: string) => ({
  field,
  groups: [AggregationGroupType.TERMS],
  functions: [],
});

const NAMES = ['buyer', 'customer'];
const is = (field: string, value: string): FilterTree => ({
  op: 'and',
  children: [{ field, operator: FilterOperator.IN, value: [value] }],
});
const grouped = (field: string, more: object = {}) => ({
  kind: 'analysis',
  groups: [{ alias: 'g', field, type: AggregationGroupType.TERMS }],
  metrics: [{ alias: 'orders', type: AggregationMetricType.COUNT }],
  ...more,
});

/** Orders as they were declared, before their source gave the fields other names. */
function orders(
  id = 'orders',
  sensitivity?: FieldSensitivity,
): DataViewDefinition {
  const base = ordersDefinition();
  return ordersDefinition({
    id,
    source: id,
    views: [
      ...base.views!,
      {
        id: 'by-buyer',
        title: 'By buyer',
        config: analysisConfig(
          grouped('buyer', {
            filter: is('buyer', 'A'),
            chart: { type: 'pie', pie: { category: 'g', value: 'orders' } },
          }) as never,
        ),
      },
    ],
    fields: [
      ...base.fields,
      {
        name: 'buyer',
        label: 'Buyer',
        kind: 'enum',
        options: [{ value: 'A', label: 'Ada' }],
        ...(sensitivity ? { sensitivity } : {}),
      },
      { name: 'placed', label: 'Placed', kind: 'datetime' },
      { name: 'state.address.city', label: 'City', kind: 'string' },
      {
        name: 'lines',
        label: 'Lines',
        kind: 'array',
        elements: [
          {
            name: 'parts',
            label: 'Parts',
            kind: 'array',
            elements: [{ name: 'code', label: 'Code', kind: 'string' }],
          },
        ],
      },
    ],
    analysis: {
      count: true,
      expressions: true,
      fields: [
        ...base.analysis!.fields,
        terms('buyer'),
        {
          field: 'placed',
          groups: [AggregationGroupType.DATE_HISTOGRAM],
          functions: [],
          dateUnits: [AggregationDateUnit.DAY],
        },
      ],
      elements: [
        { path: 'lines', aggregations: [] },
        { path: 'parts', aggregations: [terms('code')] },
      ],
    },
    metrics: [
      {
        name: 'paid',
        title: 'Paid in Oslo',
        metric: {
          type: AggregationMetricType.NUMERIC,
          function: AggregationFunction.SUM,
          alias: 'paid',
          expression: { type: 'field', field: 'amount' },
          filter: {
            op: FilterOperator.AND,
            operands: [
              {
                op: FilterOperator.EQ,
                field: 'state.address.city',
                value: 'Oslo',
              },
            ],
          },
        },
      },
    ],
  });
}

/** What the source of orders says of itself: other names, and who may see a buyer. */
function described(sensitivity?: FieldSensitivity) {
  const said = ordersDescriptor();
  const alias = (path: string, was: string, scope?: string) => ({
    ...describedField(path, scope === undefined ? {} : { scope }),
    aliases: [was],
  });
  const expanded = (path: string) => ({ path, filter: true, aggregate: true });
  return read({
    ...said,
    fields: [
      ...said.fields.filter(({ path }) => path !== 'amount'),
      alias('price', 'amount'),
      {
        ...alias('customer', 'buyer'),
        ...(sensitivity ? { sensitivity: sensitivity as never } : {}),
      },
      alias('placedAt', 'placed'),
      alias('state.location.city', 'state.address.city'),
      alias('items', 'lines'),
      alias('items.pieces', 'items.parts', 'items'),
      alias('items.pieces.sku', 'items.pieces.code', 'items.pieces'),
    ],
    elements: [expanded('items'), expanded('items.pieces')] as never,
  });
}

/** The tools over orders and `others`, a board alone being open, and what was asked. */
async function asked(
  others: readonly DataViewDefinition[] = [],
  sensitivity?: FieldSensitivity,
) {
  const answer = () =>
    Promise.resolve({ rows: [{ g: 'A', orders: 2, paid: 3 }] });
  const aggregate = vi.fn(answer);
  const paged = vi.fn(() =>
    Promise.resolve({ total: 1, exact: true, list: [{ id: 'o-1' }] }),
  );
  const engine = new ViewEngine({
    resources: [
      {
        definition: orders(),
        source: testSource({
          aggregate: aggregate as never,
          paged: paged as never,
          describe: () => Promise.resolve(described(sensitivity)),
        }),
      },
      ...others.map(definition => ({
        definition,
        source: testSource({ aggregate: answer as never }),
      })),
      {
        definition: {
          id: 'board',
          kind: 'dashboard' as const,
          title: 'Board',
          views: [
            { id: 'main', title: 'Main', config: emptyDashboardConfig() },
          ],
        },
      },
    ],
    store: new MemoryViewStore(),
  });
  const board = await engine.open('system:board:main');
  if (board.kind !== 'dashboard') throw new Error('expected dashboard');
  board.setBuilding(true);
  const registry = createViewToolRegistry();
  registry.setHostContext({ engine });
  registry.registerSurface({
    kind: 'dashboard',
    targetId: 'board',
    surfaceRole: 'workbench',
    editable: true,
    engine,
    runtime: board,
  });
  const tools = createViewEngineTools({
    registry,
    profile: 'full',
    allowDashboardDraftEdit: true,
  });
  const call = async (name: string, args: object) =>
    (await tools
      .find(each => each.name === name)!
      .execute(args as ToolJsonObject, {
        signal: new AbortController().signal,
      })) as ToolJsonObject;
  return {
    engine,
    board,
    registry,
    call,
    /** The source describes itself. */
    describe: () => engine.open('system:orders:all'),
    adHoc: (config: { readonly kind: string }, targetId?: string) =>
      call('view_explore', {
        action: 'open_ad_hoc',
        ...(targetId === undefined ? {} : { targetId }),
        targetDefinitionId: 'orders',
        resolveLabels: true,
        adHoc: { kind: config.kind, config, showInWorkbench: false },
      }),
    /** The last questions orders were asked, as JSON. */
    question: () =>
      JSON.stringify([paged.mock.lastCall, aggregate.mock.lastCall]),
  };
}

describe('a field its source gives another name', () => {
  it.each(NAMES)('is grouped by beside the page as %s', async name => {
    const { adHoc, question } = await asked();
    expect(await adHoc(grouped(name))).toMatchObject({
      ok: true,
      resolvedLabels: { g: { A: 'Ada' } },
    });
    expect(question()).toContain('"field":"customer"');
  });

  it.each([
    ['as Wow writes it', { op: 'gt', field: 'placed', value: '2026-09-01' }],
    [
      'as a view holds it',
      {
        op: 'and',
        children: [
          {
            field: 'placed',
            operator: 'gte',
            value: { type: 'absolute', from: '2026-09-02' },
          },
        ],
      },
    ],
  ])('is filtered by as what it is, %s', async (_how, filter) => {
    const answers = [];
    for (const name of ['placed', 'placedAt']) {
      const { adHoc, question } = await asked();
      const named = JSON.parse(
        JSON.stringify(filter).replace('placed', name),
      ) as object;
      const answer = await adHoc({ kind: 'record', filter: named } as never);
      expect(answer, name).toMatchObject({ ok: true });
      answers.push(question());
    }
    expect(answers[0]).toContain('"placedAt"');
    expect(answers[0]).toBe(answers[1]);
  });

  it('is told what a view cannot hold of it', async () => {
    const { adHoc } = await asked();
    for (const name of NAMES)
      expect(
        await adHoc({
          kind: 'record',
          filter: { op: 'eq', field: name, value: 'A', timeZone: 'UTC' },
        } as never),
      ).toMatchObject({ code: 'invalid_arguments' });
  });

  it('is asked for wherever a view names one', async () => {
    const { adHoc, question } = await asked();
    expect(
      await adHoc({
        kind: 'record',
        sort: [{ field: 'amount', direction: 'desc' }],
        table: { columns: [{ field: 'id' }, { field: 'buyer' }] },
        card: { title: 'buyer', fields: ['amount'], image: 'warehouse' },
        summaries: [{ field: 'amount', function: 'sum' }],
      } as never),
    ).toMatchObject({ ok: true });
    expect(question()).toContain('{"field":"price","direction":"desc"}');
    expect(question()).not.toMatch(/buyer|amount/);
    expect(
      await adHoc(
        grouped('lines.parts.code', {
          elements: [
            { path: 'lines' },
            {
              path: 'parts',
              filter: { op: 'eq', field: 'lines.parts.code', value: 'x' },
            },
          ],
        }),
      ),
    ).toMatchObject({ ok: true });
    expect(question()).toContain(
      '"elements":[{"path":"items"},{"path":"pieces","filter":{"op":"eq","field":"sku","value":"x"}}]',
    );
  });

  it('is named wherever a configuration names one, and nowhere else', () => {
    const config = (field: string) => ({
      title: 'was',
      filter: {
        op: 'or',
        operands: [
          { op: 'search', query: 'was', fields: [field] },
          { op: 'element-match', field, predicate: { op: 'eq', field } },
        ],
      },
      card: { title: field, image: field },
      kanban: { lane: field, hidden: ['was'] },
      groups: [
        {
          alias: 'was',
          expression: { type: 'date-diff', from: field, to: field },
        },
      ],
      metrics: [{ alias: 'was', type: 'last', field, orderBy: field }],
      sort: [{ alias: 'was' }],
      chart: { type: 'funnel', funnel: { stages: { from: 'was' } } },
    });
    const definition = {
      ...orders(),
      narrowing: { version: '1', findings: [], renamed: { was: 'is' } },
    };
    expect(underCurrentNames(definition, config('was'))).toEqual(config('is'));
  });

  /** A view's conditions on a field it calls `was`, those on an entry and on a time since included. */
  const under: FilterTree = {
    op: 'and',
    children: [
      { field: 'was', operator: FilterOperator.EQ, value: 'kept' },
      {
        op: 'or',
        children: [
          {
            field: 'lines',
            operator: FilterOperator.ELEMENT_MATCH,
            value: is('lines.parts', 'kept') as never,
          },
        ],
      },
      {
        field: 'was',
        operator: FilterOperator.EXPRESSION,
        value: { from: 'was', comparison: 'gt', value: 1, unit: 'hour' },
      },
    ],
  };
  const was = { type: 'field', field: 'was' } as const;
  // Every member a view's configuration has: one it gets is to be added here.
  const RECORD: Required<RecordViewConfig> = {
    kind: 'record',
    requires: [],
    refresh: { interval: null },
    filter: under,
    filterMode: 'advanced',
    sort: [{ field: 'was', direction: 'asc' }],
    pageSize: 20,
    summaries: [{ field: 'was', function: 'count' }],
    layout: 'kanban',
    table: { columns: [{ field: 'was' }, { field: 'lines.parts' }] },
    card: { title: 'was', fields: ['was'], image: 'was', perRow: 3 },
    kanban: { lane: 'was', hidden: ['kept'] },
  };
  const ANALYSIS: Required<AnalysisViewConfig> = {
    kind: 'analysis',
    requires: [],
    refresh: { interval: null },
    filter: under,
    filterMode: 'advanced',
    elements: [
      { path: 'lines' },
      { path: 'parts', filter: under },
      // The source has it outside the list it lies in.
      { path: 'away' },
    ],
    groups: [
      { alias: 'a', type: 'terms', field: 'lines.parts' },
      { alias: 'b', type: 'histogram', expression: was, interval: 1 },
    ],
    metrics: [
      { alias: 'c', type: 'count', filter: under },
      { alias: 'd', type: 'any', field: 'was' },
      { alias: 'e', type: 'last', field: 'was', orderBy: 'was' },
      {
        alias: 'f',
        type: 'numeric',
        function: 'sum',
        expression: {
          type: 'binary',
          operator: 'add',
          left: was,
          right: { type: 'date-diff', from: 'was', to: 'was', unit: 'hour' },
        },
      },
      { alias: 'g', type: 'distinct-count', expression: was },
      { alias: 'h', type: 'percentile', expression: was, percentile: 50 },
    ],
    having: { type: 'condition', metric: 'c', operator: 'gt', value: 1 },
    top: { within: 'a', metric: 'c', count: 3 },
    sort: [{ alias: 'a', direction: 'asc' }],
    limit: 10,
    layout: 'chart',
    table: { columns: [{ alias: 'a' }] },
    chart: { type: 'pie', pie: { category: 'a', value: 'c' } },
  };
  const renamed = {
    was: 'is',
    lines: 'items',
    'items.parts': 'items.pieces',
    'items.pieces.away': 'elsewhere',
  };
  const underOther = {
    ...orders(),
    narrowing: { version: '1', findings: [], renamed },
  };

  it.each([RECORD, ANALYSIS])(
    'is read in a $kind view as the engine reads it there',
    config => {
      const { draft } = engineOf(underOther)
        .create('orders', { title: 'Asked', audience: 'personal', config })
        .getSnapshot();
      expect(JSON.stringify(draft)).not.toMatch(/"was|"lines|"parts/);
      expect(underCurrentNames(underOther, config)).toEqual(draft);
    },
  );

  it('is read past an expansion that is no list of steps', () => {
    const given = (path: string) => ({
      elements: ['lines', { path: 7 }, { path }, null],
    });
    expect(underCurrentNames(underOther, given('lines'))).toEqual(
      given('items'),
    );
  });

  it.each(NAMES)('has its values looked up as %s', async field => {
    const { call } = await asked();
    expect(
      await call('field_lookup_values', { definitionId: 'orders', field }),
    ).toMatchObject({ ok: true, items: [{ value: 'A', label: 'Ada' }] });
  });

  it.each(NAMES)('is said to be no filter of a board as %s', async field => {
    const { call, describe } = await asked();
    await describe();
    expect(
      await call('field_lookup_values', { targetId: 'board', field }),
    ).toMatchObject({
      code: 'not_found',
      matchingDefinitionIds: ['orders'],
    });
  });

  it.each(NAMES)('is filtered by in a panel a board owns as %s', async name => {
    const { board, call, describe } = await asked();
    await describe();
    expect(
      await call('dashboard_control', {
        action: 'add_panel',
        panelSpec: {
          kind: 'view',
          owned: {
            definitionId: 'orders',
            config: grouped(name, {
              filter: { op: 'eq', field: name, value: 'A' },
            }),
          },
        },
      }),
    ).toMatchObject({ ok: true });
    expect(board.getSnapshot().draft.panels).toMatchObject([
      {
        owned: {
          config: {
            groups: [{ field: 'customer' }],
            filter: { children: [{ field: 'customer' }] },
          },
        },
      },
    ]);
  });
});

describe('a question carried onto data that names its field otherwise', () => {
  /** Sales by buyer, whose source names it so, answered under a scope on it. */
  async function sales(
    here?: FieldSensitivity,
    there?: FieldSensitivity,
    from = orders('sales', here),
  ) {
    const tools = await asked([from], there);
    await tools.describe();
    const runtime = await tools.engine.open('system:sales:by-buyer');
    if (runtime.kind !== 'analysis') throw new Error('expected analysis');
    runtime.setScopeFilter(is('buyer', 'A'));
    await expect.poll(() => runtime.getSnapshot().query.status).toBe('success');
    const navigate = vi.fn();
    tools.registry.registerSurface({
      kind: 'analysis',
      targetId: 'sales',
      surfaceRole: 'workbench',
      engine: tools.engine,
      runtime,
      explore: { navigate },
    } as never);
    return {
      ...tools,
      runtime,
      navigate,
      drill: () =>
        tools.call('view_explore', {
          targetId: 'sales',
          action: 'cross_dataset_drill',
          targetDefinitionId: 'orders',
          row: { g: 'A' },
        }),
      beside: () => tools.adHoc({ kind: 'record' }, 'sales'),
    };
  }

  it('asks by the name it has there', async () => {
    const { beside, drill, navigate, question } = await sales();
    expect(await drill()).toMatchObject({ ok: true, unmatched: [] });
    const [[opened]] = navigate.mock.calls as [
      [{ config: { filter: unknown }; scopeFilter: unknown }],
    ];
    expect(await beside()).toMatchObject({ ok: true });
    for (const filter of [
      JSON.stringify(opened.config.filter),
      JSON.stringify(opened.scopeFilter),
      question(),
    ]) {
      expect(filter).toContain('"customer"');
      expect(filter).not.toContain('"buyer"');
    }
  });

  it.each(['before', 'after'])(
    'asks for the field declared there by its name, a field %s it called as that one is now',
    async where => {
      const from = orders('sales');
      const customer = { name: 'customer', label: 'Customer', kind: 'string' };
      const { beside, drill } = await sales(undefined, undefined, {
        ...from,
        fields:
          where === 'before'
            ? [customer, ...from.fields]
            : [...from.fields, customer],
      });
      expect(await drill()).toMatchObject({ ok: true, unmatched: [] });
      expect(await beside()).toMatchObject({ ok: true });
    },
  );

  const withheldComparable = {
    level: SensitivityLevel.DISPLAY,
    comparable: true,
  };

  it('takes along what is withheld here and, by its source alone, there', async () => {
    const { beside, drill } = await sales(
      withheldComparable,
      withheldComparable,
    );
    expect(await drill()).toMatchObject({ ok: true });
    expect(await beside()).toMatchObject({ ok: true });
  });

  it('carries no value withheld here to where it would be shown', async () => {
    const { beside, drill, navigate, runtime } =
      await sales(withheldComparable);
    expect(await drill()).toMatchObject({ ok: false });
    expect(await beside()).toMatchObject({
      code: 'forbidden',
      message: expect.stringContaining('buyer is withheld in "sales"'),
    });
    runtime.setScopeFilter(null);
    expect(await drill()).toMatchObject({ code: 'unsupported' });
    expect(navigate).not.toHaveBeenCalled();
  });
});

describe('the metrics a definition lists', () => {
  it('are told by the names its fields are, and asked for as they are told', async () => {
    const { adHoc, call } = await asked();
    const schema = await call('catalog_discover', {
      action: 'view_schema',
      definitionId: 'orders',
    });
    expect((schema.fields as readonly { name: string }[]).map(f => f.name)) //
      .toContain('price');
    const [{ metric }] = schema.metrics as readonly { metric: object }[];
    expect(metric).toMatchObject({
      expression: { field: 'price' },
      filter: {
        operands: [{ op: 'eq', field: 'state.location.city', value: 'Oslo' }],
      },
    });
    expect(await adHoc(grouped('buyer', { metrics: [metric] }))).toMatchObject({
      ok: true,
    });
  });
});
