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
 * A running total and a running share along categories (D38): the Pareto
 * chart — the biggest buyers first, bars of what each paid and a line of the
 * share the first N of them make up. It is drawn only where it is true: the
 * result sorted by the metric the line follows, and every group there (not
 * cut short, nothing 「只保留」 dropped, no group without a number) — the
 * same rule a running total along time keeps (Q53).
 */

import { describe, expect, it } from 'vitest';
import {
  type AnalysisViewConfig,
  type CartesianData,
  type RecordData,
} from '../src/index.js';
import { DERIVED_KINDS } from '../src/model/cartesian.js';
import { shapeChart } from '../src/analysis/chart.js';
import {
  derivedGap,
  derivedValues,
  draftGap,
} from '../src/analysis/derived.js';
import { gapNotes } from '../src/ui/charts/markWords.js';
import { zhCN } from '../src/ui/index.js';
import {
  cartesianPlan,
  type CartesianContext,
} from '../src/ui/charts/cartesianPlan.js';
import { readChart } from '../src/ui/charts/reading.js';
import { cartesianTooltip } from '../src/ui/charts/cartesianTooltip.js';
import { CHART_FALLBACK } from '../src/ui/charts/theme.js';
import { defaultMessages, formatMessage } from '../src/ui/kit/messages.js';
import {
  AggregationDatePart,
  AggregationExpressionType,
  AggregationFunction,
  AggregationMetricType,
  ComparisonOperator,
  HavingExpressionType,
  SortDirection,
  AggregationGroupType,
  WindowFunction,
} from '@ahoo-wang/wow-client/dsl';

function pareto(
  overrides: Partial<AnalysisViewConfig> = {},
  kind: 'cumulative' | 'cumulative-share' = 'cumulative-share',
): AnalysisViewConfig {
  return {
    filter: { op: 'and', children: [] },
    filterMode: 'simple',
    refresh: { interval: null },
    kind: 'analysis',
    groups: [
      { type: AggregationGroupType.TERMS, field: 'buyer', alias: 'buyer' },
    ],
    metrics: [
      {
        type: AggregationMetricType.NUMERIC,
        alias: 'paid',
        function: AggregationFunction.SUM,
        expression: { type: AggregationExpressionType.FIELD, field: 'amount' },
      },
    ],
    sort: [{ alias: 'paid', direction: SortDirection.DESC }],
    limit: 100,
    layout: 'chart',
    table: { columns: [] },
    chart: {
      type: 'bar',
      cartesian: {
        x: 'buyer',
        series: [{ metric: 'paid' }],
        derived: [{ kind, metric: 'paid' }],
      },
    },
    ...overrides,
  };
}

const ROWS: RecordData[] = [
  { buyer: 'A', paid: 50 },
  { buyer: 'B', paid: 30 },
  { buyer: 'C', paid: 15 },
  { buyer: 'D', paid: 5 },
];

const shaped = (config: AnalysisViewConfig, rows = ROWS, cutShort = false) =>
  shapeChart(config, rows, undefined, {
    timeZone: 'UTC',
    cutShort,
  }) as CartesianData;

describe('a running share along a sorted categorical axis', () => {
  it('is one of the derived kinds', () => {
    expect(DERIVED_KINDS).toContain('cumulative-share');
  });

  it('is each group’s running total as a share of all of them', () => {
    expect(derivedValues([50, 30, 15, 5], 'cumulative-share', 0)).toEqual([
      0.5, 0.8, 0.95, 1,
    ]);
    const data = shaped(pareto());
    expect(data.gaps).toBeUndefined();
    expect(data.derived?.[0]?.values).toEqual([0.5, 0.8, 0.95, 1]);
  });

  it('draws the running total too, in the metric’s own numbers', () => {
    const data = shaped(pareto({}, 'cumulative'));
    expect(data.derived?.[0]?.values).toEqual([50, 80, 95, 100]);
  });

  it('sorted ascending, runs from the smallest', () => {
    const data = shaped(
      pareto({ sort: [{ alias: 'paid', direction: SortDirection.ASC }] }),
      [...ROWS].reverse(),
    );
    expect(data.derived?.[0]?.values).toEqual([0.05, 0.2, 0.5, 1]);
  });

  it.each([
    [
      'not sorted by the metric',
      pareto({ sort: [] }),
      ROWS,
      false,
      'not-sorted',
    ],
    [
      'sorted by the dimension',
      pareto({ sort: [{ alias: 'buyer', direction: SortDirection.ASC }] }),
      ROWS,
      false,
      'not-sorted',
    ],
    ['cut short at the first N', pareto(), ROWS, true, 'cut-short'],
    [
      'narrowed by 「只保留」',
      pareto({
        having: {
          type: HavingExpressionType.CONDITION,
          metric: 'paid',
          operator: ComparisonOperator.GT,
          value: 1,
        } as AnalysisViewConfig['having'],
      }),
      ROWS,
      false,
      'narrowed',
    ],
    [
      'with a group that has no number',
      pareto(),
      [...ROWS.slice(0, 3), { buyer: 'D', paid: null }],
      false,
      'holes',
    ],
  ] as const)(
    'is not drawn %s, and says why',
    (_what, config, rows, cut, gap) => {
      const data = shaped(config, [...rows], cut);
      expect(data.derived).toBeUndefined();
      expect(data.gaps).toEqual([
        expect.objectContaining({ kind: 'cumulative-share', gap }),
      ]);
    },
  );

  it('is not drawn over an average, which does not add', () => {
    const config = pareto({
      metrics: [
        {
          type: AggregationMetricType.NUMERIC,
          alias: 'paid',
          function: AggregationFunction.AVG,
          expression: {
            type: AggregationExpressionType.FIELD,
            field: 'amount',
          },
        },
      ],
    });
    expect(shaped(config).gaps?.[0]?.gap).toBe('not-additive');
  });

  it.each([
    [
      'a positive whole with a negative part (would pass 100%)',
      [
        { buyer: 'A', paid: 50 },
        { buyer: 'B', paid: 30 },
        { buyer: 'C', paid: -10 },
      ],
    ],
    [
      'a negative net whole (would turn negative)',
      [
        { buyer: 'A', paid: 1 },
        { buyer: 'B', paid: -3 },
      ],
    ],
  ])(
    'is not drawn over %s, and says why in EN and ZH (#8122)',
    (_what, rows) => {
      const cfg = pareto();
      const data = shaped(cfg, rows);
      expect(data.derived).toBeUndefined();
      expect(data.gaps).toEqual([
        { kind: 'cumulative-share', metric: 'paid', gap: 'negative' },
      ]);
      expect(
        draftGap(
          cfg,
          data,
          { kind: 'cumulative-share', metric: 'paid' },
          false,
          [],
          rows,
        ),
      ).toBe('negative');

      const enNotes = gapNotes(
        {
          label: (key, params) => formatMessage(defaultMessages, key, params),
          say: value => value,
          issue: () => '',
          issues: () => '',
        },
        data,
        alias => alias,
      );
      expect(enNotes).toEqual([
        'Running share (computed) is not drawn: some groups are negative, so a running share of the whole does not hold.',
      ]);

      const zhNotes = gapNotes(
        {
          label: (key, params) => formatMessage(zhCN, key, params),
          say: value => value,
          issue: () => '',
          issues: () => '',
        },
        data,
        alias => alias,
      );
      expect(zhNotes).toEqual([
        '累计占比（算出的）没有画：有些组是负数，整体是净值，累计占比不再成立。',
      ]);
    },
  );

  it('still draws a running share when a group is zero, and a running total when a group is negative (#8122)', () => {
    const withZero = shaped(pareto(), [
      { buyer: 'A', paid: 50 },
      { buyer: 'B', paid: 30 },
      { buyer: 'C', paid: 0 },
      { buyer: 'D', paid: 20 },
    ]);
    expect(withZero.gaps).toBeUndefined();
    expect(withZero.derived?.[0]?.values).toEqual([0.5, 0.8, 0.8, 1]);

    const runningTotal = shaped(pareto({}, 'cumulative'), [
      { buyer: 'A', paid: 50 },
      { buyer: 'B', paid: 30 },
      { buyer: 'C', paid: -10 },
    ]);
    expect(runningTotal.gaps).toBeUndefined();
    expect(runningTotal.derived?.[0]?.values).toEqual([50, 80, 70]);
  });

  it('refuses a server-computed running share whose hidden negative group pushes a share outside [0, 1] (#8122)', () => {
    const cfg = pareto();
    const visible: RecordData[] = [
      { buyer: 'A', paid: 50 },
      { buyer: 'B', paid: 30 },
    ];
    const data = shaped(cfg, visible, true);
    const server = new Map<unknown, number | null>([
      ['A', 50 / 70],
      ['B', 80 / 70],
    ]);
    expect(
      derivedGap(
        cfg,
        data,
        { kind: 'cumulative-share', metric: 'paid' },
        true,
        server,
      ),
    ).toBe('negative');
  });

  it.each([
    ['cumulative-share', AggregationDatePart.DAY_OF_WEEK, SortDirection.DESC],
    ['cumulative', AggregationDatePart.DAY_OF_WEEK, SortDirection.DESC],
    ['cumulative-share', AggregationDatePart.HOUR_OF_DAY, SortDirection.ASC],
    ['cumulative', AggregationDatePart.MONTH_OF_YEAR, SortDirection.DESC],
  ] as const)(
    'refuses %s on a DATE_PART (%s) axis sorted %s as not-sorted (#10770)',
    (kind, part, direction) => {
      const config = pareto(
        {
          groups: [
            {
              type: AggregationGroupType.DATE_PART,
              field: 'createdAt',
              alias: 'part',
              part,
            },
          ],
          metrics: [{ type: AggregationMetricType.COUNT, alias: 'orders' }],
          sort: [{ alias: 'orders', direction }],
          chart: {
            type: 'bar',
            cartesian: {
              x: 'part',
              series: [{ metric: 'orders' }],
              derived: [{ kind, metric: 'orders' }],
            },
          },
        },
        kind,
      );
      // Issue #10770 rows (weekday/orders sorted DESC), both plain and with server window columns.
      const plain: RecordData[] = [
        { part: 3, orders: 50 },
        { part: 7, orders: 45 },
        { part: 6, orders: 40 },
        { part: 1, orders: 30 },
        { part: 2, orders: 20 },
        { part: 5, orders: 10 },
        { part: 4, orders: 5 },
      ];
      let running = 0;
      const served: RecordData[] = plain.map(row => {
        running += row.orders as number;
        return {
          ...row,
          orders__cumulative: running,
          orders__share: running / 200,
        };
      });
      for (const rows of [plain, served]) {
        const data = shaped(config, rows);
        expect(data.derived).toBeUndefined();
        expect(data.gaps).toEqual([
          { kind, metric: 'orders', gap: 'not-sorted' },
        ]);
        expect(
          draftGap(
            config,
            data,
            { kind, metric: 'orders' },
            false,
            [WindowFunction.RUNNING, WindowFunction.TOTAL],
            rows,
          ),
        ).toBe('not-sorted');
      }
    },
  );
});

describe('the share line as drawn', () => {
  const context: CartesianContext = {
    spec: pareto().chart,
    label: (_alias, value) => `¥${String(value)}`,
    column: alias => alias,
    locale: 'en-US',
    animate: false,
    pickable: false,
    words: {
      derived: line => line.kind,
      statistic: (_of, value) => value,
      high: 'high',
      low: 'low',
      other: 'Other',
      ongoing: 'In progress',
      ongoingPeriod: period => period,
      cutPeriod: (period: string) => `${period} (part)`,
    },
  };

  it('stands on an axis of its own, a scale of shares', () => {
    const plan = cartesianPlan(shaped(pareto()), context);
    expect(plan.derived[0]?.side).toBe('right');
    expect(plan.sharesOn('right')).toBe(true);
    expect(plan.sharesOn('left')).toBe(false);
  });

  it('reads as a share in the tooltip and the reading table', () => {
    const data = shaped(pareto());
    const plan = cartesianPlan(data, context);
    const tooltip = cartesianTooltip(plan, {
      ...CHART_FALLBACK,
      foreground: '#000',
      muted: '#666',
      ground: '#fff',
      palette: [],
      key: 't',
      resolve: () => '#000',
    }) as {
      formatter: (params: { dataIndex: number }[]) => string;
    };
    expect(tooltip.formatter([{ dataIndex: 1 }])).toContain('80.0%');

    const reading = readChart(data, pareto().chart, {
      messages: {
        label: (key, params) => formatMessage(defaultMessages, key, params),
        say: value => value,
        issue: () => '',
        issues: () => '',
      },
      label: (_alias, value) => `¥${String(value)}`,
      column: alias => alias,
      locale: 'en-US',
    });
    expect(reading.rows.map(row => row[2])).toEqual([
      '50.0%',
      '80.0%',
      '95.0%',
      '100.0%',
    ]);
  });
});
