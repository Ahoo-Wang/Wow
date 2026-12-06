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
 * Earlier-period comparisons over row-currency money (#8010): never subtract
 * an earlier period's amount from this period's unless both currency codes
 * are known and equal — covering metric card `yearAgo` and cartesian tooltip
 * `earlierChange` (`previous-year`, `previous` at index 0, non-timeline, and
 * unread/missing currencies), while leaving fixed-currency money, counts, and
 * consecutive verified `previous` comparisons intact.
 */

import {
  AggregationDateUnit,
  AggregationExpressionType,
  AggregationFunction,
  AggregationGroupType,
  AggregationMetricType,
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
  type DerivedSeries,
  type MetricCardData,
  type RecordData,
} from '../src/index.js';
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
const CONTEXT = { timeZone: 'UTC', now: new Date('2026-09-25T00:00:00Z') };

const DAY: AnalysisGroup = {
  type: AggregationGroupType.DATE_HISTOGRAM,
  field: 'createdAt',
  alias: 'day',
  unit: AggregationDateUnit.DAY,
  timeZone: 'UTC',
};

const sum = (alias: string, field: string): AnalysisMetric => ({
  type: AggregationMetricType.NUMERIC,
  alias,
  function: AggregationFunction.SUM,
  expression: { type: AggregationExpressionType.FIELD, field },
});

const A = sum('a', 'amount');
const FIXED = sum('fixed', 'fixedAmount');
const ORDERS: AnalysisMetric = {
  type: AggregationMetricType.COUNT,
  alias: 'orders',
};

function definition(): DataViewDefinition {
  return ordersDefinition({
    fields: [
      { name: 'id', label: 'Order', kind: 'string', sortable: true },
      { name: 'currency', label: 'Currency', kind: 'string' },
      {
        name: 'amount',
        label: 'Amount',
        kind: 'number',
        summary: [AggregationFunction.SUM],
        numeric: { type: 'money', scale: 2, currencyField: 'currency' },
      },
      {
        name: 'fixedAmount',
        label: 'Fixed',
        kind: 'number',
        summary: [AggregationFunction.SUM],
        numeric: { type: 'money', scale: 2, currency: 'USD' },
      },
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
        { field: 'amount', groups: [], functions: [AggregationFunction.SUM] },
        {
          field: 'fixedAmount',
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

describe('metric card year-ago change withholds unverified row-currency money (#8010)', () => {
  const card = (
    metric: string,
    metrics: [AnalysisMetric, ...AnalysisMetric[]],
  ): AnalysisViewConfig =>
    analysisConfig({
      groups: [DAY],
      metrics,
      layout: 'chart',
      chart: {
        type: 'metric',
        metric: {
          metric,
          trend: { x: 'day', against: 'previous-year' },
        },
      },
    });

  it.each<{ name: string; row: RecordData }>([
    {
      name: 'row-currency JPY vs year-ago count 1 (USD, #8010 repro)',
      row: {
        day: Date.parse(D1),
        a: 1200,
        a__currencies: 1,
        a__currency: 'JPY',
        a__previousYear: 10,
        a__previousYear__currencies: 1,
      },
    },
    {
      name: 'row-currency USD vs year-ago count 1 (mirror: code still unverifiable)',
      row: {
        day: Date.parse(D1),
        a: 1200,
        a__currencies: 1,
        a__currency: 'USD',
        a__previousYear: 10,
        a__previousYear__currencies: 1,
      },
    },
    {
      name: 'row-currency JPY vs numeric year-ago with count 0 (unread currency)',
      row: {
        day: Date.parse(D1),
        a: 1200,
        a__currencies: 1,
        a__currency: 'JPY',
        a__previousYear: 10,
        a__previousYear__currencies: 0,
      },
    },
    {
      name: 'row-currency JPY vs year-ago count 2 (mixed)',
      row: {
        day: Date.parse(D1),
        a: 1200,
        a__currencies: 1,
        a__currency: 'JPY',
        a__previousYear: 10,
        a__previousYear__currencies: 2,
      },
    },
  ])('$name', ({ row }) => {
    const data = shapeChart(card('a', [A]), [row], undefined, {
      timeZone: 'UTC',
    }) as MetricCardData;
    expect(data.period?.against).toBe('previous-year');
    expect(data.period?.change).toBeNull();
  });

  it('still computes year-ago change for fixed-currency money and counts', () => {
    const fixedRow: RecordData = {
      day: Date.parse(D1),
      fixed: 12,
      fixed__previousYear: 8,
    };
    const fixedCard = shapeChart(
      card('fixed', [FIXED]),
      [fixedRow],
      undefined,
      { timeZone: 'UTC' },
    ) as MetricCardData;
    expect(fixedCard.period?.change).toEqual({ delta: 4, ratio: 0.5 });

    const countRow: RecordData = {
      day: Date.parse(D1),
      orders: 12,
      orders__previousYear: 8,
    };
    const countCard = shapeChart(
      card('orders', [ORDERS]),
      [countRow],
      undefined,
      { timeZone: 'UTC' },
    ) as MetricCardData;
    expect(countCard.period?.change).toEqual({ delta: 4, ratio: 0.5 });
  });
});

describe('cartesian tooltip earlierChange withholds unverified row-currency money (#8010)', () => {
  const theme: ChartTheme = {
    ...CHART_FALLBACK,
    key: 'test',
    resolve: color => color,
  };
  // eslint-disable-next-line @typescript-eslint/no-explicit-any
  type Loose = Record<string, any>;

  const lineConfig = (
    metric: string,
    metrics: [AnalysisMetric, ...AnalysisMetric[]],
    derived: DerivedSeries[],
  ): AnalysisViewConfig =>
    analysisConfig({
      groups: [DAY],
      metrics,
      layout: 'chart',
      chart: {
        type: 'line',
        cartesian: { x: 'day', series: [{ metric }], derived },
      },
    });

  const tooltipAt = (
    config: AnalysisViewConfig,
    rows: RecordData[],
    index: number,
  ): { data: CartesianData; html: string } => {
    const data = projectAnalysis(definition(), config, rows, {
      context: CONTEXT,
    }).chart as CartesianData;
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
    const { tooltip } = cartesianOption(data, context, theme) as Loose;
    return { data, html: tooltip.formatter([{ dataIndex: index }]) as string };
  };

  const dayRow = (
    at: string,
    a: number,
    currency: string | null,
    extra: RecordData = {},
  ): RecordData => ({
    day: at,
    a,
    a__currencies: currency === null ? 0 : 1,
    a__currency: currency,
    ...extra,
  });

  it('plots previous-year line for row-currency money but withholds its tooltip change (count 1 or 0)', () => {
    const config = lineConfig(
      'a',
      [A],
      [{ kind: 'previous-year', metric: 'a' }],
    );
    const rows = [
      dayRow(D1, 1200, 'JPY', {
        a__previousYear: 10,
        a__previousYear__currencies: 1,
      }),
      dayRow(D2, 1200, 'JPY', {
        a__previousYear: 10,
        a__previousYear__currencies: 0,
      }),
    ];
    const at0 = tooltipAt(config, rows, 0);
    expect(at0.data.derived?.[0].values).toEqual([10, 10]);
    expect(at0.html).not.toContain('previous-year ');
    expect(tooltipAt(config, rows, 1).html).not.toContain('previous-year ');
  });

  it('withholds previous tooltip change at index 0, on non-timeline, and when either bucket currency is unread or differs', () => {
    const config = lineConfig('a', [A], [{ kind: 'previous', metric: 'a' }]);
    const consecutive = [
      dayRow(D1, 10, null, { a__previous: 5, a__previous__currencies: 1 }),
      dayRow(D2, 20, 'USD', { a__previous: 10, a__previous__currencies: 0 }),
      dayRow(D3, 30, 'USD', { a__previous: 20, a__previous__currencies: 1 }),
    ];
    expect(tooltipAt(config, consecutive, 0).html).not.toContain('previous ');
    expect(tooltipAt(config, consecutive, 1).html).not.toContain('previous ');
    expect(tooltipAt(config, consecutive, 2).html).toContain('previous ');

    const currentUnread = [
      dayRow(D1, 10, 'USD', { a__previous: 5, a__previous__currencies: 1 }),
      dayRow(D2, 20, null, { a__previous: 10, a__previous__currencies: 1 }),
    ];
    expect(tooltipAt(config, currentUnread, 1).html).not.toContain('previous ');

    // Non-timeline axis (off-grid bucket leaves `data.timeline` undefined):
    // point 1's `before` is not guaranteed to be the previous bucket, so withheld.
    const nonTimelineRows = [
      dayRow(D1, 10, 'USD', { a__previous: 5, a__previous__currencies: 1 }),
      dayRow('2026-09-03T12:00:00.000Z', 30, 'USD', {
        a__previous: 20,
        a__previous__currencies: 1,
      }),
    ];
    const nonTimeline = tooltipAt(config, nonTimelineRows, 1);
    expect(nonTimeline.data.timeline).toBeUndefined();
    expect(nonTimeline.html).not.toContain('previous ');

    // Consecutive timeline where `before` (D2) was absent from `rows` (hole)
    // while the server returned a previous amount for D3: withheld.
    const holeBefore = tooltipAt(
      config,
      [
        dayRow(D1, 10, 'USD', { a__previous: 5, a__previous__currencies: 1 }),
        dayRow(D3, 30, 'USD', { a__previous: 20, a__previous__currencies: 1 }),
      ],
      2,
    );
    expect(holeBefore.data.timeline).toBe(true);
    expect(holeBefore.html).not.toContain('previous ');
  });

  it('keeps previous-year and previous tooltip changes for fixed-currency money', () => {
    const config = lineConfig(
      'fixed',
      [FIXED],
      [
        { kind: 'previous', metric: 'fixed' },
        { kind: 'previous-year', metric: 'fixed' },
      ],
    );
    const rows: RecordData[] = [
      { day: D1, fixed: 10, fixed__previous: 5, fixed__previousYear: 8 },
      { day: D2, fixed: 20, fixed__previous: 10, fixed__previousYear: 16 },
    ];
    const at0 = tooltipAt(config, rows, 0);
    expect(at0.html).toContain('previous ');
    expect(at0.html).toContain('previous-year ');
  });
});
