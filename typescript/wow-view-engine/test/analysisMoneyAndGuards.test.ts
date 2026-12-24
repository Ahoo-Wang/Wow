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
 * Regression suite for analysis kernel fixes (#9910):
 * 1. Variance of money prints as a plain number (squared units), not currency.
 * 2. Currency companions stay within Wow's `MAX_METRICS` (even without
 *    `capability.limits.maxMetrics`) and within `maxQueryFilterNodes`.
 * 3. Hidden currency companion aliases (`*__currency`, `*__currencies`,
 *    `*__currencyMissing`) are reserved.
 * 4. A metric's condition refuses a field whose capability entry narrowing
 *    removed while still admitting valid filterable scalar fields that were
 *    never in `analysis.fields`.
 */

import {
  AGGREGATION_LIMITS,
  AggregationFunction,
  AggregationGroupType,
  AggregationMetricType,
  AggregationExpressionType,
  FilterOperator,
  SortDirection,
} from '@ahoo-wang/wow-client/dsl';
import { describe, expect, it } from 'vitest';
import {
  builtinFieldKindRegistry,
  compileAnalysis,
  projectAnalysis,
  validateAnalysis,
  type AnalysisMetric,
  type AnalysisViewConfig,
  type DataViewDefinition,
} from '../src/index.js';
import { narrowDefinition } from '../src/capabilities/index.js';
import { aggregationWeight } from '../src/filter/queryWeight.js';
import {
  currencyCompanions,
  currencyIssues,
} from '../src/analysis/currency.js';
import { metricFormat } from '../src/analysis/metricFormat.js';
import { analysisCellText } from '../src/ui/analysis/tableColumns.js';
import { defaultMessages } from '../src/ui/kit/messages.js';
import { formattersFor } from './fixtures/columns.js';
import {
  analysisContext,
  analysisDefinition,
  analysisKernelConfig,
} from './fixtures/analysis.js';
import { describedField, ordersDescriptor } from './fixtures/descriptor.js';

const en = formattersFor(defaultMessages);
const EN = { locale: 'en-US', timeZone: 'UTC' };

function rowMoneyDefinition(maxMetrics?: number): DataViewDefinition {
  const base = analysisDefinition();
  return {
    ...base,
    fields: [
      { name: 'warehouse', label: 'Warehouse', kind: 'string' },
      { name: 'currency', label: 'Currency', kind: 'string' },
      {
        name: 'amount',
        label: 'Amount',
        kind: 'number',
        numeric: { type: 'money', currencyField: 'currency', scale: 2 },
      },
    ],
    analysis: {
      count: true,
      fields: [
        {
          field: 'warehouse',
          groups: [AggregationGroupType.TERMS],
          functions: [],
        },
        {
          field: 'currency',
          groups: [AggregationGroupType.TERMS],
          functions: [],
          any: true,
          distinctCount: true,
        },
        {
          field: 'amount',
          groups: [],
          functions: [
            AggregationFunction.SUM,
            AggregationFunction.AVG,
            AggregationFunction.STDDEV,
            AggregationFunction.VARIANCE,
          ],
        },
      ],
      ...(maxMetrics === undefined ? {} : { limits: { maxMetrics } }),
    },
  };
}

function amountMetric(
  alias: string,
  fn: AggregationFunction,
  filter?: AnalysisViewConfig['filter'],
): AnalysisMetric {
  return {
    type: AggregationMetricType.NUMERIC,
    alias,
    function: fn,
    expression: { type: AggregationExpressionType.FIELD, field: 'amount' },
    ...(filter ? { filter } : {}),
  };
}

describe('analysis money, companion budgets, reserved aliases and metric filter guard (#9910)', () => {
  it('prints variance of fixed-currency and row-currency money as a plain number, still rejecting mixed currencies', () => {
    const fixedMoney = {
      numberFormat: { style: 'currency' as const, currency: 'CNY' },
    };
    const twoDecimals = {
      minimumFractionDigits: 2,
      maximumFractionDigits: 2,
    };
    expect(
      metricFormat(amountMetric('v', AggregationFunction.VARIANCE), fixedMoney),
    ).toEqual(twoDecimals);
    expect(
      metricFormat(amountMetric('sd', AggregationFunction.STDDEV), fixedMoney),
    ).toEqual({ ...fixedMoney.numberFormat, ...twoDecimals });

    const def = rowMoneyDefinition();
    const config = analysisKernelConfig({
      groups: [
        {
          alias: 'warehouse',
          field: 'warehouse',
          type: AggregationGroupType.TERMS,
        },
      ],
      metrics: [amountMetric('v', AggregationFunction.VARIANCE)],
      sort: [],
      layout: 'table',
    });
    const view = projectAnalysis(def, config, [
      { warehouse: 'A', v: 25, v__currencies: 1, v__currency: 'USD' },
      { warehouse: 'B', v: 99, v__currencies: 2, v__currency: 'JPY' },
    ]);
    const col = view.columns.find(column => column.alias === 'v')!;
    expect(col.numberFormat).toEqual(twoDecimals);
    expect(col.numeric).toBeUndefined();
    expect(analysisCellText(view.rows[0].v, col, en, EN, view.rows[0])).toBe(
      '25.00',
    );
    expect(view.rows[1].v).toBeNull();
    expect(analysisCellText(null, col, en, EN, view.rows[1])).toBe(
      'Mixed currencies',
    );
  });

  it('caps currency companions at Wow MAX_METRICS when capability.limits.maxMetrics is absent', () => {
    const def = rowMoneyDefinition();
    const metrics: AnalysisMetric[] = [
      ...Array.from({ length: AGGREGATION_LIMITS.MAX_METRICS - 2 }, (_, i) => ({
        type: AggregationMetricType.COUNT,
        alias: `c${i}`,
      })),
      amountMetric('total', AggregationFunction.SUM),
    ];
    const config = analysisKernelConfig({
      groups: [],
      metrics: metrics as AnalysisViewConfig['metrics'],
      sort: [],
      layout: 'table',
    });
    // 63 metrics leave only 1 slot before MAX_METRICS (64), not enough for 3 companions.
    expect(currencyCompanions(def, config)).toEqual({
      companions: [],
      unchecked: ['total'],
    });
    const query = compileAnalysis(def, config, {
      kinds: builtinFieldKindRegistry,
      context: analysisContext,
    });
    expect(query.metrics.length).toBeLessThanOrEqual(
      AGGREGATION_LIMITS.MAX_METRICS,
    );

    // With a per-group top-N rank metric consuming 1 hidden slot, 60 metrics
    // leave 3 slots (fits 1 companion), while 61 metrics leave only 2 slots.
    const topBase: AnalysisMetric[] = Array.from(
      { length: AGGREGATION_LIMITS.MAX_METRICS - 4 },
      (_, i) => ({
        type: AggregationMetricType.COUNT,
        alias: `t${i}`,
      }),
    );
    const withTop = analysisKernelConfig({
      groups: [
        {
          alias: 'warehouse',
          field: 'warehouse',
          type: AggregationGroupType.TERMS,
        },
      ],
      metrics: [
        ...topBase,
        amountMetric('total', AggregationFunction.SUM),
      ] as unknown as AnalysisViewConfig['metrics'],
      top: {
        metric: 'total',
        within: 'warehouse',
        count: 5,
        direction: SortDirection.DESC,
      },
      sort: [],
      layout: 'table',
    });
    expect(currencyCompanions(def, withTop)).toEqual({
      companions: [],
      unchecked: ['total'],
    });
  });

  it('skips currency companions that would push a query past maxQueryFilterNodes and flags them unchecked', () => {
    const def = rowMoneyDefinition();
    // Eleven conditioned money sums: each filter has 3 nodes (1 AND + 2 EQ
    // leaves -> 4 nodes in weight). 11 * 4 + 1 (root filter) = 45 own nodes;
    // asking all 11 * 3 companions would push total nodes past 128.
    const filter = (i: number): AnalysisViewConfig['filter'] => ({
      op: 'and',
      children: [
        { field: 'warehouse', operator: FilterOperator.EQ, value: `W${i}` },
        { field: 'currency', operator: FilterOperator.EQ, value: 'USD' },
      ],
    });
    const metrics = Array.from({ length: 11 }, (_, i) =>
      amountMetric(`s${i}`, AggregationFunction.SUM, filter(i)),
    ) as unknown as AnalysisViewConfig['metrics'];
    const config = analysisKernelConfig({
      groups: [
        {
          alias: 'warehouse',
          field: 'warehouse',
          type: AggregationGroupType.TERMS,
        },
      ],
      metrics,
      sort: [],
      layout: 'table',
    });

    const query = compileAnalysis(def, config, {
      kinds: builtinFieldKindRegistry,
      context: analysisContext,
      limits: { maxQueryFilterNodes: 128 },
    });
    expect(aggregationWeight(query).nodes).toBeLessThanOrEqual(128);
    // At least one metric's companions were omitted to stay under 128 nodes.
    const compiledAliases = new Set(query.metrics.map(metric => metric.alias));
    const skipped = metrics
      .map(metric => metric.alias)
      .filter(alias => !compiledAliases.has(`${alias}__currencies`));
    expect(skipped.length).toBeGreaterThan(0);

    // Rows answering the compiled query lack companions for the skipped
    // metric(s), so currencyIssues flags them as unchecked.
    const row: Record<string, unknown> = { warehouse: 'W0' };
    for (const metric of metrics) {
      row[metric.alias] = 10;
      if (compiledAliases.has(`${metric.alias}__currencies`)) {
        row[`${metric.alias}__currencies`] = 1;
        row[`${metric.alias}__currency`] = 'USD';
        row[`${metric.alias}__currencyMissing`] = 0;
      }
    }
    const issues = currencyIssues(def, config, [row]);
    expect(
      issues
        .filter(found => found.code === 'analysis.metric.currency-unchecked')
        .map(found => found.params?.metric),
    ).toEqual(skipped);
  });

  it('reserves hidden currency companion alias suffixes', () => {
    const def = analysisDefinition();
    for (const alias of [
      'sales__currency',
      'sales__currencies',
      'sales__currencyMissing',
      '__currencies',
    ]) {
      const issues = validateAnalysis(
        def,
        analysisKernelConfig({
          groups: [],
          metrics: [{ type: AggregationMetricType.COUNT, alias }],
          sort: [],
          layout: 'table',
        }),
        builtinFieldKindRegistry,
      );
      expect(issues.map(found => found.code)).toContain(
        'analysis.alias.reserved',
      );
    }
    const groupIssues = validateAnalysis(
      def,
      analysisKernelConfig({
        groups: [
          {
            alias: 'warehouse__currency',
            field: 'warehouse',
            type: AggregationGroupType.TERMS,
          },
        ],
        metrics: [{ type: AggregationMetricType.COUNT, alias: 'orders' }],
        sort: [],
        layout: 'table',
      }),
      builtinFieldKindRegistry,
    );
    expect(groupIssues.map(found => found.code)).toContain(
      'analysis.alias.reserved',
    );
  });

  it('refuses a metric condition on a field whose capability entry narrowing removed', () => {
    const narrowed = narrowDefinition(
      analysisDefinition(),
      ordersDescriptor({
        fields: [
          // Warehouse has no aggregate capability on the source: narrowing
          // drops its entry from `analysis.fields` completely while keeping
          // the field in `definition.fields`.
          describedField('warehouse', { aggregate: undefined }),
          describedField('createdAt'),
          describedField('amount'),
        ],
      }),
      builtinFieldKindRegistry,
    );
    expect(
      narrowed.definition.analysis!.fields.some(
        entry => entry.field === 'warehouse',
      ),
    ).toBe(false);

    const issues = validateAnalysis(
      narrowed.definition,
      analysisKernelConfig({
        groups: [],
        metrics: [
          {
            type: AggregationMetricType.COUNT,
            alias: 'orders',
            filter: {
              op: 'and',
              children: [
                {
                  field: 'warehouse',
                  operator: FilterOperator.EQ,
                  value: 'CN',
                },
              ],
            },
          },
        ],
        sort: [],
        layout: 'table',
      }),
      builtinFieldKindRegistry,
    );
    expect(issues.map(found => found.code)).toContain(
      'analysis.metric.filter-field-unsupported',
    );
  });

  it('still admits a valid filterable scalar field not in analysis.fields on a narrowed definition', () => {
    const base = analysisDefinition();
    const withStatus: DataViewDefinition = {
      ...base,
      fields: [
        ...base.fields,
        { name: 'status', label: 'Status', kind: 'string' },
      ],
      narrowing: {
        version: '1',
        findings: [],
        renamed: { warehouse: 'warehouse' },
      },
    };
    const issues = validateAnalysis(
      withStatus,
      analysisKernelConfig({
        groups: [],
        metrics: [
          {
            type: AggregationMetricType.COUNT,
            alias: 'paid',
            filter: {
              op: 'and',
              children: [
                {
                  field: 'status',
                  operator: FilterOperator.EQ,
                  value: 'PAID',
                },
              ],
            },
          },
        ],
        sort: [],
        layout: 'table',
      }),
      builtinFieldKindRegistry,
    );
    expect(issues).toEqual([]);
  });
});
