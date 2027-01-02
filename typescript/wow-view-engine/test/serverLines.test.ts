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
 * The running lines Wow computes over every group (D87): a source whose
 * descriptor lists `RUNNING` (and `TOTAL` for a share) is asked for each
 * line as a hidden derived metric, and the line drawn from it is not greyed
 * out for a cut or for 「只保留」 — Wow computed it before `having` and
 * `limit`. Without the window, nothing changes (Q53).
 */

import {
  AGGREGATION_LIMITS,
  DerivedExpressionType,
  FilterOperator,
  RunningFunction,
  SortDirection,
  WindowFunction,
  type DerivedAggregationMetric,
  AggregationGroupType,
  AggregationDatePart,
  AggregationDateUnit,
  AggregationExpressionOperator,
  AggregationMetricType,
  AggregationFunction,
  AggregationExpressionType,
  HavingExpressionType,
  ComparisonOperator,
} from '@ahoo-wang/wow-client/dsl';
import { describe, expect, it } from 'vitest';
import {
  builtinFieldKindRegistry,
  compileAnalysis,
  projectAnalysis,
  type AnalysisViewConfig,
  type CartesianData,
  type DerivedSeries,
  type RecordData,
} from '../src/index.js';
import { shapeChart } from '../src/analysis/chart.js';
import { draftGap, movingWindow } from '../src/analysis/derived.js';
import { serverLineMetrics, yearAgoGap } from '../src/analysis/serverLines.js';
import { narrowDefinition } from '../src/capabilities/index.js';
import { ordersDescriptor } from './fixtures/descriptor.js';
import {
  analysisCapability,
  analysisContext as context,
  analysisDefinition,
  analysisKernelConfig,
} from './fixtures/analysis.js';

const windowed = (
  windows = [WindowFunction.RUNNING, WindowFunction.TOTAL] as const,
) =>
  analysisDefinition({
    analysis: { ...analysisCapability, windows: [...windows] },
  });

function daily(
  derived: DerivedSeries[],
  overrides: Partial<AnalysisViewConfig> = {},
): AnalysisViewConfig {
  return analysisKernelConfig({
    groups: [
      {
        type: AggregationGroupType.DATE_HISTOGRAM,
        field: 'createdAt',
        alias: 'day',
        unit: AggregationDateUnit.DAY,
      },
    ],
    sort: [],
    chart: {
      type: 'line',
      cartesian: { x: 'day', series: [{ metric: 'orders' }], derived },
    },
    ...overrides,
  });
}

const hidden = (definition = windowed(), config = daily([])) =>
  compileAnalysis(definition, config, {
    kinds: builtinFieldKindRegistry,
    context,
  })
    .metrics.slice(config.metrics.length)
    .map(metric => metric as DerivedAggregationMetric);

const byDay = { field: 'day', direction: SortDirection.ASC };

describe('the hidden metrics of the lines Wow computes', () => {
  it('asks for a running total, a running share and a moving average', () => {
    const metrics = hidden(
      windowed(),
      daily([
        { kind: 'cumulative', metric: 'orders' },
        { kind: 'cumulative-share', metric: 'orders' },
        { kind: 'moving-average', metric: 'orders', window: 3 },
        { kind: 'trend', metric: 'orders' },
      ]),
    );
    expect(metrics.map(metric => metric.alias)).toEqual([
      'orders__cumulative',
      'orders__share',
      'orders__moving3',
    ]);
    expect(metrics.map(metric => metric.expression)).toEqual([
      { type: DerivedExpressionType.RUNNING, metric: 'orders', order: byDay },
      {
        type: DerivedExpressionType.BINARY,
        operator: AggregationExpressionOperator.DIVIDE,
        left: {
          type: DerivedExpressionType.RUNNING,
          metric: 'orders',
          order: byDay,
        },
        right: { type: DerivedExpressionType.TOTAL, metric: 'orders' },
      },
      {
        type: DerivedExpressionType.RUNNING,
        metric: 'orders',
        order: byDay,
        frame: 3,
        function: RunningFunction.AVG,
      },
    ]);
  });

  it('runs a Pareto along the order the result is sorted in', () => {
    const config = analysisKernelConfig({
      sort: [{ alias: 'orders', direction: SortDirection.ASC }],
      chart: {
        type: 'bar',
        cartesian: {
          x: 'wh',
          series: [{ metric: 'orders' }],
          derived: [
            { kind: 'cumulative', metric: 'orders' },
            { kind: 'moving-average', metric: 'orders' },
          ],
        },
      },
    });
    expect(hidden(windowed(), config).map(metric => metric.expression)).toEqual(
      [
        {
          type: DerivedExpressionType.RUNNING,
          metric: 'orders',
          order: { field: 'orders', direction: SortDirection.ASC },
        },
      ],
    );
    expect(hidden(windowed(), { ...config, sort: [] })).toEqual([]);
  });

  it.each<[string, () => DerivedAggregationMetric[]]>([
    [
      'the source lists no window',
      () =>
        hidden(
          analysisDefinition(),
          daily([{ kind: 'cumulative', metric: 'orders' }]),
        ),
    ],
    [
      'a share without TOTAL',
      () =>
        hidden(
          windowed([WindowFunction.RUNNING] as never),
          daily([{ kind: 'cumulative-share', metric: 'orders' }]),
        ),
    ],
    [
      'a split chart',
      () =>
        hidden(
          windowed(),
          daily([{ kind: 'cumulative', metric: 'orders' }], {
            groups: [
              {
                type: AggregationGroupType.DATE_HISTOGRAM,
                field: 'createdAt',
                alias: 'day',
                unit: AggregationDateUnit.DAY,
              },
              {
                type: AggregationGroupType.TERMS,
                field: 'warehouse',
                alias: 'wh',
              },
            ],
            chart: {
              type: 'line',
              cartesian: {
                x: 'day',
                splitBy: 'wh',
                series: [{ metric: 'orders' }],
                derived: [{ kind: 'cumulative', metric: 'orders' }],
              },
            },
          }),
        ),
    ],
    [
      'a running total of an average',
      () =>
        hidden(
          windowed(),
          daily([{ kind: 'cumulative', metric: 'avg' }], {
            metrics: [
              { type: AggregationMetricType.COUNT, alias: 'orders' },
              {
                type: AggregationMetricType.NUMERIC,
                alias: 'avg',
                function: AggregationFunction.AVG,
                expression: {
                  type: AggregationExpressionType.FIELD,
                  field: 'amount',
                },
              },
            ],
          }),
        ),
    ],
    [
      'an alias already taken',
      () =>
        hidden(
          windowed(),
          daily([{ kind: 'cumulative', metric: 'orders' }], {
            metrics: [
              { type: AggregationMetricType.COUNT, alias: 'orders' },
              {
                type: AggregationMetricType.COUNT,
                alias: 'orders__cumulative',
              },
            ],
          }),
        ),
    ],
  ])('asks for none when %s', (_why, metrics) => {
    expect(metrics()).toEqual([]);
  });

  it('stays within the windows Wow computes for one query', () => {
    const lines = Array.from(
      { length: AGGREGATION_LIMITS.MAX_WINDOWS },
      (_, index): DerivedSeries => ({
        kind: 'moving-average',
        metric: 'orders',
        window: index + 2,
      }),
    );
    const metrics = hidden(
      windowed(),
      daily([{ kind: 'cumulative-share', metric: 'orders' }, ...lines]),
    );
    expect(metrics).toHaveLength(AGGREGATION_LIMITS.MAX_WINDOWS - 1);
    expect(metrics[0]?.alias).toBe('orders__share');
  });
});

const DAY = 86_400_000;

describe('a line Wow computed', () => {
  const shaped = (
    config: AnalysisViewConfig,
    rows: RecordData[],
    cutShort = false,
  ) =>
    shapeChart(config, rows, undefined, {
      timeZone: 'UTC',
      cutShort,
    }) as CartesianData;

  it('is read off its hidden metric, cut short or narrowed', () => {
    const config = daily([{ kind: 'cumulative', metric: 'orders' }], {
      having: {
        type: HavingExpressionType.CONDITION,
        metric: 'orders',
        operator: ComparisonOperator.GT,
        value: 0,
      },
    });
    const rows = [
      { day: 0, orders: 2, orders__cumulative: 12 },
      { day: DAY, orders: 3, orders__cumulative: 15 },
    ];
    const data = shaped(config, rows, true);
    expect(data.gaps).toBeUndefined();
    expect(data.derived?.[0]?.values).toEqual([12, 15]);
    // The same rows without the hidden metric: the kernel's rule (Q53).
    expect(
      shaped(
        config,
        rows.map(({ day, orders }) => ({ day, orders })),
        true,
      ).gaps?.[0]?.gap,
    ).toBe('narrowed');
  });

  it('holds a running value over a day without records', () => {
    const data = shaped(
      daily([
        { kind: 'cumulative', metric: 'orders' },
        { kind: 'cumulative-share', metric: 'orders' },
      ]),
      [
        { day: 0, orders: 2, orders__cumulative: 2, orders__share: 0.4 },
        { day: 2 * DAY, orders: 3, orders__cumulative: 5, orders__share: 1 },
      ],
    );
    expect(data.points.map(point => point.x)).toEqual([0, DAY, 2 * DAY]);
    expect(data.derived?.[0]?.values).toEqual([2, 2, 5]);
    expect(data.derived?.[1]?.values).toEqual([0.4, 0.4, 1]);
  });

  it('gives no running value over a day dropped by having or limit, and holds it where the bucket is known empty (#10769)', () => {
    const def = windowed();
    const runningLines: DerivedSeries[] = [
      { kind: 'cumulative', metric: 'orders' },
      { kind: 'cumulative-share', metric: 'orders' },
    ];
    const project = (config: AnalysisViewConfig, rows: RecordData[]) =>
      projectAnalysis(def, config, rows, {
        context: { timeZone: 'UTC' },
      });

    // Having drops day 1 (5 orders): the chart keeps day 1 on the axis,
    // without a bar, and must not repeat day 0's running value there.
    const narrowed = project(
      daily(runningLines, {
        having: {
          type: HavingExpressionType.CONDITION,
          metric: 'orders',
          operator: ComparisonOperator.GT,
          value: 10,
        },
      }),
      [
        {
          day: 0,
          orders: 100,
          orders__cumulative: 100,
          orders__share: 100 / 195,
        },
        {
          day: 2 * DAY,
          orders: 90,
          orders__cumulative: 195,
          orders__share: 1,
        },
      ],
    );
    const narrowedChart = narrowed.chart as CartesianData;
    expect(narrowedChart.gaps).toBeUndefined();
    expect(narrowedChart.points.map(point => point.x)).toEqual([
      0,
      DAY,
      2 * DAY,
    ]);
    expect(narrowedChart.derived?.[0]?.values).toEqual([100, null, 195]);
    expect(narrowedChart.derived?.[1]?.values).toEqual([100 / 195, null, 1]);

    // Consecutive dropped days stay null until the next returned row.
    const multiGap = project(
      daily([{ kind: 'cumulative', metric: 'orders' }], {
        having: {
          type: HavingExpressionType.CONDITION,
          metric: 'orders',
          operator: ComparisonOperator.GT,
          value: 10,
        },
      }),
      [
        { day: 0, orders: 100, orders__cumulative: 100 },
        { day: 3 * DAY, orders: 90, orders__cumulative: 250 },
      ],
    );
    expect((multiGap.chart as CartesianData).derived?.[0]?.values).toEqual([
      100,
      null,
      null,
      250,
    ]);

    // Sorted by metric DESC with limit: 2 plus the probe row for day 1.
    const cutByMetric = project(
      daily(runningLines, {
        limit: 2,
        sort: [{ alias: 'orders', direction: SortDirection.DESC }],
      }),
      [
        {
          day: 0,
          orders: 100,
          orders__cumulative: 100,
          orders__share: 100 / 195,
        },
        {
          day: 2 * DAY,
          orders: 90,
          orders__cumulative: 195,
          orders__share: 1,
        },
        {
          day: DAY,
          orders: 5,
          orders__cumulative: 105,
          orders__share: 105 / 195,
        },
      ],
    );
    expect(cutByMetric.truncated).toBe(true);
    const cutChart = cutByMetric.chart as CartesianData;
    expect(cutChart.gaps).toBeUndefined();
    expect(cutChart.derived?.[0]?.values).toEqual([100, null, 195]);
    expect(cutChart.derived?.[1]?.values).toEqual([100 / 195, null, 1]);

    // Unsorted with limit: 2 plus a probe row: day 1 may have been cut too.
    const cutUnsorted = project(
      daily([{ kind: 'cumulative', metric: 'orders' }], {
        limit: 2,
        sort: [],
      }),
      [
        { day: 0, orders: 100, orders__cumulative: 100 },
        { day: 2 * DAY, orders: 90, orders__cumulative: 195 },
        { day: DAY, orders: 5, orders__cumulative: 105 },
      ],
    );
    expect(cutUnsorted.truncated).toBe(true);
    expect((cutUnsorted.chart as CartesianData).derived?.[0]?.values).toEqual([
      100,
      null,
      195,
    ]);

    // Sorted by day DESC with limit: 2 (newest days kept, older day cut):
    // day 1 sits before the cutoff edge (day 0), so it is known empty and
    // still holds day 0's running value.
    const cutByDayDesc = project(
      daily([{ kind: 'cumulative', metric: 'orders' }], {
        limit: 2,
        sort: [{ alias: 'day', direction: SortDirection.DESC }],
      }),
      [
        { day: 2 * DAY, orders: 90, orders__cumulative: 290 },
        { day: 0, orders: 100, orders__cumulative: 200 },
        { day: -DAY, orders: 100, orders__cumulative: 100 },
      ],
    );
    expect(cutByDayDesc.truncated).toBe(true);
    expect((cutByDayDesc.chart as CartesianData).derived?.[0]?.values).toEqual([
      200, 200, 290,
    ]);

    // Sorted by day ASC with limit: 2 (earliest days kept, later day cut):
    // day 1 sits before the cutoff edge (day 2), so it is known empty too.
    const cutByDayAsc = project(
      daily([{ kind: 'cumulative', metric: 'orders' }], {
        limit: 2,
        sort: [{ alias: 'day', direction: SortDirection.ASC }],
      }),
      [
        { day: 0, orders: 100, orders__cumulative: 100 },
        { day: 2 * DAY, orders: 90, orders__cumulative: 190 },
        { day: 3 * DAY, orders: 50, orders__cumulative: 240 },
      ],
    );
    expect(cutByDayAsc.truncated).toBe(true);
    expect((cutByDayAsc.chart as CartesianData).derived?.[0]?.values).toEqual([
      100, 100, 190,
    ]);
  });

  it('has no moving average before its window fills, nor over a day no row stands for', () => {
    const config = daily([
      { kind: 'moving-average', metric: 'orders', window: 2 },
    ]);
    const full = shaped(
      config,
      [
        { day: 0, orders: 2, orders__moving2: 2 },
        { day: DAY, orders: 4, orders__moving2: 3 },
        { day: 2 * DAY, orders: 6, orders__moving2: 5 },
      ],
      true,
    );
    expect(full.gaps).toBeUndefined();
    expect(full.derived?.[0]?.values).toEqual([null, 3, 5]);
    const holed = shaped(config, [
      { day: 0, orders: 2, orders__moving2: 2 },
      { day: 2 * DAY, orders: 6, orders__moving2: 4 },
    ]);
    expect(holed.gaps?.[0]?.gap).toBe('holes');
  });

  it('computes a moving average locally over dense empty sum buckets instead of skipping them (#10803)', () => {
    const denseSum = (
      overrides: Partial<AnalysisViewConfig> = {},
      missing?: 'zero' | 'gap',
    ): AnalysisViewConfig =>
      analysisKernelConfig({
        groups: [
          {
            type: AggregationGroupType.DATE_HISTOGRAM,
            field: 'createdAt',
            alias: 'month',
            unit: AggregationDateUnit.MONTH,
            timeZone: 'UTC',
            dense: true,
          },
        ],
        metrics: [
          {
            type: AggregationMetricType.NUMERIC,
            alias: 'gmv',
            function: AggregationFunction.SUM,
            expression: {
              type: AggregationExpressionType.FIELD,
              field: 'amount',
            },
          },
        ],
        sort: [],
        chart: {
          type: 'line',
          cartesian: {
            x: 'month',
            series: [{ metric: 'gmv' }],
            derived: [{ kind: 'moving-average', metric: 'gmv', window: 3 }],
            ...(missing ? { missing } : {}),
          },
        },
        ...overrides,
      });

    const M1 = '2026-06-01T00:00:00.000Z';
    const M2 = '2026-07-01T00:00:00.000Z';
    const M3 = '2026-08-01T00:00:00.000Z';
    const line: DerivedSeries = {
      kind: 'moving-average',
      metric: 'gmv',
      window: 3,
    };
    const windows = [WindowFunction.RUNNING];

    // June 30, July & August empty (gmv: null, gmv__records: 0): the server's
    // SlidingWindow skips null and answers 30, while the engine counts empty
    // buckets as known 0 and answers 10.
    const emptyRows: RecordData[] = [
      { month: M1, gmv: 30, gmv__records: 2, gmv__moving3: 30 },
      { month: M2, gmv: null, gmv__records: 0, gmv__moving3: 30 },
      { month: M3, gmv: null, gmv__records: 0, gmv__moving3: 30 },
    ];
    const config = denseSum();
    const withServer = shaped(config, emptyRows);
    const withoutServer = shaped(
      config,
      emptyRows.map(({ month, gmv, gmv__records }) => ({
        month,
        gmv,
        gmv__records,
      })),
    );
    expect(withServer.gaps).toBeUndefined();
    expect(withServer.derived?.[0]?.values).toEqual([null, null, 10]);
    expect(withServer.derived?.[0]?.values).toEqual(
      withoutServer.derived?.[0]?.values,
    );
    expect(
      draftGap(config, withServer, line, false, windows, emptyRows),
    ).toBeUndefined();

    // When cut short, the engine does not hold the whole series and refuses
    // rather than drawing the server's wrong 30.
    const cut = shaped(config, emptyRows, true);
    expect(cut.gaps?.[0]?.gap).toBe('cut-short');
    expect(draftGap(config, cut, line, true, windows, emptyRows)).toBe(
      'cut-short',
    );

    // When the analyst asked to leave gaps, empty buckets stay null -> holes.
    const gapped = shaped(denseSum({}, 'gap'), emptyRows);
    expect(gapped.gaps?.[0]?.gap).toBe('holes');

    // July has records with no amount (gmv__records: 5): not empty, truly
    // unmeasured -> holes whether the server computed a window or not.
    const unmeasuredRows: RecordData[] = [
      { month: M1, gmv: 30, gmv__records: 2, gmv__moving3: 30 },
      { month: M2, gmv: null, gmv__records: 5, gmv__moving3: 30 },
      { month: M3, gmv: 60, gmv__records: 3, gmv__moving3: 45 },
    ];
    const unmeasured = shaped(config, unmeasuredRows);
    expect(unmeasured.gaps?.[0]?.gap).toBe('holes');
    expect(
      draftGap(config, unmeasured, line, false, windows, unmeasuredRows),
    ).toBe('holes');

    // Dense COUNT already answers 0 (not null) for empty months, so the
    // server's moving average already counts them as 0 even when cut short.
    const denseCount = analysisKernelConfig({
      groups: [
        {
          type: AggregationGroupType.DATE_HISTOGRAM,
          field: 'createdAt',
          alias: 'month',
          unit: AggregationDateUnit.MONTH,
          timeZone: 'UTC',
          dense: true,
        },
      ],
      sort: [],
      chart: {
        type: 'line',
        cartesian: {
          x: 'month',
          series: [{ metric: 'orders' }],
          derived: [{ kind: 'moving-average', metric: 'orders', window: 3 }],
        },
      },
    });
    const countRows: RecordData[] = [
      { month: M1, orders: 30, orders__moving3: 30 },
      { month: M2, orders: 0, orders__moving3: 15 },
      { month: M3, orders: 0, orders__moving3: 10 },
    ];
    const countShaped = shaped(denseCount, countRows, true);
    expect(countShaped.gaps).toBeUndefined();
    expect(countShaped.derived?.[0]?.values).toEqual([null, null, 10]);
  });
});

describe('the windows a source computes', () => {
  it('are the descriptor’s to say, and none from a server that says nothing', () => {
    const base = ordersDescriptor();
    const narrow = (windows?: WindowFunction[]) =>
      narrowDefinition(
        analysisDefinition({
          analysis: { ...analysisCapability, windows: [WindowFunction.RANK] },
        }),
        {
          ...base,
          analysis: {
            ...base.analysis,
            ...(windows === undefined ? {} : { windows }),
          },
        },
        builtinFieldKindRegistry,
      ).definition.analysis;
    expect(
      narrow([WindowFunction.RUNNING, WindowFunction.TOTAL])?.windows,
    ).toEqual([WindowFunction.RUNNING, WindowFunction.TOTAL]);
    expect(narrow([])).not.toHaveProperty('windows');
    expect(narrow()).not.toHaveProperty('windows');
  });

  it('omits previous lines and year-ago card metrics when an element date axis is filtered (#10133)', () => {
    const windows = [WindowFunction.PREVIOUS, WindowFunction.RUNNING];
    const baseElementConfig: AnalysisViewConfig = analysisKernelConfig({
      elements: [
        {
          path: 'items',
          filter: {
            op: 'and',
            children: [
              {
                field: 'items.shippedAt',
                operator: FilterOperator.BETWEEN,
                value: {
                  type: 'absolute',
                  from: '2026-01-01',
                  to: '2026-01-31',
                },
              },
            ],
          },
        },
      ],
      groups: [
        {
          type: AggregationGroupType.DATE_HISTOGRAM,
          field: 'items.shippedAt',
          alias: 'day',
          unit: AggregationDateUnit.DAY,
        },
      ],
      metrics: [{ type: AggregationMetricType.COUNT, alias: 'n' }],
      chart: {
        type: 'line',
        cartesian: {
          x: 'day',
          series: [{ metric: 'n' }],
          derived: [
            { kind: 'previous', metric: 'n' },
            { kind: 'previous-year', metric: 'n' },
            { kind: 'cumulative', metric: 'n' },
          ],
        },
        metric: {
          metric: 'n',
          trend: { x: 'day', against: 'previous-year', headline: 'last' },
        },
      },
    });

    // Element filter conditions the element time axis: skip previous / previous-year, keep cumulative.
    const fromElementFilter = serverLineMetrics(
      windows,
      baseElementConfig,
      line => movingWindow(baseElementConfig, line),
    );
    expect(fromElementFilter.map(m => m.alias)).toEqual(['n__cumulative']);
    expect(yearAgoGap(windows, baseElementConfig, 'n')).toBe('unsupported');

    const cartesian: CartesianData = {
      type: 'cartesian',
      chart: 'line',
      timeline: true,
      points: [
        { x: '2026-01-01', values: { n: 2 } },
        { x: '2026-01-02', values: { n: 3 } },
      ],
      series: [{ key: 'n', label: 'N', metric: 'n' }],
    };
    expect(
      draftGap(
        baseElementConfig,
        cartesian,
        { kind: 'previous', metric: 'n' },
        false,
        windows,
      ),
    ).toBe('unsupported');

    // Root element-match predicate conditioning the same element date also omits previous.
    const viaElementMatch: AnalysisViewConfig = {
      ...baseElementConfig,
      elements: [{ path: 'items' }],
      filter: {
        op: 'and',
        children: [
          {
            field: 'items',
            operator: FilterOperator.ELEMENT_MATCH,
            value: {
              op: 'and',
              children: [
                {
                  field: 'shippedAt',
                  operator: FilterOperator.BEFORE_NOW,
                  value: null,
                },
              ],
            },
          },
        ],
      },
    };
    expect(
      serverLineMetrics(windows, viaElementMatch, line =>
        movingWindow(viaElementMatch, line),
      ).map(m => m.alias),
    ).toEqual(['n__cumulative']);
    expect(yearAgoGap(windows, viaElementMatch, 'n')).toBe('unsupported');

    // Valueless calendar/existence operators (e.g. TODAY, EXISTS) and nested
    // element-match predicates conditioning the element date also omit previous.
    const nestedElementMatch: AnalysisViewConfig = {
      ...baseElementConfig,
      elements: [{ path: 'orders' }, { path: 'lines' }],
      groups: [
        {
          type: AggregationGroupType.DATE_HISTOGRAM,
          field: 'orders.lines.shippedAt',
          alias: 'day',
          unit: AggregationDateUnit.DAY,
        },
      ],
      filter: {
        op: 'and',
        children: [
          {
            field: 'orders',
            operator: FilterOperator.ELEMENT_MATCH,
            value: {
              op: 'and',
              children: [
                {
                  field: 'lines',
                  operator: FilterOperator.ELEMENT_MATCH,
                  value: {
                    op: 'and',
                    children: [
                      {
                        field: 'shippedAt',
                        operator: FilterOperator.BEFORE_NOW,
                        value: undefined,
                      } as never,
                    ],
                  },
                },
              ],
            },
          },
        ],
      },
    };
    expect(
      serverLineMetrics(windows, nestedElementMatch, line =>
        movingWindow(nestedElementMatch, line),
      ).map(m => m.alias),
    ).toEqual(['n__cumulative']);
    expect(yearAgoGap(windows, nestedElementMatch, 'n')).toBe('unsupported');

    // Unfiltered element date (or blank filter leaf) still requests previous lines.
    const unfilteredElement: AnalysisViewConfig = {
      ...baseElementConfig,
      elements: [
        {
          path: 'items',
          filter: {
            op: 'and',
            children: [
              {
                field: 'items.shippedAt',
                operator: FilterOperator.BETWEEN,
                value: null,
              },
            ],
          },
        },
      ],
      filter: { op: 'and', children: [] },
    };
    expect(
      serverLineMetrics(windows, unfilteredElement, line =>
        movingWindow(unfilteredElement, line),
      ).map(m => m.alias),
    ).toEqual(['n__previous', 'n__previousYear', 'n__cumulative']);
    expect(yearAgoGap(windows, unfilteredElement, 'n')).toBeUndefined();
  });

  it('asks the source for no running lines on a DATE_PART axis even when sorted by the metric (#10770)', () => {
    const windows = [WindowFunction.RUNNING, WindowFunction.TOTAL];
    for (const direction of [SortDirection.DESC, SortDirection.ASC]) {
      const config: AnalysisViewConfig = analysisKernelConfig({
        groups: [
          {
            type: AggregationGroupType.DATE_PART,
            field: 'createdAt',
            alias: 'weekday',
            part: AggregationDatePart.DAY_OF_WEEK,
          },
        ],
        metrics: [{ type: AggregationMetricType.COUNT, alias: 'orders' }],
        sort: [{ alias: 'orders', direction }],
        chart: {
          type: 'bar',
          cartesian: {
            x: 'weekday',
            series: [{ metric: 'orders' }],
            derived: [
              { kind: 'cumulative', metric: 'orders' },
              { kind: 'cumulative-share', metric: 'orders' },
            ],
          },
        },
      });
      expect(
        serverLineMetrics(windows, config, line => movingWindow(config, line)),
      ).toEqual([]);
    }
  });
});
