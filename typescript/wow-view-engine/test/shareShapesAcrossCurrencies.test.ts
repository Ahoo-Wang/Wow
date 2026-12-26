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
 * Shapes that are a share of a whole, over money whose currency each record
 * holds, read across rows each in one currency but not the same one (#8008
 * B). A pie of a yen shop and a dollar shop adds them into its whole; a
 * stack of them at one day adds them into its height. The shape draws
 * nothing and says why with its family's `not-additive` code; the result
 * is drawn as its table, each row in its own currency. A stack is judged at
 * each point: a stack whose every point is in one currency adds nothing
 * unlike. A stack of what does not add (an average) keeps drawing.
 */

import {
  AggregationDateUnit,
  AggregationExpressionType,
  AggregationFunction,
  AggregationGroupType,
  AggregationMetricType,
  SortDirection,
} from '@ahoo-wang/wow-client/dsl';
import {
  act,
  cleanup,
  render,
  renderHook,
  waitFor,
} from '@testing-library/react';
import { createElement } from 'react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import {
  MemoryViewStore,
  ViewEngine,
  projectAnalysis,
  type AnalysisGroup,
  type AnalysisMetric,
  type AnalysisViewConfig,
  type CartesianData,
  type ChartSpec,
  type DataViewDefinition,
  type Issue,
  type RecordData,
  type ViewRuntime,
  type ViewSource,
} from '../src/index.js';
import {
  useAnalysisEditor,
  useAnalysisResult,
  useOpenView,
  useViewRuntime,
} from '../src/react/index.js';
import { drawnResultIssues } from '../src/runtime/execute.js';
import { DataWorkbench } from '../src/ui/index.js';
import {
  analysisConfig,
  ordersDefinition,
  resourcesOf,
  testSource,
} from './fixtures.js';

afterEach(cleanup);

const D1 = '2026-09-01T00:00:00.000Z';
const D2 = '2026-09-02T00:00:00.000Z';
const CONTEXT = { timeZone: 'UTC', now: new Date('2026-09-10T00:00:00Z') };

const terms = (alias: string): AnalysisGroup => ({
  type: AggregationGroupType.TERMS,
  field: alias,
  alias,
});
const SHOP = terms('shop');
const REGION = terms('region');
const DAY: AnalysisGroup = {
  type: AggregationGroupType.DATE_HISTOGRAM,
  field: 'createdAt',
  alias: 'day',
  unit: AggregationDateUnit.DAY,
  timeZone: 'UTC',
};

const TOTAL: AnalysisMetric = {
  type: AggregationMetricType.NUMERIC,
  alias: 'total',
  function: AggregationFunction.SUM,
  expression: { type: AggregationExpressionType.FIELD, field: 'amount' },
};
const MEAN: AnalysisMetric = {
  type: AggregationMetricType.NUMERIC,
  alias: 'mean',
  function: AggregationFunction.AVG,
  expression: { type: AggregationExpressionType.FIELD, field: 'amount' },
};
/** A fee charged in the payment provider's currency, not the order's. */
const FEE: AnalysisMetric = {
  type: AggregationMetricType.NUMERIC,
  alias: 'fee',
  function: AggregationFunction.SUM,
  expression: { type: AggregationExpressionType.FIELD, field: 'fee' },
};
const ORDERS: AnalysisMetric = {
  type: AggregationMetricType.COUNT,
  alias: 'orders',
};

/** Orders whose amount is money in each record's own currency. */
function definition(): DataViewDefinition {
  return ordersDefinition({
    fields: [
      { name: 'id', label: 'Order', kind: 'string', sortable: true },
      { name: 'shop', label: 'Shop', kind: 'string' },
      { name: 'region', label: 'Region', kind: 'string' },
      { name: 'currency', label: 'Currency', kind: 'string' },
      {
        name: 'amount',
        label: 'Amount',
        kind: 'number',
        summary: [AggregationFunction.SUM, AggregationFunction.AVG],
        numeric: { type: 'money', scale: 2, currencyField: 'currency' },
      },
      { name: 'feeCurrency', label: 'Fee currency', kind: 'string' },
      {
        name: 'fee',
        label: 'Fee',
        kind: 'number',
        summary: [AggregationFunction.SUM],
        numeric: { type: 'money', scale: 2, currencyField: 'feeCurrency' },
      },
      { name: 'createdAt', label: 'Created', kind: 'datetime' },
    ],
    analysis: {
      count: true,
      fields: [
        {
          field: 'currency',
          groups: [AggregationGroupType.TERMS],
          functions: [],
          any: true,
          distinctCount: true,
        },
        { field: 'shop', groups: [AggregationGroupType.TERMS], functions: [] },
        {
          field: 'region',
          groups: [AggregationGroupType.TERMS],
          functions: [],
        },
        {
          field: 'feeCurrency',
          groups: [AggregationGroupType.TERMS],
          functions: [],
          any: true,
          distinctCount: true,
        },
        {
          field: 'amount',
          groups: [],
          functions: [AggregationFunction.SUM, AggregationFunction.AVG],
        },
        { field: 'fee', groups: [], functions: [AggregationFunction.SUM] },
        {
          field: 'createdAt',
          groups: [AggregationGroupType.DATE_HISTOGRAM],
          functions: [],
          dateUnits: [AggregationDateUnit.DAY],
        },
      ],
    },
  });
}

/** One group's orders, all in `currency`, its companions saying so. */
const row = (
  keys: Record<string, string>,
  currency: string,
  total: number,
): RecordData => ({
  ...keys,
  total,
  mean: total,
  orders: 1,
  total__currencies: 1,
  total__currency: currency,
  mean__currencies: 1,
  mean__currency: currency,
});

/** A row's fee, in the provider's currency. */
const withFee = (base: RecordData, currency: string, fee: number) => ({
  ...base,
  fee,
  fee__currencies: 1,
  fee__currency: currency,
});

const config = (
  groups: AnalysisGroup[],
  chart: ChartSpec,
  metrics: AnalysisViewConfig['metrics'] = [TOTAL, ORDERS, MEAN],
): AnalysisViewConfig =>
  analysisConfig({ groups, metrics, layout: 'chart', chart });

const stacked = (
  extra: Partial<NonNullable<ChartSpec['cartesian']>> = {},
  metric = 'total',
): ChartSpec => ({
  type: 'bar',
  cartesian: {
    x: 'day',
    splitBy: 'shop',
    series: [{ metric, stack: 'all' }],
    ...extra,
  },
});

/**
 * Each family over two groups: a dollar one and a yen one where `crossing`,
 * both in dollars where not.
 */
const FAMILIES = [
  {
    family: 'pie',
    code: 'chart.pie.not-additive',
    path: ['chart', 'pie', 'value'],
    config: config([SHOP], {
      type: 'pie',
      pie: { category: 'shop', value: 'total' },
    }),
    keys: [{ shop: 'A' }, { shop: 'B' }],
  },
  {
    family: 'treemap',
    code: 'chart.treemap.not-additive',
    path: ['chart', 'treemap', 'value'],
    config: config([SHOP], {
      type: 'treemap',
      treemap: { category: 'shop', value: 'total' },
    }),
    keys: [{ shop: 'A' }, { shop: 'B' }],
  },
  ...(['sunburst', 'tree', 'sankey'] as const).map(family => ({
    family,
    code: `chart.${family}.not-additive`,
    path: ['chart', family, 'value'],
    config: config([REGION, SHOP], {
      type: family,
      [family]: { levels: ['region', 'shop'], value: 'total' },
    }),
    keys: [
      { region: 'East', shop: 'A' },
      { region: 'East', shop: 'B' },
    ],
  })),
  {
    family: 'waterfall',
    code: 'chart.waterfall.not-additive',
    path: ['chart', 'waterfall', 'value'],
    config: config([DAY], {
      type: 'waterfall',
      waterfall: { x: 'day', value: 'total' },
    }),
    keys: [{ day: D1 }, { day: D2 }],
  },
  {
    family: 'themeRiver',
    code: 'chart.themeRiver.not-additive',
    path: ['chart', 'themeRiver', 'value'],
    config: config([DAY, SHOP], {
      type: 'themeRiver',
      themeRiver: { x: 'day', splitBy: 'shop', value: 'total' },
    }),
    keys: [
      { day: D1, shop: 'A' },
      { day: D1, shop: 'B' },
    ],
  },
  {
    family: 'a stack of bars',
    code: 'chart.cartesian.percent-not-additive',
    path: ['chart', 'cartesian', 'series', 0, 'stack'],
    config: config([DAY, SHOP], stacked()),
    keys: [
      { day: D1, shop: 'A' },
      { day: D1, shop: 'B' },
    ],
  },
  {
    family: 'a stack to 100%',
    code: 'chart.cartesian.percent-not-additive',
    path: ['chart', 'cartesian', 'percentStack'],
    config: config([DAY, SHOP], stacked({ percentStack: true })),
    keys: [
      { day: D1, shop: 'A' },
      { day: D1, shop: 'B' },
    ],
  },
];

const projected = (config: AnalysisViewConfig, rows: RecordData[]) =>
  projectAnalysis(definition(), config, rows, { context: CONTEXT });

/** What the screen says of a result, the draft drawing `drawn`. */
const said = (
  ran: AnalysisViewConfig,
  drawn: AnalysisViewConfig,
  rows: RecordData[],
  issues: Issue[] = [],
) =>
  drawnResultIssues({
    draft: drawn,
    issues,
    result: {
      config: ran,
      data: { kind: 'analysis', view: projected(ran, rows), issues: [] },
    },
  });

describe('a share of a whole across currencies draws nothing, and says why', () => {
  it.each(FAMILIES)('$family', ({ config, code, path, keys }) => {
    const rows = [row(keys[0], 'USD', 10), row(keys[1], 'JPY', 2000)];
    expect(projected(config, rows).chart).toBeUndefined();
    expect(said(config, config, rows)).toEqual([
      {
        code,
        path,
        params: { metric: 'total' },
        severity: 'warning',
      },
    ]);
  });
});

describe('a share of a whole in one currency draws as before', () => {
  it.each(FAMILIES)('$family', ({ config, keys }) => {
    const rows = [row(keys[0], 'USD', 10), row(keys[1], 'USD', 20)];
    expect(projected(config, rows).chart?.type).toBe(
      config.chart.type === 'bar' ? 'cartesian' : config.chart.type,
    );
    expect(said(config, config, rows)).toEqual([]);
  });
});

describe('a stack is judged at each point', () => {
  it.each([
    {
      // Each day's shops are in one currency: no height adds unlike
      // amounts; the days compare as bars side by side do.
      name: 'a split stack whose every day is in one currency',
      config: config([DAY, SHOP], stacked()),
      rows: [
        row({ day: D1, shop: 'A' }, 'USD', 10),
        row({ day: D1, shop: 'B' }, 'USD', 20),
        row({ day: D2, shop: 'C' }, 'JPY', 2000),
        row({ day: D2, shop: 'D' }, 'JPY', 3000),
      ],
    },
    {
      // One row a day: its segments are its own metrics, in one currency.
      name: 'an unsplit stack of an amount and a count',
      config: config([DAY], {
        type: 'bar',
        cartesian: {
          x: 'day',
          series: [
            { metric: 'total', stack: 'all' },
            { metric: 'orders', stack: 'all' },
          ],
        },
      }),
      rows: [row({ day: D1 }, 'USD', 10), row({ day: D2 }, 'JPY', 2000)],
    },
    {
      // A shop whose own orders mix currencies has no amount (`settleRow`):
      // the day's other segments are in one currency.
      name: 'a split stack beside a shop mixed within itself',
      config: config([DAY, SHOP], stacked()),
      rows: [
        row({ day: D1, shop: 'A' }, 'USD', 10),
        { ...row({ day: D1, shop: 'B' }, 'JPY', 2000), total__currencies: 2 },
        row({ day: D1, shop: 'C' }, 'USD', 20),
      ],
    },
    {
      name: 'a stack of an average, which adds nothing true anyway',
      config: config([DAY, SHOP], stacked({}, 'mean')),
      rows: [
        row({ day: D1, shop: 'A' }, 'USD', 10),
        row({ day: D1, shop: 'B' }, 'JPY', 2000),
      ],
    },
    {
      name: 'a stack of counts across currencies: a count has none',
      config: config([DAY, SHOP], stacked({}, 'orders')),
      rows: [
        row({ day: D1, shop: 'A' }, 'USD', 10),
        row({ day: D1, shop: 'B' }, 'JPY', 2000),
      ],
    },
    {
      // Side by side, nothing is added: the charts that only compare keep
      // drawing (#8019).
      name: 'the same bars unstacked',
      config: config([DAY, SHOP], {
        type: 'bar',
        cartesian: { x: 'day', splitBy: 'shop', series: [{ metric: 'total' }] },
      }),
      rows: [
        row({ day: D1, shop: 'A' }, 'USD', 10),
        row({ day: D1, shop: 'B' }, 'JPY', 2000),
      ],
    },
    {
      // Two stacks side by side, each in its own currency: no height adds
      // an order's dollars to a provider's euros.
      name: 'two stacks, each in one currency of its own',
      config: config(
        [DAY],
        {
          type: 'bar',
          cartesian: {
            x: 'day',
            series: [
              { metric: 'total', stack: 'orders' },
              { metric: 'fee', stack: 'fees' },
            ],
          },
        },
        [TOTAL, FEE],
      ),
      rows: [withFee(row({ day: D1 }, 'USD', 10), 'EUR', 1)],
    },
    {
      // Each axis stacks its own: one name on two axes is two stacks.
      name: 'one stack name on two axes, each in one currency of its own',
      config: config(
        [DAY],
        {
          type: 'bar',
          cartesian: {
            x: 'day',
            series: [
              { metric: 'total', stack: 'all' },
              { metric: 'fee', stack: 'all', axis: 'right' },
            ],
          },
        },
        [TOTAL, FEE],
      ),
      rows: [withFee(row({ day: D1 }, 'USD', 10), 'EUR', 1)],
    },
    {
      // A combo's line draws its own value whatever the bars do.
      name: 'a combo whose line is in another currency than its stack',
      config: config(
        [DAY],
        {
          type: 'combo',
          cartesian: {
            x: 'day',
            series: [
              { metric: 'total', type: 'bar', stack: 'all' },
              { metric: 'orders', type: 'bar', stack: 'all' },
              { metric: 'fee', type: 'line', stack: 'all' },
            ],
          },
        },
        [TOTAL, ORDERS, FEE],
      ),
      rows: [withFee(row({ day: D1 }, 'USD', 10), 'EUR', 1)],
    },
    {
      name: 'a stack to 100% whose every day is in one currency',
      config: config([DAY, SHOP], stacked({ percentStack: true })),
      rows: [
        row({ day: D1, shop: 'A' }, 'USD', 10),
        row({ day: D1, shop: 'B' }, 'USD', 20),
        row({ day: D2, shop: 'C' }, 'JPY', 2000),
        row({ day: D2, shop: 'D' }, 'JPY', 3000),
      ],
    },
    {
      // A theme river stacks its streams at each day, as a stack does.
      name: 'a theme river whose every day is in one currency',
      config: config([DAY, SHOP], {
        type: 'themeRiver',
        themeRiver: { x: 'day', splitBy: 'shop', value: 'total' },
      }),
      rows: [
        row({ day: D1, shop: 'A' }, 'USD', 10),
        row({ day: D1, shop: 'B' }, 'USD', 20),
        row({ day: D2, shop: 'C' }, 'JPY', 2000),
        row({ day: D2, shop: 'D' }, 'JPY', 3000),
      ],
    },
  ])('and draws as before: $name', ({ config, rows }) => {
    expect(projected(config, rows).chart?.type).toBe(
      config.chart.type === 'themeRiver' ? 'themeRiver' : 'cartesian',
    );
    expect(said(config, config, rows)).toEqual([]);
  });
});

describe('a cartesian chart not yet given its axes', () => {
  it('says nothing about the rows, having nothing stacked', () => {
    const shops = config([SHOP], {
      type: 'bar',
      cartesian: { x: 'shop', series: [{ metric: 'total' }] },
    });
    const bare = config([SHOP], { type: 'bar' });
    const rows = [
      row({ shop: 'A' }, 'USD', 10),
      row({ shop: 'B' }, 'JPY', 2000),
    ];
    expect(said(shops, bare, rows)).toEqual([]);
  });
});

describe('what is said is about what is drawn', () => {
  const STACK = config([DAY, SHOP], stacked());
  const CROSSING = [
    row({ day: D1, shop: 'A' }, 'USD', 10),
    row({ day: D1, shop: 'B' }, 'JPY', 2000),
  ];

  it('judges the chart the rows draw while a dimension waits for Apply', () => {
    // The day replaced by a week, not yet run: the result block draws the
    // draft's bars refitted to the days that ran (`drawnChart`), and the
    // sentence is about those.
    const WEEK: AnalysisGroup = { ...DAY, alias: 'week' };
    const weekly = config([WEEK, SHOP], stacked({ x: 'week' }));
    expect(said(STACK, weekly, CROSSING).map(found => found.code)).toEqual([
      'chart.cartesian.percent-not-additive',
    ]);
    const eachDayOne = [
      row({ day: D1, shop: 'A' }, 'USD', 10),
      row({ day: D2, shop: 'B' }, 'JPY', 2000),
    ];
    expect(said(STACK, weekly, eachDayOne)).toEqual([]);
  });

  it('judges the chart the rows draw while a metric waits for Apply', () => {
    // A pie of the total ran over a dollar shop and a yen shop; the total
    // swapped for the order count in the tray, not yet run, takes the
    // draft pie's value with it. The result block draws the pie refitted
    // to the total that ran, refused: the sentence says why (#8028).
    const pie = (value: string) => ({
      type: 'pie' as const,
      pie: { category: 'shop', value },
    });
    const ran = config([SHOP], pie('total'), [TOTAL]);
    const draft = config([SHOP], pie('orders'), [ORDERS]);
    const rows = [
      row({ shop: 'A' }, 'USD', 10),
      row({ shop: 'B' }, 'JPY', 2000),
    ];
    expect(said(ran, draft, rows).map(found => found.code)).toEqual([
      'chart.pie.not-additive',
    ]);
    // A projection a host built without the result's schema is read off
    // its columns, as the result block reads it.
    const unschemed = { ...projected(ran, rows), schema: undefined };
    expect(
      drawnResultIssues({
        draft,
        result: {
          config: ran,
          data: { kind: 'analysis', view: unschemed, issues: [] },
        },
      }).map(found => found.code),
    ).toEqual(['chart.pie.not-additive']);
  });

  it('judges the shape that ran, not the draft’s, for whether it is drawn as the table', () => {
    // Ran over three dimensions, bars cannot draw it: a dimension taken
    // away in the draft, not yet run, leaves the table drawn for its shape,
    // and nothing is said of currencies.
    const three = config([DAY, SHOP, REGION], stacked());
    const rows = [
      row({ day: D1, shop: 'A', region: 'East' }, 'USD', 10),
      row({ day: D1, shop: 'B', region: 'East' }, 'JPY', 2000),
    ];
    expect(said(three, STACK, rows)).toEqual([]);
    // Ran over two, refused across currencies: a third dimension in the
    // draft does not make the bars drawn over these rows unfit.
    // The draft says its bars are drawn as the table (`chart.as-table`):
    // about the draft's three, not the two the bars are drawn over.
    const asTable: Issue = {
      code: 'chart.as-table',
      path: ['chart', 'type'],
      params: { type: 'bar', reason: 'groups' },
      severity: 'note',
    };
    expect(
      said(STACK, three, CROSSING, [asTable]).map(found => found.code),
    ).toEqual(['chart.cartesian.percent-not-additive']);
  });

  it('judges no value that does not add, which the draft’s validation refuses', () => {
    // A theme river of an average across currencies: the draft's own error
    // says it; as a stack of an average, nothing about the rows is.
    const river = config([DAY, SHOP], {
      type: 'themeRiver',
      themeRiver: { x: 'day', splitBy: 'shop', value: 'mean' },
    });
    expect(said(river, river, CROSSING)).toEqual([]);
    expect(projected(river, CROSSING).chart).toBeDefined();
  });

  it('judges the groups cut short as the table drawn for the shape', () => {
    // A pie over two dimensions cannot draw them: ranked and cut at two, it
    // is the ranked table, which asked for its top two.
    const pie = {
      ...config([SHOP, REGION], {
        type: 'pie',
        pie: { category: 'shop', value: 'total' },
      }),
      sort: [{ alias: 'total', direction: SortDirection.DESC }],
      limit: 2,
    };
    const rows = [
      row({ shop: 'A', region: 'East' }, 'USD', 10),
      row({ shop: 'B', region: 'East' }, 'USD', 20),
    ];
    expect(
      drawnResultIssues({
        draft: pie,
        result: {
          config: pie,
          data: {
            kind: 'analysis',
            view: { ...projected(pie, rows), truncated: true },
            issues: [],
          },
        },
      }),
    ).toEqual([]);
  });

  it('says a refusal the draft raises about another metric', () => {
    // The draft's error is about the average a 100% box cannot share; the
    // rows' warning is about the total stacked across currencies: two
    // sentences, each true.
    const state = {
      draft: STACK,
      result: {
        config: STACK,
        data: {
          kind: 'analysis' as const,
          view: projected(STACK, CROSSING),
          issues: [],
        },
      },
      issues: [
        {
          code: 'chart.cartesian.percent-not-additive',
          path: ['chart', 'cartesian', 'percentStack'],
          params: { metric: 'mean' },
          severity: 'error' as const,
        },
      ],
    };
    expect(drawnResultIssues(state)).toEqual([
      {
        code: 'chart.cartesian.percent-not-additive',
        path: ['chart', 'cartesian', 'series', 0, 'stack'],
        params: { metric: 'total' },
        severity: 'warning',
      },
    ]);
  });

  it('says nothing of the currencies where the shape is drawn as the table anyway', async () => {
    // Bars over three dimensions cannot draw their shape (`chart.as-table`):
    // the table is drawn for that, and a stack that is not drawn has no
    // currencies to cross.
    const unfit = config([DAY, SHOP, REGION], stacked());
    const rows = [
      row({ day: D1, shop: 'A', region: 'East' }, 'USD', 10),
      row({ day: D1, shop: 'B', region: 'East' }, 'JPY', 2000),
    ];
    const source = testSource({
      aggregate: vi.fn((_query, options) => {
        options?.onFreshness?.('current');
        return Promise.resolve({ rows: rows });
      }),
    });
    const engine = new ViewEngine({
      resources: resourcesOf([definition()], () => source),
      store: new MemoryViewStore({
        instances: [
          {
            id: 'unfit-1',
            definitionId: definition().id,
            title: 'Unfit',
            scope: 'personal',
            revision: '1',
            config: unfit,
          },
        ],
      }),
    });
    const runtime = await engine.open('unfit-1');
    await waitFor(() =>
      expect(runtime.getSnapshot().query.status).toBe('success'),
    );
    const snapshot = runtime.getSnapshot();
    expect(snapshot.issues.map(found => found.code)).toContain(
      'chart.as-table',
    );
    const result = snapshot.result?.data;
    expect(
      result?.kind === 'analysis' && result.issues.map(found => found.code),
    ).toEqual([]);
    expect(drawnResultIssues(snapshot)).toEqual([]);
  });

  /** Twelve shops on one day, past the palette, alternating currencies. */
  const SHOPS = Array.from({ length: 12 }, (_, at) =>
    row({ day: D1, shop: `S${at}` }, at % 2 === 0 ? 'USD' : 'JPY', 10 + at),
  );
  const opened = async (
    config: AnalysisViewConfig,
    aggregate: NonNullable<ViewSource['aggregate']>,
  ) => {
    const source = testSource({ aggregate });
    const engine = new ViewEngine({
      resources: resourcesOf([definition()], () => source),
      store: new MemoryViewStore({
        instances: [
          {
            id: 'split-1',
            definitionId: definition().id,
            title: 'Split',
            scope: 'personal',
            revision: '1',
            config,
          },
        ],
      }),
    });
    const runtime = await engine.open('split-1');
    await waitFor(() =>
      expect(runtime.getSnapshot().query.status).toBe('success'),
    );
    return { runtime, source };
  };

  it('keeps the rest of a split the currencies refuse, for the edit that draws it', async () => {
    // Refused as stacked, the split still asks for its rest: turned off,
    // the bars draw at once with their seven largest and 「其他」, without
    // asking again — as the same bars run afresh would.
    const aggregate = vi
      .fn()
      .mockResolvedValueOnce({ rows: SHOPS })
      .mockResolvedValueOnce({ rows: [{ day: D1, total: 1000 }] });
    const source = testSource({ aggregate });
    const engine = new ViewEngine({
      resources: resourcesOf([definition()], () => source),
      store: new MemoryViewStore({
        instances: [
          {
            id: 'split-1',
            definitionId: definition().id,
            title: 'Split',
            scope: 'personal',
            revision: '1',
            config: STACK,
          },
        ],
      }),
    });
    const { result } = renderHook(() => {
      const open = useOpenView(engine, 'split-1');
      const runtime = open.runtime as ViewRuntime<AnalysisViewConfig> | null;
      const state = useViewRuntime(runtime);
      const analysis = useAnalysisEditor(runtime);
      return {
        runtime,
        result: useAnalysisResult(runtime, {
          analysis,
          workbench: {
            state,
            canDrill: false,
            drill: () => {},
            follow: () => {},
          },
        }),
      };
    });
    await waitFor(() => expect(result.current.result.view).not.toBeNull());
    expect(result.current.result.chartData).toBeUndefined();
    expect(aggregate).toHaveBeenCalledTimes(2);
    act(() =>
      result.current.runtime?.edit({
        chart: {
          type: 'bar',
          cartesian: {
            x: 'day',
            splitBy: 'shop',
            series: [{ metric: 'total' }],
          },
        },
      }),
    );
    await waitFor(() => expect(result.current.result.chartData).toBeDefined());
    const series = (result.current.result.chartData as CartesianData).series;
    expect(series).toHaveLength(8);
    expect(series[7]).toMatchObject({ other: true });
    expect(aggregate).toHaveBeenCalledTimes(2);
  });

  it('says a rest it could not have only once the chart that folds it is drawn', async () => {
    const aggregate = vi
      .fn()
      .mockImplementationOnce((_query, options) => {
        options?.onFreshness?.('current');
        return Promise.resolve({ rows: SHOPS });
      })
      .mockRejectedValueOnce(new Error('rest refused'));
    const { runtime } = await opened(STACK, aggregate);
    const codes = () =>
      drawnResultIssues(runtime.getSnapshot()).map(found => found.code);
    expect(codes()).toEqual(['chart.cartesian.percent-not-additive']);
    runtime.edit({
      chart: {
        type: 'bar',
        cartesian: { x: 'day', splitBy: 'shop', series: [{ metric: 'total' }] },
      },
    });
    expect(codes()).toEqual(['analysis.split.whole-failed']);
    // Drawn as the table, or as bars that split nothing, nothing is folded.
    const analysis = runtime as ViewRuntime<AnalysisViewConfig>;
    analysis.edit({ layout: 'table' });
    expect(codes()).toEqual([]);
    analysis.edit({
      layout: 'chart',
      chart: {
        type: 'bar',
        cartesian: { x: 'day', series: [{ metric: 'total' }] },
      },
    });
    expect(codes()).toEqual([]);
  });

  it('says no lost rest beside a table drawn for its shape', async () => {
    // Run as the table, the split still asked for its rest, and lost it;
    // switched to the chart, bars over three dimensions are the table.
    const three = {
      ...config([DAY, SHOP, REGION], stacked({}, 'orders')),
      layout: 'table' as const,
    };
    const aggregate = vi
      .fn()
      .mockResolvedValueOnce({
        rows: SHOPS.map(found => ({ ...found, region: 'East' })),
      })
      .mockRejectedValueOnce(new Error('rest refused'));
    const { runtime } = await opened(three, aggregate);
    expect(aggregate).toHaveBeenCalledTimes(2);
    (runtime as ViewRuntime<AnalysisViewConfig>).edit({ layout: 'chart' });
    expect(
      drawnResultIssues(runtime.getSnapshot()).map(found => found.code),
    ).not.toContain('analysis.split.whole-failed');
  });

  it('asks no rest for a split drawn as the table for its shape', async () => {
    // Bars over three dimensions cannot draw them, and no edit of the chart
    // alone makes them: the one query is all it asks.
    const three = config([DAY, SHOP, REGION], stacked());
    const { source } = await opened(
      three,
      vi.fn(() =>
        Promise.resolve({
          rows: SHOPS.map(found => ({ ...found, region: 'East' })),
        }),
      ),
    );
    expect(source.aggregate).toHaveBeenCalledTimes(1);
  });
});

describe('a stack crossing at a point', () => {
  it('is refused on the right axis too', () => {
    const right = config(
      [DAY, SHOP],
      stacked({ series: [{ metric: 'total', stack: 'all', axis: 'right' }] }),
    );
    const rows = [
      row({ day: D1, shop: 'A' }, 'USD', 10),
      row({ day: D1, shop: 'B' }, 'JPY', 2000),
    ];
    expect(projected(right, rows).chart).toBeUndefined();
    expect(said(right, right, rows).map(found => found.path)).toEqual([
      ['chart', 'cartesian', 'series', 0, 'stack'],
    ]);
  });

  it('is refused where only some series stack, as the chart stacks those', () => {
    // The panel offers one stack for the whole chart; a host's spec may
    // stack some series and not others, and the chart stacks those.
    const partly = config(
      [DAY],
      {
        type: 'bar',
        cartesian: {
          x: 'day',
          series: [
            { metric: 'total', stack: 'all' },
            { metric: 'fee', stack: 'all' },
            { metric: 'orders' },
          ],
        },
      },
      [TOTAL, FEE, ORDERS],
    );
    const rows = [withFee(row({ day: D1 }, 'USD', 10), 'EUR', 1)];
    expect(projected(partly, rows).chart).toBeUndefined();
    expect(said(partly, partly, rows)).toEqual([
      {
        code: 'chart.cartesian.percent-not-additive',
        path: ['chart', 'cartesian', 'series', 0, 'stack'],
        params: { metric: 'total' },
        severity: 'warning',
      },
    ]);
  });

  it.each([
    { name: 'a stacked area chart', type: 'area' as const },
    { name: 'a combo’s stacked bars', type: 'combo' as const },
  ])('is refused as $name', ({ type }) => {
    // A combo never draws to 100%, so its refusal is its series' stack,
    // though the box is ticked.
    const spec = config([DAY, SHOP], {
      type,
      cartesian: {
        x: 'day',
        splitBy: 'shop',
        percentStack: true,
        series: [
          type === 'combo'
            ? { metric: 'total', type: 'bar', stack: 'all' }
            : { metric: 'total', stack: 'all' },
        ],
      },
    });
    const rows = [
      row({ day: D1, shop: 'A' }, 'USD', 10),
      row({ day: D1, shop: 'B' }, 'JPY', 2000),
    ];
    expect(projected(spec, rows).chart).toBeUndefined();
    expect(said(spec, spec, rows)).toEqual([
      {
        code: 'chart.cartesian.percent-not-additive',
        path:
          type === 'combo'
            ? ['chart', 'cartesian', 'series', 0, 'stack']
            : ['chart', 'cartesian', 'percentStack'],
        params: { metric: 'total' },
        severity: 'warning',
      },
    ]);
  });

  it('is refused though one of its shops’ currency nobody could read', () => {
    const stack = config([DAY, SHOP], stacked());
    const rows = [
      row({ day: D1, shop: 'A' }, 'USD', 10),
      row({ day: D1, shop: 'B' }, 'JPY', 2000),
      { ...row({ day: D1, shop: 'C' }, 'USD', 5), total__currencies: 0 },
    ];
    expect(projected(stack, rows).chart).toBeUndefined();
    expect(said(stack, stack, rows).map(found => found.code)).toEqual([
      'chart.cartesian.percent-not-additive',
    ]);
  });
});

describe('the result in its table', () => {
  const PIE = FAMILIES[0].config;
  const BARS = config([SHOP], {
    type: 'bar',
    cartesian: { x: 'shop', series: [{ metric: 'total' }] },
  });
  const ROWS = [row({ shop: 'A' }, 'USD', 10), row({ shop: 'B' }, 'JPY', 2000)];

  it('bars redrawn as a pie say why the pie is a table, though nothing ran again', () => {
    expect(said(BARS, BARS, ROWS)).toEqual([]);
    expect(said(BARS, PIE, ROWS).map(found => found.code)).toEqual([
      'chart.pie.not-additive',
    ]);
  });

  it('judges the groups cut short as the table drawn in the pie’s place', () => {
    // A pie ranked by its total and cut at two: as a pie, its slices are
    // shares of what is shown, a warning; refused, it is the ranked table,
    // which asked for its top two and is told nothing.
    const ranked = {
      ...PIE,
      sort: [{ alias: 'total', direction: SortDirection.DESC }],
      limit: 2,
    };
    const cut = (rows: RecordData[]) =>
      drawnResultIssues({
        draft: ranked,
        result: {
          config: ranked,
          data: {
            kind: 'analysis',
            view: { ...projected(ranked, rows), truncated: true },
            issues: [],
          },
        },
      }).map(found => found.code);
    expect(cut(ROWS)).toEqual(['chart.pie.not-additive']);
    expect(
      cut([row({ shop: 'A' }, 'USD', 10), row({ shop: 'B' }, 'USD', 20)]),
    ).toEqual(['analysis.result.more-groups']);
  });

  it('is not said again where the draft’s own validation refuses the shape', async () => {
    const source = testSource({
      aggregate: vi.fn((_query, options) => {
        options?.onFreshness?.('current');
        return Promise.resolve({ rows: ROWS });
      }),
    });
    const engine = new ViewEngine({
      resources: resourcesOf([definition()], () => source),
      store: new MemoryViewStore({
        instances: [
          {
            id: 'shops-1',
            definitionId: definition().id,
            title: 'Sales by shop',
            scope: 'personal',
            revision: '1',
            config: BARS,
          },
        ],
      }),
    });
    const runtime = await engine.open('shops-1');
    await waitFor(() =>
      expect(runtime.getSnapshot().query.status).toBe('success'),
    );
    // The total made an average in the draft, and the bars a pie of it:
    // the draft's pie is refused as an error about its metric, which says
    // the sentence; the rows that ran a sum say nothing more.
    runtime.edit({
      metrics: [{ ...TOTAL, function: AggregationFunction.AVG }, ORDERS, MEAN],
      chart: PIE.chart,
    });
    const snapshot = runtime.getSnapshot();
    expect(
      snapshot.issues
        .filter(found => found.severity === 'error')
        .map(found => found.code),
    ).toContain('chart.pie.not-additive');
    expect(drawnResultIssues(snapshot).map(found => found.code)).not.toContain(
      'chart.pie.not-additive',
    );
  });

  it('keeps the refused chart picked, so its options can put it right', async () => {
    const STACK = config([DAY, SHOP], stacked());
    const rows = [
      row({ day: D1, shop: 'A' }, 'USD', 10),
      row({ day: D1, shop: 'B' }, 'JPY', 2000),
    ];
    const source = testSource({
      aggregate: vi.fn((_query, options) => {
        options?.onFreshness?.('current');
        return Promise.resolve({ rows: rows });
      }),
    });
    const engine = new ViewEngine({
      resources: resourcesOf([definition()], () => source),
      store: new MemoryViewStore({
        instances: [
          {
            id: 'days-1',
            definitionId: definition().id,
            title: 'Sales by day',
            scope: 'personal',
            revision: '1',
            config: STACK,
          },
        ],
      }),
    });
    const { result } = renderHook(() => {
      const open = useOpenView(engine, 'days-1');
      const runtime = open.runtime as ViewRuntime<AnalysisViewConfig> | null;
      const state = useViewRuntime(runtime);
      const analysis = useAnalysisEditor(runtime);
      return {
        runtime,
        result: useAnalysisResult(runtime, {
          analysis,
          workbench: {
            state,
            canDrill: false,
            drill: () => {},
            follow: () => {},
          },
        }),
      };
    });
    await waitFor(() => expect(result.current.result.view).not.toBeNull());
    // Drawn as the table, the stack still the chart picked: the options
    // panel shows the bars' own pages, where the stack is turned off.
    expect(result.current.result.chartData).toBeUndefined();
    expect(result.current.result.picked).toBe('bar');
    const calls = vi.mocked(source.aggregate).mock.calls.length;
    act(() =>
      result.current.runtime?.edit({
        chart: {
          type: 'bar',
          cartesian: {
            x: 'day',
            splitBy: 'shop',
            series: [{ metric: 'total' }],
          },
        },
      }),
    );
    await waitFor(() => expect(result.current.result.chartData).toBeDefined());
    expect(result.current.result.picked).toBe('bar');
    expect(vi.mocked(source.aggregate).mock.calls).toHaveLength(calls);
  });

  it('draws the same chart from render to render while a dimension waits for Apply', async () => {
    // The chart refitted to the shape that ran is built once, not on each
    // render: a new one would redraw the chart and reset its zoom.
    const BARS_BY_DAY = config([DAY, SHOP], {
      type: 'bar',
      cartesian: { x: 'day', splitBy: 'shop', series: [{ metric: 'total' }] },
    });
    const rows = [
      row({ day: D1, shop: 'A' }, 'USD', 10),
      row({ day: D1, shop: 'B' }, 'USD', 20),
    ];
    const source = testSource({
      aggregate: vi.fn((_query, options) => {
        options?.onFreshness?.('current');
        return Promise.resolve({ rows: rows });
      }),
    });
    const engine = new ViewEngine({
      resources: resourcesOf([definition()], () => source),
      store: new MemoryViewStore({
        instances: [
          {
            id: 'days-2',
            definitionId: definition().id,
            title: 'Sales by day',
            scope: 'personal',
            revision: '1',
            config: BARS_BY_DAY,
          },
        ],
      }),
    });
    const { result, rerender } = renderHook(() => {
      const open = useOpenView(engine, 'days-2');
      const runtime = open.runtime as ViewRuntime<AnalysisViewConfig> | null;
      const state = useViewRuntime(runtime);
      const analysis = useAnalysisEditor(runtime);
      return {
        runtime,
        result: useAnalysisResult(runtime, {
          analysis,
          workbench: {
            state,
            canDrill: false,
            drill: () => {},
            follow: () => {},
          },
        }),
      };
    });
    await waitFor(() => expect(result.current.result.chartData).toBeDefined());
    act(() => result.current.runtime?.edit({ groups: [DAY, SHOP, REGION] }));
    const drawn = result.current.result.chartData;
    expect(drawn).toBeDefined();
    rerender();
    expect(result.current.result.chartData).toBe(drawn);
  });

  it('is a warning about the rows: the view still runs and still saves', async () => {
    const source = testSource({
      aggregate: vi.fn((_query, options) => {
        options?.onFreshness?.('current');
        return Promise.resolve({ rows: ROWS });
      }),
    });
    const store = new MemoryViewStore({
      instances: [
        {
          id: 'shops-1',
          definitionId: definition().id,
          title: 'Sales by shop',
          scope: 'personal',
          revision: '1',
          config: BARS,
        },
      ],
    });
    const engine = new ViewEngine({
      resources: resourcesOf([definition()], () => source),
      store,
    });
    const runtime = await engine.open('shops-1');
    await waitFor(() =>
      expect(runtime.getSnapshot().query.status).toBe('success'),
    );
    // Redrawn as a pie over a dollar shop and a yen shop: refused, and
    // nothing in it stops a run or a save, which only an error does.
    runtime.edit({ chart: PIE.chart });
    const snapshot = runtime.getSnapshot();
    expect(said(BARS, PIE, ROWS).map(found => found.severity)).toEqual([
      'warning',
    ]);
    expect(snapshot.issues.filter(found => found.severity === 'error')).toEqual(
      [],
    );
    await engine.save(runtime);
    expect((await store.get('shops-1')).config).toMatchObject({
      chart: PIE.chart,
    });
    // And it runs again when asked, the refusal said beside its result for
    // the chart on screen (`drawnResultIssues`).
    const calls = vi.mocked(source.aggregate).mock.calls.length;
    runtime.refresh();
    await waitFor(() =>
      expect(vi.mocked(source.aggregate).mock.calls.length).toBe(calls + 1),
    );
    await waitFor(() =>
      expect(runtime.getSnapshot().query.status).toBe('success'),
    );
    expect(
      drawnResultIssues(runtime.getSnapshot()).map(found => found.code),
    ).toEqual(['chart.pie.not-additive']);
  });

  it('draws the table in the pie’s place, each row in its own currency, and says why', async () => {
    const source = testSource({
      aggregate: vi.fn((_query, options) => {
        options?.onFreshness?.('current');
        return Promise.resolve({ rows: ROWS });
      }),
    });
    const engine = new ViewEngine({
      resources: resourcesOf([definition()], () => source),
      store: new MemoryViewStore({
        instances: [
          {
            id: 'shops-1',
            definitionId: definition().id,
            title: 'Sales by shop',
            scope: 'personal',
            revision: '1',
            config: PIE,
          },
        ],
      }),
    });
    render(
      createElement(DataWorkbench, {
        engine,
        definitionId: definition().id,
        instanceId: 'shops-1',
        viewKinds: ['analysis'],
      }),
    );
    // The result's own table (`AnalysisTable`), not the chart's reading of
    // its marks: under a chart that draws, the workbench draws no such table.
    const resultTable = () =>
      document.querySelector('[data-slot="analysis-table"]');
    await waitFor(() => expect(source.aggregate).toHaveBeenCalled());
    await waitFor(() => expect(resultTable()).not.toBeNull());
    const runtime = engine.openRuntimes()[0];
    const result = runtime.getSnapshot().result?.data;
    expect(
      result?.kind === 'analysis' && result.issues.map(found => found.code),
    ).toContain('chart.pie.not-additive');
    expect(resultTable()?.textContent).toContain('$10.00');
    expect(resultTable()?.textContent).toContain('¥2,000');
    // Said once, in the status line, which reads the judgement for the
    // chart on screen (`drawnResultIssues`).
    const PIE_SAYS =
      'A pie’s slices are shares of a whole, so it needs numbers that add up (a record count, or a sum in one currency)';
    expect(
      document.querySelector('[data-slot="status-line"]')?.textContent,
    ).toContain(PIE_SAYS);
    expect(document.body.textContent?.split(PIE_SAYS)).toHaveLength(2);
    // Redrawn as bars, side by side, the chart is back: nothing ran again.
    const calls = vi.mocked(source.aggregate).mock.calls.length;
    act(() => runtime.edit({ chart: BARS.chart }));
    await waitFor(() => expect(resultTable()).toBeNull());
    expect(document.body.textContent).not.toContain('A pie’s slices');
    expect(vi.mocked(source.aggregate).mock.calls).toHaveLength(calls);
  });
});
