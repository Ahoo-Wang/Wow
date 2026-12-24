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

import { cartesianCurrencyAt } from '../../analysis/chartCurrencies.js';
import {
  peaksOnlyLabels,
  valueLabelsOn,
  type CartesianData,
  type PlacedLine,
} from '../../analysis/index.js';
import type { ChartSpec } from '../../model/index.js';
import { logScaleFits } from '../../analysis/logScale.js';
import { allWhole, axisId, categoryTick, formatShare } from './axis.js';
import { LARGE_FROM } from './cartesianZoom.js';
import type {
  ChangeAmount,
  ColumnTitle,
  FilledNote,
  SeriesName,
  ToneOf,
  ValueLabel,
} from './family.js';
import type { MarkWords } from './markWords.js';
import { measureText } from './measure.js';
import { exact, sharedScales, type NiceScale } from './scale.js';
import {
  derivedLines,
  drawnSeries,
  reachOf,
  stackTotals,
  withoutHidden,
  type CartesianBands,
  type DrawnDerived,
  type DrawnSeries,
} from './cartesianSeries.js';
import { hasBound, zeroBasedAxes } from './cartesianBounds.js';
import { stackPlan, stacksOf } from './cartesianStacks.js';

export { drawnSeries, withoutHidden, type DrawnSeries };

/** What a cartesian drawing reads besides its data. */
export interface CartesianContext {
  spec?: ChartSpec;
  label: ValueLabel;
  change?: ChangeAmount;
  column: ColumnTitle;
  /**
   * What a pivoted series is called (`useSeriesName`): 「新客：是」 for a
   * split by a yes/no field; left out, its value as its column reads it.
   */
  seriesName?: SeriesName;
  /**
   * The tone a split value's option gives it (`useToneOf`): a series split
   * by a toned enum wears its tone's colour, as the pie's slice and the
   * value's badge do (`heldTones`).
   */
  toneOf?: ToneOf;
  locale?: string;
  /** Whether the marks grow into place (`useChartMotion`). */
  animate: boolean;
  /** Whether a press on a mark opens the follow-up menu. */
  pickable: boolean;
  /**
   * The category ticks written short, one per point, where the axis is a
   * date bucket (`shortDateTicks`); a point with none is written as its
   * column reads it. The tooltip still names the whole bucket.
   */
  ticks?: readonly (string | undefined)[];
  /**
   * The short ticks of some of the axis's buckets, as `ticks` writes all of
   * them: where a thinned axis names every few, the year is written where
   * it changes among the ones named, not among all (`datedFit`).
   */
  tickFor?: (values: readonly unknown[]) => (string | undefined)[] | undefined;
  /**
   * What joins two column titles into one axis title, 「、」 or ", " — an
   * axis of a two-axis chart that measures several metrics names them all.
   */
  join?: string;
  /** A filled-in value as the tooltip says it (`useFilledNote`). */
  filled?: FilledNote;
  /**
   * The series the reader switched off in the legend, by key. They keep
   * their colour and their place in the legend, and are drawn nowhere else:
   * not as marks, not in a stack's shares or totals, not on a scale, not in
   * the tooltip — the axis is fitted to what is left (D33 batch A).
   */
  hidden?: ReadonlySet<string>;
  /**
   * What a change in the tooltip is measured against, 「较上一期」: given,
   * a time axis's tooltip says how each number moved from the bucket
   * before (`bucketChange`); left out, it says only the numbers.
   */
  against?: string;
  /**
   * Whether a long axis also zooms by gesture — a pinch, Ctrl + wheel — as
   * well as by its slider (`zoomOption`): a workbench's chart, not a
   * dashboard panel's or a read-only embedding's.
   */
  zoomGestures?: boolean;
  /**
   * Whether a drag along the axis brushes a stretch of it for the follow-up
   * menu (D33 Q52, `brushOption`): a time axis whose marks are pressable.
   */
  brushes?: boolean;
  /**
   * What the marks drawn over the chart say (D33 batch B): a derived line's
   * name, a statistic line's caption, the words by the highest and lowest
   * points. Left out, those say nothing but their numbers.
   */
  words?: MarkWords;
}

type Side = 'left' | 'right';

/**
 * The widest a category name is drawn upright before the bars lie on their
 * side, in pixels at the page's 12px: some eight CJK characters or a dozen
 * Latin ones. Past it the names slant, and a slanted name of a ranking is
 * read with the head tilted — Metabase and every BI tool turn such a chart
 * into a row chart instead (2026-09-23 audit).
 */
export const LONG_NAME = 96;

/**
 * Whether a bar chart lies on its side: as the analyst said, and — where
 * they said nothing — when a category's name is too long to stand under
 * its bar. A time axis never does: dates read left to right, and they are
 * short. Lines, areas and combos stay upright: a line lying on its side is
 * no line chart anyone reads.
 */
export function drawsHorizontal(
  spec: ChartSpec | undefined,
  names: readonly string[],
  dated: boolean,
  measure: (text: string) => number = text => measureText(text),
): boolean {
  const orientation = spec?.cartesian?.orientation;
  if (orientation !== undefined) return orientation === 'horizontal';
  return (
    spec?.type === 'bar' &&
    !dated &&
    names.some(name => measure(categoryTick(name)) > LONG_NAME)
  );
}

/**
 * Everything a cartesian chart decides before it knows its theme or its
 * size: which way it lies, its series and their stacks, what each mark
 * draws, the scale of each value axis, and the text each label writes.
 * The option (`cartesianOption`) and the size's adjustments
 * (`cartesianFit`) both read it, so the two cannot disagree about, say,
 * which labels there are.
 */
export interface CartesianPlan {
  data: CartesianData;
  context: CartesianContext;
  horizontal: boolean;
  /** The category names, as their column reads them. */
  names: string[];
  /**
   * A category's tick, by its name — the library hands a tick its name and
   * an index counted from the zoom's first category, so the name is the
   * one to go by: short on a time axis (`ticks`), cut for its axis else.
   */
  tickOf(name: string): string;
  /** The series drawn: every one the legend has not switched off. */
  series: DrawnSeries[];
  /**
   * Every series, switched off or not, in the colour each keeps either way:
   * what the legend lists.
   */
  legend: DrawnSeries[];
  /** The value axes there are: the left, and the right when anything is on it. */
  sides: Side[];
  stackOf(entry: DrawnSeries): string | undefined;
  /** The members of each stack, by the stack's name. */
  stacks: Map<string, DrawnSeries[]>;
  /** Whether a series stands in a stack of more than one. */
  stacked(entry: DrawnSeries): boolean;
  /** Whether a series is drawn as its shares of a 100% stack. */
  asShares(entry: DrawnSeries): boolean;
  shareAt(entry: DrawnSeries, index: number): number | undefined;
  /** What a series draws at one point: its value, or its share. */
  drawnAt(entry: DrawnSeries, index: number): number | null;
  /** A drawn number as text: a share as a percentage, a value as its column. */
  drawnText(entry: DrawnSeries, value: number, index?: number): string;
  /** Whether a series writes its values at all (`valueLabelsOn`). */
  labelled(entry: DrawnSeries): boolean;
  /**
   * Whether a series' bars, left to their default, write only their peak
   * and trough (`peaksOnlyLabels`), as its extremes are marked, rather than
   * a number over every bar: an upright chart of `PEAKS_ONLY_FROM` bars or
   * more that stand on their own and have a peak apart from their trough.
   * Zoomed to fewer than that, every bar on screen writes its number again
   * (`cartesianFit`).
   */
  peaksOnly(entry: DrawnSeries): boolean;
  /**
   * Whether the kernel filled a series' value at one point rather than
   * measured it (`CartesianData.points[].filled`): a known 0, still drawn —
   * the line drops to it, the bar stands at nothing — but never labelled,
   * since a screen of 「0」 buried the bars that have a number (D23, Q14).
   */
  filledAt(entry: DrawnSeries, index: number): boolean;
  /**
   * What a stacked bar's segment writes inside itself at one point: its
   * part — and nothing for a part of nothing, or for the one part a stack
   * has, which is its total and is written over it.
   */
  insideText(entry: DrawnSeries, index: number): string;
  /**
   * The bar stacks that write a total over themselves, and each total:
   * `every` is each stack's sum, `texts` what is written over it — the same,
   * or on a long upright row of stacks left to its default only its highest
   * and lowest, with their words (「最高 ¥4.5万」), as a long row of single
   * bars writes only its peak and trough (`peaksOnly`). Zoomed to fewer
   * stacks than that, `cartesianFit` writes `every` again.
   */
  totals: {
    members: DrawnSeries[];
    texts: string[];
    every: string[];
    peaksOnly: boolean;
  }[];
  /** Every value label written past a mark's end, a total's included. */
  outerTexts: string[];
  /**
   * The value axes' scales, where the chart owns them (`sharedScales`):
   * every axis, unless one carries a bound the analyst set — then the
   * library rounds, and two axes are lined up by its `alignTicks`.
   */
  scales: Partial<Record<Side, NiceScale>>;
  /**
   * The span each value axis runs: owned, or the bounds the option writes
   * for an axis of shares (`sharesReach`), or as far as the marks reach.
   */
  span(side: Side): { min: number; max: number };
  /**
   * The highest and the lowest the marks reach on one axis, and — with
   * `withLines` — its reference lines.
   */
  reach(side: Side, withLines: boolean): { high: number; low: number };
  /** Whether an axis steps in whole numbers only. */
  wholeOn(side: Side): boolean;
  /** Whether an axis measures shares: a 100% stack stands on it. */
  sharesOn(side: Side): boolean;
  /**
   * How far an axis of shares runs: 0 to 100%, past either end only as far
   * as a share drawn on it goes (#7901). A 100% stack's negative part hangs
   * below 0, and a running share passes 100% where a part of the whole is
   * negative.
   */
  sharesReach(side: Side): { high: number; low: number };
  /**
   * Whether an axis is stepped by powers of ten: the spec asks, and every
   * number on it is above zero (`logScaleFits`, D33 batch E).
   */
  logOn(side: Side): boolean;
  /** The axes the spec asks a log scale of and whose numbers refuse it. */
  logRefused: Side[];
  /** Constant reference lines whose value falls outside their axis bounds (#8123). */
  linesOutside: PlacedLine[];
  /** Every value an axis carries: its series' and its reference lines'. */
  valuesOn(side: Side): number[];
  /** The reference lines, where the kernel placed them. */
  lines: PlacedLine[];
  /** The derived lines drawn: every one the legend has not switched off. */
  derived: DrawnDerived[];
  /** Every derived line, switched off or not: what the legend lists. */
  derivedLegend: DrawnDerived[];
  /**
   * Whether a series marks its highest and lowest point: the spec asks or
   * its bars write only those two (`peaksOnly`), the
   * kernel found two to mark, and it stands on its own — a segment of a
   * stack stands at the stack's height, and past `LARGE_FROM` bars there is
   * no mark to hang one on.
   */
  extremesOf(entry: DrawnSeries): { high: number; low: number } | undefined;
}

/**
 * The reference lines where the kernel placed them: a statistic at its
 * number. Only a constant is the analyst's number, and only it may decide
 * that an axis steps in whole numbers.
 * Data shaped elsewhere than `shapeChart` carries none: its constant lines
 * are the spec's as written, a statistic having no number to stand at.
 */
function placedLines(
  data: CartesianData,
  spec: ChartSpec | undefined,
): PlacedLine[] {
  return (
    data.references ??
    (spec?.cartesian?.referenceLines ?? []).flatMap(line =>
      line.statistic === undefined && typeof line.value === 'number'
        ? [{ ...line, value: line.value }]
        : [],
    )
  );
}

/**
 * The value labels written past the marks' ends: each labelled series' that
 * is not a stacked bar or written only at its peaks, and the stacks' totals.
 */
function outerTextsOf(
  {
    data,
    series,
    labelled,
    stacked,
    peaksOnly,
    drawnAt,
    filledAt,
    drawnText,
  }: Pick<
    CartesianPlan,
    | 'data'
    | 'series'
    | 'labelled'
    | 'stacked'
    | 'peaksOnly'
    | 'drawnAt'
    | 'filledAt'
    | 'drawnText'
  >,
  totals: CartesianPlan['totals'],
): string[] {
  return [
    ...series
      // A stacked bar writes its part inside its segment, and a long row
      // of bars only its peak and trough, which their marks write.
      .filter(
        entry => labelled(entry) && !(entry.kind === 'bar' && stacked(entry)),
      )
      .filter(entry => !peaksOnly(entry))
      .flatMap(entry =>
        data.points.map((_point, index) => {
          const value = drawnAt(entry, index);
          return value === null || filledAt(entry, index)
            ? ''
            : drawnText(entry, value, index);
        }),
      ),
    ...totals.flatMap(total => total.texts),
  ];
}

/**
 * A category's tick: the short one given for it, the first where a name
 * repeats, else the name itself cut to a tick (`categoryTick`).
 */
function tickNamer(
  names: readonly string[],
  ticks: CartesianContext['ticks'],
): (name: string) => string {
  const shortTick = new Map<string, string>();
  names.forEach((name, index) => {
    const short = ticks?.[index];
    if (short !== undefined && !shortTick.has(name)) shortTick.set(name, short);
  });
  return (name: string) => shortTick.get(name) ?? categoryTick(name);
}

/** The value axes drawn: the left, and the right where anything stands on it. */
function sidesOf(
  series: readonly DrawnSeries[],
  lines: readonly PlacedLine[],
  derived: readonly DrawnDerived[],
  bands: CartesianBands,
): Side[] {
  const hasRight =
    series.some(entry => entry.side === 'right') ||
    lines.some(line => axisId(line.axis) === 'right') ||
    derived.some(line => line.side === 'right') ||
    bands.some(band => axisId(band.axis) === 'right');
  return hasRight ? ['left', 'right'] : ['left'];
}

/** The scales the chart owns, each under the side it was worked out for. */
function bySide(
  sides: readonly Side[],
  owned: readonly NiceScale[],
): Partial<Record<Side, NiceScale>> {
  const scales: Partial<Record<Side, NiceScale>> = {};
  for (const [index, side] of sides.entries())
    if (owned[index]) scales[side] = owned[index];
  return scales;
}

export function cartesianPlan(
  data: CartesianData,
  context: CartesianContext,
): CartesianPlan {
  const { spec, label, ticks } = context;
  const cartesian = spec?.cartesian;
  const names = data.points.map(point => label(cartesian?.x, point.x));
  const horizontal = drawsHorizontal(spec, names, ticks !== undefined);
  // Coloured before any is taken away, so a series keeps its colour when
  // the one before it is switched off.
  const legend = drawnSeries(data, context);
  const hidden = context.hidden;
  const series =
    hidden && hidden.size > 0
      ? legend.filter(entry => !hidden.has(entry.key))
      : legend;
  const lines = placedLines(data, spec);
  const bands: CartesianBands = cartesian?.referenceBands ?? [];
  const { derivedLegend, derived } = derivedLines(
    data,
    legend,
    series,
    hidden,
    context.words,
  );
  const sides = sidesOf(series, lines, derived, bands);
  const {
    stackOf,
    percent,
    shareAt: shareOf,
  } = stackPlan(withoutHidden(data, hidden), spec);
  const stacks = stacksOf(series, stackOf);
  const stacked = (entry: DrawnSeries) =>
    (stacks.get(stackOf(entry) ?? '')?.length ?? 0) > 1;
  const yAxis = zeroBasedAxes(cartesian?.yAxis, series, stacked).yAxis;
  const asShares = (entry: DrawnSeries) =>
    percent && stackOf(entry) !== undefined;
  const shareAt = (entry: DrawnSeries, index: number) =>
    shareOf(entry.key, index);
  const drawnAt = (entry: DrawnSeries, index: number): number | null => {
    const value = data.points[index]?.values[entry.key] ?? null;
    if (!asShares(entry) || value === null) return value;
    return shareAt(entry, index) ?? null;
  };
  const drawnText = (entry: DrawnSeries, value: number, index?: number) =>
    asShares(entry)
      ? formatShare(value, context.locale)
      : label(
          entry.metric,
          value,
          true,
          index === undefined
            ? undefined
            : cartesianCurrencyAt(data, entry.key, index),
        );
  // Bars in large mode (`LARGE_FROM`) are one path, and carry no labels.
  const labelled = (entry: DrawnSeries) =>
    valueLabelsOn(spec, entry.kind) &&
    !(entry.kind === 'bar' && data.points.length > LARGE_FROM);
  // A line or an area is not labelled unasked, and asked, it writes all.
  const peaksOnly = (entry: DrawnSeries) =>
    !horizontal &&
    peaksOnlyLabels(spec, data.points.length) &&
    labelled(entry) &&
    !stacked(entry) &&
    !asShares(entry) &&
    data.extremes?.[entry.key] !== undefined;
  const filledAt = (entry: DrawnSeries, index: number) =>
    data.points[index]?.filled?.includes(entry.key) === true;
  // An axis measures shares where a 100% stack stands on it, or where only
  // running shares do (D38): 0 to 100% or as far as a share on it goes.
  const sharesOn = (side: Side) => {
    const own = series.filter(entry => entry.side === side);
    const lines = derived.filter(line => line.side === side);
    return own.length > 0
      ? percent && own.some(entry => stackOf(entry) !== undefined)
      : lines.length > 0 &&
          lines.every(line => line.kind === 'cumulative-share');
  };

  const valuesOn = (side: Side) => [
    ...series
      .filter(entry => entry.side === side)
      .flatMap(entry =>
        data.points.map((_point, index) => drawnAt(entry, index)),
      )
      .filter((value): value is number => value !== null),
    ...lines
      .filter(
        line => axisId(line.axis) === side && line.statistic === undefined,
      )
      .map(line => line.value),
  ];
  const reachOn = (side: Side, withLines = true) =>
    reachOf(side, withLines, {
      data,
      series,
      drawnAt,
      stackOf,
      lines,
      bands,
      derived,
    });
  const sharesReach = (side: Side) => sharesReachOf(side, reachOn, derived);
  const wholeOn = (side: Side) => !sharesOn(side) && allWhole(valuesOn(side));
  const logAsked = (side: Side) => cartesian?.yAxis?.[side]?.scale === 'log';
  const logOn = (side: Side) => logAsked(side) && logScaleFits(valuesOn(side));
  // A bound the analyst set is theirs, and so is a log scale, which steps by
  // powers of ten rather than in the steps of a shared count: the library
  // scales that chart.
  const bounded = sides.some(side => hasBound(yAxis?.[side]) || logOn(side));
  const owned = bounded
    ? []
    : sharedScales(
        sides.map(side =>
          sharesOn(side)
            ? { ...sharesReach(side), whole: false }
            : { ...reachOn(side), whole: wholeOn(side) },
        ),
      );
  const scales = bySide(sides, owned);
  const span = (side: Side) =>
    spanOf(side, yAxis?.[side], {
      scales,
      sharesOn,
      sharesReach,
      reach: reachOn,
    });

  /** Whether a stack of these members writes a total over itself. */
  function totalsOn(members: readonly DrawnSeries[]) {
    const bars = members.filter(member => member.kind === 'bar');
    return bars.length > 1 && labelled(bars[0]) && !asShares(bars[0]);
  }
  const insideText = (entry: DrawnSeries, index: number): string =>
    insideTextOf(
      { data, stackOf, stacks, asShares, drawnAt, filledAt, drawnText },
      totalsOn,
      entry,
      index,
    );

  // Past `PEAKS_ONLY_FROM` upright stacks left to their default, a total
  // over each is a row of numbers turned on their sides and read as noise:
  // only the highest and the lowest are written, and say which they are.
  const totalPeaksOnly =
    !horizontal && peaksOnlyLabels(spec, data.points.length);
  const totals = stackTotals(
    [...stacks.values()],
    totalsOn,
    totalPeaksOnly,
    data,
    label,
    context.words,
  );

  const outerTexts = outerTextsOf(
    {
      data,
      series,
      labelled,
      stacked,
      peaksOnly,
      drawnAt,
      filledAt,
      drawnText,
    },
    totals,
  );

  const tickOf = tickNamer(names, ticks);
  const extremesOf = (entry: DrawnSeries) =>
    (cartesian?.extremes !== true && !peaksOnly(entry)) ||
    stacked(entry) ||
    asShares(entry) ||
    (entry.kind === 'bar' && data.points.length > LARGE_FROM)
      ? undefined
      : data.extremes?.[entry.key];

  return {
    data,
    context,
    horizontal,
    names,
    tickOf,
    series,
    legend,
    sides,
    stackOf,
    stacks,
    stacked,
    asShares,
    shareAt,
    drawnAt,
    drawnText,
    labelled,
    peaksOnly,
    filledAt,
    insideText,
    totals,
    outerTexts,
    scales,
    span,
    reach: reachOn,
    wholeOn,
    sharesOn,
    sharesReach,
    logOn,
    logRefused: sides.filter(side => logAsked(side) && !logOn(side)),
    linesOutside: linesOutsideOf(lines, yAxis, sharesOn, span),
    valuesOn,
    lines,
    derived,
    derivedLegend,
    extremesOf,
  };
}

/**
 * How far an axis of shares runs (`CartesianPlan.sharesReach`). Each part of
 * a 100% stack keeps its sign: the library stacks the positive parts up from
 * 0 and the negative ones down (`samesign`, which `reachOf` counts alike),
 * so a stack spans 100% of the axis, from its lowest part to its highest.
 * Pinned at 0, a negative part's share was not drawn while the tooltip and
 * the reading table said it (#7901). A running share passes 100% where a
 * part of the whole is negative. Reference lines and bands are not shares
 * and do not stretch it. A sum of shares is a float (6, 23 and 1 add up to
 * 1.0000000000000002): read to twelve digits, as `sharedScales` reads its
 * steps, it is the whole it stands for, and a stack of positive parts keeps
 * its axis at exactly 0 to 100%.
 */
function sharesReachOf(
  side: Side,
  reach: (side: Side, withLines: boolean) => { high: number; low: number },
  derived: readonly DrawnDerived[],
): { high: number; low: number } {
  const marks = reach(side, false);
  let low = Math.min(0, marks.low);
  let high = Math.max(1, marks.high);
  for (const line of derived)
    if (line.side === side && line.kind === 'cumulative-share')
      for (const value of line.values)
        if (value !== null && Number.isFinite(value)) {
          low = Math.min(low, value);
          high = Math.max(high, value);
        }
  return { low: exact(low), high: exact(high) };
}

/**
 * The span a value axis runs (`CartesianPlan.span`): its scale where the
 * chart owns it, else a bound the analyst set and, for the other end, how
 * far the marks reach. An axis of shares runs as far as its shares, out to
 * the next tenth so its ends are round numbers: the option writes the same
 * (but on a log axis, which takes `logBounds`), so the labels fitted and the
 * words placed by the span stand where the marks do.
 */
function spanOf(
  side: Side,
  axis: { min?: number; max?: number } | undefined,
  plan: Pick<CartesianPlan, 'scales' | 'sharesOn' | 'sharesReach' | 'reach'>,
): { min: number; max: number } {
  const scale = plan.scales[side];
  if (scale) return { min: scale.min, max: scale.max };
  if (plan.sharesOn(side)) {
    const { low, high } = plan.sharesReach(side);
    return {
      min: axis?.min ?? tenthBelow(low),
      max: axis?.max ?? -tenthBelow(-high),
    };
  }
  const reach = plan.reach(side, true);
  return {
    min: axis?.min ?? reach.low,
    // The library rounds the top up; a tenth is about what it adds.
    max: axis?.max ?? (reach.high > 0 ? reach.high * 1.1 : 1),
  };
}

/** What a stacked bar segment writes inside itself at one point (`CartesianPlan.insideText`). */
function insideTextOf(
  plan: Pick<
    CartesianPlan,
    | 'data'
    | 'stackOf'
    | 'stacks'
    | 'asShares'
    | 'drawnAt'
    | 'filledAt'
    | 'drawnText'
  >,
  totalsOn: (members: readonly DrawnSeries[]) => boolean,
  entry: DrawnSeries,
  index: number,
): string {
  const value = plan.drawnAt(entry, index);
  if (value === null || value === 0 || plan.filledAt(entry, index)) return '';
  const stack = plan.stackOf(entry);
  const members = stack === undefined ? [] : (plan.stacks.get(stack) ?? []);
  const parts = members.filter(member => {
    const at = plan.data.points[index]?.values[member.key];
    return typeof at === 'number' && at !== 0;
  });
  // The stack's one part is its whole: the total over the stack says it,
  // and the segment saying it too wrote one number twice.
  const totalled =
    !plan.asShares(entry) && totalsOn(members) && parts.length === 1;
  return totalled ? '' : plan.drawnText(entry, value, index);
}

/** The tenth at or below a number: -0.17 → -0.2, 0 → 0, 1 → 1. */
function tenthBelow(value: number): number {
  // A float a hair over a tenth (1.1 as 1.1000000000000001) is that tenth.
  return exact(Math.floor(value * 10 + 1e-9) / 10) || 0;
}

/** Constant reference lines whose value falls outside their axis bounds (#8123). */
function linesOutsideOf(
  lines: readonly PlacedLine[],
  yAxis: NonNullable<ChartSpec['cartesian']>['yAxis'],
  sharesOn: (side: Side) => boolean,
  span: (side: Side) => { min: number; max: number },
): PlacedLine[] {
  return lines.filter(line => {
    if (line.statistic !== undefined) return false;
    const side = axisId(line.axis);
    if (sharesOn(side)) {
      const { min, max } = span(side);
      return line.value < min || line.value > max;
    }
    const axis = yAxis?.[side];
    return (
      (axis?.min !== undefined && line.value < axis.min) ||
      (axis?.max !== undefined && line.value > axis.max)
    );
  });
}
