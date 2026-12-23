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
 * What a validated analysis becomes: the aggregation query Wow executes, the
 * ungrouped totals beside it, and the per-metric filters that decide, record
 * by record, which rows a metric counts.
 */

import {
  AGGREGATION_LIMITS,
  AggregationGroupType,
  AggregationMetricType,
  DerivedExpressionType,
  FilterOperator,
  SortDirection,
  HavingExpressionType,
  ComparisonOperator,
  AggregationDateUnit,
  AggregationFunction,
  AggregationExpressionType,
  AggregationExpressionOperator,
} from '@ahoo-wang/wow-client/dsl';
import { describe, expect, it } from 'vitest';
import {
  builtinFieldKindRegistry,
  compileAnalysis,
  validateAnalysis,
  type AnalysisViewConfig,
  withFieldKinds,
  DEFAULT_RUNTIME_LIMITS,
  type FilterOperatorName,
  type FilterTree,
  type FilterValue,
} from '../src/index.js';
import {
  asksForWhole,
  compileAnalysisTotals,
} from '../src/analysis/compile.js';
import {
  analysisCapability,
  analysisContext as context,
  analysisDefinition as definition,
  analysisKernelConfig as config,
  errorCodes as codes,
} from './fixtures/analysis.js';

describe('compileAnalysis', () => {
  it('asks for its first groups in key order when the view has no sort of its own', () => {
    const unsorted = compileAnalysis(definition(), config({ sort: [] }), {
      kinds: builtinFieldKindRegistry,
      context,
    });
    expect(unsorted.sort).toEqual([
      { field: 'wh', direction: SortDirection.ASC },
    ]);
    const ungrouped = compileAnalysis(
      definition(),
      config({ groups: [], sort: [] }),
      { kinds: builtinFieldKindRegistry, context },
    );
    expect(ungrouped.sort).toBeUndefined();
  });

  it('maps the config onto the aggregation protocol', () => {
    const query = compileAnalysis(
      definition(),
      config({
        filter: {
          op: 'and',
          children: [
            { field: 'warehouse', operator: FilterOperator.EQ, value: 'SH' },
          ],
        },
        having: {
          type: HavingExpressionType.CONDITION,
          metric: 'orders',
          operator: ComparisonOperator.GT,
          value: 10,
        },
      }),
      { kinds: builtinFieldKindRegistry, context },
    );

    expect(query).toMatchObject({
      filter: { op: FilterOperator.EQ, field: 'warehouse' },
      groupBy: [
        {
          type: AggregationGroupType.TERMS,
          field: 'warehouse',
          alias: 'wh',
        },
      ],
      metrics: [{ type: AggregationMetricType.COUNT, alias: 'orders' }],
      sort: [{ field: 'orders', direction: SortDirection.DESC }],
      // One more than the configured 100: the probe row (D20 Ⅷ).
      limit: 101,
      having: { metric: 'orders', value: 10 },
    });
  });

  it('carries a metric-level filter, which is what a funnel needs', () => {
    const query = compileAnalysis(
      definition(),
      config({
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
                  value: 'SH',
                },
              ],
            },
          },
        ],
      }),
      { kinds: builtinFieldKindRegistry, context },
    );
    expect(query.metrics[0]).toMatchObject({
      filter: { op: FilterOperator.EQ, field: 'warehouse' },
    });
  });

  it('maps every metric and group shape', () => {
    const query = compileAnalysis(
      definition(),
      config({
        groups: [
          {
            type: AggregationGroupType.DATE_HISTOGRAM,
            field: 'createdAt',
            alias: 'month',
            unit: AggregationDateUnit.MONTH,
            timeZone: 'UTC',
            dense: true,
          },
          {
            type: AggregationGroupType.HISTOGRAM,
            field: 'amount',
            alias: 'bucket',
            interval: 10,
          },
        ],
        metrics: [
          {
            type: AggregationMetricType.NUMERIC,
            alias: 'total',
            function: AggregationFunction.SUM,
            expression: {
              type: AggregationExpressionType.BINARY,
              operator: AggregationExpressionOperator.MULTIPLY,
              left: { type: AggregationExpressionType.FIELD, field: 'amount' },
              right: { type: AggregationExpressionType.CONSTANT, value: 2 },
            },
          },
          { type: AggregationMetricType.ANY, alias: 'first', field: 'amount' },
          {
            type: AggregationMetricType.DISTINCT_COUNT,
            alias: 'skus',
            expression: {
              type: AggregationExpressionType.FIELD,
              field: 'amount',
            },
          },
          {
            type: AggregationMetricType.PERCENTILE,
            alias: 'p95',
            expression: {
              type: AggregationExpressionType.FIELD,
              field: 'amount',
            },
            percentile: 95,
          },
          {
            type: AggregationMetricType.DERIVED,
            alias: 'ratio',
            expression: {
              type: DerivedExpressionType.BINARY,
              operator: AggregationExpressionOperator.DIVIDE,
              left: { type: DerivedExpressionType.METRIC_REF, metric: 'total' },
              right: { type: DerivedExpressionType.CONSTANT, value: 2 },
            },
          },
        ],
        sort: [],
        layout: 'table',
        table: { columns: [] },
        chart: {
          type: 'heatmap',
          heatmap: { x: 'month', y: 'bucket', value: 'total' },
        },
      }),
      { kinds: builtinFieldKindRegistry, context },
    );

    expect(query.groupBy).toHaveLength(2);
    expect(query.metrics.map(metric => metric.type)).toEqual([
      AggregationMetricType.NUMERIC,
      AggregationMetricType.ANY,
      AggregationMetricType.DISTINCT_COUNT,
      AggregationMetricType.PERCENTILE,
      AggregationMetricType.DERIVED,
      // How many records the sum read, over a histogram the source fills.
      AggregationMetricType.COUNT,
    ]);
  });

  it('runs totals as their own ungrouped query, or not at all', () => {
    expect(
      compileAnalysisTotals(definition(), config(), {
        kinds: builtinFieldKindRegistry,
        context,
      }),
    ).toBeNull();

    const totals = compileAnalysisTotals(
      definition(),
      config({ table: { columns: [], totals: true } }),
      { kinds: builtinFieldKindRegistry, context },
    );
    expect(totals?.groupBy).toBeUndefined();
    expect(totals?.metrics).toHaveLength(1);
  });

  it('asks for the whole under a metric card over a trend read as the whole', () => {
    // Its headline is the whole; the buckets are only the groups that fit
    // the limit. No totals row is drawn, and the whole is still asked.
    const day = {
      type: AggregationGroupType.DATE_HISTOGRAM,
      field: 'createdAt',
      alias: 'day',
      unit: AggregationDateUnit.DAY,
    } as const;
    const card = config({
      groups: [day],
      chart: {
        type: 'metric',
        metric: { metric: 'orders', trend: { x: 'day', headline: 'whole' } },
      },
    });
    expect(asksForWhole(card)).toBe(true);
    // Read as its last period — the default — the headline is a bucket, and
    // the whole is one query nobody would draw.
    const last = config({
      groups: [day],
      chart: {
        type: 'metric',
        metric: { metric: 'orders', trend: { x: 'day' } },
      },
    });
    expect(asksForWhole(last)).toBe(false);
    expect(
      compileAnalysisTotals(definition(), last, {
        kinds: builtinFieldKindRegistry,
        context,
      }),
    ).toBeNull();
    const whole = compileAnalysisTotals(definition(), card, {
      kinds: builtinFieldKindRegistry,
      context,
    });
    expect(whole?.groupBy).toBeUndefined();

    // A card without a trend is ungrouped: its one row is the whole.
    expect(
      asksForWhole(
        config({
          groups: [],
          chart: { type: 'metric', metric: { metric: 'orders' } },
        }),
      ),
    ).toBe(false);
  });

  it('refuses a definition without the analysis capability', () => {
    expect(() =>
      compileAnalysis(definition({ analysis: undefined }), config(), {
        kinds: builtinFieldKindRegistry,
        context,
      }),
    ).toThrow(/no analysis capability/);
  });
});

/**
 * One row more than the reader asked for, so "are there more groups?" is a
 * question the source answers rather than one the projection guesses at
 * (D20 Ⅷ). The probe never passes a ceiling, because a query beyond one is
 * refused rather than answered — and a limit already on the ceiling is
 * therefore the one case that cannot be probed at all.
 */
describe('the probe row', () => {
  const limitOf = (
    overrides: Partial<AnalysisViewConfig>,
    capped?: number,
  ): number =>
    compileAnalysis(
      capped === undefined
        ? definition()
        : definition({
            analysis: { ...analysisCapability, limits: { maxLimit: capped } },
          }),
      config(overrides),
      { kinds: builtinFieldKindRegistry, context },
    ).limit as number;

  it('asks for one row more than the configured limit', () => {
    expect(limitOf({ limit: 25 })).toBe(26);
  });

  it('stops at the capability’s own ceiling', () => {
    expect(limitOf({ limit: 9 }, 20)).toBe(10);
    expect(limitOf({ limit: 19 }, 20)).toBe(20);
  });

  /**
   * On the ceiling there is no row left to ask for, so the query is the one
   * it always was and `projectAnalysis` falls back to "may have been cut
   * short". Asking for 21 here would trade the whole result for the probe.
   */
  it('does not probe a limit that already sits on the ceiling', () => {
    expect(limitOf({ limit: 20 }, 20)).toBe(20);
  });

  it('stops at what the server admits when the capability declares nothing', () => {
    // A Wow server's HTTP guard refuses more than 1,000 rows by default, and
    // the runtime's `maxAnalysisRows` says so (D42): 1,001 would lose the
    // whole result to a 400.
    const rows = DEFAULT_RUNTIME_LIMITS.maxAnalysisRows;
    expect(rows).toBe(1000);
    expect(limitOf({ limit: rows })).toBe(rows);
    expect(limitOf({ limit: rows - 1 })).toBe(rows);
    // A host that raised the server's guard raises the runtime's with it,
    // up to Wow's own ceiling.
    const raised = (limit: number) =>
      compileAnalysis(definition(), config({ limit }), {
        kinds: builtinFieldKindRegistry,
        context,
        limits: { maxAnalysisRows: Number.POSITIVE_INFINITY },
      }).limit;
    expect(raised(rows)).toBe(rows + 1);
    expect(raised(AGGREGATION_LIMITS.MAX_LIMIT)).toBe(
      AGGREGATION_LIMITS.MAX_LIMIT,
    );
  });

  /**
   * An ungrouped aggregation answers its one row whatever the limit says, so
   * there is nothing a ceiling could cut and nothing to probe for.
   */
  it('leaves an analysis with no grouping alone', () => {
    expect(limitOf({ groups: [], sort: [], limit: 1 })).toBe(1);
  });

  /**
   * `validateAnalysis` refuses these, but compilation is exported and a host
   * may reach it with a config nothing admitted. Passing the number through
   * leaves the refusal where it already was, in Wow.
   */
  it.each([
    ['zero', 0],
    ['a fraction', 2.5],
    ['infinity', Number.POSITIVE_INFINITY],
  ] as const)('passes %s through untouched', (_name, limit) => {
    expect(limitOf({ limit })).toBe(limit);
  });

  /** The totals query is ungrouped and carries no limit to probe. */
  it('leaves the totals query without one', () => {
    const totals = compileAnalysisTotals(
      definition(),
      config({ limit: 25, table: { columns: [], totals: true } }),
      { kinds: builtinFieldKindRegistry, context },
    );

    expect(totals).not.toBeNull();
    expect(totals).not.toHaveProperty('limit');
  });
});

/**
 * A metric's own filter reaches `compileAnalysis` either way, and nothing was
 * admitting it: an unknown field went all the way to `compileFilter`, which
 * answers that by throwing. Wow also allows less here than at the root,
 * because a metric filter decides per record whether that record counts, so
 * it has one record's value to work with.
 */
describe('metric filters', () => {
  const wide = () =>
    definition({
      fields: [
        ...definition().fields,
        {
          name: 'items',
          label: 'Items',
          kind: 'array',
          elements: [{ name: 'sku', label: 'SKU', kind: 'string' }],
        },
        {
          name: 'lines',
          label: 'Lines',
          kind: 'elementMatch',
          elements: [{ name: 'status', label: 'Status', kind: 'string' }],
        },
        { name: '@search', label: 'Search', kind: 'search' },
        { name: '@ownerId', label: 'Created by', kind: 'ownerId' },
      ],
    });

  const withFilter = (filter: FilterTree) =>
    validateAnalysis(
      wide(),
      config({
        metrics: [
          { type: AggregationMetricType.COUNT, alias: 'orders', filter },
        ],
      }),
      builtinFieldKindRegistry,
    );

  const leaf = (
    field: string,
    operator: FilterOperatorName,
    value: FilterValue,
  ): FilterTree => ({ op: 'and', children: [{ field, operator, value }] });

  it('admits a filter that names a real field', () => {
    expect(
      codes(withFilter(leaf('warehouse', FilterOperator.EQ, 'WH-1'))),
    ).toEqual([]);
  });

  it('reports a field that does not exist', () => {
    // This used to reach compileFilter, which answers an unknown field by
    // throwing rather than by reporting it.
    expect(codes(withFilter(leaf('ghost', FilterOperator.EQ, 'x')))).toEqual([
      'filter.field.unknown',
    ]);
  });

  it('reports a value the field cannot take', () => {
    expect(
      codes(withFilter(leaf('amount', FilterOperator.EQ, 'not-a-number'))),
    ).toEqual(['filter.value.expected-number']);
  });

  it('paths an issue under the metric that carries the filter', () => {
    const issues = validateAnalysis(
      wide(),
      config({
        metrics: [
          { type: AggregationMetricType.COUNT, alias: 'orders' },
          {
            type: AggregationMetricType.COUNT,
            alias: 'other',
            filter: leaf('ghost', FilterOperator.EQ, 'x'),
          },
        ],
        sort: [],
        chart: {
          type: 'bar',
          cartesian: { x: 'wh', series: [{ metric: 'orders' }] },
        },
      }),
      builtinFieldKindRegistry,
    );

    expect(issues.map(found => found.path)).toContainEqual([
      'metrics',
      1,
      'filter',
      'children',
      0,
    ]);
  });

  it.each([
    ['items', FilterOperator.IN, ['a'] as FilterValue],
    [
      'lines',
      FilterOperator.ELEMENT_MATCH,
      { op: 'and', children: [] } as FilterValue,
    ],
  ])('refuses %s, which holds several values', (field, operator, value) => {
    // No single value to test, so the question is "does some entry match",
    // which is an element question rather than a whole-record one.
    expect(
      codes(withFilter(leaf(field, operator as FilterOperatorName, value))),
    ).toEqual(['analysis.metricFilter.not-scalar']);
  });

  it('refuses a search, which matches text rather than a value', () => {
    expect(
      codes(withFilter(leaf('@search', FilterOperator.SEARCH, 'premium'))),
    ).toEqual(['analysis.metricFilter.not-scalar']);
  });

  it('asks the registry rather than the kind id', () => {
    // `withFieldKinds` lets an app replace a built-in kind, so a replacement
    // that does test one value must be usable here.
    const scalarSearch = withFieldKinds(builtinFieldKindRegistry, [
      { ...builtinFieldKindRegistry.get('search')!, scalar: true },
    ]);

    expect(
      codes(
        validateAnalysis(
          wide(),
          config({
            metrics: [
              {
                type: AggregationMetricType.COUNT,
                alias: 'orders',
                filter: leaf('@search', FilterOperator.SEARCH, 'premium'),
              },
            ],
          }),
          scalarSearch,
        ),
      ),
    ).toEqual([]);
  });

  it('refuses a custom kind that says it tests no single value', () => {
    const custom = withFieldKinds(builtinFieldKindRegistry, [
      { ...builtinFieldKindRegistry.get('string')!, scalar: false },
    ]);

    expect(
      codes(
        validateAnalysis(
          wide(),
          config({
            metrics: [
              {
                type: AggregationMetricType.COUNT,
                alias: 'orders',
                filter: leaf('warehouse', FilterOperator.EQ, 'WH-1'),
              },
            ],
          }),
          custom,
        ),
      ),
    ).toEqual(['analysis.metricFilter.not-scalar']);
  });

  it('honours a caller that widened the tree limits', () => {
    // The root filter and a metric filter must agree on the budget.
    const deep = (depth: number): FilterTree =>
      depth <= 1
        ? {
            op: 'and',
            children: [
              { field: 'warehouse', operator: FilterOperator.EQ, value: 'x' },
            ],
          }
        : { op: 'nor', children: [deep(depth - 1)] };

    const overrides = {
      metrics: [
        {
          type: AggregationMetricType.COUNT,
          alias: 'orders',
          filter: deep(12),
        },
      ] as AnalysisViewConfig['metrics'],
    };

    expect(
      codes(
        validateAnalysis(wide(), config(overrides), builtinFieldKindRegistry),
      ),
    ).toEqual(['filter.tree.too-deep']);
    expect(
      codes(
        validateAnalysis(wide(), config(overrides), builtinFieldKindRegistry, {
          limits: { ...DEFAULT_RUNTIME_LIMITS, maxFilterDepth: 16 },
        }),
      ),
    ).toEqual([]);
  });

  it('admits a metadata filter, unlike an element predicate', () => {
    // An element has no owner, but a metric filter is looking at a whole
    // record and that is exactly what OWNER_ID asks about.
    expect(
      codes(withFilter(leaf('@ownerId', FilterOperator.OWNER_ID, 'u-1'))),
    ).toEqual([]);
  });

  it('refuses a condition with no value', () => {
    // Not the rule the filter panel follows. An empty condition is dropped at
    // compile, so the metric would silently count every record instead of the
    // subset the filter was meant to name.
    expect(codes(withFilter(leaf('warehouse', FilterOperator.EQ, '')))).toEqual(
      ['analysis.metricFilter.incomplete'],
    );
  });

  it.each([
    ['no children at all', { op: 'and', children: [] } as FilterTree],
    [
      'nothing but empty groups',
      {
        op: 'and',
        children: [{ op: 'or', children: [] }],
      } as FilterTree,
    ],
  ])('refuses a filter with %s', (_name, tree) => {
    // It compiles to MATCH_ALL, so the metric covers every record — the same
    // silent widening as an empty condition, through another door.
    expect(codes(withFilter(tree))).toEqual(['analysis.metricFilter.empty']);
  });

  it('paths an empty filter at the filter itself', () => {
    const issues = validateAnalysis(
      wide(),
      config({
        metrics: [
          {
            type: AggregationMetricType.COUNT,
            alias: 'orders',
            filter: { op: 'and', children: [] },
          },
        ],
      }),
      builtinFieldKindRegistry,
    );

    expect(issues.map(found => found.path)).toContainEqual([
      'metrics',
      0,
      'filter',
    ]);
  });

  it('says nothing about a value the operator does not take', () => {
    // IS_NULL carries no value, so there is nothing to fill in.
    expect(
      codes(withFilter(leaf('warehouse', FilterOperator.IS_NULL, null))),
    ).toEqual([]);
  });

  it('reports the kind before the empty value, never both', () => {
    expect(codes(withFilter(leaf('items', FilterOperator.IN, [])))).toEqual([
      'analysis.metricFilter.not-scalar',
    ]);
  });

  it('ignores a stale filter left on a DERIVED metric', () => {
    // `compileMetric` never emits one, so refusing the config would block it
    // over a property that changes nothing.
    const stale = {
      type: AggregationMetricType.DERIVED,
      alias: 'share',
      expression: { type: DerivedExpressionType.METRIC_REF, metric: 'orders' },
      filter: leaf('ghost', FilterOperator.EQ, 'x'),
    } as unknown as AnalysisViewConfig['metrics'][number];

    expect(
      codes(
        validateAnalysis(
          wide(),
          config({
            metrics: [
              { type: AggregationMetricType.COUNT, alias: 'orders' },
              stale,
            ],
          }),
          builtinFieldKindRegistry,
        ),
      ),
    ).toEqual([]);
  });

  it('compiles a DERIVED metric without its stale filter', () => {
    // Validation lets the filter through because it changes nothing, so
    // compilation must not turn around and compile it: the field it names is
    // gone, and `compileFilter` answers that by throwing.
    const stale = {
      type: AggregationMetricType.DERIVED,
      alias: 'share',
      expression: { type: DerivedExpressionType.METRIC_REF, metric: 'orders' },
      filter: leaf('ghost', FilterOperator.EQ, 'x'),
    } as unknown as AnalysisViewConfig['metrics'][number];

    const query = compileAnalysis(
      wide(),
      config({
        metrics: [
          { type: AggregationMetricType.COUNT, alias: 'orders' },
          stale,
        ],
      }),
      { kinds: builtinFieldKindRegistry, context },
    );
    expect(query.metrics[1]).toEqual({
      type: AggregationMetricType.DERIVED,
      alias: 'share',
      expression: { type: DerivedExpressionType.METRIC_REF, metric: 'orders' },
    });
  });

  it('stops at the budget rather than walking the tree again', () => {
    // The budget exists so a tree from a store cannot cost unbounded work; a
    // second walk would spend exactly what it refused.
    const wide_ = (leaves: number): FilterTree => ({
      op: 'and',
      children: Array.from({ length: leaves }, () => ({
        field: 'items',
        operator: FilterOperator.IN as FilterOperatorName,
        value: [] as FilterValue,
      })),
    });

    expect(codes(withFilter(wide_(400)))).toEqual([
      'filter.tree.too-many-nodes',
    ]);
  });
});
