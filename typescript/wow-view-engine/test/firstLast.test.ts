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
 * The opening and the closing value (N1, Wow's `FIRST` / `LAST`) as
 * ordinary metrics, and the candlestick family drawn from a field's four
 * numbers: admission, the descriptor, compilation, the tray's builders, the
 * set a candle is recognised as, its fit and its shaping.
 */

import {
  AggregationDateUnit,
  AggregationFunction,
  AggregationGroupType,
  AggregationMetricType,
  type QueryModelDescriptor,
  AggregationExpressionType,
  AggregationExpressionOperator,
  DerivedExpressionType,
  HavingExpressionType,
  ComparisonOperator,
  WindowFunction,
} from '@ahoo-wang/wow-client/dsl';
import { describe, expect, it } from 'vitest';
import {
  builtinFieldKindRegistry,
  compileAnalysis,
  validateAnalysis,
  validateDefinition,
  type AnalysisCapability,
  type AnalysisMetric,
  type AnalysisViewConfig,
  type DataViewDefinition,
} from '../src/index.js';
import {
  firstMetric,
  metricOfSummary,
  summaryChoices,
  summaryOf,
} from '../src/analysis/defaults.js';
import { fitCharts } from '../src/analysis/fitCharts.js';
import { isValueMetric } from '../src/model/analysis.js';
import { readsAsItsField } from '../src/analysis/metricFormat.js';
import { shapeChart } from '../src/analysis/chart.js';
import {
  isOhlcSet,
  ohlcMetrics,
  ohlcSet,
  ohlcSets,
} from '../src/analysis/candlestick.js';
import { narrowDefinition } from '../src/capabilities/index.js';
import {
  analysisContext as context,
  analysisKernelConfig as config,
  errorCodes as codes,
} from './fixtures/analysis.js';
import { describedField, ordersDescriptor } from './fixtures/descriptor.js';
import { fitChartSlots } from '../src/analysis/chartSlots.js';

const capability: AnalysisCapability = {
  count: true,
  fields: [
    {
      field: 'placedAt',
      groups: [AggregationGroupType.DATE_HISTOGRAM],
      functions: [AggregationFunction.MIN, AggregationFunction.MAX],
      dateUnits: [AggregationDateUnit.DAY],
    },
    {
      field: 'price',
      groups: [],
      functions: [AggregationFunction.MIN, AggregationFunction.MAX],
      firstLast: true,
    },
    {
      field: 'qty',
      groups: [AggregationGroupType.TERMS],
      functions: [AggregationFunction.SUM],
    },
  ],
  elements: [
    {
      path: 'lines',
      aggregations: [
        { field: 'price', groups: [], functions: [], firstLast: true },
        {
          field: 'at',
          groups: [AggregationGroupType.DATE_HISTOGRAM],
          functions: [],
          dateUnits: [AggregationDateUnit.DAY],
        },
      ],
    },
  ],
  expressions: true,
  having: true,
};

function definition(
  overrides: Partial<DataViewDefinition> = {},
): DataViewDefinition {
  return {
    id: 'trades',
    title: 'Trades',
    kind: 'data',
    source: 'trades',
    fields: [
      { name: 'placedAt', label: 'Placed', kind: 'datetime' },
      {
        name: 'price',
        label: 'Price',
        kind: 'number',
        numberFormat: { style: 'currency', currency: 'CNY' },
      },
      { name: 'qty', label: 'Qty', kind: 'number' },
      {
        name: 'lines',
        label: 'Lines',
        kind: 'array',
        elements: [
          { name: 'price', label: 'Line price', kind: 'number' },
          { name: 'at', label: 'Line time', kind: 'datetime' },
        ],
      },
    ],
    analysis: capability,
    ...overrides,
  };
}

const DAY = {
  type: AggregationGroupType.DATE_HISTOGRAM,
  field: 'placedAt',
  alias: 'day',
  unit: AggregationDateUnit.DAY,
} as const;
const open: AnalysisMetric = {
  type: AggregationMetricType.FIRST,
  alias: 'open',
  field: 'price',
};
const high: AnalysisMetric = {
  type: AggregationMetricType.NUMERIC,
  alias: 'high',
  function: AggregationFunction.MAX,
  expression: { type: AggregationExpressionType.FIELD, field: 'price' },
};
const low: AnalysisMetric = {
  type: AggregationMetricType.NUMERIC,
  alias: 'low',
  function: AggregationFunction.MIN,
  expression: { type: AggregationExpressionType.FIELD, field: 'price' },
};
const close: AnalysisMetric = {
  type: AggregationMetricType.LAST,
  alias: 'close',
  field: 'price',
};
const OHLC = [open, high, low, close] as [AnalysisMetric, ...AnalysisMetric[]];

const candleConfig = (
  overrides: Partial<AnalysisViewConfig> = {},
): AnalysisViewConfig =>
  config({
    groups: [DAY],
    metrics: OHLC,
    sort: [],
    chart: {
      type: 'candlestick',
      candlestick: {
        x: 'day',
        open: 'open',
        high: 'high',
        low: 'low',
        close: 'close',
      },
    },
    ...overrides,
  });

const check = (overrides: Partial<AnalysisViewConfig>) =>
  codes(
    validateAnalysis(
      definition(),
      candleConfig(overrides),
      builtinFieldKindRegistry,
    ),
  );

describe('the opening and the closing value as metrics', () => {
  it('are offered as a field’s summaries where it declares them', () => {
    expect(
      summaryChoices({ ...capability.fields[1]!, field: 'price' }),
    ).toEqual([
      AggregationFunction.MIN,
      AggregationFunction.MAX,
      AggregationMetricType.FIRST,
      AggregationMetricType.LAST,
    ]);
    expect(
      summaryChoices({ ...capability.fields[2]!, field: 'qty' }),
    ).not.toContain(AggregationMetricType.FIRST);
    expect(
      metricOfSummary({ field: 'price' }, AggregationMetricType.LAST, 'p'),
    ).toEqual({
      type: AggregationMetricType.LAST,
      alias: 'p',
      field: 'price',
    });
    expect(summaryOf(open)).toBe(AggregationMetricType.FIRST);
    expect(isValueMetric(close)).toBe(true);
    expect(readsAsItsField(open)).toBe(true);
  });

  it('are admitted where declared, and refused where not', () => {
    expect(check({})).toEqual([]);
    expect(
      check({
        metrics: [
          { type: AggregationMetricType.FIRST, alias: 'open', field: 'qty' },
        ],
        chart: { type: 'bar', cartesian: { x: 'day', series: [] } },
      }),
    ).toEqual(['analysis.first-last.undeclared']);
    expect(
      check({
        metrics: [
          {
            type: AggregationMetricType.FIRST,
            alias: 'open',
            field: 'price',
            orderBy: 'gone',
          },
        ],
        chart: { type: 'bar', cartesian: { x: 'day', series: [] } },
      }),
    ).toEqual(['analysis.field.unknown']);
  });

  it('must name a time inside expanded entries, which have no event time', () => {
    const inLines = (orderBy?: string) =>
      codes(
        validateAnalysis(
          definition(),
          config({
            elements: [{ path: 'lines' }],
            groups: [],
            metrics: [
              {
                type: AggregationMetricType.LAST,
                alias: 'close',
                field: 'lines.price',
                ...(orderBy ? { orderBy } : {}),
              },
            ],
            sort: [],
            chart: { type: 'metric', metric: { metric: 'close' } },
          }),
          builtinFieldKindRegistry,
        ),
      );
    expect(inLines()).toEqual(['analysis.first-last.order-by-required']);
    expect(inLines('lines.at')).toEqual([]);
  });

  it('are no operand of a derived metric and nothing 「只保留」 compares', () => {
    expect(
      check({
        metrics: [
          ...OHLC,
          {
            type: AggregationMetricType.DERIVED,
            alias: 'range',
            expression: {
              type: DerivedExpressionType.BINARY,
              operator: AggregationExpressionOperator.SUBTRACT,
              left: { type: DerivedExpressionType.METRIC_REF, metric: 'close' },
              right: { type: DerivedExpressionType.METRIC_REF, metric: 'open' },
            },
          },
        ],
      }),
    ).toContain('analysis.derived.unknown-metric');
    expect(
      check({
        having: {
          type: HavingExpressionType.CONDITION,
          metric: 'close',
          operator: ComparisonOperator.GT,
          value: 1,
        },
      }),
    ).toContain('analysis.having.unknown-metric');
  });

  it('compile with their order, relative to the element they read', () => {
    const query = compileAnalysis(
      definition(),
      candleConfig({
        metrics: [
          { ...open, orderBy: 'placedAt' },
          high,
          low,
          { ...close, filter: { op: 'and', children: [] } },
        ],
      }),
      { kinds: builtinFieldKindRegistry, context },
    );
    expect(query.metrics[0]).toEqual({
      type: AggregationMetricType.FIRST,
      field: 'price',
      orderBy: 'placedAt',
      alias: 'open',
    });
    expect(query.metrics[3]).toMatchObject({
      type: AggregationMetricType.LAST,
      field: 'price',
      alias: 'close',
    });
    expect(query.metrics[3]).not.toHaveProperty('orderBy');

    const inLines = compileAnalysis(
      definition(),
      config({
        elements: [{ path: 'lines' }],
        groups: [],
        metrics: [
          {
            type: AggregationMetricType.FIRST,
            alias: 'open',
            field: 'lines.price',
            orderBy: 'lines.at',
          },
        ],
        sort: [],
        chart: { type: 'metric', metric: { metric: 'open' } },
      }),
      { kinds: builtinFieldKindRegistry, context },
    );
    expect(inLines.metrics[0]).toMatchObject({ field: 'price', orderBy: 'at' });
  });

  it('start an analysis only when nothing else can', () => {
    expect(
      firstMetric(false, [
        { field: 'price', groups: [], functions: [], firstLast: true },
      ]),
    ).toEqual({
      type: AggregationMetricType.LAST,
      alias: 'price_last',
      field: 'price',
    });
    expect(
      validateDefinition(
        definition({
          analysis: {
            count: false,
            fields: [
              { field: 'price', groups: [], functions: [], firstLast: true },
            ],
          },
        }),
        builtinFieldKindRegistry,
      ).filter(found => found.code === 'definition.analysis.no-metric'),
    ).toEqual([]);
  });
});

describe('narrowing by the descriptor', () => {
  function described(
    edit: (descriptor: QueryModelDescriptor) => void,
  ): QueryModelDescriptor {
    const base = ordersDescriptor();
    const descriptor: QueryModelDescriptor = {
      ...base,
      fields: [
        describedField('placedAt'),
        describedField('price'),
        describedField('qty'),
      ],
      elements: [],
      analysis: {
        ...base.analysis,
        dateUnits: [AggregationDateUnit.DAY],
        firstLastOrderBy: 'eventTime',
      },
    };
    edit(descriptor);
    return descriptor;
  }
  const noElements = definition({
    analysis: { ...capability, elements: undefined },
  });

  it('keeps them where the model reads both ends, and says its default order', () => {
    const { definition: narrowed } = narrowDefinition(
      noElements,
      described(() => {}),
      builtinFieldKindRegistry,
    );
    expect(narrowed.analysis?.fields[1]).toMatchObject({ firstLast: true });
    expect(narrowed.analysis?.firstLastOrderBy).toBe('eventTime');
  });

  it('takes the windows the source offers that the engine knows, and leaves out one it does not', () => {
    const newer = narrowDefinition(
      noElements,
      described(descriptor => {
        descriptor.analysis.windows = [
          'median',
          WindowFunction.RANK,
          WindowFunction.TOTAL,
        ];
      }),
      builtinFieldKindRegistry,
    );
    expect(newer.definition.analysis?.windows).toEqual([
      WindowFunction.RANK,
      WindowFunction.TOTAL,
    ]);
    const unknownOnly = narrowDefinition(
      noElements,
      described(descriptor => {
        descriptor.analysis.windows = ['median'];
      }),
      builtinFieldKindRegistry,
    );
    expect(unknownOnly.definition.analysis).not.toHaveProperty('windows');
  });

  it('takes the root groups the source offers, and none from an older one', () => {
    const offered = narrowDefinition(
      noElements,
      described(descriptor => {
        descriptor.analysis.rootGroups = true;
      }),
      builtinFieldKindRegistry,
    );
    expect(offered.definition.analysis?.rootGroups).toBe(true);
    // A definition that turns them off keeps them off.
    const declined = narrowDefinition(
      definition({
        analysis: { ...capability, elements: undefined, rootGroups: false },
      }),
      described(descriptor => {
        descriptor.analysis.rootGroups = true;
      }),
      builtinFieldKindRegistry,
    );
    expect(declined.definition.analysis).not.toHaveProperty('rootGroups');
    const older = narrowDefinition(
      definition({
        analysis: { ...capability, elements: undefined, rootGroups: true },
      }),
      described(() => {}),
      builtinFieldKindRegistry,
    );
    expect(older.definition.analysis).not.toHaveProperty('rootGroups');
  });

  it('takes the source’s word on whether it hides small groups, whatever the definition says (#10806)', () => {
    const narrowed = (says?: boolean, declares?: boolean) =>
      narrowDefinition(
        definition({
          analysis: {
            ...capability,
            elements: undefined,
            ...(declares === undefined ? {} : { hidesGroups: declares }),
          },
        }),
        described(descriptor => {
          if (says !== undefined) descriptor.analysis.hidesGroups = says;
        }),
        builtinFieldKindRegistry,
      );
    for (const declares of [undefined, true, false]) {
      const hiding = narrowed(true, declares);
      expect(hiding.definition.analysis?.hidesGroups).toBe(true);
      // It takes nothing away, so there is nothing to find.
      expect(hiding.findings).toEqual(narrowed(false, declares).findings);
      for (const says of [undefined, false])
        expect(narrowed(says, declares).definition.analysis).not.toHaveProperty(
          'hidesGroups',
        );
    }
  });

  it('takes them away where the model or the field reads no end', () => {
    const noMetric = narrowDefinition(
      noElements,
      described(descriptor => {
        descriptor.analysis.metrics = descriptor.analysis.metrics.filter(
          type => type !== AggregationMetricType.LAST,
        );
        delete descriptor.analysis.firstLastOrderBy;
      }),
      builtinFieldKindRegistry,
    );
    expect(noMetric.definition.analysis?.fields[1]).toMatchObject({
      firstLast: false,
    });
    expect(noMetric.definition.analysis).not.toHaveProperty('firstLastOrderBy');
    expect(noMetric.findings).toEqual(
      expect.arrayContaining([
        expect.objectContaining({
          code: 'capability.analysis.field-narrowed',
          params: { field: 'price', dropped: 'label.capability.first-last' },
        }),
      ]),
    );

    const noField = narrowDefinition(
      noElements,
      described(descriptor => {
        descriptor.fields[1] = describedField('price', {
          aggregate: {
            ...describedField('price').aggregate!,
            firstLast: false,
          },
        });
      }),
      builtinFieldKindRegistry,
    );
    expect(noField.definition.analysis?.fields[1]).toMatchObject({
      firstLast: false,
    });
  });
});

describe('a candle’s four numbers', () => {
  it('are recognised as one field’s open, high, low and close', () => {
    expect(ohlcSets(OHLC)).toEqual([
      { open: 'open', high: 'high', low: 'low', close: 'close' },
    ]);
    expect(
      isOhlcSet(ohlcSets(OHLC)[0]!, alias =>
        OHLC.find(metric => metric.alias === alias),
      ),
    ).toBe(true);
    // A close ordered by another time closes another period.
    expect(
      ohlcSets([open, high, low, { ...close, orderBy: 'placedAt' }]),
    ).toEqual([]);
    // A moment is no price.
    expect(ohlcSets(OHLC, new Set(['open', 'high', 'low']))).toEqual([]);
    // Two fields are no candle.
    expect(
      isOhlcSet(
        { open: 'open', high: 'high', low: 'low', close: 'other' },
        alias =>
          alias === 'other'
            ? { type: AggregationMetricType.LAST, alias, field: 'qty' }
            : OHLC.find(metric => metric.alias === alias),
      ),
    ).toBe(false);
    const otherMetrics: AnalysisMetric[] = [
      { ...open, alias: 'o2', orderBy: 'placedAt' },
      { ...high, alias: 'h2' },
      { ...low, alias: 'l2' },
      { ...close, alias: 'c2', orderBy: 'placedAt' },
    ];
    const other = { open: 'o2', high: 'h2', low: 'l2', close: 'c2' };
    const first = ohlcSets(OHLC)[0]!;
    const both = new Map(
      [...OHLC, ...otherMetrics].map(metric => [metric.alias, metric]),
    );
    const onlyFirst = new Map(OHLC.map(metric => [metric.alias, metric]));
    // A set the spec names is kept while `isOhlcSet` accepts it; one the metrics no longer hold is not.
    expect(ohlcSet(other, [first], alias => both.get(alias))).toEqual(other);
    expect(ohlcSet(other, [first], alias => onlyFirst.get(alias))).toBe(first);
    expect(ohlcSet(undefined, [], () => undefined)).toEqual({
      open: '',
      high: '',
      low: '',
      close: '',
    });
  });

  it('are completed from any one of them, under its condition and order', () => {
    const filter = { op: 'and' as const, children: [] };
    const added = ohlcMetrics({ ...close, orderBy: 'placedAt', filter }, [
      'close',
    ]);
    expect(added).toEqual([
      expect.objectContaining({
        type: AggregationMetricType.FIRST,
        field: 'price',
        orderBy: 'placedAt',
        filter,
      }),
      expect.objectContaining({
        type: AggregationMetricType.NUMERIC,
        function: AggregationFunction.MAX,
        filter,
      }),
      expect.objectContaining({
        type: AggregationMetricType.NUMERIC,
        function: AggregationFunction.MIN,
        filter,
      }),
    ]);
    expect(added?.map(metric => metric.alias)).toEqual([
      expect.stringMatching(/^price_open/),
      expect.stringMatching(/^price_high/),
      expect.stringMatching(/^price_low/),
    ]);
    expect(ohlcMetrics(high, [])?.map(metric => metric.type)).toEqual([
      AggregationMetricType.FIRST,
      AggregationMetricType.NUMERIC,
      AggregationMetricType.LAST,
    ]);
    expect(
      ohlcMetrics({ type: AggregationMetricType.COUNT, alias: 'n' }, []),
    ).toBeUndefined();
    expect(
      ohlcMetrics(
        {
          type: AggregationMetricType.NUMERIC,
          alias: 'total',
          function: AggregationFunction.SUM,
          expression: { type: AggregationExpressionType.FIELD, field: 'price' },
        },
        [],
      ),
    ).toBeUndefined();
  });
});

describe('the candlestick family', () => {
  it('fits one date dimension holding a field’s four numbers', () => {
    const fits = fitCharts({ groups: [DAY], metrics: OHLC, rows: [] });
    expect(fits.candlestick).toMatchObject({ available: true });
    expect(
      fitCharts({
        groups: [
          { type: AggregationGroupType.TERMS, field: 'qty', alias: 'q' },
        ],
        metrics: OHLC,
        rows: [],
      }).candlestick,
    ).toMatchObject({ available: false, reason: 'chart.fit.needs-date' });
    expect(
      fitCharts({ groups: [DAY], metrics: [open, high], rows: [] }).candlestick,
    ).toMatchObject({ available: false, reason: 'chart.fit.needs-ohlc' });
    expect(
      fitCharts({ groups: [], metrics: OHLC, rows: [] }).candlestick,
    ).toMatchObject({ available: false, reason: 'chart.fit.needs-dimension' });
  });

  it('fills its slots from the set the metrics hold', () => {
    expect(
      fitChartSlots({ type: 'candlestick' }, [DAY], OHLC).candlestick,
    ).toEqual({
      x: 'day',
      open: 'open',
      high: 'high',
      low: 'low',
      close: 'close',
    });
    // A chosen valid candle stays even when another open/close pair of the
    // same field appears earlier in the metrics, and updates `x` if the group
    // changes; removing or marking a slot as a moment replaces it.
    const openOther: AnalysisMetric = {
      type: AggregationMetricType.FIRST,
      alias: 'open_placed',
      field: 'price',
      orderBy: 'placedAt',
    };
    const closeOther: AnalysisMetric = {
      type: AggregationMetricType.LAST,
      alias: 'close_placed',
      field: 'price',
      orderBy: 'placedAt',
    };
    const chosenCandle = {
      x: 'day',
      open: 'open',
      high: 'high',
      low: 'low',
      close: 'close',
    };
    expect(
      fitChartSlots(
        { type: 'candlestick', candlestick: chosenCandle },
        [DAY],
        [openOther, closeOther, ...OHLC],
      ).candlestick,
    ).toEqual(chosenCandle);
    expect(
      fitChartSlots(
        { type: 'candlestick', candlestick: chosenCandle },
        [{ ...DAY, alias: 'week' }],
        [openOther, closeOther, ...OHLC],
      ).candlestick,
    ).toEqual({ ...chosenCandle, x: 'week' });
    expect(
      fitChartSlots(
        { type: 'candlestick', candlestick: chosenCandle },
        [DAY],
        [openOther, closeOther, ...OHLC],
        new Set(['close']),
      ).candlestick,
    ).toEqual({
      x: 'day',
      open: 'open_placed',
      high: 'high',
      low: 'low',
      close: 'close_placed',
    });
  });

  it('refuses a non-date axis and four numbers that are no set', () => {
    // Unfit for its shape, the chart is drawn as the table (D20) and says so.
    expect(
      validateAnalysis(
        definition(),
        candleConfig({
          groups: [
            { type: AggregationGroupType.TERMS, field: 'qty', alias: 'day' },
          ],
        }),
        builtinFieldKindRegistry,
      ),
    ).toEqual([
      expect.objectContaining({
        code: 'chart.as-table',
        params: expect.objectContaining({ reason: 'chart.fit.needs-date' }),
      }),
    ]);
    // The result holds a candle, but the spec draws another field's
    // highest in it: four numbers that are no set.
    expect(
      check({
        metrics: [
          ...OHLC,
          {
            type: AggregationMetricType.NUMERIC,
            alias: 'most',
            function: AggregationFunction.SUM,
            expression: { type: AggregationExpressionType.FIELD, field: 'qty' },
          },
        ],
        chart: {
          type: 'candlestick',
          candlestick: {
            x: 'day',
            open: 'open',
            high: 'most',
            low: 'low',
            close: 'close',
          },
        },
      }),
    ).toContain('chart.candlestick.not-ohlc');
  });

  it('shapes a candle per period, earliest first, and counts the incomplete', () => {
    const data = shapeChart(candleConfig(), [
      { day: Date.UTC(2026, 8, 3), open: 10, high: 12, low: 9, close: 11 },
      { day: Date.UTC(2026, 8, 1), open: 10, high: 10, low: 8, close: 8 },
      { day: Date.UTC(2026, 8, 2), open: 9, high: 9, low: 9, close: 9 },
      {
        day: Date.UTC(2026, 8, 4),
        open: null,
        high: null,
        low: null,
        close: null,
      },
    ]);
    expect(data).toMatchObject({ type: 'candlestick', omitted: 1 });
    if (data?.type !== 'candlestick') return;
    expect(data.candles.map(candle => candle.direction)).toEqual([
      'fall',
      'flat',
      'rise',
    ]);
    expect(data.candles[2]).toMatchObject({
      open: 10,
      high: 12,
      low: 9,
      close: 11,
    });
  });
});
