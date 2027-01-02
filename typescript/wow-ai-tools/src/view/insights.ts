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

import type { ToolJsonObject } from '../core/contract.js';
import type {
  CartesianData,
  ChartData,
  HeatmapData,
} from '@ahoo-wang/wow-view-engine';
import type { AnalysisViewConfig } from '@ahoo-wang/wow-view-engine';
import { stageValue } from '@ahoo-wang/wow-view-engine/spi';
import { stepValue } from '@ahoo-wang/wow-view-engine/spi';
import { maskMetricLabel, type WithholdsPath } from './withheldConditions.js';
import { toToolJson, toToolJsonObject } from './text.js';
import { AggregationGroupTypes } from './wire.js';

const MAX_ITEMS = 10;

function extractCartesianInsights(chart: CartesianData): ToolJsonObject {
  return toToolJsonObject({
    type: chart.type,
    chart: chart.chart,
    pointCount: chart.points.length,
    timeline: chart.timeline ?? false,
    seriesCount: chart.series.length,
    series: chart.series.slice(0, MAX_ITEMS).map(series => ({
      key: series.key,
      label: maskMetricLabel(series.label),
      metric: series.metric,
      other: series.other ?? false,
    })),
    extremes: chart.extremes ?? null,
    references: chart.references ?? [],
    derivedSummaries: (chart.derived ?? []).map(line => {
      const valid = line.values.filter(
        (value): value is number =>
          typeof value === 'number' && Number.isFinite(value),
      );
      return {
        kind: line.kind,
        metric: line.metric,
        first: valid[0] ?? null,
        last: valid[valid.length - 1] ?? null,
        count: valid.length,
      };
    }),
    unfinished: chart.unfinished ?? null,
    // The periods the extremes, references and trend were read without.
    partial: chart.partial ?? [],
    gaps: chart.gaps ?? [],
    crowded: chart.crowded ?? false,
  });
}

function extractHeatmapInsights(chart: HeatmapData): ToolJsonObject {
  const topCells: { x: unknown; y: unknown; value: number }[] = [];
  for (let yIdx = 0; yIdx < chart.cells.length; yIdx += 1) {
    const row = chart.cells[yIdx];
    for (let xIdx = 0; xIdx < row.length; xIdx += 1) {
      const val = row[xIdx];
      if (typeof val === 'number' && Number.isFinite(val)) {
        topCells.push({
          x: chart.xs[xIdx],
          y: chart.ys[yIdx],
          value: val,
        });
      }
    }
  }
  topCells.sort((left, right) => right.value - left.value);
  return toToolJsonObject({
    type: chart.type,
    xCount: chart.xs.length,
    yCount: chart.ys.length,
    topCells: topCells.slice(0, MAX_ITEMS),
  });
}

/** What the engine marks a chart with where it is not the whole answer. */
const MARKS = [
  'omitted',
  'unmeasured',
  'uncertain',
  'unfinished',
  'totalUnmeasured',
] as const;

/**
 * Extracts a compact, token-efficient insight summary from a shaped
 * `ChartData` object without duplicating raw `rows` or full `chart.points`,
 * with every mark of {@link MARKS} the chart carries, whatever its family.
 */
export function extractChartInsights(
  chart: ChartData | undefined,
  options?: { readonly cutPeriods?: readonly unknown[] },
): ToolJsonObject | undefined {
  if (!chart) return undefined;
  const marked = chart as Partial<Record<(typeof MARKS)[number], unknown>>;
  return toToolJsonObject({
    ...Object.fromEntries(MARKS.map(mark => [mark, marked[mark]])),
    ...familyInsights(chart, options?.cutPeriods),
  });
}

function familyInsights(
  chart: ChartData,
  cutPeriods?: readonly unknown[],
): ToolJsonObject {
  switch (chart.type) {
    case 'metric':
      return toToolJsonObject({
        type: chart.type,
        headline: chart.value,
        measured: chart.measured,
        target: chart.target,
        compare: chart.compare,
        period: chart.period,
        whole: chart.whole,
        wholeUnknown: chart.wholeUnknown,
        cut: chart.cut,
        mixedCurrency: chart.mixedCurrency,
        trendPoints: chart.trend?.length,
      });

    case 'funnel':
      return toToolJsonObject({
        type: chart.type,
        cumulative: chart.cumulative ?? false,
        largestDropIndex: chart.largestDrop ?? null,
        largestDropStage:
          chart.largestDrop !== undefined
            ? maskMetricLabel(chart.stages[chart.largestDrop]?.label ?? '') ||
              null
            : null,
        stageCount: chart.stages.length,
        stages: chart.stages.slice(0, MAX_ITEMS).map(stage => ({
          label: maskMetricLabel(stage.label),
          value: stageValue(stage),
          conversion: stage.conversion ?? null,
          share: stage.share ?? null,
          drop: stage.drop ?? null,
        })),
      });

    case 'gauge':
      return toToolJsonObject({
        type: chart.type,
        value: chart.value,
        target: chart.target ?? null,
        reached: chart.reached ?? null,
        min: chart.min,
        max: chart.max,
        beyond: chart.beyond ?? null,
      });

    case 'cartesian':
      return extractCartesianInsights(chart);

    case 'pie': {
      const total = chart.slices.reduce((sum, slice) => sum + slice.value, 0);
      return toToolJsonObject({
        type: chart.type,
        sliceCount: chart.slices.length,
        total,
        omitted: chart.omitted ?? 0,
        // Groups not above zero are no slice (#9933): the total and the
        // shares are of the slices above zero, as the drawing's are.
        notAboveZero: chart.notAboveZero ?? 0,
        topSlices: chart.slices.slice(0, MAX_ITEMS).map(slice => ({
          category: toToolJson(slice.category),
          value: slice.value,
          share: total > 0 ? slice.value / total : null,
          other: slice.other ?? false,
        })),
      });
    }

    case 'waterfall':
      return toToolJsonObject({
        type: chart.type,
        stepCount: chart.steps.length,
        total: chart.total ?? null,
        totalWhole: chart.totalWhole ?? false,
        totalPartial: chart.totalPartial ?? false,
        steps: chart.steps.slice(0, MAX_ITEMS).map(step => ({
          x: toToolJson(step.x),
          value: stepValue(step),
          start: step.start,
          end: step.end,
        })),
      });

    case 'boxplot':
      return toToolJsonObject({
        type: chart.type,
        boxCount: chart.boxes.length,
        approximate: chart.approximate ?? false,
        boxes: chart.boxes.slice(0, MAX_ITEMS).map(box => ({
          group: toToolJson(box.group),
          low: box.low,
          q1: box.q1,
          median: box.median,
          q3: box.q3,
          high: box.high,
        })),
      });

    case 'heatmap':
      return extractHeatmapInsights(chart);

    case 'scatter':
      return toToolJsonObject({
        type: chart.type,
        pointCount: chart.points.length,
        omitted: chart.omitted ?? 0,
        sample: chart.points.slice(0, MAX_ITEMS),
      });

    case 'treemap':
      return toToolJsonObject({
        type: chart.type,
        tileCount: chart.tiles.length,
        topTiles: chart.tiles.slice(0, MAX_ITEMS),
      });

    case 'candlestick':
      return toToolJsonObject({
        type: chart.type,
        candleCount: chart.candles.length,
        latest: chart.candles[chart.candles.length - 1] ?? null,
      });

    case 'radar':
    case 'parallel':
      return toToolJsonObject({
        type: chart.type,
        axisCount: chart.metrics.length,
        profileCount: chart.profiles.length,
        metrics: chart.metrics.slice(0, MAX_ITEMS),
      });

    case 'sankey':
      return toToolJsonObject({
        type: chart.type,
        nodeCount: chart.nodes.length,
        linkCount: chart.links.length,
        topLinks: [...chart.links]
          .sort((left, right) => right.value - left.value)
          .slice(0, MAX_ITEMS),
      });

    case 'sunburst':
    case 'tree':
      return toToolJsonObject({
        type: chart.type,
        rootCount: chart.nodes.length,
        depth: chart.depth,
      });

    case 'calendar': {
      const excluded = new Set<unknown>(cutPeriods ?? []);
      if (chart.unfinished !== undefined) excluded.add(chart.unfinished.at);
      const finished =
        excluded.size === 0
          ? chart.days
          : chart.days.filter(day => !excluded.has(day.at));
      const vals = finished.map(day => day.value);
      return toToolJsonObject({
        type: chart.type,
        dayCount: chart.days.length,
        years: chart.years,
        min: vals.length > 0 ? Math.min(...vals) : null,
        max: vals.length > 0 ? Math.max(...vals) : null,
      });
    }

    case 'themeRiver':
      return toToolJsonObject({
        type: chart.type,
        streamCount: chart.streams.length,
      });

    case 'map':
      return toToolJsonObject({
        type: chart.type,
        regionCount: chart.regions.length,
        topRegions: [...chart.regions]
          .sort((left, right) => right.value - left.value)
          .slice(0, MAX_ITEMS),
      });
  }
}

/** The question a board panel's answer ran as (`answerOnPanel`). */
export interface BoardAnswer {
  readonly config: AnalysisViewConfig;
  /** The fields the board withholds a value on in its scope. */
  readonly withheld: ReadonlySet<string>;
}

/**
 * The insights a tool may show of an analysis's chart: none, only that they
 * are withheld, where a group or metric of the chart is over a withheld field,
 * since categories, series and values would show it; and, of a board's answer
 * over withheld dates, not those {@link toldByRange}, for the caller to say so.
 */
export function chartInsightsShown(
  chart: ChartData | undefined,
  config: AnalysisViewConfig,
  withholdsAlias: WithholdsPath,
  answer: BoardAnswer | undefined,
  columns?: readonly {
    readonly alias: string;
    readonly cutPeriods?: readonly unknown[];
  }[],
): ToolJsonObject | undefined {
  const dateAlias =
    chart?.type === 'calendar' ? config.chart.calendar?.date : undefined;
  const cutPeriods = dateAlias
    ? columns?.find(col => col.alias === dateAlias)?.cutPeriods
    : undefined;
  const insights = extractChartInsights(chart, { cutPeriods });
  if (!chart || !insights) return undefined;
  if (chartShowsSensitive(config, withholdsAlias))
    return toToolJsonObject({ type: chart.type, withheld: WITHHELD });
  const left = answer ? toldByRange(chart, answer) : [];
  return Object.fromEntries(
    Object.entries(insights).filter(([name]) => !left.includes(name)),
  );
}

/**
 * The insights left out of `chart` where the range of a date is withheld, as
 * they are read off the range and not the rows: which period a headline is,
 * which are cut short or under way, and, as an axis runs out to the ends of its
 * range, how many it has and what is read along it. Two stay though the range
 * may move them, for they are the card itself: its headline, and what that is
 * compared with (`compare`), which says when the two do not match.
 */
function toldByRange(chart: ChartData, answer: BoardAnswer): readonly string[] {
  const { chart: spec } = answer.config;
  const dates = withheldDates(answer);
  const along = (axis: string | undefined, ...names: readonly string[]) =>
    axis !== undefined && dates.includes(axis) ? names : [];
  switch (chart.type) {
    case 'cartesian':
      return along(
        spec.cartesian?.x,
        'pointCount',
        'timeline',
        'extremes',
        'references',
        'derivedSummaries',
        'unfinished',
        'partial',
        'gaps',
      );
    case 'heatmap':
      return [
        ...along(spec.heatmap?.x, 'xCount'),
        ...along(spec.heatmap?.y, 'yCount'),
      ];
    case 'calendar':
      return along(spec.calendar?.date, 'min', 'max', 'unfinished');
    default:
      return dates.length > 0 ? ['period', 'trendPoints', 'unfinished'] : [];
  }
}

/** The dates an answer groups by whose range the board withholds, by alias. */
function withheldDates({ config, withheld }: BoardAnswer): readonly string[] {
  return config.groups
    .filter(
      group =>
        group.type === AggregationGroupTypes.DATE_HISTOGRAM &&
        withheld.has(group.field),
    )
    .map(group => group.alias);
}

/**
 * Whether the periods of an answer's dates are withheld: they are read off the
 * conditions on the date grouped by, so they tell one that a board withholds. A
 * condition on another field says nothing of them.
 */
export function withholdsPeriods(answer: BoardAnswer | undefined): boolean {
  return answer !== undefined && withheldDates(answer).length > 0;
}

/**
 * What is said in place of the periods {@link withholdsPeriods} holds back:
 * also those under a condition the board no longer sets, as nothing says any
 * more whether the filter that set it is a shown one.
 */
export const PERIODS_WITHHELD =
  'The dates this answer ran under are withheld, or may be now that the board has moved on: a headline and what it is compared with may be one period, not the whole, a period may be cut short or under way, and what a chart reads along the dates is left out.';

/** Why a chart's figures are not shown. */
export const WITHHELD =
  'The chart shows a sensitive field, so its figures are not shown.';

/** Whether a group or metric of `config` is over a withheld field. */
export function chartShowsSensitive(
  config: AnalysisViewConfig,
  withholdsAlias: WithholdsPath,
): boolean {
  return [
    ...config.groups.map(group => group.alias),
    ...config.metrics.map(metric => metric.alias),
  ].some(alias => withholdsAlias(alias));
}
