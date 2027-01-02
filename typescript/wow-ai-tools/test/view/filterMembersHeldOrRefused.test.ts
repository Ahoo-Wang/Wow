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
 * A member of a filter that the view's filter cannot hold is refused by its
 * name, by every tool that takes a filter and wherever the filter stands;
 * what the view can hold reaches the source as it was written.
 */

import { describe, expect, it, vi } from 'vitest';
import {
  aggregation,
  AggregationGroupType,
  ComparisonOperator,
  DateDiffUnit,
  filter as dsl,
  type FilterExpression,
} from '@ahoo-wang/wow-client/dsl';
import {
  MemoryViewStore,
  ViewEngine,
  defaultRuntimeEnvironment,
  emptyDashboardConfig,
  type AnalysisViewConfig,
  type AnalysisViewRuntime,
  type DataViewDefinition,
  type FilterTree,
  type RecordViewRuntime,
  type ViewSource,
} from '@ahoo-wang/wow-view-engine';
import { memorySource } from '@ahoo-wang/wow-view-engine/testing';
import type { ToolJsonObject } from '../../src/core/contract.js';
import { schemaIssues } from '../../src/client/schemaIssues.js';
import {
  createViewEngineTools,
  createViewToolRegistry,
} from '../../src/view/index.js';
import { analysisConfig, ordersDefinition } from '../fixtures.js';

const NOW = new Date('2026-09-16T20:30:00.000Z');

const LINE = [
  { name: 'sku', label: 'SKU', kind: 'string' },
  { name: 'at', label: 'At', kind: 'datetime' },
];

/** A metric computed from another, and the filter a view still holds on it. */
const SHARE = {
  alias: 'share',
  type: 'derived',
  expression: {
    type: 'binary',
    operator: 'divide',
    left: { type: 'metric-ref', metric: 'orders' },
    right: { type: 'metric-ref', metric: 'orders' },
  },
} as const;
const SHARE_HELD: FilterTree = {
  op: 'and',
  children: [{ field: 'status', operator: 'eq', value: 'NEW' }],
};

/**
 * Orders with a field for each member a condition may carry: `status`
 * compares text in any case and `code` by it, `q` searches two fields for
 * words, `lines` takes an element match and `items` an analysis of its
 * elements.
 */
function orders(): DataViewDefinition {
  const base = ordersDefinition();
  return {
    ...base,
    fields: [
      ...base.fields,
      {
        name: 'code',
        label: 'Code',
        kind: 'string',
        stringComparison: 'case-sensitive',
      },
      { name: 'createdAt', label: 'Created', kind: 'datetime' },
      { name: 'shippedAt', label: 'Shipped', kind: 'datetime' },
      { name: 'owner', label: 'Owner', kind: 'ownerId' },
      {
        name: 'q',
        label: 'Search',
        kind: 'search',
        searchFields: ['status', 'warehouse'],
      },
      { name: 'lines', label: 'Lines', kind: 'elementMatch', elements: LINE },
      {
        name: 'items',
        label: 'Items',
        kind: 'array',
        elements: [
          ...LINE,
          {
            name: 'parts',
            label: 'Parts',
            kind: 'elementMatch',
            elements: LINE,
          },
        ],
      },
    ],
    analysis: {
      ...base.analysis!,
      expressions: true,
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
    views: [
      ...base.views!,
      { id: 'count', title: 'Count', config: analysisConfig() },
      {
        id: 'share',
        title: 'Share',
        config: analysisConfig({
          metrics: [
            { alias: 'orders', type: 'count' },
            { ...SHARE, filter: SHARE_HELD },
          ] as unknown as AnalysisViewConfig['metrics'],
        }),
      },
    ],
  };
}

type Asked = Readonly<{
  filter?: FilterExpression;
  metrics?: readonly { filter?: FilterExpression }[];
  elements?: readonly { filter?: FilterExpression }[];
}>;

/** Where a filter stands in a view, and where the query then carries it. */
const PLACES = {
  view: {
    config: (filter: unknown) => ({ filter }),
    asked: (query: Asked) => query.filter,
  },
  metric: {
    config: (filter: unknown) => ({
      metrics: [{ alias: 'orders', type: 'count', filter }],
    }),
    asked: (query: Asked) => query.metrics?.[0].filter,
  },
  metricOfElements: {
    config: (filter: unknown) => ({
      elements: [{ path: 'items' }],
      groups: [],
      metrics: [{ alias: 'orders', type: 'count', filter }],
    }),
    asked: (query: Asked) => query.metrics?.[0].filter,
  },
  element: {
    config: (filter: unknown) => ({
      elements: [{ path: 'items', filter }],
      groups: [],
      metrics: [{ alias: 'orders', type: 'count' }],
    }),
    asked: (query: Asked) => query.elements?.[0].filter,
  },
} as const;
type Place = keyof typeof PLACES;

/** What a tool answered, what it then had the source asked, and what it changed. */
interface Outcome {
  readonly out: ToolJsonObject;
  readonly asked: Asked | undefined;
  readonly changed: boolean;
}

function lastOf<T>(list: readonly T[]): T | undefined {
  return list[list.length - 1];
}

async function setup() {
  const memory = memorySource([], { now: () => NOW });
  const queries: Asked[] = [];
  const source: ViewSource = {
    ...memory,
    paged: (query, options) => {
      queries.push(query as unknown as Asked);
      return memory.paged!(query, options);
    },
    aggregate: (query, options) => {
      queries.push(query as unknown as Asked);
      return memory.aggregate!(query, options);
    },
  };
  const engine = new ViewEngine({
    resources: [
      { definition: orders(), source },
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
    environment: defaultRuntimeEnvironment({ now: () => NOW, timeZone: 'UTC' }),
  });
  const registry = createViewToolRegistry();
  registry.setHostContext({ engine });
  const tools = createViewEngineTools({
    registry,
    allowDashboardDraftEdit: true,
  });
  const run = async (name: string, args: unknown) =>
    (await tools
      .find(tool => tool.name === name)!
      .execute(JSON.parse(JSON.stringify(args)) as ToolJsonObject, {
        signal: new AbortController().signal,
      })) as ToolJsonObject;
  return { engine, registry, queries, tools, run };
}

async function viewQuery(
  view: 'all' | 'count' | 'share',
  args: unknown,
): Promise<Outcome> {
  const { engine, registry, queries, run } = await setup();
  const runtime = (await engine.open(`system:orders:${view}`)) as
    RecordViewRuntime | AnalysisViewRuntime;
  registry.registerSurface({
    kind: view === 'all' ? 'record' : 'analysis',
    targetId: 'view',
    surfaceRole: 'workbench',
    engine,
    runtime,
  } as Parameters<typeof registry.registerSurface>[0]);
  // Opening asks once; what is counted is what the tool asks.
  await vi.waitFor(() => expect(runtime.getSnapshot().result).not.toBeNull());
  queries.length = 0;
  const before = runtime.getSnapshot().draft;
  const out = await run('view_query', {
    targetId: 'view',
    ...(args as object),
  });
  return {
    out,
    asked: lastOf(queries),
    changed: runtime.getSnapshot().draft !== before,
  };
}

/** Members a call gives beside those of the tool, at each level of it. */
interface Beside {
  readonly call?: object;
  readonly spec?: object;
  readonly owned?: object;
}

async function openAdHoc(
  config: object,
  { call, spec }: Beside = {},
): Promise<Outcome> {
  const { queries, run } = await setup();
  const out = await run('view_explore', {
    action: 'open_ad_hoc',
    targetDefinitionId: 'orders',
    adHoc: { kind: 'analysis', config, showInWorkbench: false, ...spec },
    ...call,
  });
  return { out, asked: lastOf(queries), changed: false };
}

async function addPanel(
  config: object,
  { call, spec, owned }: Beside = {},
): Promise<Outcome> {
  const { engine, registry, queries, run } = await setup();
  const runtime = await engine.open('system:board:main');
  if (runtime.kind !== 'dashboard') throw new Error('expected dashboard');
  runtime.setBuilding(true);
  registry.registerSurface({
    kind: 'dashboard',
    targetId: 'board',
    surfaceRole: 'workbench',
    editable: true,
    engine,
    runtime,
  });
  const out = await run('dashboard_control', {
    action: 'add_panel',
    panelSpec: {
      kind: 'view',
      owned: {
        definitionId: 'orders',
        config: { ...analysisConfig(), ...config },
        ...owned,
      },
      ...spec,
    },
    ...call,
  });
  const added = lastOf(runtime.getSnapshot().draft.panels) as
    { owned?: { config: AnalysisViewConfig } } | undefined;
  if (added?.owned) {
    const view = engine.create('orders', {
      title: 'Panel',
      audience: 'personal',
      config: added.owned.config,
    });
    view.apply();
    await vi.waitFor(() => expect(queries.length).toBeGreaterThan(0));
  }
  return { out, asked: lastOf(queries), changed: added !== undefined };
}

/** The tools that take a filter the model writes. */
const TOOLS: readonly [
  string,
  (place: Place, filter: unknown) => Promise<Outcome>,
][] = [
  [
    'view_query',
    (place, filter) =>
      place === 'view'
        ? viewQuery('all', { filter })
        : viewQuery('count', { analysis: PLACES[place].config(filter) }),
  ],
  [
    'view_explore open_ad_hoc',
    (place, filter) => openAdHoc(PLACES[place].config(filter)),
  ],
  [
    'dashboard_control add_panel',
    (place, filter) => addPanel(PLACES[place].config(filter)),
  ],
];

function expectRefused({ out, asked, changed }: Outcome, member: string) {
  expect(out, JSON.stringify(out)).toMatchObject({
    ok: false,
    code: 'invalid_arguments',
    message: expect.stringContaining(`"${member}"`),
  });
  expect(asked).toBeUndefined();
  expect(changed).toBe(false);
}

const PAID = dsl.eq('status', 'PAID');
/** More than two hours from created to shipped, as a view writes it. */
const TWO_HOURS = {
  from: 'createdAt',
  comparison: 'gt',
  value: 2,
  unit: 'hour',
};
const tree = (field: string, operator: string, value: unknown) => ({
  op: 'and',
  children: [{ field, operator, value }],
});
const inLines = (predicate: unknown) => ({
  op: 'element-match',
  field: 'lines',
  predicate,
});

/** A filter as an expression or a tree, and the member no view holds of it. */
const REFUSED: readonly [string, unknown, string][] = [
  ['before-now with an offset', dsl.beforeNow('createdAt', '-P7D'), 'offset'],
  ['after-now with an offset', dsl.afterNow('createdAt', '-PT5H'), 'offset'],
  [
    'before-now in a time zone',
    dsl.beforeNow('createdAt', 'PT0S', { timeZone: 'Asia/Shanghai' }),
    'timeZone',
  ],
  [
    'a calendar day in a time zone',
    dsl.today('createdAt', { timeZone: 'Asia/Shanghai' }),
    'timeZone',
  ],
  [
    'recent days in a time zone',
    dsl.recentDays('createdAt', 7, { timeZone: 'Asia/Shanghai' }),
    'timeZone',
  ],
  [
    'a comparison by case on a field that ignores it',
    dsl.contains('status', 'red', 'case-sensitive'),
    'stringComparison',
  ],
  [
    'a comparison in any case on a field that heeds it',
    dsl.startsWith('code', 'red', 'case-insensitive'),
    'stringComparison',
  ],
  [
    'a comparison in any case where equality has none',
    {
      op: 'eq',
      field: 'status',
      value: 'x',
      stringComparison: 'case-insensitive',
    },
    'stringComparison',
  ],
  [
    'a search of one field',
    dsl.search('fox', { fields: ['warehouse'] }),
    'fields',
  ],
  ['a search of the whole model', dsl.search('fox'), 'fields'],
  [
    'a search for a phrase',
    { op: 'search', query: 'red fox', mode: 'phrase' },
    'mode',
  ],
  ['match-all under or', dsl.or([dsl.matchAll(), PAID]), 'match-all'],
  ['match-all under nor', dsl.nor([dsl.matchAll(), PAID]), 'match-all'],
  [
    'an and of match-all under or',
    dsl.or([dsl.and([dsl.matchAll()]), PAID]),
    'match-all',
  ],
  [
    'match-all among the children of an or',
    {
      op: 'or',
      children: [
        { op: 'match-all' },
        { field: 'status', operator: 'eq', value: 'PAID' },
      ],
    },
    'match-all',
  ],
  ['match-none', dsl.matchNone(), 'match-none'],
  ['before-today', dsl.beforeToday('createdAt', '08:00'), 'before-today'],
  ['earlier-days', dsl.earlierDays('createdAt', 30), 'earlier-days'],
  [
    'an operator the view has not, among the children of a tree',
    { op: 'and', children: [dsl.earlierDays('createdAt', 30)] },
    'earlier-days',
  ],
  [
    'a value beside an operator that takes none',
    { op: 'is-null', field: 'status', value: false },
    'value',
  ],
  [
    'an offset written as the value of a tree condition',
    {
      op: 'and',
      children: [{ field: 'createdAt', operator: 'before-now', value: '-P7D' }],
    },
    'value',
  ],
  [
    'an offset beside a tree condition',
    {
      op: 'and',
      children: [
        { field: 'createdAt', operator: 'before-now', offset: '-P7D' },
      ],
    },
    'offset',
  ],
  [
    'a comparison beside a tree condition',
    {
      op: 'and',
      children: [
        {
          field: 'status',
          operator: 'ends-with',
          value: 'red',
          stringComparison: 'case-sensitive',
        },
      ],
    },
    'stringComparison',
  ],
  [
    'a group operator beside a tree condition',
    {
      op: 'and',
      children: [{ op: 'nor', field: 'status', operator: 'eq', value: 'PAID' }],
    },
    'op',
  ],
  [
    'a time zone on a group',
    { ...dsl.and([dsl.today('createdAt')]), timeZone: 'Asia/Shanghai' },
    'timeZone',
  ],
  [
    'a time zone in the value of a calendar window',
    {
      op: 'and',
      children: [
        {
          field: 'createdAt',
          operator: 'between',
          value: { type: 'preset', preset: 'today', timeZone: 'Asia/Shanghai' },
        },
      ],
    },
    'timeZone',
  ],
  [
    'a time zone in the value of a relative window',
    {
      op: 'gte',
      field: 'createdAt',
      value: { type: 'relative', amount: 7, unit: 'day', timeZone: '+08:00' },
    },
    'timeZone',
  ],
  [
    'a member no date has, in a date with no type',
    { op: 'gte', field: 'createdAt', value: { from: '2026-09-17', tz: 'Z' } },
    'tz',
  ],
  [
    'an expression a view writes as a duration',
    dsl.expression(
      aggregation.dateDiff('createdAt', 'shippedAt', DateDiffUnit.HOUR),
      ComparisonOperator.GT,
      2,
    ),
    'expression',
  ],
  [
    'how a filter is put in force, on a group inside it',
    { op: 'and', children: [{ mode: 'merge', op: 'or', children: [PAID] }] },
    'mode',
  ],
  [
    'an offset that is no duration',
    { op: 'before-now', field: 'createdAt', offset: 'P' },
    'offset',
  ],
  [
    'a value given twice',
    { op: 'in', field: 'status', value: ['PAID'], values: ['NEW'] },
    'value',
  ],
  [
    'a field another operator reads',
    { op: 'owner-id', field: 'status', value: 'u1' },
    'field',
  ],
  [
    'a member no filter has',
    { op: 'eq', field: 'status', value: 'PAID', not: true },
    'not',
  ],
  [
    'an offset inside an element match',
    inLines(dsl.beforeNow('lines.at', '-P7D')),
    'offset',
  ],
  [
    'an offset on a name of the element itself',
    inLines(dsl.beforeNow('at', '-P7D')),
    'offset',
  ],
  [
    'a comparison by case inside an element match',
    inLines(dsl.contains('lines.sku', 'a', 'case-sensitive')),
    'stringComparison',
  ],
  [
    'match-all under or inside the element match of a tree',
    {
      op: 'and',
      children: [
        {
          field: 'lines',
          operator: 'element-match',
          value: dsl.or([dsl.matchAll(), dsl.eq('lines.sku', 'a')]),
        },
      ],
    },
    'match-all',
  ],
  [
    'a condition with no value inside an element match',
    inLines({
      op: 'and',
      operands: [
        dsl.eq('lines.sku', 'a'),
        { op: 'gte', field: 'lines.at', value: '' },
      ],
    }),
    'lines.at',
  ],
  [
    'a condition with no value inside the element match of a tree',
    {
      op: 'and',
      children: [
        {
          field: 'lines',
          operator: 'element-match',
          value: {
            op: 'and',
            children: [
              { field: 'lines.sku', operator: 'eq', value: 'a' },
              { field: 'lines.at', operator: 'gte', value: null },
            ],
          },
        },
      ],
    },
    'lines.at',
  ],
  [
    'a second bound in the value of a duration',
    tree('shippedAt', 'expression', { ...TWO_HOURS, max: 5 }),
    'max',
  ],
  [
    'a time zone in the value of a duration',
    tree('shippedAt', 'expression', { ...TWO_HOURS, timeZone: 'UTC' }),
    'timeZone',
  ],
  [
    'both ends of a range given to gte',
    {
      op: 'gte',
      field: 'createdAt',
      value: { from: '2026-09-17', to: '2026-09-20' },
    },
    'between',
  ],
  [
    'both ends of a range given to lte in a tree',
    tree('createdAt', 'lte', ['2026-09-17', '2026-09-20']),
    'between',
  ],
  [
    'both ends of a range given to gte inside an element match',
    inLines({
      op: 'and',
      children: [
        {
          field: 'lines.at',
          operator: 'gte',
          value: { type: 'absolute', from: '2026-09-17', to: '2026-09-20' },
        },
      ],
    }),
    'between',
  ],
];

/** The neighbours: the same operators as a view holds them. */
const KEPT: readonly [string, unknown, FilterExpression][] = [
  [
    'before-now at now',
    { op: 'before-now', field: 'createdAt', offset: 'P0D' },
    dsl.beforeNow('createdAt'),
  ],
  [
    'before-now at the number 0',
    { op: 'before-now', field: 'createdAt', offset: 0 },
    dsl.beforeNow('createdAt'),
  ],
  [
    'before-now at a zero with a fraction',
    { op: 'before-now', field: 'createdAt', offset: '-PT0.0S' },
    dsl.beforeNow('createdAt'),
  ],
  [
    'a duration between two times',
    tree('shippedAt', 'expression', TWO_HOURS),
    dsl.expression(
      aggregation.dateDiff('createdAt', 'shippedAt', DateDiffUnit.HOUR),
      ComparisonOperator.GT,
      2,
    ),
  ],
  [
    'a duration between two bounds, as two conditions',
    {
      op: 'and',
      children: [
        { field: 'shippedAt', operator: 'expression', value: TWO_HOURS },
        {
          field: 'shippedAt',
          operator: 'expression',
          value: { ...TWO_HOURS, comparison: 'lt', value: 5 },
        },
      ],
    },
    dsl.and([
      dsl.expression(
        aggregation.dateDiff('createdAt', 'shippedAt', DateDiffUnit.HOUR),
        ComparisonOperator.GT,
        2,
      ),
      dsl.expression(
        aggregation.dateDiff('createdAt', 'shippedAt', DateDiffUnit.HOUR),
        ComparisonOperator.LT,
        5,
      ),
    ]),
  ],
  [
    'all of, or any of, one condition',
    {
      op: 'and',
      children: [
        { op: 'and', field: 'status', operator: 'eq', value: 'PAID' },
        { logic: 'OR', field: 'code', operator: 'eq', value: 'A' },
      ],
    },
    dsl.and([PAID, dsl.eq('code', 'A')]),
  ],
  [
    'after-now with no offset',
    { op: 'after-now', field: 'createdAt' },
    dsl.afterNow('createdAt'),
  ],
  [
    'a calendar day in no named zone',
    {
      op: 'period',
      field: 'createdAt',
      unit: 'day',
      offset: 0,
      timeZone: null,
    },
    dsl.between('createdAt', Date.UTC(2026, 8, 16), Date.UTC(2026, 8, 17) - 1),
  ],
  [
    'an absolute window with a time zone of its own',
    {
      op: 'and',
      children: [
        {
          field: 'createdAt',
          operator: 'between',
          value: {
            type: 'absolute',
            from: '2026-09-17',
            to: '2026-09-17',
            timeZone: 'Asia/Shanghai',
          },
        },
      ],
    },
    dsl.between(
      'createdAt',
      Date.parse('2026-09-17T00:00:00+08:00'),
      Date.parse('2026-09-18T00:00:00+08:00') - 1,
    ),
  ],
  [
    'the comparison of a field that ignores case',
    dsl.contains('status', 'red', 'case-insensitive'),
    dsl.contains('status', 'red', 'case-insensitive'),
  ],
  [
    'the comparison of a field that heeds case',
    dsl.contains('code', 'red', 'case-sensitive'),
    dsl.contains('code', 'red', 'case-sensitive'),
  ],
  [
    'the field’s own comparison beside a tree condition',
    {
      op: 'and',
      children: [
        {
          field: 'code',
          operator: 'ends-with',
          value: 'red',
          stringComparison: 'case-sensitive',
        },
      ],
    },
    dsl.endsWith('code', 'red', 'case-sensitive'),
  ],
  [
    'a search as the view’s own, its fields in any order',
    dsl.search('red fox', { fields: ['warehouse', 'status'] }),
    dsl.search('red fox', { fields: ['status', 'warehouse'] }),
  ],
  ['match-all under and', dsl.and([dsl.matchAll(), PAID]), PAID],
  [
    'an empty group under or, a view’s way to say no condition',
    {
      op: 'or',
      children: [
        { op: 'and', children: [] },
        { field: 'status', operator: 'eq', value: 'PAID' },
      ],
    },
    PAID,
  ],
  [
    'a value left empty beside an operator that takes none',
    {
      op: 'and',
      children: [
        {
          field: 'lines',
          operator: 'is-empty',
          value: { op: 'and', children: [] },
        },
      ],
    },
    dsl.or([dsl.isEmpty('lines'), dsl.isNull('lines')]),
  ],
  [
    'true beside an operator that takes no value',
    { op: 'exists', field: 'status', value: true },
    dsl.exists('status'),
  ],
  [
    'the view’s own field beside an operator that names none',
    { op: 'owner-id', field: 'owner', value: 'u1' },
    dsl.ownerId('u1'),
  ],
  [
    'a comparison inside an element match',
    inLines(dsl.contains('lines.sku', 'a', 'case-insensitive')),
    dsl.elementMatch('lines', dsl.contains('sku', 'a', 'case-insensitive')),
  ],
];

describe.each(TOOLS)('%s', (_name, ask) => {
  it.each(REFUSED)('refuses %s', async (_n, filter, member) => {
    expectRefused(await ask('view', filter), member);
  });

  it.each(KEPT)('keeps %s', async (_n, filter, expected) => {
    const { out, asked } = await ask('view', filter);
    expect(out.ok, JSON.stringify(out)).toBe(true);
    expect(asked?.filter).toEqual(expected);
  });

  describe.each([
    ['metric', 'status', 'createdAt'],
    ['metricOfElements', 'items.sku', 'items.at'],
    ['element', 'items.sku', 'items.at'],
  ] as const)('in the filter of an analysis’s %s', (place, text, time) => {
    it.each<[string, FilterExpression, string]>([
      ['an offset', dsl.beforeNow(time, '-P7D'), 'offset'],
      ['a time zone', dsl.today(time, { timeZone: '+08:00' }), 'timeZone'],
      [
        'a comparison by case',
        dsl.contains(text, 'red', 'case-sensitive'),
        'stringComparison',
      ],
      [
        'match-all under nor',
        dsl.nor([dsl.matchAll(), dsl.eq(text, 'red')]),
        'match-all',
      ],
    ])('refuses %s', async (_n, filter, member) => {
      expectRefused(await ask(place, filter), member);
    });

    it('keeps the comparison of the field', async () => {
      const { out, asked } = await ask(
        place,
        dsl.contains(text, 'red', 'case-insensitive'),
      );
      expect(out.ok, JSON.stringify(out)).toBe(true);
      expect(PLACES[place].asked(asked!)).toEqual(
        dsl.contains(text.replace('items.', ''), 'red', 'case-insensitive'),
      );
    });
  });
});

it.each(TOOLS)(
  '%s refuses a condition with no value inside an element match of an analysis’s element',
  async (_n, ask) => {
    const filter = {
      op: 'element-match',
      field: 'items.parts',
      predicate: {
        op: 'and',
        operands: [
          dsl.eq('items.parts.sku', 'a'),
          { op: 'gte', field: 'items.parts.at', value: '' },
        ],
      },
    };
    expectRefused(await ask('element', filter), 'items.parts.at');
  },
);

describe('what the refusal of a time zone says to write instead', () => {
  const DAY = Date.parse('2026-09-17T00:00:00+08:00');
  const LAST = DAY + 86_400_000 - 1;
  const IN_ZONE = {
    type: 'absolute',
    from: '2026-09-17',
    timeZone: 'Asia/Shanghai',
  };
  const by = (operator: string, to?: string) => ({
    conditions: [
      {
        field: 'createdAt',
        operator,
        value: { ...IN_ZONE, ...(to ? { to } : {}) },
      },
    ],
  });

  it('names a day in a zone for gt and lt too', async () => {
    const { out } = await viewQuery('all', {
      filter: {
        ...dsl.gt('createdAt', '2026-09-17'),
        timeZone: 'Asia/Shanghai',
      },
    });
    expect(out.message).toContain(
      'by gte or lte, or by gt or lt in an expression ({ op, field, value }), with { type: "absolute", from, timeZone }',
    );
  });

  it.each<[string, unknown, FilterExpression]>([
    ['gte', by('gte'), dsl.gte('createdAt', DAY)],
    ['lte', by('lte'), dsl.lte('createdAt', LAST)],
    [
      'between',
      by('between', '2026-09-17'),
      dsl.between('createdAt', DAY, LAST),
    ],
    [
      'gt and a day in a zone',
      { op: 'gt', field: 'createdAt', value: IN_ZONE },
      dsl.gte('createdAt', LAST + 1),
    ],
    [
      'lt and a day in a zone',
      { op: 'lt', field: 'createdAt', value: IN_ZONE },
      dsl.lte('createdAt', DAY - 1),
    ],
    [
      'gt and a plain date',
      dsl.gt('createdAt', '2026-09-17'),
      dsl.gte('createdAt', Date.UTC(2026, 8, 18)),
    ],
    [
      'lt and a plain date',
      dsl.lt('createdAt', '2026-09-17'),
      dsl.lte('createdAt', Date.UTC(2026, 8, 17) - 1),
    ],
  ])('asks what it says, by %s', async (_n, filter, expected) => {
    const { out, asked } = await viewQuery('all', { filter });
    expect(out.ok, JSON.stringify(out)).toBe(true);
    expect(asked?.filter).toEqual(expected);
  });
});

describe('a filter a view holds on a derived metric', () => {
  const sent = (filter: unknown) =>
    viewQuery('share', {
      analysis: {
        metrics: [
          { alias: 'orders', type: 'count' },
          { ...SHARE, filter },
        ],
      },
    });

  it('is sent back as it is held', async () => {
    const { out, asked } = await sent(SHARE_HELD);
    expect(out.ok, JSON.stringify(out)).toBe(true);
    expect(asked?.metrics?.map(metric => metric.filter)).toEqual([
      undefined,
      undefined,
    ]);
  });

  it('is refused when it is another', async () => {
    expectRefused(await sent(PAID), 'filter');
  });
});

describe('a filter given where none is read', () => {
  const COUNT = { alias: 'orders', type: 'count' };
  const ANALYSIS_TOOLS: readonly [
    string,
    (config: object) => Promise<Outcome>,
  ][] = [
    ['view_query', config => viewQuery('count', { analysis: config })],
    ['view_explore open_ad_hoc', openAdHoc],
    ['dashboard_control add_panel', addPanel],
  ];

  describe.each(ANALYSIS_TOOLS)('%s', (_name, ask) => {
    it.each<[string, object, string, string]>([
      [
        'where of a metric',
        { metrics: [{ ...COUNT, where: PAID }] },
        'where',
        'write it as its "filter"',
      ],
      [
        'conditions of a metric',
        {
          metrics: [
            {
              ...COUNT,
              conditions: [{ field: 'status', operator: 'eq', value: 'PAID' }],
            },
          ],
        },
        'conditions',
        'write it as its "filter"',
      ],
      [
        'filter of a derived metric',
        { metrics: [COUNT, { ...SHARE, filter: PAID }] },
        'filter',
        'a derived metric reads none, so leave it out',
      ],
      [
        'filter inside the expression of a derived metric',
        {
          metrics: [
            COUNT,
            {
              ...SHARE,
              expression: {
                ...SHARE.expression,
                left: { ...SHARE.expression.left, filter: PAID },
              },
            },
          ],
        },
        'filter',
        'compute from that metric',
      ],
      [
        'where in the expression of a numeric metric',
        {
          metrics: [
            {
              alias: 'orders',
              type: 'numeric',
              function: 'sum',
              expression: { type: 'field', field: 'amount', where: PAID },
            },
          ],
        },
        'where',
        'write it as the "filter" of a metric',
      ],
      [
        'filter of a group',
        {
          groups: [
            { alias: 'wh', type: 'terms', field: 'warehouse', filter: PAID },
          ],
        },
        'filter',
        'give the',
      ],
      [
        'where of an element',
        {
          elements: [{ path: 'items', where: dsl.eq('items.sku', 'a') }],
          groups: [],
          metrics: [COUNT],
        },
        'where',
        'write it as its "filter"',
      ],
      ['where of the view', { where: PAID }, 'where', 'give the'],
      [
        'where of a metric that keeps no record',
        { metrics: [{ ...COUNT, where: dsl.matchNone() }] },
        'where',
        'write it as its "filter"',
      ],
    ])('refuses the %s', async (_n, config, member, belongs) => {
      const outcome = await ask(config);
      expectRefused(outcome, member);
      expect(outcome.out.message).toContain(belongs);
    });

    it.each([
      ['null', null],
      ['an empty list', []],
      ['an empty object', {}],
      ['a group of no conditions', { op: 'and', conditions: [] }],
    ])('passes over a where that is %s', async (_n, where) => {
      const { out, asked } = await ask({
        groups: [],
        metrics: [{ ...COUNT, where }],
      });
      expect(out.ok, JSON.stringify(out)).toBe(true);
      expect(asked?.metrics?.[0].filter).toBeUndefined();
    });
  });

  it.each<[string, () => Promise<Outcome>, string]>([
    [
      'record of view_query',
      () => viewQuery('all', { record: { filter: PAID } }),
      'filter',
    ],
    [
      'a summary of view_query',
      () =>
        viewQuery('all', {
          record: {
            summaries: [{ field: 'amount', function: 'sum', filter: PAID }],
          },
        }),
      'filter',
    ],
    [
      'analysis of view_query',
      () => viewQuery('count', { analysis: { filter: PAID } }),
      'filter',
    ],
    [
      'the call of view_query, by another name',
      () => viewQuery('all', { where: PAID }),
      'where',
    ],
    [
      'the call of open_ad_hoc',
      () => openAdHoc({}, { call: { filter: PAID } }),
      'filter',
    ],
    ['adHoc', () => openAdHoc({}, { spec: { filter: PAID } }), 'filter'],
    [
      'the call of add_panel',
      () => addPanel({}, { call: { filter: PAID } }),
      'filter',
    ],
    ['panelSpec', () => addPanel({}, { spec: { filter: PAID } }), 'filter'],
    [
      'panelSpec.owned',
      () => addPanel({}, { owned: { filter: PAID } }),
      'filter',
    ],
  ])('refuses one in %s', async (_n, ask, member) => {
    expectRefused(await ask(), member);
  });
});

describe('a group gives its conditions as a list', () => {
  const VALUE = { field: 'status', operator: 'eq', value: 'PAID' };
  const KEYS = [
    ['children', VALUE],
    ['operands', PAID],
    ['conditions', VALUE],
  ] as const;

  for (const [name, ask] of TOOLS)
    for (const [key, one] of KEYS) {
      it.each<[string, unknown]>([
        ['one condition', { [key]: one }],
        ['one condition under an operator', { op: 'or', [key]: one }],
        ['a text', { op: 'and', [key]: 'status = PAID' }],
        [
          'one condition, in a group inside it',
          { op: 'and', children: [{ op: 'nor', [key]: one }] },
        ],
      ])(`${name} refuses ${key} given as %s`, async (_n, filter) => {
        expectRefused(await ask('view', filter), key);
      });
    }

  it.each([
    [{ children: null }],
    [{ operands: null }],
    [{ children: [] }],
    [{ op: 'and', operands: [] }],
    [{ conditions: [] }],
    [{ op: 'or', conditions: [] }],
  ])('view_query reads %j as no condition', async filter => {
    const { out, asked } = await viewQuery('all', { filter });
    expect(out.ok, JSON.stringify(out)).toBe(true);
    expect(asked?.filter).toEqual(dsl.matchAll());
  });
});

describe('a date bound reads one end', () => {
  const DAY = '2026-09-17';
  const SPELLED: readonly [string, (to?: string) => unknown][] = [
    ['an absolute value', to => ({ type: 'absolute', from: DAY, to })],
    ['a value with no type', to => ({ from: DAY, to })],
    ['a pair', to => (to === undefined ? DAY : [DAY, to])],
  ];
  const WRITTEN: readonly [
    string,
    readonly string[],
    (operator: string, value: unknown) => unknown,
  ][] = [
    [
      'as conditions',
      ['gte', 'lte'],
      (operator, value) => ({
        conditions: [{ field: 'createdAt', operator, value }],
      }),
    ],
    [
      'as an expression',
      ['gt', 'gte', 'lt', 'lte'],
      (op, value) => ({ op, field: 'createdAt', value }),
    ],
  ];
  const START = Date.parse(`${DAY}T00:00:00Z`);
  const ASKED: Readonly<Record<string, FilterExpression>> = {
    gte: dsl.gte('createdAt', START),
    lte: dsl.lte('createdAt', START + 86_400_000 - 1),
  };

  for (const [form, operators, write] of WRITTEN)
    for (const operator of operators)
      for (const [spelling, value] of SPELLED) {
        it(`refuses two ends under ${operator}, ${spelling} ${form}`, async () => {
          const filter = write(operator, value('2026-09-20'));
          expectRefused(await viewQuery('all', { filter }), 'between');
        });

        // How gt and lt read a day: `filterKeepsItsMeaning.test.ts`.
        if (operator in ASKED)
          it.each([
            ['one end', undefined],
            ['the same end twice', DAY],
          ])(
            `keeps %s under ${operator}, ${spelling} ${form}`,
            async (_n, to) => {
              const filter = write(operator, value(to));
              const { out, asked } = await viewQuery('all', { filter });
              expect(out.ok, JSON.stringify(out)).toBe(true);
              expect(asked?.filter).toEqual(ASKED[operator]);
            },
          );
      }
});

describe('view_query, a filter written as conditions', () => {
  const VALUE = { field: 'status', operator: 'eq', value: 'PAID' };

  it.each<[string, unknown, string]>([
    [
      'an offset',
      {
        conditions: [
          { field: 'createdAt', operator: 'before-now', offset: '-P7D' },
        ],
      },
      'offset',
    ],
    [
      'a calendar day in a time zone',
      {
        conditions: [
          {
            field: 'createdAt',
            operator: 'period',
            unit: 'day',
            offset: 0,
            timeZone: '+08:00',
          },
        ],
      },
      'timeZone',
    ],
    [
      'a day beside a calendar operator',
      {
        conditions: [
          {
            field: 'createdAt',
            operator: 'period',
            unit: 'day',
            offset: 0,
            value: '2026-09-01',
          },
        ],
      },
      'value',
    ],
    [
      'a period offset with no calendar preset',
      {
        conditions: [
          {
            field: 'createdAt',
            operator: 'period',
            unit: 'month',
            offset: -3,
          },
        ],
      },
      'offset',
    ],
    [
      'match-all under or',
      { op: 'or', conditions: [{ op: 'match-all' }, VALUE] },
      'match-all',
    ],
    [
      'a condition that is the whole filter',
      { field: 'createdAt', operator: 'after-now', offset: 'P1D' },
      'offset',
    ],
    ['a mode there is not', { mode: 'append', conditions: [VALUE] }, 'mode'],
    ['conditions in no group', [VALUE], 'filter'],
    ['text', 'status = PAID', 'filter'],
    [
      'members that make no condition',
      { operator: 'eq', value: 1 },
      'operator',
    ],
  ])('refuses %s', async (_n, filter, member) => {
    expectRefused(await viewQuery('all', { filter }), member);
  });

  it.each([['or'], ['nor']])(
    'refuses the default of a deletion condition under %s, on a view that declares none',
    async op => {
      const { out, asked, changed } = await viewQuery('all', {
        filter: {
          op,
          conditions: [{ op: 'deletion', state: 'active' }, VALUE],
        },
      });
      expect(out).toMatchObject({
        ok: false,
        issues: [
          { code: 'filter.field.unknown', params: { field: 'deleted' } },
        ],
      });
      expect(asked).toBeUndefined();
      expect(changed).toBe(false);
    },
  );

  it('takes merge as how a filter is put in force, beside a search too', async () => {
    const { out, asked } = await viewQuery('all', {
      filter: { mode: 'merge', op: 'search', query: 'fox' },
    });
    expect(out.ok, JSON.stringify(out)).toBe(true);
    expect(asked?.filter).toEqual(
      dsl.search('fox', { fields: ['status', 'warehouse'] }),
    );
  });

  it('admits period conditions (with and without offset) in the view_query tool schema and translates them to calendar presets', async () => {
    const { tools } = await setup();
    const schema = tools.find(tool => tool.name === 'view_query')!.parameters;

    const lastMonthArgs = {
      filter: {
        conditions: [
          {
            field: 'createdAt',
            operator: 'period',
            unit: 'month',
            offset: -1,
          },
        ],
      },
    };
    const thisMonthArgs = {
      filter: {
        conditions: [{ field: 'createdAt', operator: 'period', unit: 'month' }],
      },
    };

    expect(schemaIssues(lastMonthArgs, schema, {})).toEqual([]);
    expect(schemaIssues(thisMonthArgs, schema, {})).toEqual([]);
    expect(
      schemaIssues(
        {
          filter: {
            conditions: [
              {
                field: 'createdAt',
                operator: 'period',
                unit: 'month',
                offset: 5,
              },
            ],
          },
        },
        schema,
        {},
      ),
    ).not.toEqual([]);

    const prev = await viewQuery('all', lastMonthArgs);
    expect(prev.out.ok, JSON.stringify(prev.out)).toBe(true);
    expect(prev.asked?.filter).toEqual(
      dsl.between(
        'createdAt',
        Date.UTC(2026, 7, 1, 0, 0, 0, 0),
        Date.UTC(2026, 7, 31, 23, 59, 59, 999),
      ),
    );

    const curr = await viewQuery('all', thisMonthArgs);
    expect(curr.out.ok, JSON.stringify(curr.out)).toBe(true);
    expect(curr.asked?.filter).toEqual(
      dsl.between(
        'createdAt',
        Date.UTC(2026, 8, 1, 0, 0, 0, 0),
        Date.UTC(2026, 8, 30, 23, 59, 59, 999),
      ),
    );
  });
});

describe('dashboard_control, the value of a date filter', () => {
  const ZONED = { type: 'preset', preset: 'today', timeZone: 'Asia/Shanghai' };
  const TODAY = { type: 'preset', preset: 'today' };

  async function board() {
    const { engine, registry, run } = await setup();
    const runtime = await engine.open('system:board:main');
    if (runtime.kind !== 'dashboard') throw new Error('expected dashboard');
    runtime.setBuilding(true);
    const name = runtime.addFilter({ label: 'Day', type: 'date' })!;
    registry.registerSurface({
      kind: 'dashboard',
      targetId: 'board',
      surfaceRole: 'workbench',
      editable: true,
      engine,
      runtime,
    });
    return {
      state: () => runtime.getSnapshot(),
      control: (args: (filterName: string) => unknown) =>
        run('dashboard_control', args(name)),
    };
  }

  it.each<[string, (name: string, value: unknown) => unknown]>([
    [
      'set_filter',
      (filterName, filterValue) => ({
        action: 'set_filter',
        filterName,
        filterValue,
      }),
    ],
    [
      'manage_filter add',
      (_name, defaultValue) => ({
        action: 'manage_filter',
        filterSpec: { op: 'add', label: 'Shipped', type: 'date', defaultValue },
      }),
    ],
    [
      'manage_filter update',
      (name, defaultValue) => ({
        action: 'manage_filter',
        filterSpec: { op: 'update', name, defaultValue },
      }),
    ],
  ])('%s refuses a time zone the value cannot hold', async (_n, args) => {
    const { state, control } = await board();
    const { draft, filters } = state();
    const out = await control(name => args(name, ZONED));
    expect(out, JSON.stringify(out)).toMatchObject({
      ok: false,
      code: 'invalid_arguments',
      message: expect.stringContaining('"timeZone"'),
    });
    expect(state().draft).toBe(draft);
    expect(state().filters.values).toEqual(filters.values);

    expect(await control(name => args(name, TODAY))).toMatchObject({
      ok: true,
    });
  });
});
