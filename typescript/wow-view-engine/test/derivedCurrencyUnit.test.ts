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

import {
  AggregationDateUnit,
  AggregationExpressionOperator,
  AggregationExpressionType,
  AggregationFunction,
  AggregationGroupType,
  AggregationMetricType,
  DerivedExpressionType,
} from '@ahoo-wang/wow-client/dsl';
import { describe, expect, it } from 'vitest';
import {
  builtinFieldKindRegistry,
  validateAnalysis,
  type AnalysisDerivedExpression,
  type AnalysisGroup,
  type AnalysisMetric,
  type CartesianData,
  type DataViewDefinition,
  type MetricCardData,
  type RecordData,
} from '../src/index.js';
import {
  amountCurrency,
  currenciesAcross,
  isMoneyExpression,
  metricCurrencyReading,
} from '../src/analysis/currency.js';
import { derivedOperandFormat } from '../src/analysis/metricFormat.js';
import { projectAnalysis } from '../src/analysis/project.js';
import { shareRefusals } from '../src/analysis/shareCurrency.js';
import { analysisConfig, ordersDefinition } from './fixtures.js';

const D1 = '2026-01-01T00:00:00Z';
const D2 = '2026-01-02T00:00:00Z';
const CONTEXT = { now: new Date('2026-02-01T00:00:00Z'), timeZone: 'UTC' };

const DAY: AnalysisGroup = {
  type: AggregationGroupType.DATE_HISTOGRAM,
  field: 'createdAt',
  alias: 'day',
  unit: AggregationDateUnit.DAY,
};
const SHOP: AnalysisGroup = {
  type: AggregationGroupType.TERMS,
  field: 'shop',
  alias: 'shop',
};

const TOTAL: AnalysisMetric = {
  type: AggregationMetricType.NUMERIC,
  alias: 'total',
  function: AggregationFunction.SUM,
  expression: { type: AggregationExpressionType.FIELD, field: 'amount' },
};
const REFUND: AnalysisMetric = {
  type: AggregationMetricType.NUMERIC,
  alias: 'refund',
  function: AggregationFunction.SUM,
  expression: { type: AggregationExpressionType.FIELD, field: 'refunded' },
};
const ORDERS: AnalysisMetric = {
  type: AggregationMetricType.COUNT,
  alias: 'orders',
};

const ref = (metric: string): AnalysisDerivedExpression => ({
  type: DerivedExpressionType.METRIC_REF,
  metric,
});
const num = (value: number): AnalysisDerivedExpression => ({
  type: DerivedExpressionType.CONSTANT,
  value,
});
const bin = (
  operator: AggregationExpressionOperator,
  left: AnalysisDerivedExpression,
  right: AnalysisDerivedExpression,
): AnalysisDerivedExpression => ({
  type: DerivedExpressionType.BINARY,
  operator,
  left,
  right,
});

const derived = (
  alias: string,
  expression: AnalysisDerivedExpression,
  format?: { style: 'currency' | 'percent' | 'number'; currency?: string },
): AnalysisMetric => ({
  type: AggregationMetricType.DERIVED,
  alias,
  expression,
  ...(format ? { format } : {}),
});

const RATE = derived(
  'rate',
  bin(AggregationExpressionOperator.DIVIDE, ref('refund'), ref('total')),
);
const MARGIN = derived(
  'margin',
  bin(
    AggregationExpressionOperator.DIVIDE,
    bin(AggregationExpressionOperator.SUBTRACT, ref('total'), ref('refund')),
    ref('total'),
  ),
);
const RATE_PCT = derived(
  'ratePct',
  bin(AggregationExpressionOperator.MULTIPLY, ref('rate'), num(100)),
);
const NET = derived(
  'net',
  bin(AggregationExpressionOperator.SUBTRACT, ref('total'), ref('refund')),
);
const TAX = derived(
  'tax',
  bin(AggregationExpressionOperator.MULTIPLY, ref('total'), num(0.1)),
);
const SCALED_LEFT = derived(
  'scaledLeft',
  bin(AggregationExpressionOperator.MULTIPLY, num(0.1), ref('total')),
);
const AOV = derived(
  'aov',
  bin(AggregationExpressionOperator.DIVIDE, ref('total'), ref('orders')),
  { style: 'currency' },
);
const PRODUCT = derived(
  'product',
  bin(AggregationExpressionOperator.MULTIPLY, ref('total'), ref('refund')),
);
const INVERSE = derived(
  'inverse',
  bin(AggregationExpressionOperator.DIVIDE, num(1), ref('total')),
);
const MIXED_ADD = derived(
  'mixedAdd',
  bin(AggregationExpressionOperator.ADD, ref('total'), ref('orders')),
);

function rowMoneyDefinition(): DataViewDefinition {
  const moneyField = (name: string, label: string) => ({
    name,
    label,
    kind: 'number' as const,
    summary: [AggregationFunction.SUM],
    numeric: { type: 'money' as const, scale: 2, currencyField: 'currency' },
  });
  return ordersDefinition({
    fields: [
      { name: 'id', label: 'Order', kind: 'string', sortable: true },
      { name: 'currency', label: 'Currency', kind: 'string' },
      { name: 'shop', label: 'Shop', kind: 'string' },
      moneyField('amount', 'Amount'),
      moneyField('refunded', 'Refunded'),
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
        { field: 'amount', groups: [], functions: [AggregationFunction.SUM] },
        { field: 'refunded', groups: [], functions: [AggregationFunction.SUM] },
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

function fixedMoneyDefinition(): DataViewDefinition {
  const usdField = (name: string, label: string) => ({
    name,
    label,
    kind: 'number' as const,
    summary: [AggregationFunction.SUM],
    numeric: { type: 'money' as const, scale: 2, currency: 'USD' },
  });
  return ordersDefinition({
    fields: [
      { name: 'id', label: 'Order', kind: 'string', sortable: true },
      usdField('amount', 'Amount'),
      usdField('refunded', 'Refunded'),
      { name: 'createdAt', label: 'Created', kind: 'datetime' },
    ],
    analysis: {
      count: true,
      fields: [
        { field: 'amount', groups: [], functions: [AggregationFunction.SUM] },
        { field: 'refunded', groups: [], functions: [AggregationFunction.SUM] },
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

function moneyRow(
  keys: RecordData,
  currency: string,
  total: number,
  refund: number,
  extra: RecordData = {},
): RecordData {
  return {
    ...keys,
    total,
    total__currencies: 1,
    total__currency: currency,
    refund,
    refund__currencies: 1,
    refund__currency: currency,
    orders: 2,
    rate: refund / total,
    margin: (total - refund) / total,
    ratePct: (refund / total) * 100,
    net: total - refund,
    tax: total * 0.1,
    scaledLeft: total * 0.1,
    aov: total / 2,
    product: total * refund,
    inverse: 1 / total,
    mixedAdd: total + 2,
    ...extra,
  };
}

describe('derived metric currency unit follows its expression (D532 ③, #8024)', () => {
  const USD_DAY = moneyRow({ day: Date.parse(D1) }, 'USD', 10, 1);
  const JPY_DAY = moneyRow({ day: Date.parse(D2) }, 'JPY', 1000, 100);
  const ALL_METRICS: [AnalysisMetric, ...AnalysisMetric[]] = [
    TOTAL,
    REFUND,
    ORDERS,
    RATE,
    MARGIN,
    RATE_PCT,
    NET,
    TAX,
    SCALED_LEFT,
    AOV,
    PRODUCT,
    INVERSE,
    MIXED_ADD,
  ];
  const CONFIG = analysisConfig({ groups: [DAY], metrics: ALL_METRICS });

  it('reads a ratio of two amounts in one currency (and expressions of it) as a pure number across rows', () => {
    for (const pureAlias of ['rate', 'margin', 'ratePct']) {
      expect(currenciesAcross(pureAlias, CONFIG, [USD_DAY, JPY_DAY])).toBe(
        false,
      );
      expect(amountCurrency(pureAlias, CONFIG, USD_DAY)).toBeUndefined();
      expect(amountCurrency(pureAlias, CONFIG, JPY_DAY)).toBeUndefined();
    }

    // Average reference line and moving average over `rate` draw across USD and JPY days.
    const lineConfig = analysisConfig({
      groups: [DAY],
      metrics: [TOTAL, REFUND, RATE],
      layout: 'chart',
      chart: {
        type: 'line',
        cartesian: {
          x: 'day',
          series: [{ metric: 'rate' }],
          referenceLines: [
            { axis: 'left', statistic: 'average', metric: 'rate' },
          ],
          derived: [{ kind: 'moving-average', metric: 'rate', window: 2 }],
        },
      },
    });
    const projected = projectAnalysis(
      rowMoneyDefinition(),
      lineConfig,
      [USD_DAY, JPY_DAY],
      { context: CONTEXT },
    );
    const chart = projected.chart as CartesianData;
    expect(chart.gaps).toBeUndefined();
    expect(chart.references).toHaveLength(1);
    expect(chart.references?.[0]?.value).toBeCloseTo(0.1);
    expect(chart.derived).toHaveLength(1);

    // Metric card comparing JPY day against USD day on `rate` computes the delta.
    const cardConfig = analysisConfig({
      groups: [DAY],
      metrics: [TOTAL, REFUND, RATE],
      layout: 'chart',
      chart: {
        type: 'metric',
        metric: {
          metric: 'rate',
          trend: { x: 'day', headline: 'last' },
        },
      },
    });
    const cardProjection = projectAnalysis(
      rowMoneyDefinition(),
      cardConfig,
      [USD_DAY, JPY_DAY],
      { context: CONTEXT },
    );
    const card = cardProjection.chart as MetricCardData;
    expect(card.value).toBeCloseTo(0.1);
    expect(card.period?.change?.delta).toBeCloseTo(0);
    expect(card.period?.change?.ratio).toBeCloseTo(0);
  });

  it('does not stamp a currency on a ratio column even when all rows share one currency', () => {
    const rateAsCurrency = derived(
      'rate',
      bin(AggregationExpressionOperator.DIVIDE, ref('refund'), ref('total')),
      { style: 'currency' },
    );
    const config = analysisConfig({
      groups: [DAY],
      metrics: [TOTAL, REFUND, ORDERS, rateAsCurrency, AOV],
      layout: 'table',
    });
    const projected = projectAnalysis(rowMoneyDefinition(), config, [USD_DAY], {
      context: CONTEXT,
    });
    const rateColumn = projected.columns.find(col => col.alias === 'rate');
    const aovColumn = projected.columns.find(col => col.alias === 'aov');
    expect(rateColumn?.numberFormat?.currency).toBeUndefined();
    expect(aovColumn?.numberFormat?.currency).toBe('USD');

    // Admission also rejects an inherited currency format on a pure ratio.
    const codes = validateAnalysis(
      rowMoneyDefinition(),
      config,
      builtinFieldKindRegistry,
    ).map(found => found.code);
    expect(codes).toContain('analysis.derived.currency-unknown');

    const fixedCodes = validateAnalysis(
      fixedMoneyDefinition(),
      config,
      builtinFieldKindRegistry,
    ).map(found => found.code);
    expect(fixedCodes).toContain('analysis.derived.currency-unknown');
  });

  it('still withholds a ratio on a single row whose operands mix currencies', () => {
    const mixedRow: RecordData = {
      day: Date.parse(D1),
      total: 100,
      total__currencies: 1,
      total__currency: 'USD',
      refund: 200,
      refund__currencies: 1,
      refund__currency: 'JPY',
      rate: 2,
    };
    const byAlias = new Map([TOTAL, REFUND, RATE].map(m => [m.alias, m]));
    expect(metricCurrencyReading(RATE, byAlias, mixedRow)).toEqual({
      type: 'mixed',
      count: 2,
    });

    const config = analysisConfig({
      groups: [DAY],
      metrics: [TOTAL, REFUND, RATE],
      layout: 'table',
    });
    const projected = projectAnalysis(
      rowMoneyDefinition(),
      config,
      [mixedRow],
      { context: CONTEXT },
    );
    expect(projected.rows[0]?.rate).toBeNull();
  });

  it('keeps amounts added/subtracted, scaled by pure numbers, and unknown units as money', () => {
    for (const moneyAlias of [
      'net',
      'tax',
      'scaledLeft',
      'aov',
      'product',
      'inverse',
      'mixedAdd',
    ]) {
      expect(currenciesAcross(moneyAlias, CONFIG, [USD_DAY, JPY_DAY])).toBe(
        true,
      );
      expect(amountCurrency(moneyAlias, CONFIG, USD_DAY)).toBe('USD');
      expect(amountCurrency(moneyAlias, CONFIG, JPY_DAY)).toBe('JPY');
    }

    // Average reference line over `net` across USD and JPY days stays withheld.
    const netConfig = analysisConfig({
      groups: [DAY],
      metrics: [TOTAL, REFUND, NET],
      layout: 'chart',
      chart: {
        type: 'line',
        cartesian: {
          x: 'day',
          series: [{ metric: 'net' }],
          referenceLines: [
            { axis: 'left', statistic: 'average', metric: 'net' },
          ],
        },
      },
    });
    const projected = projectAnalysis(
      rowMoneyDefinition(),
      netConfig,
      [USD_DAY, JPY_DAY],
      { context: CONTEXT },
    );
    const chart = projected.chart as CartesianData;
    expect(chart.references).toBeUndefined();
    expect(chart.gaps?.some(gap => gap.gap === 'not-additive')).toBe(true);
  });

  it('handles unknown/missing operands, constants, and cycles safely', () => {
    const pureConst = derived(
      'half',
      bin(AggregationExpressionOperator.DIVIDE, num(5), num(2)),
    );
    const missingOperand = derived('broken', ref('missing'));
    const cycleA: AnalysisMetric = derived('cycleA', ref('cycleB'));
    const cycleB: AnalysisMetric = derived('cycleB', ref('cycleA'));
    const byAlias = new Map(
      [
        TOTAL,
        REFUND,
        ORDERS,
        RATE,
        pureConst,
        missingOperand,
        cycleA,
        cycleB,
      ].map(m => [m.alias, m]),
    );
    const money = new Set(['total', 'refund']);
    expect(isMoneyExpression(pureConst, byAlias, money)).toBe(false);
    expect(isMoneyExpression(missingOperand, byAlias, money)).toBe(false);
    expect(isMoneyExpression(cycleA, byAlias, money)).toBe(false);
    expect(isMoneyExpression(RATE, byAlias, money)).toBe(false);
    expect(isMoneyExpression(NET, byAlias, money)).toBe(true);
    expect(metricCurrencyReading(pureConst, byAlias, USD_DAY)).toBeUndefined();
    expect(
      metricCurrencyReading(missingOperand, byAlias, USD_DAY),
    ).toBeUndefined();
    expect(metricCurrencyReading(cycleA, byAlias, USD_DAY)).toBeUndefined();
    expect(currenciesAcross('unknownMetric', CONFIG, [USD_DAY])).toBe(false);
    // Unread refund beside USD total stays unknown (not pure, not USD).
    const unreadRefund = {
      ...USD_DAY,
      refund__currencies: 0,
      refund__currency: null,
    };
    expect(metricCurrencyReading(RATE, byAlias, unreadRefund)).toBeUndefined();
  });

  it('computes fixed-currency derivedOperandFormat with the same expression algebra', () => {
    const formats = new Map([
      ['total', { style: 'currency' as const, currency: 'USD' }],
      ['refund', { style: 'currency' as const, currency: 'USD' }],
      ['fee', { style: 'currency' as const, currency: 'JPY' }],
      ['orders', { maximumFractionDigits: 0 }],
    ]);
    const of = (alias: string) => formats.get(alias);
    expect(
      derivedOperandFormat(
        bin(AggregationExpressionOperator.DIVIDE, ref('refund'), ref('total')),
        of,
      ),
    ).toBeUndefined();
    expect(
      derivedOperandFormat(
        bin(AggregationExpressionOperator.DIVIDE, ref('total'), ref('orders')),
        of,
      ),
    ).toEqual({ style: 'currency', currency: 'USD' });
    expect(
      derivedOperandFormat(
        bin(
          AggregationExpressionOperator.SUBTRACT,
          ref('total'),
          ref('refund'),
        ),
        of,
      ),
    ).toEqual({ style: 'currency', currency: 'USD' });
    expect(
      derivedOperandFormat(
        bin(AggregationExpressionOperator.MULTIPLY, num(2), ref('total')),
        of,
      ),
    ).toEqual({ style: 'currency', currency: 'USD' });
    expect(
      derivedOperandFormat(
        bin(
          AggregationExpressionOperator.DIVIDE,
          bin(AggregationExpressionOperator.SUBTRACT, ref('total'), ref('fee')),
          ref('orders'),
        ),
        of,
      ),
    ).toBeUndefined();
  });

  it('refuses stacking a derived amount across currencies while allowing a stacked ratio (D532 ③)', () => {
    const usdShop = moneyRow({ day: Date.parse(D1), shop: 'A' }, 'USD', 10, 1);
    const jpyShop = moneyRow(
      { day: Date.parse(D1), shop: 'B' },
      'JPY',
      1000,
      100,
    );
    const stackedConfig = (metric: string, extra: AnalysisMetric) =>
      analysisConfig({
        groups: [DAY, SHOP],
        metrics: [TOTAL, REFUND, ORDERS, extra],
        layout: 'chart',
        chart: {
          type: 'bar',
          cartesian: {
            x: 'day',
            splitBy: 'shop',
            series: [{ metric, stack: 'all' }],
          },
        },
      });

    // Stacking `net = total - refund` across USD and JPY shops at the same day is refused.
    const netStacked = stackedConfig('net', NET);
    expect(
      shareRefusals(netStacked, [usdShop, jpyShop]).map(one => one.code),
    ).toEqual(['chart.cartesian.percent-not-additive']);
    expect(
      projectAnalysis(rowMoneyDefinition(), netStacked, [usdShop, jpyShop], {
        context: CONTEXT,
      }).chart,
    ).toBeUndefined();

    // Stacking `aov = total ÷ orders` across USD and JPY shops at the same day is refused.
    const aovStacked = stackedConfig('aov', AOV);
    expect(
      shareRefusals(aovStacked, [usdShop, jpyShop]).map(one => one.code),
    ).toEqual(['chart.cartesian.percent-not-additive']);

    // Stacking `net` when each day is in one currency draws cleanly.
    const day2Jpy = moneyRow(
      { day: Date.parse(D2), shop: 'B' },
      'JPY',
      1000,
      100,
    );
    expect(shareRefusals(netStacked, [usdShop, day2Jpy])).toEqual([]);

    // Stacking `rate = refund ÷ total` across USD and JPY shops on the same day draws cleanly.
    const rateStacked = stackedConfig('rate', RATE);
    expect(shareRefusals(rateStacked, [usdShop, jpyShop])).toEqual([]);
    expect(
      projectAnalysis(rowMoneyDefinition(), rateStacked, [usdShop, jpyShop], {
        context: CONTEXT,
      }).chart?.type,
    ).toBe('cartesian');
  });
});
