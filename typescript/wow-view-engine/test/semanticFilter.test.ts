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
 * A KPI's own filter as a view holds one (`filterExpressionToTree`, RT-04):
 * said whole, or not at all; and the alias a default view gives what a
 * dataset named (`admittedAlias`, RT-05).
 */
import {
  AggregationExpressionType,
  AggregationFunction,
  AggregationGroupType,
  AggregationMetricType,
  FilterOperator,
  QuerySemanticTypes,
  QueryValueTypes,
  StringComparison,
  filter,
  type FilterExpression,
  type SemanticMetricDescriptor,
} from '@ahoo-wang/wow-client/dsl';
import { describe, expect, it } from 'vitest';
import { aliasIssues, admittedAlias } from '../src/analysis/validateAliases.js';
import {
  builtinFieldKindRegistry,
  compileFilter,
  defineDataset,
  synthesizeDefaultDatasetViews,
  validateFilter,
  withFieldKinds,
  type AnalysisViewConfig,
  type FieldKindRegistry,
  type FilterTree,
} from '../src/index.js';
import { DEFAULT_RUNTIME_LIMITS } from '../src/model/index.js';
import { filterExpressionToTree } from '../src/runtime/define/semanticFilter.js';
import { describedField, ordersDescriptor } from './fixtures/descriptor.js';
import { andTree, filterContext, filterFields } from './fixtures/filter.js';

const fields = filterFields;
const read = (
  expression: unknown,
  kinds: FieldKindRegistry = builtinFieldKindRegistry,
) =>
  filterExpressionToTree(
    expression as FilterExpression | undefined,
    { fields },
    kinds,
  );
const leaf = (field: string, operator: FilterOperator, value: unknown) =>
  ({ field, operator, value }) as FilterTree['children'][number];

describe('a filter a tree says whole', () => {
  it.each<[string, FilterExpression, FilterTree]>([
    [
      'equality',
      filter.eq('id', 'A1'),
      andTree(leaf('id', FilterOperator.EQ, 'A1')),
    ],
    [
      'one of an option’s values, which the kind keeps as a list',
      filter.isIn('status', ['PENDING', 'SHIPPED']),
      andTree(leaf('status', FilterOperator.IN, ['PENDING', 'SHIPPED'])),
    ],
    [
      'a comparison',
      filter.gte('amount', 10),
      andTree(leaf('amount', FilterOperator.GTE, 10)),
    ],
    [
      'a range',
      filter.between('amount', 1, 9),
      andTree(leaf('amount', FilterOperator.BETWEEN, [1, 9])),
    ],
    [
      'being there',
      filter.isNotNull('amount'),
      andTree(leaf('amount', FilterOperator.IS_NOT_NULL, null)),
    ],
    [
      'a match that ignores case, as a view’s do',
      filter.contains('id', 'A', StringComparison.CASE_INSENSITIVE),
      andTree(leaf('id', FilterOperator.CONTAINS, 'A')),
    ],
    [
      'every one of several',
      filter.and([filter.eq('id', 'A1'), filter.gt('amount', 1)]),
      andTree(
        leaf('id', FilterOperator.EQ, 'A1'),
        leaf('amount', FilterOperator.GT, 1),
      ),
    ],
    [
      'either of two, and none of others',
      filter.or([
        filter.eq('id', 'A1'),
        filter.nor([filter.gt('amount', 1), filter.isNull('id')]),
      ]),
      {
        op: FilterOperator.OR,
        children: [
          leaf('id', FilterOperator.EQ, 'A1'),
          {
            op: FilterOperator.NOR,
            children: [
              leaf('amount', FilterOperator.GT, 1),
              leaf('id', FilterOperator.IS_NULL, null),
            ],
          },
        ],
      },
    ],
    [
      // A group's own leaves name a field once.
      'one field asked twice, the second in a group of its own',
      filter.or([
        filter.eq('id', 'A1'),
        filter.eq('id', 'B2'),
        filter.eq('id', 'C3'),
      ]),
      {
        op: FilterOperator.OR,
        children: [
          leaf('id', FilterOperator.EQ, 'A1'),
          andTree(leaf('id', FilterOperator.EQ, 'B2')),
          andTree(leaf('id', FilterOperator.EQ, 'C3')),
        ],
      },
    ],
    [
      'everything beside a condition, which adds nothing to it',
      filter.and([filter.matchAll(), filter.eq('id', 'A1')]),
      andTree(leaf('id', FilterOperator.EQ, 'A1')),
    ],
  ])('%s', (_, expression, expected) => {
    const tree = read(expression)!;
    expect(tree).toEqual(expected);
    expect(validateFilter(fields, tree, builtinFieldKindRegistry)).toEqual([]);
  });

  it('asks the same question when it runs', () => {
    const asked = filter.and([
      filter.eq('id', 'A1'),
      filter.or([filter.gt('amount', 1), filter.isNull('amount')]),
    ]);
    expect(
      compileFilter(
        fields,
        read(asked)!,
        builtinFieldKindRegistry,
        filterContext,
      ),
    ).toEqual(asked);
  });

  it('takes an option equal to one value as being one of that value', () => {
    const tree = read(filter.eq('status', 'SHIPPED'))!;
    expect(
      compileFilter(fields, tree, builtinFieldKindRegistry, filterContext),
    ).toEqual(filter.isIn('status', ['SHIPPED']));
  });

  it.each<[string, FilterExpression | undefined]>([
    ['no filter', undefined],
    ['every record', filter.matchAll()],
    ['a conjunction of nothing', { op: FilterOperator.AND, operands: [] }],
    ['everything and everything', filter.and([filter.matchAll()])],
  ])('is undefined for %s, which narrows nothing', (_, expression) => {
    expect(read(expression)).toBeUndefined();
  });
});

describe('a filter no tree says word for word', () => {
  /** `depth` groups, one inside the other, around one condition. */
  const nested = (depth: number): FilterExpression =>
    Array.from({ length: depth }).reduce<FilterExpression>(
      inner => ({ op: FilterOperator.AND, operands: [inner] }),
      filter.eq('id', 'A1'),
    );

  it.each<[string, unknown]>([
    ['a field the definition lacks', filter.eq('gone', 1)],
    ['an operator that names no field', filter.id('A1')],
    [
      'an operator no leaf is read off',
      { op: 'LATER', field: 'id', value: 'A1' },
    ],
    ['a condition on no field', { op: FilterOperator.EQ, value: 'A1' }],
    [
      'a match in one case, where a view’s would match more',
      filter.contains('id', 'a', StringComparison.CASE_SENSITIVE),
    ],
    [
      'a match that leaves its case unsaid, which is in one case',
      { op: FilterOperator.CONTAINS, field: 'id', value: 'a' },
    ],
    [
      'an option its leaf has no place for',
      { ...filter.eq('id', 'A1'), later: true },
    ],
    ['a value of another kind', filter.eq('amount', 'ten')],
    ['a value nobody gave', { op: FilterOperator.EQ, field: 'amount' }],
    ['an operator the kind does not take', filter.gt('paid', 1)],
    ['an option the field does not have', filter.eq('status', 'GONE')],
    [
      'half a range',
      { op: FilterOperator.BETWEEN, field: 'amount', lowerBound: 1 },
    ],
    [
      'one part of several',
      filter.and([filter.eq('id', 'A1'), filter.eq('gone', 1)]),
    ],
    [
      'everything or a condition, which is everything',
      { op: FilterOperator.OR, operands: [filter.matchAll()] },
    ],
    [
      'none of everything, which is nothing',
      { op: FilterOperator.NOR, operands: [filter.matchAll()] },
    ],
    ['either of nothing', { op: FilterOperator.OR, operands: [] }],
    ['a group that holds no list', { op: FilterOperator.AND }],
    ['what is no expression', 'status = PAID'],
    ['more levels than a view holds', nested(40)],
  ])('is null for %s', (_, expression) => {
    expect(read(expression)).toBeNull();
  });

  it('refuses exactly from the depth admission refuses', () => {
    const readable = Array.from(
      { length: DEFAULT_RUNTIME_LIMITS.maxFilterDepth + 2 },
      (_, depth) => depth,
    ).filter(depth => read(nested(depth)));
    const deepest = Math.max(...readable);
    const tree = read(nested(deepest))!;
    expect(
      validateFilter(fields, tree, builtinFieldKindRegistry).filter(
        found => found.severity === 'error',
      ),
    ).toEqual([]);
    expect(read(nested(deepest + 1))).toBeNull();
  });

  it('is null where a host’s kind throws, rather than the engine', () => {
    const text = builtinFieldKindRegistry.get('string')!;
    const throwing = withFieldKinds(builtinFieldKindRegistry, [
      {
        ...text,
        compile() {
          throw new Error('not today');
        },
      },
    ]);
    expect(read(filter.eq('id', 'A1'), throwing)).toBeNull();
    expect(read(filter.gt('amount', 1), throwing)).not.toBeNull();
  });
});

describe('the KPI a default view opens on', () => {
  const count = (
    name: string,
    expression?: FilterExpression,
  ): SemanticMetricDescriptor => ({
    name,
    metric: {
      type: AggregationMetricType.COUNT,
      alias: name,
      ...(expression ? { filter: expression } : {}),
    } as SemanticMetricDescriptor['metric'],
  });

  const overviewOf = (
    metrics: SemanticMetricDescriptor[],
    inMetricFilter = true,
  ) => {
    const text = describedField('any').aggregate!;
    const descriptor = ordersDescriptor({
      fields: [
        describedField('id', { aggregate: { ...text, groups: [] } }),
        describedField('status', {
          aggregate: {
            ...text,
            groups: [AggregationGroupType.TERMS],
            functions: [],
            inMetricFilter,
          },
        }),
        describedField('amount', {
          types: [QueryValueTypes.DECIMAL],
          semantic: { type: QuerySemanticTypes.DECIMAL, scale: 2 },
          aggregate: {
            ...text,
            groups: [],
            functions: [AggregationFunction.SUM],
          },
        }),
      ],
      metrics,
    });
    const definition = defineDataset(descriptor, {
      id: 'orders',
      source: 'orders',
      title: 'Orders',
    });
    return synthesizeDefaultDatasetViews(descriptor, { definition }).find(
      view => view.id === 'overview',
    )!.config as AnalysisViewConfig;
  };
  const paid = count('paid', filter.eq('status', 'PAID'));

  it('keeps its filter', () => {
    expect(overviewOf([paid]).metrics).toEqual([
      {
        type: AggregationMetricType.COUNT,
        alias: 'paid',
        filter: andTree(leaf('status', FilterOperator.EQ, 'PAID')),
      },
    ]);
  });

  it('is the next one where a view cannot say the first one’s filter', () => {
    const odd = count('odd', filter.id('A1'));
    expect(overviewOf([odd, paid]).metrics[0]?.alias).toBe('paid');
    // None of them: the sum of an amount, over every record and named so.
    expect(overviewOf([odd]).metrics).toEqual([
      expect.objectContaining({
        type: AggregationMetricType.NUMERIC,
        expression: { type: AggregationExpressionType.FIELD, field: 'amount' },
      }),
    ]);
    expect(overviewOf([odd]).metrics[0]).not.toHaveProperty('filter');
  });

  it('is passed over where a field takes no condition inside a metric', () => {
    expect(overviewOf([paid, count('all')], false).metrics).toEqual([
      { type: AggregationMetricType.COUNT, alias: 'all' },
    ]);
  });

  it('is sorted and drawn by the alias it ends up with', () => {
    const overview = overviewOf([count('status')]);
    expect(overview.groups.map(group => group.alias)).toEqual(['status']);
    expect(overview.metrics.map(metric => metric.alias)).toEqual(['status_2']);
    expect(overview.sort.map(sort => sort.alias)).toEqual(['status_2']);
    expect(overview.chart.cartesian).toMatchObject({
      x: 'status',
      series: [{ metric: 'status_2' }],
    });
  });
});

describe('admittedAlias', () => {
  it.each([
    ['gmv', 'gmv'],
    ['@id', '@id'],
    ['Paid Orders', 'Paid_Orders'],
    ['orders.total', 'orders_total'],
    ['2024_gmv', '_2024_gmv'],
    ['__wowTotal', 'wowTotal'],
    ['total__currency', 'total_currency'],
    ['__currencies', 'currencies'],
    ['  net (USD) ', 'net_USD'],
    ['订单', 'metric'],
    ['', 'metric'],
    ['--', 'metric'],
  ])('reads %j as %j', (wanted, alias) => {
    expect(admittedAlias(wanted, 'metric', new Set())).toBe(alias);
    expect(aliasIssues(alias, [])).toEqual([]);
  });

  it('numbers a name past those taken, whoever chose it', () => {
    const taken = new Set(['city', 'city_2', 'metric']);
    expect(admittedAlias('city', 'metric', taken)).toBe('city_3');
    expect(admittedAlias('订单', 'metric', taken)).toBe('metric_2');
    expect(admittedAlias('Ci ty', 'metric', taken)).toBe('Ci_ty');
  });

  it('says what is wrong with an alias at its path, and a reserved one once', () => {
    const codes = (alias: string) =>
      aliasIssues(alias, ['metrics', 0]).map(found => [found.code, found.path]);
    const at = ['metrics', 0];
    expect(codes('gmv')).toEqual([]);
    expect(codes('a.b')).toEqual([['analysis.alias.not-a-segment', at]]);
    expect(codes('2024')).toEqual([['analysis.alias.invalid', at]]);
    expect(codes('x__currencyMissing')).toEqual([
      ['analysis.alias.reserved', at],
    ]);
  });
});
