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

import { describe, expect, it } from 'vitest';
import type {
  AnalysisGroup,
  AnalysisMetric,
  AnalysisViewConfig,
  ChartSpec,
  ChartType,
} from '../src/index.js';
import { comboMark } from '../src/analysis/familySlots.js';
import { withStagesFrom } from '../src/analysis/chartOptions.js';
import { leadMetric, switchChartType } from '../src/analysis/chartSwitch.js';
import { validateChart } from '../src/analysis/validateChart.js';
import { analysisKernelConfig } from './fixtures/analysis.js';
import {
  AggregationDateUnit,
  AggregationExpressionType,
  AggregationFunction,
  AggregationGroupType,
  AggregationMetricType,
} from '@ahoo-wang/wow-client/dsl';
import { CHART_TYPES } from '../src/model/chart.js';
import { fitChartSlots } from '../src/analysis/chartSlots.js';

const WAREHOUSE: AnalysisGroup = {
  type: AggregationGroupType.TERMS,
  field: 'warehouse',
  alias: 'wh',
};
const MONTH: AnalysisGroup = {
  type: AggregationGroupType.DATE_HISTOGRAM,
  field: 'createdAt',
  alias: 'month',
  unit: AggregationDateUnit.MONTH,
};
const COUNT: AnalysisMetric = {
  type: AggregationMetricType.COUNT,
  alias: 'orders',
};
const TOTAL: AnalysisMetric = {
  type: AggregationMetricType.NUMERIC,
  alias: 'total',
  function: AggregationFunction.SUM,
  expression: { type: AggregationExpressionType.FIELD, field: 'amount' },
};
const AVERAGE: AnalysisMetric = {
  type: AggregationMetricType.NUMERIC,
  alias: 'average',
  function: AggregationFunction.AVG,
  expression: { type: AggregationExpressionType.FIELD, field: 'amount' },
};

/** The chart's own issues, which is what a switch must not produce. */
function issuesOf(
  chart: ChartSpec,
  groups: AnalysisGroup[],
  metrics: AnalysisMetric[],
): string[] {
  const config = analysisKernelConfig({
    groups,
    metrics: metrics as AnalysisViewConfig['metrics'],
    chart,
    sort: [],
    table: { columns: [] },
  });
  return validateChart(config).map(issue => issue.code);
}

describe('fitChartSlots', () => {
  /**
   * The whole spec, not just its `type`: switching used to change the one
   * word and leave the family sub-object absent, so `validateChart` reported
   * `chart.family.missing` and the chart disappeared.
   */
  it('builds the family the new type needs, from the shape in force', () => {
    const fitted = fitChartSlots({ type: 'pie' }, [WAREHOUSE], [COUNT, TOTAL]);

    expect(fitted).toEqual({
      type: 'pie',
      pie: { category: 'wh', value: 'orders' },
    });
    expect(issuesOf(fitted, [WAREHOUSE], [COUNT, TOTAL])).toEqual([]);
  });

  /**
   * One dimension and two metrics is the shape the editor starts most views
   * in, so every type it offers has to come out of a switch drawable — or,
   * where the shape cannot express one, say which slot is missing rather
   * than that the family is.
   */
  it('leaves no chart type reporting a missing family', () => {
    const groups = [WAREHOUSE, MONTH];
    const metrics = [COUNT, TOTAL];
    const missing = CHART_TYPES.filter((type: ChartType) =>
      issuesOf(fitChartSlots({ type }, groups, metrics), groups, metrics).some(
        code => code === 'chart.family.missing',
      ),
    );

    expect(missing).toEqual([]);
  });

  it('switches a cartesian chart back and forth without an issue', () => {
    const groups = [WAREHOUSE];
    const metrics = [COUNT, TOTAL];
    for (const type of ['bar', 'line', 'area', 'combo'] as const) {
      const fitted = fitChartSlots({ type }, groups, metrics);
      expect(issuesOf(fitted, groups, metrics)).toEqual([]);
      // A combo draws one mark per series and each names its own.
      expect(fitted.cartesian?.series.every(s => s.metric !== '')).toBe(true);
      if (type === 'combo')
        expect(fitted.cartesian?.series.map(s => s.type)).toEqual([
          'bar',
          'line',
        ]);
    }
  });

  /**
   * A combo is bars with a line (audit P1-8): picked, it used to draw every
   * series as bars — a bar chart under another name.
   */
  it('draws a combo’s first metric as bars and the others as lines, unless told', () => {
    const metrics = [COUNT, TOTAL, AVERAGE];
    const fitted = fitChartSlots({ type: 'combo' }, [WAREHOUSE], metrics);
    expect(fitted.cartesian?.series).toEqual([
      { metric: 'orders', type: 'bar' },
      { metric: 'total', type: 'line' },
      { metric: 'average', type: 'line' },
    ]);
    // The axes are left alone: the scales are the rows' fact, which the
    // slots never see.
    expect(fitted.cartesian?.series.every(s => s.axis === undefined)).toBe(
      true,
    );

    // A mark the analyst chose stands, whatever its place.
    const chosen = fitChartSlots(
      {
        type: 'combo',
        cartesian: {
          x: 'wh',
          series: [
            { metric: 'total', type: 'area' },
            { metric: 'orders' },
            { metric: 'average', type: 'bar' },
          ],
        },
      },
      [WAREHOUSE],
      metrics,
    );
    expect(chosen.cartesian?.series.map(s => s.type)).toEqual([
      'area',
      'line',
      'bar',
    ]);
    expect(comboMark(0)).toBe('bar');
    expect(comboMark(2)).toBe('line');
  });

  it('brings the other metrics in as lines when a one-series chart becomes a combo', () => {
    const metrics = [COUNT, TOTAL];
    // A bar chart narrowed to the amount: one mark is no combo.
    const bar = fitChartSlots(
      {
        type: 'bar',
        cartesian: { x: 'wh', series: [{ metric: 'total', axis: 'right' }] },
      },
      [WAREHOUSE],
      metrics,
    );
    const combo = fitChartSlots(
      switchChartType(bar, 'combo'),
      [WAREHOUSE],
      metrics,
    );
    // Fitted with no measures, every metric is one measure: the line joins
    // the bars' axis, wherever the analyst had put them.
    expect(combo.cartesian?.series).toEqual([
      { metric: 'total', axis: 'right', type: 'bar' },
      { metric: 'orders', type: 'line', axis: 'right' },
    ]);
    expect(issuesOf(combo, [WAREHOUSE], metrics)).toEqual([]);

    // A combo the analyst narrowed to one series on its options page names
    // its mark, and stays one series on every redraw.
    const narrowed = fitChartSlots(
      {
        type: 'combo',
        cartesian: { x: 'wh', series: [{ metric: 'total', type: 'bar' }] },
      },
      [WAREHOUSE],
      metrics,
    );
    expect(narrowed.cartesian?.series).toEqual([
      { metric: 'total', type: 'bar' },
    ]);
    // A split draws one metric: nothing to bring in.
    const split = fitChartSlots(
      {
        type: 'combo',
        cartesian: { x: 'wh', splitBy: 'month', series: [{ metric: 'total' }] },
      },
      [WAREHOUSE, MONTH],
      metrics,
    );
    expect(split.cartesian?.series).toEqual([{ metric: 'total', type: 'bar' }]);
  });

  /**
   * A cartesian chart consumes every dimension, so the second one becomes the
   * split and the series narrow to the one metric a pivot can draw.
   */
  it('pivots on a second dimension and opens back up when it goes', () => {
    const one = fitChartSlots({ type: 'bar' }, [WAREHOUSE], [COUNT, TOTAL]);
    const two = fitChartSlots(one, [WAREHOUSE, MONTH], [COUNT, TOTAL]);

    expect(two.cartesian).toEqual({
      x: 'wh',
      splitBy: 'month',
      series: [{ metric: 'orders' }],
    });
    expect(issuesOf(two, [WAREHOUSE, MONTH], [COUNT, TOTAL])).toEqual([]);

    const back = fitChartSlots(two, [WAREHOUSE], [COUNT, TOTAL]);
    expect(back.cartesian).toEqual({
      x: 'wh',
      series: [{ metric: 'orders' }, { metric: 'total' }],
    });
    expect(issuesOf(back, [WAREHOUSE], [COUNT, TOTAL])).toEqual([]);
  });

  /**
   * The series list is a slot the analyst fills too, and this function runs
   * again on every redraw: a list re-derived here is a series the options
   * panel cannot remove — pressed, it came straight back (D20 屏 J).
   */
  it('keeps the series the chart names, and fills the list only when it is empty', () => {
    const one: ChartSpec = {
      type: 'bar',
      cartesian: { x: 'wh', series: [{ metric: 'total', axis: 'right' }] },
    };
    expect(
      fitChartSlots(one, [WAREHOUSE], [COUNT, TOTAL]).cartesian?.series,
    ).toEqual([{ metric: 'total', axis: 'right' }]);

    // A metric that left takes its series with it, and a list with nothing
    // left in it fills again rather than drawing nothing at all.
    expect(
      fitChartSlots(one, [WAREHOUSE], [COUNT, AVERAGE]).cartesian?.series,
    ).toEqual([{ metric: 'orders' }, { metric: 'average' }]);
    expect(
      fitChartSlots(
        { type: 'bar', cartesian: { x: 'wh', series: [] } },
        [WAREHOUSE],
        [COUNT, TOTAL],
      ).cartesian?.series,
    ).toEqual([{ metric: 'orders' }, { metric: 'total' }]);
  });

  it('lets a reference line go with the axis its series was on', () => {
    // A line hangs on an axis, and an axis is an axis because a series
    // measures on it. When the metric that opened the right-hand one
    // leaves the shape, the line that named it has nothing to hang from —
    // and a line drawn against an axis nobody can see is a number floating
    // on the plot.
    const both: ChartSpec = {
      type: 'line',
      cartesian: {
        x: 'wh',
        series: [{ metric: 'orders' }, { metric: 'total', axis: 'right' }],
        referenceLines: [
          { axis: 'left', value: 100, label: 'target' },
          { axis: 'right', value: 20 },
        ],
      },
    };

    // Both series still drawn: both lines stay, said as they were said.
    expect(fitChartSlots(both, [WAREHOUSE], [COUNT, TOTAL]).cartesian).toEqual(
      both.cartesian,
    );

    // The total leaves the shape; so does the axis it held, so does its
    // line. The left one is untouched.
    expect(fitChartSlots(both, [WAREHOUSE], [COUNT]).cartesian).toEqual({
      x: 'wh',
      series: [{ metric: 'orders' }],
      referenceLines: [{ axis: 'left', value: 100, label: 'target' }],
    });

    // And when the last line goes, the member goes with it rather than
    // staying behind as an empty array in the saved config.
    expect(
      fitChartSlots(
        {
          type: 'line',
          cartesian: {
            x: 'wh',
            series: [{ metric: 'total', axis: 'right' }],
            referenceLines: [{ axis: 'right', value: 20 }],
          },
        },
        [WAREHOUSE],
        [COUNT],
      ).cartesian,
    ).toEqual({ x: 'wh', series: [{ metric: 'orders' }] });
  });

  it('keeps a slot the user chose while it still names something', () => {
    const chosen: ChartSpec = {
      type: 'bar',
      cartesian: {
        x: 'month',
        series: [{ metric: 'total', axis: 'right' }],
        orientation: 'horizontal',
      },
    };

    const fitted = fitChartSlots(chosen, [MONTH, WAREHOUSE], [COUNT, TOTAL]);
    expect(fitted.cartesian).toEqual({
      x: 'month',
      splitBy: 'wh',
      series: [{ metric: 'total', axis: 'right' }],
      orientation: 'horizontal',
    });
  });

  it('drops a slot whose alias is gone and fills it again', () => {
    const chosen: ChartSpec = {
      type: 'heatmap',
      heatmap: { x: 'gone', y: 'month', value: 'nowhere', scale: 'log' },
    };

    expect(fitChartSlots(chosen, [WAREHOUSE, MONTH], [COUNT]).heatmap).toEqual({
      x: 'wh',
      y: 'month',
      value: 'orders',
      scale: 'log',
    });
  });

  /**
   * The merged tail of a pie is the sum of the slices it swallowed, so it
   * only means anything for a metric that adds. Switching the value to an
   * average takes the merge with it rather than leaving an issue behind.
   */
  it('gives a pie a metric that adds up, its merged tail kept (D33 Q56)', () => {
    const chosen: ChartSpec = {
      type: 'pie',
      pie: { category: 'wh', value: 'average', maxSlices: 3, donut: true },
    };

    // A slice is a share of a whole: the average gives way to the sum.
    expect(fitChartSlots(chosen, [WAREHOUSE], [AVERAGE, TOTAL]).pie).toEqual({
      category: 'wh',
      value: 'total',
      donut: true,
      maxSlices: 3,
    });
  });

  it('keeps how a scatter draws its axes, whichever metrics they hold', () => {
    expect(
      fitChartSlots(
        {
          type: 'scatter',
          scatter: {
            category: 'wh',
            x: 'orders',
            y: 'gone',
            xAxis: { scale: 'log' },
            yAxis: { label: 'Amount' },
          },
        },
        [WAREHOUSE],
        [COUNT, TOTAL],
      ).scatter,
    ).toEqual({
      category: 'wh',
      x: 'orders',
      y: 'total',
      xAxis: { scale: 'log' },
      yAxis: { label: 'Amount' },
    });
  });

  /** A scatter measures two different metrics, one per axis. */
  it('gives a scatter two different metrics', () => {
    expect(
      fitChartSlots({ type: 'scatter' }, [WAREHOUSE], [COUNT, TOTAL]).scatter,
    ).toEqual({ category: 'wh', x: 'orders', y: 'total' });
  });

  /**
   * A sparkline needs exactly one time dimension and a headline that adds up,
   * because over a trend the headline is the buckets summed.
   */
  it('gives a metric card a trend only where one can be drawn', () => {
    expect(fitChartSlots({ type: 'metric' }, [MONTH], [COUNT]).metric).toEqual({
      metric: 'orders',
      trend: { x: 'month' },
    });
    // An average does not add up, so the buckets cannot make a headline.
    expect(fitChartSlots({ type: 'metric' }, [MONTH], [AVERAGE]).type).toBe(
      'bar',
    );
    // A card is one number, so a dimension it cannot draw as a sparkline
    // moves it to a family that can address one.
    expect(fitChartSlots({ type: 'metric' }, [WAREHOUSE], [COUNT])).toEqual({
      type: 'bar',
      cartesian: { x: 'wh', series: [{ metric: 'orders' }] },
    });
  });

  /**
   * Removing the last dimension is a change to the question, not to the
   * chart, so the chart follows rather than turning the config red: there is
   * one family that draws an ungrouped aggregation.
   */
  it('becomes a card when the last dimension goes', () => {
    const bar = fitChartSlots({ type: 'bar' }, [WAREHOUSE], [COUNT, TOTAL]);

    const none = fitChartSlots(bar, [], [COUNT, TOTAL]);
    expect(none.type).toBe('metric');
    expect(none.metric).toEqual({ metric: 'orders' });
    expect(issuesOf(none, [], [COUNT, TOTAL])).toEqual([]);
  });

  /**
   * Stages come from metrics when there is nothing to group by, and from the
   * values of the one dimension otherwise — whose business order is data the
   * kernel has never seen, so one already written down is kept.
   */
  it('stages a funnel from whichever the shape offers', () => {
    expect(
      fitChartSlots({ type: 'funnel' }, [], [COUNT, TOTAL]).funnel,
    ).toEqual({
      stages: {
        from: 'metrics',
        items: [{ metric: 'orders' }, { metric: 'total' }],
      },
    });

    const staged: ChartSpec = {
      type: 'funnel',
      funnel: {
        stages: {
          from: 'group',
          category: 'wh',
          value: 'orders',
          order: ['CN', 'JP'],
        },
        orientation: 'horizontal',
      },
    };
    expect(fitChartSlots(staged, [WAREHOUSE], [COUNT]).funnel).toEqual(
      staged.funnel,
    );

    // Metric stages are a hand-made order too, so the list the spec holds
    // stands and a metric it has never named joins at the end — one that
    // adds up: an average is no stage of a funnel.
    const ordered: ChartSpec = {
      type: 'funnel',
      funnel: {
        stages: {
          from: 'metrics',
          items: [{ metric: 'total' }],
        },
      },
    };
    expect(
      fitChartSlots(ordered, [], [COUNT, AVERAGE, TOTAL]).funnel?.stages,
    ).toEqual({
      from: 'metrics',
      items: [{ metric: 'total' }, { metric: 'orders' }],
    });
  });

  /**
   * A funnel is how many entered and how many remained: its stages add up
   * (`chart.funnel.not-additive`). A lead that does not — an average, a
   * distinct count — gives way to the first metric that does, rather than
   * the funnel refusing; a stage that does not leaves the list.
   */
  it('measures a funnel with what adds up, the first of it when the lead does not', () => {
    const averaged: ChartSpec = {
      type: 'funnel',
      funnel: {
        stages: {
          from: 'group',
          category: 'wh',
          value: 'average',
          order: ['CN', 'JP'],
        },
      },
    };
    expect(
      fitChartSlots(averaged, [WAREHOUSE], [AVERAGE, COUNT, TOTAL]).funnel
        ?.stages,
    ).toMatchObject({ value: 'orders', order: ['CN', 'JP'] });
    // Nothing adds up: the slot is left empty for validation to name.
    expect(
      fitChartSlots(averaged, [WAREHOUSE], [AVERAGE]).funnel?.stages,
    ).toMatchObject({ value: '' });
    // A bar chart of the average picked as a funnel measures the count.
    const bars = fitChartSlots({ type: 'bar' }, [WAREHOUSE], [AVERAGE, COUNT]);
    expect(
      fitChartSlots(
        switchChartType(bars, 'funnel'),
        [WAREHOUSE],
        [AVERAGE, COUNT],
      ).funnel?.stages,
    ).toMatchObject({ value: 'orders' });
    // Metric stages drop the average they named.
    const staged: ChartSpec = {
      type: 'funnel',
      funnel: {
        stages: {
          from: 'metrics',
          items: [{ metric: 'average' }, { metric: 'orders' }],
        },
      },
    };
    expect(fitChartSlots(staged, [], [AVERAGE, COUNT]).funnel?.stages).toEqual({
      from: 'metrics',
      items: [{ metric: 'orders' }],
    });
  });

  it('keeps a stage listed twice once', () => {
    const twice: ChartSpec = {
      type: 'funnel',
      funnel: {
        stages: {
          from: 'group',
          category: 'wh',
          value: 'orders',
          order: ['CN', 'CN', 'JP'],
        },
      },
    };
    expect(
      fitChartSlots(twice, [WAREHOUSE], [COUNT]).funnel?.stages,
    ).toMatchObject({ order: ['CN', 'JP'] });
  });

  it('clears a funnel stage order when its stage dimension is replaced, so old stages never draw as 0', () => {
    const status: AnalysisGroup = {
      type: AggregationGroupType.TERMS,
      field: 'status',
      alias: 'status',
    };
    const staged: ChartSpec = {
      type: 'funnel',
      funnel: {
        stages: {
          from: 'group',
          category: 'status',
          value: 'orders',
          order: ['NEW', 'PAID'],
          cumulative: true,
        },
        orientation: 'horizontal',
      },
    };
    // Adding a second dimension while `status` stays keeps the order.
    const withSecond = fitChartSlots(staged, [status, WAREHOUSE], [COUNT]);
    expect(withSecond.funnel?.stages).toEqual({
      from: 'group',
      category: 'status',
      value: 'orders',
      order: ['NEW', 'PAID'],
      cumulative: true,
    });
    // Removing `status` replaces the stage dimension with `wh`: the old order
    // goes so `withStagesFrom` can fill from the new dimension's rows.
    const replaced = fitChartSlots(withSecond, [WAREHOUSE], [COUNT]);
    expect(replaced.funnel).toEqual({
      stages: {
        from: 'group',
        category: 'wh',
        value: 'orders',
        order: [],
        cumulative: true,
      },
      orientation: 'horizontal',
    });
    expect(
      withStagesFrom(replaced, [
        { wh: 'SH', orders: 7 },
        { wh: 'BJ', orders: 3 },
      ]).funnel?.stages,
    ).toMatchObject({
      category: 'wh',
      order: ['SH', 'BJ'],
    });
  });

  it('carries every other family over untouched', () => {
    const chosen: ChartSpec = {
      type: 'pie',
      pie: { category: 'wh', value: 'orders' },
      heatmap: { x: 'stale', y: 'stale', value: 'stale' },
      legend: 'right',
    };

    const fitted = fitChartSlots(chosen, [WAREHOUSE], [COUNT]);
    expect(fitted.heatmap).toEqual(chosen.heatmap);
    expect(fitted.legend).toBe('right');
  });

  it('leaves a type it does not know alone', () => {
    const unknown = { type: 'chord' as ChartType };

    expect(fitChartSlots(unknown, [WAREHOUSE], [COUNT])).toBe(unknown);
  });
});

/**
 * Picking another type changes how the numbers are drawn, not which numbers
 * (the user's 2026-09-23 decision, audit P0-10): bars of the amount turned
 * into a pie used to become a pie of the record count.
 */
describe('a type switch keeps the metric', () => {
  const groups = [WAREHOUSE];
  const metrics = [COUNT, TOTAL];
  const bars: ChartSpec = {
    type: 'bar',
    cartesian: { x: 'wh', series: [{ metric: 'total' }] },
  };
  const switched = (chart: ChartSpec, type: ChartType) =>
    fitChartSlots(switchChartType(chart, type), groups, metrics);

  it('leaves the legend it was set for behind, and keeps it within a family (R2-P1-2)', () => {
    const quiet: ChartSpec = { ...bars, legend: 'none' };
    // A pie's slices wear their shares only: the legend is their key.
    expect(switchChartType(quiet, 'pie').legend).toBeUndefined();
    expect(switchChartType(quiet, 'line').legend).toBe('none');
    expect(switchChartType({ ...bars, legend: 'bottom' }, 'area').legend).toBe(
      'bottom',
    );
  });

  it('reads the metric a chart is about off its first mark', () => {
    expect(leadMetric(bars)).toBe('total');
    expect(
      leadMetric({ type: 'pie', pie: { category: 'wh', value: 'orders' } }),
    ).toBe('orders');
    expect(leadMetric({ type: 'pie' })).toBeUndefined();
    expect(leadMetric({ type: 'metric', metric: { metric: 'total' } })).toBe(
      'total',
    );
    expect(
      leadMetric({
        type: 'heatmap',
        heatmap: { x: 'wh', y: 'month', value: 'total' },
      }),
    ).toBe('total');
    expect(
      leadMetric({
        type: 'scatter',
        scatter: { category: 'wh', x: 'total', y: 'orders' },
      }),
    ).toBe('total');
    expect(
      leadMetric({
        type: 'funnel',
        funnel: {
          stages: { from: 'metrics', items: [{ metric: 'orders' }] },
        },
      }),
    ).toBe('orders');
  });

  it('carries it into a heatmap and onto a scatter’s horizontal measure', () => {
    const two = [WAREHOUSE, MONTH];
    const heat = fitChartSlots(
      switchChartType(bars, 'heatmap'),
      two,
      metrics,
    ).heatmap;
    expect(heat?.value).toBe('total');
    const visited: ChartSpec = {
      ...bars,
      heatmap: { x: 'wh', y: 'month', value: 'orders' },
    };
    expect(switchChartType(visited, 'heatmap').heatmap).toEqual({
      x: 'wh',
      y: 'month',
      value: 'total',
    });

    // A scatter reads two measures; the lead takes the horizontal one,
    // unless it already is the vertical one — a point plotted against
    // itself is a diagonal line.
    const scattered: ChartSpec = {
      ...bars,
      scatter: { category: 'wh', x: 'orders', y: 'average' },
    };
    expect(switchChartType(scattered, 'scatter').scatter?.x).toBe('total');
    expect(
      switchChartType(
        { ...bars, scatter: { category: 'wh', x: 'orders', y: 'total' } },
        'scatter',
      ).scatter,
    ).toEqual({ category: 'wh', x: 'orders', y: 'total' });
  });

  it('makes it the one series of a pivot', () => {
    const pie: ChartSpec = {
      type: 'pie',
      pie: { category: 'wh', value: 'total' },
      cartesian: {
        x: 'wh',
        splitBy: 'month',
        series: [{ metric: 'orders', axis: 'right' }],
      },
    };
    expect(switchChartType(pie, 'bar').cartesian?.series).toEqual([
      { metric: 'total', axis: 'right' },
    ]);
  });

  it('carries it into a family never visited', () => {
    const three = [COUNT, AVERAGE, TOTAL];
    expect(switched(bars, 'pie').pie?.value).toBe('total');
    expect(
      fitChartSlots(switchChartType(bars, 'funnel'), groups, three).funnel
        ?.stages,
    ).toEqual({
      from: 'group',
      category: 'wh',
      value: 'total',
      order: [],
    });
    expect(
      fitChartSlots(switchChartType(bars, 'scatter'), groups, three).scatter,
    ).toEqual({
      category: 'wh',
      x: 'total',
      y: 'orders',
    });

    // Two dimensions: a heatmap of `total` switched to split bars for the
    // first time keeps `total` as the one pivoted series.
    const heatmap: ChartSpec = {
      type: 'heatmap',
      heatmap: { x: 'wh', y: 'month', value: 'total' },
    };
    const splitBars = fitChartSlots(
      switchChartType(heatmap, 'bar'),
      [WAREHOUSE, MONTH],
      three,
    );
    expect(splitBars.cartesian?.splitBy).toBe('month');
    expect(splitBars.cartesian?.series.map(series => series.metric)).toEqual([
      'total',
    ]);

    // One dimension without a split: unvisited bars still draw every metric,
    // carry no synthetic `splitBy`, and honor an explicit `series` merged over
    // the switch (as `wow-ai-tools` `mergeChartSpec` does).
    const pie: ChartSpec = {
      type: 'pie',
      pie: { category: 'wh', value: 'total' },
    };
    const pieToBar = switchChartType(pie, 'bar');
    expect(pieToBar.cartesian?.splitBy).toBeUndefined();
    expect(
      fitChartSlots(pieToBar, groups, three).cartesian?.series.map(
        series => series.metric,
      ),
    ).toEqual(['orders', 'average', 'total']);
    const withExplicitSeries: ChartSpec = {
      ...pieToBar,
      cartesian: { ...pieToBar.cartesian!, series: [{ metric: 'average' }] },
    };
    expect(
      fitChartSlots(withExplicitSeries, groups, three).cartesian?.series.map(
        series => series.metric,
      ),
    ).toEqual(['average']);
    const withOrientation: ChartSpec = {
      ...pieToBar,
      cartesian: { ...pieToBar.cartesian!, orientation: 'horizontal' },
    };
    const oriented = fitChartSlots(withOrientation, groups, three).cartesian;
    expect(oriented?.orientation).toBe('horizontal');
    expect(oriented?.series.map(series => series.metric)).toEqual([
      'orders',
      'average',
      'total',
    ]);

    // Non-additive lead falls back to the first additive metric on a funnel.
    const averages: ChartSpec = {
      type: 'bar',
      cartesian: { x: 'wh', series: [{ metric: 'average' }] },
    };
    expect(
      fitChartSlots(switchChartType(averages, 'funnel'), groups, three).funnel
        ?.stages,
    ).toMatchObject({
      from: 'group',
      value: 'orders',
    });
  });

  it('carries it into a family visited before, keeping the rest', () => {
    const visited: ChartSpec = {
      ...bars,
      pie: { category: 'wh', value: 'orders', donut: true },
    };
    const pie = switched(visited, 'pie').pie;
    expect(pie?.value).toBe('total');
    expect(pie?.donut).toBe(true);

    // Visited group-backed funnel keeps its stage order and cumulative flag.
    const visitedFunnel: ChartSpec = {
      ...bars,
      funnel: {
        stages: {
          from: 'group',
          category: 'wh',
          value: 'orders',
          order: ['SH', 'BJ'],
          cumulative: true,
        },
      },
    };
    expect(switched(visitedFunnel, 'funnel').funnel?.stages).toEqual({
      from: 'group',
      category: 'wh',
      value: 'total',
      order: ['SH', 'BJ'],
      cumulative: true,
    });

    // Visited metric-backed funnel keeps its stage items untouched.
    const metricFunnel: ChartSpec = {
      ...bars,
      funnel: {
        stages: {
          from: 'metrics',
          items: [{ metric: 'orders' }, { metric: 'total' }],
        },
      },
    };
    expect(switchChartType(metricFunnel, 'funnel').funnel).toEqual(
      metricFunnel.funnel,
    );

    // Visited unsplit bars that already draw the lead metric stay unchanged.
    const alreadyDrawn: ChartSpec = {
      type: 'pie',
      pie: { category: 'wh', value: 'total' },
      cartesian: {
        x: 'wh',
        series: [{ metric: 'orders' }, { metric: 'total' }],
      },
    };
    expect(
      switchChartType(alreadyDrawn, 'bar').cartesian?.series.map(s => s.metric),
    ).toEqual(['orders', 'total']);
  });

  it('brings it back to the bars, at the front of the list', () => {
    const pie: ChartSpec = {
      type: 'pie',
      pie: { category: 'wh', value: 'total' },
      cartesian: { x: 'wh', series: [{ metric: 'orders' }] },
    };
    expect(
      switched(pie, 'bar').cartesian?.series.map(series => series.metric),
    ).toEqual(['total', 'orders']);
  });

  it('leaves the fit to fall back where the new family cannot measure it', () => {
    // A card over a trend headlines the buckets' whole: an average does not
    // add up, so the card takes the first metric that does.
    const averages: ChartSpec = {
      type: 'bar',
      cartesian: { x: 'month', series: [{ metric: 'average' }] },
    };
    const card = fitChartSlots(
      switchChartType(averages, 'metric'),
      [MONTH],
      [AVERAGE, COUNT],
    );
    expect(card.metric?.metric).toBe('orders');
  });

  it('keeps a metric card valid with a trend when a date group is added over an untrendable comparison (#10775)', () => {
    const compared: ChartSpec = {
      type: 'metric',
      metric: {
        metric: 'total',
        compare: { metric: 'average', mode: 'delta' },
      },
    };
    const fitted = fitChartSlots(compared, [MONTH], [TOTAL, AVERAGE]);
    expect(issuesOf(fitted, [MONTH], [TOTAL, AVERAGE])).toEqual([]);
    expect(fitted.type).toBe('metric');
    expect(fitted.metric?.trend?.x).toBe('month');
    expect(fitted.metric?.compare).toBeUndefined();

    // A trendable comparison stays alongside the trend.
    const trendableCompare: ChartSpec = {
      type: 'metric',
      metric: {
        metric: 'total',
        compare: { metric: 'orders', mode: 'delta' },
      },
    };
    const kept = fitChartSlots(trendableCompare, [MONTH], [COUNT, TOTAL]);
    expect(issuesOf(kept, [MONTH], [COUNT, TOTAL])).toEqual([]);
    expect(kept.metric?.compare).toEqual({ metric: 'orders', mode: 'delta' });
    expect(kept.metric?.trend?.x).toBe('month');
  });

  it('tops up radar and parallel axes to three when dropping a metric leaves fewer (#10775)', () => {
    const metric = (alias: string): AnalysisMetric => ({
      alias,
      type: AggregationMetricType.COUNT,
    });
    const a = metric('a');
    const b = metric('b');
    const c = metric('c');
    const d = metric('d');
    const e = metric('e');

    const radar: ChartSpec = {
      type: 'radar',
      radar: { category: 'wh', metrics: ['a', 'b', 'c'] },
    };
    const fittedRadar = fitChartSlots(radar, [WAREHOUSE], [a, b, d]);
    expect(issuesOf(fittedRadar, [WAREHOUSE], [a, b, d])).toEqual([]);
    expect(fittedRadar.radar?.metrics).toEqual(['a', 'b', 'd']);

    // Tops up only to three rather than pulling in every remaining quantity.
    const toppedToThree = fitChartSlots(radar, [WAREHOUSE], [a, b, d, e]);
    expect(issuesOf(toppedToThree, [WAREHOUSE], [a, b, d, e])).toEqual([]);
    expect(toppedToThree.radar?.metrics).toEqual(['a', 'b', 'd']);

    // Already three surviving axes stay as chosen.
    const keptThree = fitChartSlots(radar, [WAREHOUSE], [a, b, c, d]);
    expect(keptThree.radar?.metrics).toEqual(['a', 'b', 'c']);

    const parallel: ChartSpec = {
      type: 'parallel',
      parallel: { category: 'wh', metrics: ['a', 'b', 'c'] },
    };
    const fittedParallel = fitChartSlots(parallel, [WAREHOUSE], [a, b, d]);
    expect(issuesOf(fittedParallel, [WAREHOUSE], [a, b, d])).toEqual([]);
    expect(fittedParallel.parallel?.metrics).toEqual(['a', 'b', 'd']);
  });
});
