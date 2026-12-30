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

import { readInstant } from '../filter/index.js';
import type {
  AnalysisMetric,
  AnalysisViewConfig,
  RecordData,
} from '../model/index.js';
import {
  AggregationGroupTypes,
  isValueMetric,
  SortDirections,
} from '../model/index.js';
import { measuredNumber } from '../model/values.js';
import { answersForNone, recordCounts } from './recordCounts.js';
import { narrowsGroups } from './top.js';

/**
 * What every chart family reads its rows by: a group value as a key that
 * keeps apart what the query kept apart (`seriesKey`), a number off a row
 * (`measure`, which never reads "nothing measured" as 0), whether a bucket
 * the source answered is known to be empty (`answeredEmpty`, apart from a
 * null the projection wrote), and whether a group the rows lack is known to
 * be empty (`absenceReader`).
 */

/**
 * A split value's identity as a string key.
 *
 * Two values a query kept apart must stay apart here: `null` and `''` are two
 * series, `1` and `'1'` are two heatmap cells, and a key that merged them let
 * whichever row came second overwrite the first — wrong numbers, no warning.
 * So only a string is its own key, and everything else carries a type tag. A
 * string that holds the tag character doubles it, which is what keeps the two
 * alphabets from meeting: a tagged key's second character is a type letter,
 * an escaped string's is the tag again.
 *
 * A string is left alone rather than tagged too, because this key is also the
 * legend label of a cartesian pivot series, and a group value is a string in
 * every case that reaches a chart legend.
 */
const TYPE_TAG = '\u0001';

export function seriesKey(value: unknown): string {
  if (typeof value === 'string')
    return value.includes(TYPE_TAG)
      ? value.split(TYPE_TAG).join(`${TYPE_TAG}${TYPE_TAG}`)
      : value;
  if (value === null) return `${TYPE_TAG}n`;
  if (value === undefined) return `${TYPE_TAG}u`;
  if (typeof value === 'number') return `${TYPE_TAG}d${value}`;
  if (typeof value === 'boolean') return `${TYPE_TAG}b${value}`;
  return `${TYPE_TAG}j${JSON.stringify(value) ?? ''}`;
}

/**
 * The key of a split's folded 「其他」 series (`foldOther`): tagged, so no
 * group value's key is ever the same — a tag letter no value is given.
 */
export const OTHER_SERIES_KEY = `${TYPE_TAG}o`;

/**
 * What a metric no row measured reads as: not a number, and not one a
 * shaper can stand in for one by accident (#7900). It is a symbol, not
 * null, so `measure(row, alias) ?? 0` keeps it and is no `number`: every
 * family has to say, in its own code, what it draws where nothing was
 * measured — leaves the row out and counts it, keeps its place empty, or
 * holds a null its own type names.
 */
export const UNMEASURED: unique symbol = Symbol('unmeasured');

/** A metric as one row measured it: its number, or `UNMEASURED`. */
export type Measured = number | typeof UNMEASURED;

/**
 * The number a row holds for a metric — the one way a family reads a value
 * it turns into a mark. Anything but a number is `UNMEASURED`: the null the
 * kernel answers for an average of no records (kernels.md Q14), the null
 * the projection writes for a metric out of the question's dates
 * (`withoutOutOfReach`) or a sum of several currencies (`settleRow`), a
 * metric the row does not carry. None of them is 0.
 */
export function measure(row: RecordData, alias: string): Measured {
  const value = row[alias];
  return typeof value === 'number' ? value : UNMEASURED;
}

/**
 * Whether `metric` reads an exact number text as a number: every metric but
 * one record's value (`isValueMetric`: `ANY`, `FIRST`, `LAST`), plus a value
 * metric whose field has `kind === 'number'` (`numericMetrics`, #9149, #9152).
 */
export function measuresExactText(
  metric: AnalysisMetric | undefined,
  numericMetrics?: Iterable<string>,
): boolean {
  if (!metric) return false;
  if (!isValueMetric(metric)) return true;
  if (!numericMetrics) return false;
  const numeric =
    numericMetrics instanceof Set ? numericMetrics : new Set(numericMetrics);
  return numeric.has(metric.alias);
}

/**
 * `measure` for the metrics of `config`: a number, or a number's exact text
 * by its double where the metric's value is a number — every non-value metric,
 * and any `ANY`, `FIRST` or `LAST` listed in `numericMetrics` as reading a
 * number field (#9149, #9152). An alias that names no metric of `config`
 * reads as `measure` does.
 */
export function metricReader(
  config: Pick<AnalysisViewConfig, 'metrics'>,
  numericMetrics?: Iterable<string>,
): RowReader {
  const numeric =
    numericMetrics instanceof Set
      ? numericMetrics
      : numericMetrics
        ? new Set(numericMetrics)
        : undefined;
  const text = new Set(
    config.metrics
      .filter(metric => !isValueMetric(metric) || numeric?.has(metric.alias))
      .map(metric => metric.alias),
  );
  return (row, alias) =>
    measuredNumber(row[alias], text.has(alias)) ?? UNMEASURED;
}

/** How a family reads a metric off a row: `measure`, or `rowReader`'s. */
export type RowReader = (row: RecordData, alias: string) => Measured;

/**
 * The nulls the projection wrote itself, by the row it wrote them in: the
 * aliases of a metric out of the question's dates (`withoutOutOfReach`) and
 * of a sum of several currencies (`settleRow`). Nothing measured those. A
 * sum out of the question's dates read no records, so the source answers it
 * as it does a bucket with none, count and all, and the mark is what keeps
 * it from reading as that known 0 (`answeredEmpty`). Of both it tells which
 * lines the source computed over them (`deriveLines`). By identity, as the
 * card's `FILLED` is: the rows are the projection's own objects from the
 * moment it writes the null to every shaper, and a copy made past them reads
 * as a row the source answered — a known 0 where nothing was measured.
 *
 * Two sites shape a chart from those rows, and both rely on that identity:
 * `projectAnalysis`'s own `shapeChart` over the rows it kept, and
 * `useAnalysisResult`'s over the `view.rows` the runtime stored, which is
 * the chart every surface draws. Nothing between the projection and either
 * copies a row: `cutShort` copies the array, `undatedLast` filters it, and
 * the runtime stores the projection as it came. Two tests hold them, and a
 * row copied on either path fails one: the first site is held by
 * test/chartUnmeasuredProjected.test.ts, the second by
 * test/chartUnmeasuredHook.test.tsx.
 */
const PROJECTED_NULLS = new WeakMap<RecordData, ReadonlySet<string>>();

/**
 * `row` with each of `aliases` read as null by the projection, and marked
 * so (`PROJECTED_NULLS`), with the marks `row` already carried; `row`
 * itself when there are none.
 */
export function withProjectedNulls(
  row: RecordData,
  aliases: readonly string[],
): RecordData {
  if (aliases.length === 0) return row;
  const nulled: RecordData = { ...row };
  const marked = new Set(PROJECTED_NULLS.get(row));
  for (const alias of aliases) {
    nulled[alias] = null;
    marked.add(alias);
  }
  PROJECTED_NULLS.set(nulled, marked);
  return nulled;
}

/**
 * Whether the projection itself read `row[alias]` as null
 * (`withProjectedNulls`): a metric out of the question's dates, or a sum of
 * several currencies — a number the source gave that nothing measured.
 */
export function projectedNull(row: RecordData, alias: string): boolean {
  return PROJECTED_NULLS.get(row)?.has(alias) === true;
}

/**
 * Whether the source answered `row[alias]` over no records, so that a sum
 * is a known 0 there: a `null`, and the count of the records it read
 * (`recordCounts`) is 0. Only where the source answers for no records at all
 * (`answersForNone`), with counts 0 and value metrics null
 * (`EmptyAggregationValues`).
 *
 * A `null` alone does not say it: MongoDB and Elasticsearch answer one for
 * records that are there and hold no value, and there the sum is no number
 * (#10469). So is one without a count beside it — a source that offers none,
 * a question at a limit of its source (`askedBeside`) — and one the
 * projection wrote itself (`withProjectedNulls`): a sum out of the question's
 * dates or of several currencies. What does not add — an average, a derived
 * metric — has no number over no records.
 *
 * The one reading of such a bucket: the cartesian projection, the card's
 * trend, its headline and its summed whole, and every family on
 * `rowReader` read it so; the totals row, the ungrouped answer of the
 * whole, by `wholeReader`.
 */
export function answeredEmpty(
  config: Pick<AnalysisViewConfig, 'groups' | 'metrics'>,
): (row: RecordData, alias: string) => boolean {
  if (!answersForNone(config.groups)) return () => false;
  const counts = recordCounts(config).of;
  return (row, alias) => {
    const count = counts.get(alias);
    return (
      count !== undefined &&
      row[count] === 0 &&
      row[alias] === null &&
      !projectedNull(row, alias)
    );
  };
}

/**
 * `measure`, for one question's rows: a bucket the source answered as empty
 * (`answeredEmpty`) reads as its known 0, as it did before nothing measured
 * stopped being read as 0 (#7900); every other value as `measure` reads it.
 */
export function rowReader(
  config: Pick<AnalysisViewConfig, 'groups' | 'metrics'>,
  numericMetrics?: Iterable<string>,
): RowReader {
  const empty = answeredEmpty(config);
  const read = metricReader(config, numericMetrics);
  return (row, alias) => (empty(row, alias) ? 0 : read(row, alias));
}

/**
 * How the totals row is read: the ungrouped question's own summary row,
 * so a sum it answered null over no records is its known 0
 * (`answeredEmpty`), as on the rows of a question with no groups.
 */
export function wholeReader(
  config: Pick<AnalysisViewConfig, 'metrics'>,
  numericMetrics?: Iterable<string>,
): RowReader {
  return rowReader({ groups: [], metrics: config.metrics }, numericMetrics);
}

/**
 * The reader the projection read each of its rows with, by the row: its
 * question's `rowReader` for a group's row, `wholeReader` for the totals
 * row and the whole. A surface that draws a row as text and has no config
 * — the result table, the file it exports (`analysisCellValue`) — reads
 * it here, so one number has one reading on the chart and in the table.
 * By identity, as `PROJECTED_NULLS` is, and for the same reason: the rows
 * are the projection's own objects all the way to the surface. A row the
 * projection wrote no null in is the source's own object, so a host that
 * projects one answer twice under two configs reads both with the later
 * one's reader; the engine projects an answer under one config only.
 */
const READERS = new WeakMap<RecordData, RowReader>();

/** Marks each of `rows` as read with `read` (`READERS`). */
export function readWith(rows: readonly RecordData[], read: RowReader): void {
  for (const row of rows) READERS.set(row, read);
}

/**
 * `row[alias]` as a surface that shows it as text reads it: a null the
 * source answered for a bucket with no records, in a metric that adds, is
 * its known 0, as every chart reads it (`answeredEmpty`); everything else —
 * a group key, a null the projection wrote, a metric that does not add — is
 * the value the row holds. A row no projection read (a view built by hand)
 * is read as it is.
 * @experimental
 */
export function analysisCellValue(row: RecordData, alias: string): unknown {
  const value = row[alias];
  return value === null && READERS.get(row)?.(row, alias) === 0 ? 0 : value;
}

/**
 * `row` without `aliases`, with the nulls the projection wrote in it still
 * marked (`PROJECTED_NULLS`): a copy that loses the marks reads a sum out
 * of the question's dates as a bucket the source answered empty. What a row
 * carries under no alias (`powerOn`) is copied with it.
 */
export function withoutAliases(
  row: RecordData,
  aliases: readonly string[],
): RecordData {
  const kept: RecordData = { ...row };
  for (const alias of aliases) delete kept[alias];
  const marked = PROJECTED_NULLS.get(row);
  if (marked) PROJECTED_NULLS.set(kept, marked);
  return kept;
}

/** A measured value as the families whose data hold "no number" as null. */
export function orNull(value: Measured): number | null {
  return value === UNMEASURED ? null : value;
}

/**
 * The rows that measured every one of `aliases`, each with its numbers in
 * that order, and how many did not: a family that draws one mark per row
 * from several numbers (a scatter's point, a box, a candle, a profile)
 * leaves out a row that lacks one and counts it, rather than draw it at 0.
 */
export function measuredRows(
  rows: readonly RecordData[],
  aliases: readonly string[],
  read: RowReader = measure,
): { drawn: { row: RecordData; values: number[] }[]; omitted: number } {
  const drawn: { row: RecordData; values: number[] }[] = [];
  for (const row of rows) {
    const values: number[] = [];
    for (const alias of aliases) {
      const value = read(row, alias);
      if (value === UNMEASURED) break;
      values.push(value);
    }
    if (values.length === aliases.length) drawn.push({ row, values });
  }
  return { drawn, omitted: rows.length - drawn.length };
}

/**
 * Whether a group the rows lack had no records — so an additive metric over
 * it is 0 — rather than records the query left out, which nobody can put a
 * number on. `at` is the missing group's values by alias, as far as known.
 *
 * A row is left out by three things. `having` (「只保留」) drops groups by
 * their numbers, so under it nothing absent is known to be empty. Nor is
 * anything over a source that hides the groups of few records
 * (`hidesGroups`, a dataset policy its descriptor tells): it leaves out a
 * group it hides and one with no records alike (#10806). The limit cuts the
 * rows at the end of the view's sort: a result shorter than the limit is
 * every group there is, and one that fills it may have lost rows — but only
 * past its last row in the sort's leading dimension, so a group whose
 * leading value comes before that row's, in the sort's own direction, is
 * still whole. Sorted by day, newest first, thirty days of a longer history
 * are thirty whole days, and a day between two of them with no row is a day
 * with no records.
 *
 * "Before" is the source's order. A leading value some row holds is before
 * the edge exactly when it is not the edge's: the rows came back in that
 * order, but for one move. Sorted by a date, the projection puts the group
 * with no date last, wherever the source put it (`undatedLast`); a source
 * that sorts it first ended on the last dated row. So where the last row
 * has no date, both it and the last dated row may be the edge, and neither
 * is known whole. One no row holds — a stage the funnel names, a hole the
 * time axis places — is before the last dated row only where the engine
 * knows how the source orders the two (`sourceOrder`): a day's, not a
 * warehouse name's, whose collation is the source's. Where it cannot tell,
 * it is not known.
 */
export function absenceReader(
  config: AnalysisViewConfig,
  rows: readonly RecordData[],
  hidesGroups: boolean,
): (at: Readonly<Record<string, unknown>>) => boolean {
  if (hidesGroups || narrowsGroups(config)) return () => false;
  const limit = config.limit;
  if (Number.isInteger(limit) && rows.length < limit) return () => true;
  const sort = config.sort[0];
  const last = rows[rows.length - 1];
  if (sort === undefined || last === undefined) return () => false;
  const lead = sort.alias;
  const held = new Set(rows.map(row => seriesKey(row[lead])));
  const order = sourceOrder(config, lead);
  const placed = lastPlaced(rows, value => order(value[lead]));
  const edges = new Set(
    [last, placed?.row].flatMap(row => (row ? [seriesKey(row[lead])] : [])),
  );
  const edgeAt = placed?.at;
  const descending = sort.direction === SortDirections.DESC;
  return at => {
    if (!owns(at, lead)) return false;
    const key = seriesKey(at[lead]);
    if (held.has(key)) return !edges.has(key);
    const place = order(at[lead]);
    if (place === undefined || edgeAt === undefined) return false;
    return descending ? place > edgeAt : place < edgeAt;
  };
}

/** The last row `place` puts somewhere in the source's order, and where. */
function lastPlaced(
  rows: readonly RecordData[],
  place: (row: RecordData) => number | undefined,
): { row: RecordData; at: number } | undefined {
  for (let index = rows.length - 1; index >= 0; index -= 1) {
    const at = place(rows[index]);
    if (at !== undefined) return { row: rows[index], at };
  }
  return undefined;
}

/**
 * Where a value of the group `alias` names stands in the order the source
 * sorts it, where the engine knows that order: a date bucket's instant
 * (`readInstant`, as the time axis reads it). Any other value — a name,
 * whose collation is the source's; a calendar part, which an engine may
 * number its own way before Wow names it — has no place the engine can
 * vouch for.
 */
function sourceOrder(
  config: AnalysisViewConfig,
  alias: string,
): (value: unknown) => number | undefined {
  const dated = config.groups.some(
    group =>
      group.alias === alias &&
      group.type === AggregationGroupTypes.DATE_HISTOGRAM,
  );
  return dated ? value => readInstant(value)?.ms : () => undefined;
}

/**
 * Whether `record` holds `key` itself: a split value may be any string,
 * `toString` included, and `in` would find that one on every object.
 */
export function owns(record: object, key: string): boolean {
  return Object.prototype.hasOwnProperty.call(record, key);
}

/**
 * A group value as text: the one spelling of a category or a split value
 * wherever a string has to name it — the key of `ChartSpec.colors` (see its
 * contract in `model/chart.ts`), a pivot series' legend label, a React key.
 * Nothing and null print as empty, a number or a boolean as `String` has it,
 * anything else as JSON. The kernel labels a split series with it and every
 * chart family looks a pinned colour up by it, so a key written once colours
 * the same category in a pie and in a split.
 */
export function groupKeyText(value: unknown): string {
  if (value === null || value === undefined) return '';
  if (typeof value === 'string') return value;
  if (typeof value === 'number' || typeof value === 'boolean')
    return String(value);
  return JSON.stringify(value) ?? '';
}
