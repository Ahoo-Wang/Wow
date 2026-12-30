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
 * Charts over a dimension on a list field (BI-01): an order with two tags is
 * in two groups, so the groups' sums come to more than the orders do. What
 * compares the groups is drawn; what adds them up — a stack, a running
 * total, a folded rest, a share — is not, and the reader is told why.
 */
import {
  AggregationExpressionOperator as Op,
  AggregationExpressionType,
  AggregationFunction,
  AggregationGroupType,
  AggregationMetricType,
  DerivedExpressionType,
  SortDirection,
} from '@ahoo-wang/wow-client/dsl';
import { act, cleanup, render, screen, waitFor } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import {
  builtinFieldKindRegistry,
  MemoryViewStore,
  projectAnalysis,
  validateAnalysis,
  ViewEngine,
  type AnalysisDerivedExpression,
  type AnalysisGroup,
  type AnalysisMetric,
  type AnalysisViewConfig,
  type CartesianData,
  type ChartSpec,
  type DataViewDefinition,
  type Issue,
  type PieData,
  type RecordData,
} from '../src/index.js';
import { shapeChart } from '../src/analysis/chart.js';
import { splitBy } from '../src/analysis/drill.js';
import { overlapRefusals } from '../src/analysis/overlap.js';
import { overlappingOf } from '../src/analysis/project.js';
import { viewRefusals } from '../src/analysis/shareCurrency.js';
import { foldsSplit, splitFoldable } from '../src/analysis/splitOther.js';
import { CHART_COLOR_SLOTS } from '../src/model/chart.js';
import { drawnResultIssues } from '../src/runtime/execute.js';
import { pieOption } from '../src/ui/charts/pieOption.js';
import { CHART_FALLBACK, type ChartTheme } from '../src/ui/charts/theme.js';
import { DataWorkbench } from '../src/ui/index.js';
import {
  analysisConfig,
  ordersDefinition,
  resourcesOf,
  testSource,
} from './fixtures.js';
import { WRONG } from './fixtures/storedShapes.js';

afterEach(cleanup);

const terms = (name: string): AnalysisGroup => ({
  type: AggregationGroupType.TERMS,
  field: name,
  alias: name,
});
const TAGS = terms('tags');
const SHOP = terms('shop');
const TOTAL: AnalysisMetric = {
  type: AggregationMetricType.NUMERIC,
  alias: 'total',
  function: AggregationFunction.SUM,
  expression: { type: AggregationExpressionType.FIELD, field: 'amount' },
};
const MEAN: AnalysisMetric = {
  ...TOTAL,
  alias: 'mean',
  function: AggregationFunction.AVG,
};

/** Orders holding tags, and lines holding labels of their own. */
function definition(): DataViewDefinition {
  const groups = [AggregationGroupType.TERMS];
  const functions = [AggregationFunction.SUM, AggregationFunction.AVG];
  return ordersDefinition({
    fields: [
      { name: 'id', label: 'Order', kind: 'string', sortable: true },
      { name: 'shop', label: 'Shop', kind: 'string' },
      { name: 'tags', label: 'Tags', kind: 'string', list: true },
      { name: 'amount', label: 'Amount', kind: 'number' },
      {
        name: 'lines',
        label: 'Lines',
        kind: 'elementMatch',
        list: true,
        elements: [
          { name: 'sku', label: 'SKU', kind: 'string' },
          { name: 'labels', label: 'Labels', kind: 'string', list: true },
          { name: 'price', label: 'Price', kind: 'number' },
        ],
      },
    ],
    analysis: {
      count: true,
      rootGroups: true,
      fields: [
        { field: 'shop', groups, functions: [] },
        { field: 'tags', groups, functions: [] },
        { field: 'amount', groups: [], functions },
      ],
      elements: [
        {
          path: 'lines',
          aggregations: [
            { field: 'sku', groups, functions: [] },
            { field: 'labels', groups, functions: [] },
            { field: 'price', groups: [], functions },
          ],
        },
      ],
    },
  });
}

const config = (
  chart: ChartSpec,
  groups: AnalysisGroup[] = [SHOP, TAGS],
  metrics: [AnalysisMetric, ...AnalysisMetric[]] = [TOTAL],
): AnalysisViewConfig =>
  analysisConfig({ groups, metrics, sort: [], layout: 'chart', chart });

type Series = NonNullable<ChartSpec['cartesian']>['series'];

const bars = (
  series: Series = [{ metric: 'total', stack: 'one' }],
  over: Partial<NonNullable<ChartSpec['cartesian']>> = {},
  type: ChartSpec['type'] = 'bar',
): ChartSpec => ({
  type,
  cartesian: { x: 'shop', splitBy: 'tags', series, ...over },
});

const BY_TAG: ReadonlySet<string> = new Set(['tags']);

describe('which groups overlap', () => {
  it('finds a list the record holds, and none that each record is in once', () => {
    expect([
      ...overlappingOf(definition(), config(bars(), [SHOP, TAGS])),
    ]).toEqual(['tags']);
    expect(overlappingOf(definition(), config(bars(), [SHOP])).size).toBe(0);
  });

  it('under an expansion, finds the element’s own list and the record’s, not the element', () => {
    const labels = terms('lines.labels');
    const sku = terms('lines.sku');
    const found = overlappingOf(definition(), {
      groups: [TAGS, labels, sku],
      elements: [{ path: 'lines' }],
    });
    expect([...found].sort()).toEqual(['lines.labels', 'tags']);
  });

  // The chart picker asks before anything ran, so of a config admission
  // refused too: it finds what is there, and the issue is admission's.
  it.each<[string, Record<string, unknown>, string[], (string | number)[]]>([
    ...Object.entries(WRONG)
      .filter(([kind]) => kind !== 'array')
      .map(
        ([kind, value]): [
          string,
          Record<string, unknown>,
          string[],
          (string | number)[],
        ] => [`groups: ${kind}`, { groups: value }, [], ['groups']],
      ),
    ['groups: [null]', { groups: [null, TAGS] }, ['tags'], ['groups', 0]],
    ['groups: [string]', { groups: ['oops', TAGS] }, ['tags'], ['groups', 0]],
    ...Object.entries(WRONG)
      .filter(([kind]) => kind !== 'array')
      .map(
        ([kind, value]): [
          string,
          Record<string, unknown>,
          string[],
          (string | number)[],
        ] => [`elements: ${kind}`, { elements: value }, ['tags'], ['elements']],
      ),
    [
      // The chain ends at the entry that is none, whatever follows it.
      'elements: [null]',
      { elements: [null, { path: 'lines' }] },
      ['tags'],
      ['elements', 0],
    ],
    ['elements: [string]', { elements: ['oops'] }, ['tags'], ['elements', 0]],
  ])('reads a malformed %s without throwing', (_, wrong, found, path) => {
    const stored = {
      ...config(bars(), [TAGS, terms('lines.labels')]),
      ...wrong,
    } as AnalysisViewConfig;
    expect([...overlappingOf(definition(), stored)]).toEqual(found);
    expect(
      validateAnalysis(definition(), stored, builtinFieldKindRegistry),
    ).toMatchObject([{ code: 'analysis.config.malformed', path }]);
  });

  it('marks the column, for whoever reads the result alone', () => {
    const { columns } = projectAnalysis(definition(), config(bars()), []);
    expect(
      columns.map(column => [column.alias, column.overlapping ?? false]),
    ).toEqual([
      ['shop', false],
      ['tags', true],
      ['total', false],
    ]);
  });
});

describe('overlapRefusals: a chart that can draw them, set to add them up', () => {
  const stages = (cumulative: boolean): ChartSpec => ({
    type: 'funnel',
    funnel: {
      stages: {
        from: 'group',
        category: 'tags',
        value: 'total',
        order: ['a', 'b'],
        cumulative,
      },
    },
  });

  it.each<[string, AnalysisViewConfig, (string | number)[] | null]>([
    [
      'a stack split by tags',
      config(bars()),
      ['chart', 'cartesian', 'series', 0, 'stack'],
    ],
    [
      'the stacked series among others',
      config(
        bars([{ metric: 'mean' }, { metric: 'total', stack: 'one' }]),
        [SHOP, TAGS],
        [MEAN, TOTAL],
      ),
      ['chart', 'cartesian', 'series', 1, 'stack'],
    ],
    [
      'a stack to 100%',
      config(bars(undefined, { percentStack: true })),
      ['chart', 'cartesian', 'percentStack'],
    ],
    [
      // A combo never draws to 100%, so its series' own stack is at fault.
      'a combo’s stack, with a 100% left from the bars it was',
      config(
        bars(
          [{ metric: 'total', type: 'bar', stack: 'one' }],
          { percentStack: true },
          'combo',
        ),
      ),
      ['chart', 'cartesian', 'series', 0, 'stack'],
    ],
    [
      'a cumulative funnel over tags',
      config(stages(true), [TAGS]),
      ['chart', 'funnel', 'stages', 'cumulative'],
    ],
    ['bars side by side', config(bars([{ metric: 'total' }])), null],
    [
      'a stack along the tags, split by shop',
      config(bars(undefined, { x: 'tags', splitBy: 'shop' })),
      null,
    ],
    [
      'a stack of what does not add up anyway',
      config(bars([{ metric: 'mean', stack: 'one' }]), [SHOP, TAGS], [MEAN]),
      null,
    ],
    [
      'a funnel of each stage’s own number',
      config(stages(false), [TAGS]),
      null,
    ],
    [
      'a funnel of metrics',
      config({
        type: 'funnel',
        funnel: { stages: { from: 'metrics' } },
      } as ChartSpec),
      null,
    ],
    [
      'a pie still holding the bars it was',
      config({ ...bars(), type: 'pie' }),
      null,
    ],
    ['the table', { ...config(bars()), layout: 'table' }, null],
    ['series that are no list', config(bars('oops' as never)), null],
    [
      'series one of which is none',
      config(
        bars([null, { metric: 'total', stack: 'one' }] as never, {
          percentStack: true,
        }),
      ),
      null,
    ],
  ])('%s', (_, asked, path) => {
    const found = overlapRefusals(asked, BY_TAG);
    expect(found).toEqual(
      path === null
        ? []
        : [
            {
              code: 'chart.group.overlapping',
              path,
              params: { alias: 'tags' },
              severity: 'warning',
            },
          ],
    );
    // Left out, as an older caller leaves it, nothing is refused.
    expect(overlapRefusals(asked, undefined)).toEqual([]);
  });

  describe('a stack of a metric derived from others', () => {
    type Node = AnalysisDerivedExpression;
    const ref = (metric: string): Node => ({
      type: DerivedExpressionType.METRIC_REF,
      metric,
    });
    const fixed = (value: number): Node => ({
      type: DerivedExpressionType.CONSTANT,
      value,
    });
    const of =
      (operator: Op) =>
      (left: Node, right: Node): Node => ({
        type: DerivedExpressionType.BINARY,
        operator,
        left,
        right,
      });
    const plus = of(Op.ADD);
    const minus = of(Op.SUBTRACT);
    const times = of(Op.MULTIPLY);
    const over = of(Op.DIVIDE);
    const derived = (alias: string, expression: Node): AnalysisMetric => ({
      type: AggregationMetricType.DERIVED,
      alias,
      expression,
    });
    const COST: AnalysisMetric = { ...TOTAL, alias: 'cost' };
    const COUNT: AnalysisMetric = {
      type: AggregationMetricType.COUNT,
      alias: 'n',
    };
    const profit = minus(ref('total'), ref('cost'));
    const stackOf = (expression: Node, more: AnalysisMetric[] = []) =>
      config(
        bars([{ metric: 'derived', stack: 'one' }]),
        [SHOP, TAGS],
        [TOTAL, COST, COUNT, MEAN, ...more, derived('derived', expression)],
      );

    it.each<[string, Node, AnalysisMetric[]?]>([
      ['a difference of sums', profit],
      ['a sum of sums and a count', plus(profit, ref('n'))],
      ['a sum times a number', times(ref('total'), fixed(2))],
      ['a number times a difference', times(fixed(2), profit)],
      ['a difference over a number', over(profit, fixed(100))],
      ['one scaled by a formula', times(profit, minus(fixed(1), fixed(0.1)))],
      [
        'one derived from another',
        over(ref('margin'), fixed(2)),
        [derived('margin', profit)],
      ],
    ])('is refused for %s, which adds up', (_, expression, more) => {
      expect(overlapRefusals(stackOf(expression, more), BY_TAG)).toEqual([
        {
          code: 'chart.group.overlapping',
          path: ['chart', 'cartesian', 'series', 0, 'stack'],
          params: { alias: 'tags' },
          severity: 'warning',
        },
      ]);
    });

    it.each<[string, unknown, AnalysisMetric[]?]>([
      ['a ratio of two metrics', over(ref('total'), ref('n'))],
      ['a sum times a ratio', times(profit, over(ref('cost'), ref('total')))],
      ['a number over a sum', over(fixed(1), ref('total'))],
      ['a product of two sums', times(ref('total'), ref('cost'))],
      ['a sum plus a number', plus(ref('total'), fixed(5))],
      ['a sum less an average', minus(ref('total'), ref('mean'))],
      ['a number alone', fixed(5)],
      ['a metric that is not there', ref('gone')],
      ['itself', ref('derived')],
      [
        'one that comes back to it',
        ref('loop'),
        [derived('loop', plus(ref('derived'), ref('total')))],
      ],
      ['no expression', undefined],
      ['one lacking a side', { ...profit, right: null }],
      ['one of a later release', { type: 'LATER' }],
    ])('is not refused for %s', (_, expression, more) => {
      expect(
        overlapRefusals(stackOf(expression as Node, more), BY_TAG),
      ).toEqual([]);
    });

    it('withholds the chart of a profit, and not that of a ratio', () => {
      const row = { shop: 'A', total: 9, cost: 4, n: 1, mean: 9, derived: 5 };
      const rows = [
        { ...row, tags: 'a' },
        { ...row, tags: 'b' },
      ];
      const refused = (asked: AnalysisViewConfig) =>
        viewRefusals(asked, projectAnalysis(definition(), asked, rows)).map(
          found => found.code,
        );
      expect(refused(stackOf(profit))).toEqual(['chart.group.overlapping']);
      expect(refused(stackOf(over(ref('total'), ref('n'))))).toEqual([]);
    });
  });

  it('is what the result says of its rows, read off the marked columns', () => {
    for (const asked of [config(bars()), config(stages(true), [TAGS])]) {
      const view = projectAnalysis(definition(), asked, [
        { shop: 'A', tags: 'a', total: 1 },
        { shop: 'A', tags: 'b', total: 1 },
      ]);
      expect(viewRefusals(asked, view)).toEqual(overlapRefusals(asked, BY_TAG));
    }
  });

  it('is warned of by admission too where a setting alone asks for it', () => {
    for (const asked of [
      config(bars(undefined, { percentStack: true })),
      config(stages(true), [TAGS]),
    ])
      expect(
        validateAnalysis(definition(), asked, builtinFieldKindRegistry),
      ).toEqual(overlapRefusals(asked, BY_TAG));
  });

  it('shows the table for a chart that is a whole, and says why', () => {
    const pie = config(
      { type: 'pie', pie: { category: 'tags', value: 'total' } },
      [TAGS],
    );
    // The type does not fit the shape: nothing is refused, so the view runs.
    expect(
      validateAnalysis(definition(), pie, builtinFieldKindRegistry).map(
        found => [found.code, found.severity, found.params?.reason],
      ),
    ).toEqual([['chart.as-table', 'note', 'chart.fit.overlapping-groups']]);
  });
});

describe('what is drawn over them', () => {
  const many: RecordData[] = Array.from(
    { length: CHART_COLOR_SLOTS + 2 },
    (_, at) => ({
      shop: 'A',
      tags: `t${at}`,
      total: 10,
    }),
  );

  it('folds no rest: the whole less the seven largest is no group', () => {
    const split = config(bars([{ metric: 'total' }]));
    expect(foldsSplit(split, many)).toBe(true);
    expect(foldsSplit(split, many, BY_TAG)).toBe(false);
    expect(splitFoldable(split, BY_TAG)).toBe(false);
    const shaped = (overlapping?: ReadonlySet<string>) =>
      shapeChart(split, many, undefined, {
        timeZone: 'UTC',
        splitWhole: [{ shop: 'A', total: 200 }],
        ...(overlapping ? { overlapping } : {}),
      }) as CartesianData;
    expect(shaped().series.some(series => series.other)).toBe(true);
    const data = shaped(BY_TAG);
    expect(data.series).toHaveLength(many.length);
    expect(data.series.some(series => series.other)).toBe(false);
  });

  it('runs no total along them, and says so on the chart', () => {
    const running = (kind: 'cumulative' | 'cumulative-share') =>
      ({
        ...config(
          {
            type: 'bar',
            cartesian: {
              x: 'tags',
              series: [{ metric: 'total' }],
              derived: [{ kind, metric: 'total' }],
            },
          },
          [TAGS],
        ),
        sort: [{ alias: 'total', direction: SortDirection.DESC }],
      }) satisfies AnalysisViewConfig;
    const rows = [
      { tags: 'vip', total: 80 },
      { tags: 'rush', total: 70 },
    ];
    for (const kind of ['cumulative', 'cumulative-share'] as const) {
      const shaped = (overlapping?: ReadonlySet<string>) =>
        shapeChart(running(kind), rows, undefined, {
          timeZone: 'UTC',
          ...(overlapping ? { overlapping } : {}),
        }) as CartesianData;
      expect(shaped().gaps).toBeUndefined();
      const over = shaped(BY_TAG);
      expect(over.overlapping).toBe(true);
      expect(over.gaps).toEqual([
        { kind, metric: 'total', gap: 'not-additive' },
      ]);
      // The bars themselves are true, and stay.
      expect(over.points).toHaveLength(2);
    }
  });

  it('draws a pie’s slices whole, with no rest, share or total', () => {
    const spec: ChartSpec = {
      type: 'pie',
      pie: { category: 'tags', value: 'total', donut: true, maxSlices: 2 },
    };
    const rows = many.slice(0, 4);
    const shaped = (overlapping?: ReadonlySet<string>) =>
      shapeChart(config(spec, [TAGS]), rows, undefined, {
        timeZone: 'UTC',
        ...(overlapping ? { overlapping } : {}),
      }) as PieData;
    expect(shaped().slices.some(slice => slice.other)).toBe(true);
    const data = shaped(BY_TAG);
    expect(data.overlapping).toBe(true);
    expect(data.slices.map(slice => slice.category)).toEqual([
      't0',
      't1',
      't2',
      't3',
    ]);
    const theme: ChartTheme = {
      ...CHART_FALLBACK,
      key: 'test',
      resolve: color => color,
    };
    const drawn = (of: PieData) =>
      pieOption(
        of,
        {
          spec,
          label: (_alias, value) => String(value),
          locale: 'en',
          other: 'Other',
          total: 'Total',
          adds: true,
          animate: false,
          pickable: false,
        },
        theme,
      );
    expect(drawn(shaped())).toHaveProperty('graphic');
    expect(drawn(data)).not.toHaveProperty('graphic');
  });

  it('splits a pie by tags into bars, which compare them', () => {
    const pie = config(
      { type: 'pie', pie: { category: 'shop', value: 'total' } },
      [SHOP],
    );
    expect(splitBy(pie, [], TAGS).chart.type).toBe('pie');
    const split = splitBy(pie, [], TAGS, undefined, BY_TAG).chart;
    expect(split.type).toBe('bar');
    expect(split.cartesian).toMatchObject({
      x: 'tags',
      series: [{ metric: 'total' }],
    });
  });
});

describe('a stack by tags, opened', () => {
  it.each([
    // Said by the result, and to 100% by admission as well: once either way.
    ['a stack', bars(), 0],
    ['a stack to 100%', bars(undefined, { percentStack: true }), 1],
  ])(
    'runs %s once, says why it is a table once, and draws it side by side',
    async (_, chart, warned) => {
      const rows = Array.from({ length: CHART_COLOR_SLOTS + 2 }, (_, at) => ({
        shop: 'A',
        tags: `t${at}`,
        total: 10,
      }));
      const source = testSource({
        aggregate: vi.fn((_query, options) => {
          options?.onFreshness?.('current');
          return Promise.resolve({ rows });
        }),
      });
      const engine = new ViewEngine({
        resources: resourcesOf([definition()], () => source),
        store: new MemoryViewStore({
          instances: [
            {
              id: 'tags-1',
              definitionId: definition().id,
              title: 'Sales by tag',
              scope: 'personal',
              revision: '1',
              config: config(chart),
            },
          ],
        }),
      });
      render(
        <DataWorkbench
          engine={engine}
          definitionId={definition().id}
          instanceId="tags-1"
          viewKinds={['analysis']}
        />,
      );
      const table = () =>
        document.querySelector('[data-slot="analysis-table"]');
      await waitFor(() => expect(table()).not.toBeNull());
      // Past the palette, yet no second question for a rest nothing folds into.
      expect(source.aggregate).toHaveBeenCalledTimes(1);

      const runtime = engine.openRuntimes()[0]!;
      const overlaps = (issues: readonly Issue[]) =>
        issues.filter(
          found =>
            found.code === 'chart.group.overlapping' &&
            found.severity === 'warning',
        ).length;
      expect(overlaps(runtime.getSnapshot().issues)).toBe(warned);
      expect(overlaps(drawnResultIssues(runtime.getSnapshot()))).toBe(
        1 - warned,
      );
      expect(screen.getAllByText(/several values of Tags/)).toHaveLength(1);

      act(() => runtime.edit({ chart: bars([{ metric: 'total' }]) } as never));
      await waitFor(() => expect(table()).toBeNull());
      expect(source.aggregate).toHaveBeenCalledTimes(1);
      expect(screen.queryByText(/several values of Tags/)).toBeNull();
    },
  );
});
