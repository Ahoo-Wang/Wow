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
 * #8008: a number read across rows of money in a currency each record
 * holds, where each row is in one currency but not the same one — a dollar
 * day beside a yen day. No row is mixed, so the projection nulls none; a
 * number that adds or subtracts across the rows is still no number. These
 * are the single numbers inside a chart that is otherwise sound: the card's
 * whole added up over its buckets, its change against the period before,
 * the tooltip's change against the bucket before and against an earlier
 * period's line, and a funnel's accumulated stages and conversions.
 */

import {
  AggregationDateUnit,
  AggregationExpressionOperator,
  AggregationExpressionType,
  AggregationFunction,
  AggregationGroupType,
  AggregationMetricType,
  DerivedExpressionType,
  WindowFunction,
} from '@ahoo-wang/wow-client/dsl';
import { describe, expect, it } from 'vitest';
import {
  projectAnalysis,
  type AnalysisGroup,
  type AnalysisMetric,
  type AnalysisViewConfig,
  type CartesianData,
  type DataViewDefinition,
  type FunnelData,
  type MetricCardData,
  type RecordData,
} from '../src/index.js';
import { bucketChange } from '../src/analysis/bucketChange.js';
import { OTHER_SERIES_KEY } from '../src/analysis/chartRows.js';
import { shapeChart } from '../src/analysis/chart.js';
import {
  cartesianOption,
  type CartesianContext,
} from '../src/ui/charts/cartesianOption.js';
import { CHART_FALLBACK, type ChartTheme } from '../src/ui/charts/theme.js';
import { analysisConfig, ordersDefinition } from './fixtures.js';

const D1 = '2026-09-01T00:00:00.000Z';
const D2 = '2026-09-02T00:00:00.000Z';
const D3 = '2026-09-03T00:00:00.000Z';
const CONTEXT = { timeZone: 'UTC', now: new Date('2026-09-10T00:00:00Z') };

const DAY: AnalysisGroup = {
  type: AggregationGroupType.DATE_HISTOGRAM,
  field: 'createdAt',
  alias: 'day',
  unit: AggregationDateUnit.DAY,
  timeZone: 'UTC',
};
const STATUS: AnalysisGroup = {
  type: AggregationGroupType.TERMS,
  field: 'status',
  alias: 'status',
};

const sum = (alias: string, field: string): AnalysisMetric => ({
  type: AggregationMetricType.NUMERIC,
  alias,
  function: AggregationFunction.SUM,
  expression: { type: AggregationExpressionType.FIELD, field },
});
const TOTAL = sum('total', 'amount');
const REFUND = sum('refund', 'refunded');

/** Orders whose amounts are money in each record's own currency. */
function definition(): DataViewDefinition {
  const money = (name: string, label: string) => ({
    name,
    label,
    kind: 'number' as const,
    summary: [AggregationFunction.SUM],
    numeric: {
      type: 'money' as const,
      scale: 2,
      currencyField: 'currency',
    },
  });
  return ordersDefinition({
    fields: [
      { name: 'id', label: 'Order', kind: 'string', sortable: true },
      { name: 'currency', label: 'Currency', kind: 'string' },
      { name: 'status', label: 'Status', kind: 'string' },
      money('amount', 'Amount'),
      money('refunded', 'Refunded'),
      { name: 'createdAt', label: 'Created', kind: 'datetime' },
    ],
    analysis: {
      count: true,
      windows: [WindowFunction.PREVIOUS],
      fields: [
        {
          field: 'currency',
          groups: [AggregationGroupType.TERMS],
          functions: [],
          any: true,
          distinctCount: true,
        },
        {
          field: 'status',
          groups: [AggregationGroupType.TERMS],
          functions: [],
        },
        { field: 'amount', groups: [], functions: [AggregationFunction.SUM] },
        {
          field: 'refunded',
          groups: [],
          functions: [AggregationFunction.SUM],
        },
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

/** A row of `total` in `currency`, keyed by `at` under `key`. */
const money = (
  key: string,
  at: unknown,
  total: number,
  currency: string,
): RecordData => ({
  [key]: at,
  total,
  total__currencies: 1,
  total__currency: currency,
});

describe('the card', () => {
  const card = (headline?: 'whole'): AnalysisViewConfig =>
    analysisConfig({
      groups: [DAY],
      metrics: [TOTAL],
      layout: 'chart',
      chart: {
        type: 'metric',
        metric: {
          metric: 'total',
          trend: { x: 'day', ...(headline ? { headline } : {}) },
        },
      },
    });
  const shaped = (config: AnalysisViewConfig, rows: RecordData[]) =>
    shapeChart(
      config,
      rows.map(row => ({ ...row, day: Date.parse(row.day as string) })),
      undefined,
      { timeZone: 'UTC' },
    ) as MetricCardData;

  it('has no whole added up over a yen day and a dollar day', () => {
    // No totals row ran: the card adds its buckets up itself.
    const mixed = [money('day', D1, 1, 'USD'), money('day', D2, 200, 'JPY')];
    expect(shaped(card('whole'), mixed).value).toBeNull();
    const one = [money('day', D1, 1, 'USD'), money('day', D2, 2, 'USD')];
    expect(shaped(card('whole'), one).value).toBe(3);
  });

  it('has no change from a yen day to a dollar day, and still names the day before', () => {
    const mixed = [money('day', D1, 200, 'JPY'), money('day', D2, 2, 'USD')];
    const period = shaped(card(), mixed).period;
    expect(period?.previous).toEqual({ at: Date.parse(D1), value: 200 });
    expect(period?.change).toBeNull();
    const one = [money('day', D1, 1, 'USD'), money('day', D2, 2, 'USD')];
    expect(shaped(card(), one).period?.change).toEqual({
      delta: 1,
      ratio: 1,
    });
  });
});

describe('the card against another metric', () => {
  it('has no difference between two amounts in different currencies', () => {
    const config = analysisConfig({
      groups: [],
      metrics: [TOTAL, REFUND],
      layout: 'chart',
      chart: {
        type: 'metric',
        metric: {
          metric: 'total',
          compare: { metric: 'refund', mode: 'delta' },
        },
      },
    });
    const row = {
      total: 100,
      total__currencies: 1,
      total__currency: 'USD',
      refund: 900,
      refund__currencies: 1,
      refund__currency: 'JPY',
    };
    const shaped = (read: RecordData) =>
      (
        shapeChart(config, [read], undefined, {
          timeZone: 'UTC',
        }) as MetricCardData
      ).compare;
    expect(shaped(row)).toEqual({
      value: 900,
      delta: null,
      mixedCurrency: true,
    });
    expect(shaped({ ...row, refund: 9, refund__currency: 'USD' })).toEqual({
      value: 9,
      delta: 91,
    });
  });
});

describe('the tooltip on a time axis', () => {
  const line = (derived: { kind: 'previous'; metric: string }[] = []) =>
    analysisConfig({
      groups: [DAY],
      metrics: [TOTAL],
      layout: 'chart',
      chart: {
        type: 'line',
        cartesian: { x: 'day', series: [{ metric: 'total' }], derived },
      },
    });
  // A yen day between two dollar days.
  const rows = [
    money('day', D1, 1, 'USD'),
    money('day', D2, 200, 'JPY'),
    money('day', D3, 3, 'USD'),
  ];
  const drawn = (config: AnalysisViewConfig, read: RecordData[]) =>
    projectAnalysis(definition(), config, read, { context: CONTEXT })
      .chart as CartesianData;

  const theme: ChartTheme = {
    ...CHART_FALLBACK,
    key: 'test',
    resolve: color => color,
  };
  // The option is the library's loose shape; the test reads into it freely.
  // eslint-disable-next-line @typescript-eslint/no-explicit-any
  type Loose = Record<string, any>;
  const tooltipAt = (
    config: AnalysisViewConfig,
    read: RecordData[],
    index: number,
  ): string => {
    const context: CartesianContext = {
      spec: config.chart,
      label: (alias, value) => `${alias}=${String(value)}`,
      column: () => undefined,
      locale: 'en',
      animate: false,
      pickable: false,
      against: 'the day before',
      words: {
        derived: () => 'computed',
        changeFrom: (kind: string, change: string) => `${kind} ${change}`,
      } as unknown as CartesianContext['words'],
    };
    const { tooltip } = cartesianOption(
      drawn(config, read),
      context,
      theme,
    ) as Loose;
    return tooltip.formatter([{ dataIndex: index }]) as string;
  };

  it('has no change from the bucket before in another currency', () => {
    const data = drawn(line(), rows);
    expect(bucketChange(data, 'total', 1)).toBeUndefined();
    expect(bucketChange(data, 'total', 2)).toBeUndefined();
    const one = rows.map(row => ({ ...row, total__currency: 'USD' }));
    expect(bucketChange(drawn(line(), one), 'total', 2)).toEqual({
      delta: -197,
      ratio: -0.985,
    });
  });

  it('reads each series of a split by its own rows', () => {
    const config = analysisConfig({
      groups: [DAY, STATUS],
      metrics: [TOTAL],
      layout: 'chart',
      chart: {
        type: 'bar',
        cartesian: {
          x: 'day',
          series: [{ metric: 'total' }],
          splitBy: 'status',
        },
      },
    });
    // Shop a goes from dollars to yen; shop b stays in dollars.
    const split = [
      { ...money('status', 'a', 1, 'USD'), day: D1 },
      { ...money('status', 'a', 200, 'JPY'), day: D2 },
      { ...money('status', 'b', 1, 'USD'), day: D1 },
      { ...money('status', 'b', 2, 'USD'), day: D2 },
    ];
    const data = drawn(config, split);
    const key = (value: string) =>
      data.series.find(entry => entry.value === value)!.key;
    expect(bucketChange(data, key('a'), 1)).toBeUndefined();
    expect(bucketChange(data, key('b'), 1)).toEqual({ delta: 1, ratio: 1 });
  });

  it('reads it so through the drawing, which copies the data', () => {
    expect(tooltipAt(line(), rows, 2)).not.toContain('%');
    const one = rows.map(row => ({ ...row, total__currency: 'USD' }));
    expect(tooltipAt(line(), one, 2)).toContain('%');
  });

  it('has no change against the previous period’s line where that bucket is in another currency', () => {
    // The previous period's point at each day is the day before's amount,
    // each bucket in one currency.
    const read = rows.map((row, index) => ({
      ...row,
      total__previous: [5, 1, 200][index],
      total__previous__currencies: 1,
    }));
    // The first point's bucket before is no row of the result: its currency
    // cannot be verified against point 0's, so the change is withheld (#8010).
    expect(
      tooltipAt(line([{ kind: 'previous', metric: 'total' }]), read, 0),
    ).not.toContain('previous ');
    const html = tooltipAt(
      line([{ kind: 'previous', metric: 'total' }]),
      read,
      2,
    );
    expect(html).not.toContain('previous ');
    const one = read.map(row => ({ ...row, total__currency: 'USD' }));
    expect(
      tooltipAt(line([{ kind: 'previous', metric: 'total' }]), one, 2),
    ).toContain('previous ');
  });
});

describe('the funnel', () => {
  const funnel = (cumulative?: true): AnalysisViewConfig =>
    analysisConfig({
      groups: [STATUS],
      metrics: [TOTAL],
      layout: 'chart',
      chart: {
        type: 'funnel',
        funnel: {
          stages: {
            from: 'group',
            category: 'status',
            value: 'total',
            order: ['placed', 'paid', 'shipped'],
            ...(cumulative ? { cumulative } : {}),
          },
        },
      },
    });
  const shaped = (config: AnalysisViewConfig, rows: RecordData[]) =>
    projectAnalysis(definition(), config, rows, { context: CONTEXT })
      .chart as FunnelData;

  // A yen stage after a dollar one, then a yen one.
  const rows = [
    money('status', 'placed', 100, 'USD'),
    money('status', 'paid', 8000, 'JPY'),
    money('status', 'shipped', 4000, 'JPY'),
  ];

  it('converts no stage from one in another currency', () => {
    const { stages, largestDrop } = shaped(funnel(), rows);
    expect(stages.map(stage => stage.conversion)).toEqual([1, undefined, 0.5]);
    expect(stages.map(stage => stage.share)).toEqual([1, undefined, undefined]);
    expect(stages.map(stage => stage.drop)).toEqual([
      undefined,
      undefined,
      4000,
    ]);
    expect(largestDrop).toBeUndefined();
  });

  it('accumulates no stage across currencies', () => {
    const { stages } = shaped(funnel(true), rows);
    expect(stages.map(stage => stage.unmeasured ?? stage.value)).toEqual([
      true,
      12000,
      4000,
    ]);
  });

  it('reads a funnel in one currency as it always has', () => {
    const one = rows.map(row => ({ ...row, total__currency: 'JPY' }));
    const { stages, largestDrop } = shaped(funnel(), one);
    expect(stages.map(stage => stage.conversion)).toEqual([1, 80, 0.5]);
    expect(largestDrop).toBe(2);
    expect(shaped(funnel(true), one).stages.map(stage => stage.value)).toEqual([
      12100, 12000, 4000,
    ]);
  });

  it('converts a stage whose currency nobody could read as it always has', () => {
    // The paid stage's records hold no currency: its count is 0. Nothing
    // says it differs from the others.
    const unread = [
      money('status', 'placed', 100, 'JPY'),
      {
        status: 'paid',
        total: 80,
        total__currencies: 0,
        total__currency: null,
      },
      money('status', 'shipped', 40, 'JPY'),
    ];
    const { stages } = shaped(funnel(), unread);
    expect(stages.map(stage => stage.conversion)).toEqual([1, 0.8, 0.5]);
    expect(
      shaped(funnel(true), unread).stages.map(stage => stage.value),
    ).toEqual([220, 120, 40]);
  });

  it('reads a metric computed from money by its operand’s currencies', () => {
    const HALF: AnalysisMetric = {
      type: AggregationMetricType.DERIVED,
      alias: 'half',
      expression: {
        type: DerivedExpressionType.BINARY,
        operator: AggregationExpressionOperator.DIVIDE,
        left: { type: DerivedExpressionType.METRIC_REF, metric: 'total' },
        right: { type: DerivedExpressionType.CONSTANT, value: 2 },
      },
    };
    const base = funnel();
    const config = analysisConfig({
      ...base,
      metrics: [TOTAL, HALF],
      chart: {
        type: 'funnel',
        funnel: {
          stages: {
            from: 'group',
            category: 'status',
            value: 'half',
            order: ['placed', 'paid', 'shipped'],
          },
        },
      },
    });
    const halves = rows.map(row => ({ ...row, half: Number(row.total) / 2 }));
    expect(
      shaped(config, halves).stages.map(stage => stage.conversion),
    ).toEqual([1, undefined, 0.5]);
  });

  it('converts no metric’s stage from one in another currency', () => {
    const config = analysisConfig({
      groups: [],
      metrics: [TOTAL, REFUND],
      layout: 'chart',
      chart: {
        type: 'funnel',
        funnel: {
          stages: {
            from: 'metrics',
            items: [{ metric: 'total' }, { metric: 'refund' }],
          },
        },
      },
    });
    const row = {
      total: 100,
      total__currencies: 1,
      total__currency: 'USD',
      refund: 900,
      refund__currencies: 1,
      refund__currency: 'JPY',
    };
    expect(shaped(config, [row]).stages.map(stage => stage.conversion)).toEqual(
      [1, undefined],
    );
    expect(
      shaped(config, [
        { ...row, refund: 9, refund__currency: 'USD' },
      ]).stages.map(stage => stage.conversion),
    ).toEqual([1, 0.09]);
  });
});

describe('a split folded past the palette', () => {
  // Ten values of a split, five in dollars and five in yen, on one day: the
  // seven largest are drawn and 「其他」 is the day's whole less them. The
  // whole comes from a second query with its own currency companions, and a
  // day whose whole holds several currencies has no rest.
  const config = analysisConfig({
    groups: [DAY, STATUS],
    metrics: [TOTAL],
    layout: 'chart',
    chart: {
      type: 'bar',
      cartesian: { x: 'day', series: [{ metric: 'total' }], splitBy: 'status' },
    },
  });
  const rows: RecordData[] = Array.from({ length: 10 }, (_, index) => ({
    ...money('status', `s${index}`, index + 1, index < 5 ? 'USD' : 'JPY'),
    day: D1,
  }));
  const rest = (whole: RecordData, read: RecordData[] = rows) => {
    const data = projectAnalysis(definition(), config, read, {
      context: { ...CONTEXT, splitWhole: [whole] },
    }).chart as CartesianData;
    const other = data.series.find(entry => entry.other === true);
    return other && data.points[0].values[other.key];
  };

  it('has no change in its rest from a dollar day to a yen day', () => {
    // Every value in dollars on the first day, in yen on the second: each
    // day's whole is in one currency, and the two are not the same.
    const days = [
      ...rows.map(row => ({ ...row, total__currency: 'USD' })),
      ...rows.map(row => ({
        ...row,
        day: D2,
        total: Number(row.total) * 1000,
        total__currency: 'JPY',
      })),
    ];
    const data = projectAnalysis(definition(), config, days, {
      context: {
        ...CONTEXT,
        splitWhole: [
          money('day', D1, 55, 'USD'),
          money('day', D2, 55000, 'JPY'),
        ],
      },
    }).chart as CartesianData;
    expect(data.points[1].values[OTHER_SERIES_KEY]).toBe(6000);
    expect(bucketChange(data, OTHER_SERIES_KEY, 1)).toBeUndefined();
    const dollars = projectAnalysis(
      definition(),
      config,
      days.map(row => ({ ...row, total__currency: 'USD' })),
      {
        context: {
          ...CONTEXT,
          splitWhole: [
            money('day', D1, 55, 'USD'),
            money('day', D2, 55000, 'USD'),
          ],
        },
      },
    ).chart as CartesianData;
    expect(bucketChange(dollars, OTHER_SERIES_KEY, 1)).toEqual({
      delta: 5994,
      ratio: 999,
    });
  });

  it('has no rest on a day whose whole is in several currencies', () => {
    expect(rest({ day: D1, total: 55, total__currencies: 2 })).toBeNull();
    // Every value in dollars: the rest is the whole less the seven.
    const dollars = rows.map(row => ({ ...row, total__currency: 'USD' }));
    expect(rest(money('day', D1, 55, 'USD'), dollars)).toBe(6);
  });
});
