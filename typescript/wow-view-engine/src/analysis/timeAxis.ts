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

import type { AggregationGroupType } from '@ahoo-wang/wow-client/dsl';
import { AGGREGATION_LIMITS } from '@ahoo-wang/wow-client/dsl';
import {
  AggregationGroupTypes,
  DATE_PART_DOMAINS,
  SortDirections,
} from '../model/index.js';
import type { AnalysisGroup, AnalysisViewConfig } from '../model/index.js';
import { readInstant, type DateInstant } from '../filter/index.js';
import {
  bucketRange,
  bucketStart,
  canReadTimeZone,
  wallClockAt,
} from './buckets.js';
import { appliedWindow, bucketSpan, configWindow } from './periodWindow.js';
import { narrowsGroups } from './top.js';

export { appliedWindow, bucketSpan, configWindow };

/**
 * A time axis as the chart projection draws one: earliest first whatever
 * the rows' order (`forwardInTime`), and without holes between its first
 * and its last bucket (`withoutHoles`). What a hole holds is the caller's
 * to say; where it falls is time's.
 */

export type DateGroup = Extract<
  AnalysisGroup,
  { type: typeof AggregationGroupType.DATE_HISTOGRAM }
>;

/**
 * The time dimension — a date bucket — `alias` names in the config the rows
 * came from, if it names one.
 */
export function timeGroup(
  config: AnalysisViewConfig,
  alias: string | undefined,
): DateGroup | undefined {
  return config.groups.find(
    (group): group is DateGroup =>
      group.alias === alias &&
      group.type === AggregationGroupTypes.DATE_HISTOGRAM,
  );
}

type PartGroup = Extract<
  AnalysisGroup,
  { type: typeof AggregationGroupType.DATE_PART }
>;

/** The calendar part dimension — the weekday, the hour — `alias` names, if it names one. */
export function partGroup(
  config: AnalysisViewConfig,
  alias: string | undefined,
): PartGroup | undefined {
  return config.groups.find(
    (group): group is PartGroup =>
      group.alias === alias && group.type === AggregationGroupTypes.DATE_PART,
  );
}

/**
 * `items` along a calendar part's cycle: its keys in their own order —
 * Monday to Sunday, 0 to 23 o'clock — and every key of the part's domain
 * (`DATE_PART_DOMAINS`) there, whatever the rows held. A Wednesday with no
 * orders is still a Wednesday, and a week read 周一 周二 周四 hides the day
 * the question was about; unlike a time axis the run is known before any row
 * arrives, so it never depends on the rows at either end. What a hole holds
 * is the caller's to say (`hole`). A key outside the domain — a
 * missing-value sentinel — follows the cycle, in the order it came.
 */
export function alongPart<T>(
  items: readonly T[],
  at: (item: T) => unknown,
  group: PartGroup,
  hole: (key: number) => T,
): T[] {
  const [first, last] = DATE_PART_DOMAINS[group.part];
  const byKey = new Map<number, T[]>();
  const outside: T[] = [];
  for (const item of items) {
    const raw = at(item);
    const key =
      typeof raw === 'string' && raw.trim() !== '' ? Number(raw) : raw;
    if (
      typeof key === 'number' &&
      Number.isInteger(key) &&
      key >= first &&
      key <= last
    )
      byKey.set(key, [...(byKey.get(key) ?? []), item]);
    else outside.push(item);
  }
  const run: T[] = [];
  for (let key = first; key <= last; key++)
    run.push(...(byKey.get(key) ?? [hole(key)]));
  return [...run, ...outside];
}

/**
 * `items` by the number each one's key reads as, without filling a domain:
 * a calendar part's order (Monday to Sunday, 0 to 23 o'clock), or a band's
 * — a `HISTOGRAM` key is its band's lower bound. A key that reads as no
 * number, a missing-value sentinel, comes last, in the order it came.
 */
export function inNumberOrder<T>(
  items: readonly T[],
  at: (item: T) => unknown,
): T[] {
  const order = (item: T) => {
    const raw = at(item);
    const key =
      typeof raw === 'number' || (typeof raw === 'string' && raw.trim() !== '')
        ? Number(raw)
        : Number.NaN;
    return Number.isFinite(key) ? key : Number.POSITIVE_INFINITY;
  };
  return items
    .map((item, index) => ({ item, index, key: order(item) }))
    .sort((a, b) => a.key - b.key || a.index - b.index)
    .map(entry => entry.item);
}

/**
 * `items` earliest first, by the bucket `at` reads off each.
 *
 * A time axis runs forward whatever order the rows came in. The rows are in
 * the view's sort, and a view of the last thirty days is sorted newest first
 * on purpose — its table leads with today — but the same rows drawn in that
 * order put today on the left and yesterday to its right: every line slopes
 * the wrong way and every bar reads backwards, with nothing on screen to say
 * so. The table is the view's to order; an axis is time's.
 *
 * A bucket is read the way the drill reads it (`readInstant`), so a key that
 * arrives as epoch milliseconds, as a string of digits or as a wall-clock day
 * sorts the same. One that names no instant — a missing-value sentinel — is
 * no point in time, so it goes after the last one, and ties and unreadable
 * keys keep the order they came in.
 */
export function forwardInTime<T>(
  items: readonly T[],
  at: (item: T) => unknown,
): T[] {
  return items
    .map((item, index) => ({ item, index, ms: readInstant(at(item))?.ms }))
    .sort((a, b) => {
      if (a.ms === undefined || b.ms === undefined)
        return a.ms === b.ms ? a.index - b.index : a.ms === undefined ? 1 : -1;
      return a.ms - b.ms || a.index - b.index;
    })
    .map(entry => entry.item);
}

/**
 * `config` with no group filled by the source (`dense`), as the answer of a
 * source that hides the groups of few records reads: it leaves out the empty
 * buckets it filled with the hidden ones, so the rows hold none, and its
 * holes are the kernel's to place (`withoutHoles`), each not known (#10806).
 */
export function unfilled(config: AnalysisViewConfig): AnalysisViewConfig {
  return {
    ...config,
    groups: config.groups.map(group =>
      'dense' in group ? { ...group, dense: false } : group,
    ),
  };
}

/**
 * The most buckets a filled time axis runs to: as many as a `dense` query
 * could have answered. Past it the rows are left as they came rather than
 * padded into an axis no source would return.
 */
const MAX_RUN = AGGREGATION_LIMITS.MAX_LIMIT;

/**
 * `items` — already earliest first (`forwardInTime`) — with a hole for every
 * bucket of `group`'s unit that is missing between the first and the last.
 *
 * A time axis is time: a day with no rows is still a day. Drawn as a
 * category axis of the buckets that came back, 8/20 sat next to 8/23, a bar
 * chart read as consecutive days and a line smoothed three days of zero into
 * a slope — and "which days did nothing happen" is the question an operator
 * looks at a daily chart to answer.
 *
 * The buckets are stepped with the drill's own `bucketRange`, in the zone the
 * histogram was cut in: the group's `timeZone`, else the engine's. A bucket
 * written as a wall-clock day (`2026-09-18`) names a day and no zone, and is
 * stepped at UTC, where `readInstant` reads it. Every present bucket must lie
 * on the stepped run — a key cut in another zone, or a week that starts on
 * another day, does not — and when one does not, nothing is filled: a hole
 * the kernel cannot place is left out rather than invented. So is a `dense`
 * histogram, which the source has filled already. A bucket that names no
 * moment — the missing-value sentinel — stays after the last one, and a hole
 * is written the way the first bucket was (a number, digits, a day), so the
 * UI reads it as its column does.
 *
 * Given a `window` — the instants `[from, to)` the question was over — the
 * run reaches out to the buckets holding its two ends as well, so a quiet
 * first or last day is a day too. It is the caller's to pass one only when
 * the question dropped no bucket there itself (`knownWindow`). With a window
 * one bucket, or none, is an axis already; with none there is no key to
 * write a hole like, and a hole is the epoch milliseconds a Wow histogram
 * answers with. A window with no `from` says only where the run ends: it
 * starts at the first bucket that came back, or, with none, is its last
 * bucket alone.
 */
export function withoutHoles<T>(
  items: readonly T[],
  at: (item: T) => unknown,
  group: DateGroup,
  timeZone: string,
  hole: (key: unknown) => T,
  window?: TimeWindow,
): T[] {
  if (group.dense === true) return [...items];
  const timed: { item: T; key: unknown; instant: DateInstant }[] = [];
  const untimed: T[] = [];
  for (const item of items) {
    const key = at(item);
    const instant = readInstant(key);
    if (instant) timed.push({ item, key, instant });
    else untimed.push(item);
  }
  const edges =
    window && window.to > (window.from ?? -Infinity) ? window : undefined;
  if (!edges && timed.length < 2) return [...items];

  const sample = timed.length > 0 ? timed[0] : undefined;
  const wallClock = sample?.instant.wallClock === true;
  const cut = group.timeZone ?? timeZone;
  if (!canReadTimeZone(cut)) return [...items];
  const zone = wallClock ? 'UTC' : cut;
  const byMs = new Map<number, T[]>();
  for (const { item, instant } of timed)
    byMs.set(instant.ms, [...(byMs.get(instant.ms) ?? []), item]);
  // The window's ends on the axis the keys are read on: a wall-clock key
  // names the day the zone's clock shows, read at UTC.
  const onAxis = (ms: number) =>
    bucketStart(group.unit, wallClock ? wallClockAt(ms, cut) : ms, zone);
  const from = edges?.from === undefined ? [] : [onAxis(edges.from)];
  const end = edges ? [onAxis(edges.to - 1)] : [];
  const starts = [...byMs.keys(), ...from];
  const first = Math.min(...(starts.length > 0 ? starts : end));
  const last = Math.max(...starts, ...end);

  const run: number[] = [];
  for (let start = first; start <= last;) {
    if (run.length === MAX_RUN) return [...items];
    run.push(start);
    const next = bucketRange(group.unit, start, zone).to;
    if (!(next > start)) return [...items];
    start = next;
  }
  if (run.length === byMs.size) return [...items];
  const stepped = new Set(run);
  if ([...byMs.keys()].some(ms => !stepped.has(ms))) return [...items];

  return [
    ...run.flatMap(
      ms => byMs.get(ms) ?? [hole(sample ? keyLike(sample, ms) : ms)],
    ),
    ...untimed,
  ];
}

/**
 * Instants `[from, to)` in epoch milliseconds: what a question was over.
 * Without `from`, where it starts is not known.
 */
interface TimeWindow {
  from?: number;
  to: number;
}

/**
 * Whether the rows run latest first on the time axis `x` — the view sorted
 * by it descending before anything else — so a limit cuts the earliest
 * buckets off and never the latest. Any other order, cut short, may have
 * left the latest out.
 */
export function latestFirst(config: AnalysisViewConfig, x: string): boolean {
  const first = Array.isArray(config.sort) ? config.sort[0] : undefined;
  return first?.alias === x && first.direction === SortDirections.DESC;
}

/**
 * The window a time axis runs to, when no bucket of it was dropped by the
 * question itself: what the conditions pin on the axis's field — a view's
 * own 「近 30 天」, or the window a board anchored it to, which reaches it as
 * a condition too — read at the moment the question was asked, and never
 * past that moment's bucket, since a day that has not come yet had no
 * records only so far.
 *
 * The question drops one by 「只保留」, by its numbers, and by the limit,
 * off an end (D14): under the first, or with as many rows as the limit, or
 * with no moment to read the conditions at, or no lower bound to start
 * from, there is no window, and the axis runs between the buckets that came
 * back. A trend card's sparkline (D39) and a chart's time axis ask the same
 * question here.
 *
 * What a bucket the rows lack there holds is `absenceReader`'s to say: a
 * known 0, or, over a source that hides the groups of few records, nothing.
 * That axis runs to the window all the same (#10806): were it to stop at
 * the buckets that came back, a hidden last day would make the one before
 * it read as the latest. Over such a source (`hidesGroups`) it therefore
 * runs to the window's end wherever the limit cut no bucket off there: with
 * no lower bound too, or with the earliest buckets cut off (`latestFirst`).
 * Where it starts is then not known, and the window has no `from`.
 */
export function knownWindow(
  axis: DateGroup,
  config: AnalysisViewConfig,
  rows: number,
  now: Date | undefined,
  timeZone: string,
  hidesGroups = false,
): TimeWindow | undefined {
  if (!now || narrowsGroups(config)) return undefined;
  if (!Number.isInteger(config.limit)) return undefined;
  const whole = rows < config.limit;
  const window = configWindow(config, axis.field, now, timeZone);
  const asked = now.getTime() + 1;
  const to = window.to === null ? asked : Math.min(window.to, asked);
  if (whole && window.from !== null) return { from: window.from, to };
  return hidesGroups && (whole || latestFirst(config, axis.alias))
    ? { to }
    : undefined;
}

/**
 * The period still under way at the end of a time axis: the first of `keys`
 * whose bucket — as much of it as the applied conditions hold
 * (`configWindow`) — had not ended at `now`; records dated ahead may put
 * others after it (#10247). A chart draws
 * it and marks it, and reads nothing from it (second review R2-P1-7): the
 * nine days of a month so far are no month, and a line that ends in them
 * reads as a fall. Nothing without `now`, or on an axis that is not time.
 */
export function unfinishedBucket(
  config: AnalysisViewConfig,
  alias: string | undefined,
  keys: readonly unknown[],
  timeZone: string,
  now: Date | undefined,
): { at: unknown } | undefined {
  const group = timeGroup(config, alias);
  if (!group || !now) return undefined;
  const window = configWindow(config, group.field, now, timeZone);
  let open: { at: unknown; from: number } | undefined;
  for (const at of keys) {
    const span = bucketSpan(group, at, timeZone, now, window);
    if (span && !span.ended && (open === undefined || span.from < open.from))
      open = { at, from: span.from };
  }
  return open && { at: open.at };
}

/**
 * The buckets along a time axis that are not whole (#9905): the one still
 * under way at `now`, and one the question's window cuts short — the first
 * month of 「近 90 天」 holds the days of it inside the window. A chart draws
 * them and reads nothing from them: no change against the period before,
 * no average, no extreme, no trend through them. None on an axis that is
 * not time.
 */
export function partialBuckets(
  config: AnalysisViewConfig,
  alias: string | undefined,
  keys: readonly unknown[],
  timeZone: string,
  now: Date | undefined,
): unknown[] {
  const group = timeGroup(config, alias);
  if (!group) return [];
  const window = now
    ? configWindow(config, group.field, now, timeZone)
    : undefined;
  return keys.filter(key => {
    const span = bucketSpan(group, key, timeZone, now, window);
    return span !== undefined && (span.clipped === true || !span.ended);
  });
}

/**
 * The bucket of a time group still under way when the question was asked —
 * this month, while the month runs — wherever the rows put it, so a table
 * sorted newest first marks it as a chart's axis does at its end
 * (`unfinishedBucket`). A bucket the question's conditions close before
 * `now` has ended; one not yet begun is none.
 */
export function ongoingBucket(
  config: AnalysisViewConfig,
  alias: string,
  keys: readonly unknown[],
  timeZone: string,
  now: Date | undefined,
): { at: unknown } | undefined {
  const group = timeGroup(config, alias);
  if (!group || !now) return undefined;
  const window = configWindow(config, group.field, now, timeZone);
  const at = keys.find(key => {
    const span = bucketSpan(group, key, timeZone, now, window);
    return span !== undefined && !span.ended && !span.future;
  });
  return at === undefined ? undefined : { at };
}

/**
 * The buckets of a time group the question's dates cut short (#10310),
 * earliest first, including any cut period with no row that an axis fills
 * over `knownWindow`:
 * - an ended period counts when either end is cut;
 * - a period still under way counts only when its start is cut (so "last 90
 *   days" ending tonight never marks the month under way as cut, while "last
 *   7 days" read mid-month marks it both cut and in progress);
 * - a period that has not begun never counts.
 */
export function cutPeriodBuckets(
  config: AnalysisViewConfig,
  alias: string,
  keys: readonly unknown[],
  rowCount: number,
  timeZone: string,
  now: Date | undefined,
  hidesGroups = false,
): unknown[] {
  const group = timeGroup(config, alias);
  if (!group || !now) return [];
  const window = configWindow(config, group.field, now, timeZone);
  if (window.from === null && window.to === null) return [];
  const same = (key: unknown) => key;
  const unique = forwardInTime([...new Set(keys)], same);
  const known = knownWindow(
    group,
    config,
    rowCount,
    now,
    timeZone,
    hidesGroups,
  );
  const stepped = withoutHoles(unique, same, group, timeZone, same, known);
  return stepped.filter(key => {
    const span = bucketSpan(group, key, timeZone, now, window);
    if (!span || span.future) return false;
    return span.ended ? span.clipped === true : span.startCut === true;
  });
}

/**
 * Whether the buckets `items` stand for — earliest first — run one after
 * another, each starting where the one before it ended (`bucketSpan`), so
 * the point before one is its previous period. Items naming no moment (the
 * missing-value sentinel, last) are no bucket and are passed over. A time
 * axis `withoutHoles` could not fill, or one cut in a zone the kernel does
 * not step in, is not consecutive, and nothing reads a change across it.
 */
export function consecutive<T>(
  items: readonly T[],
  at: (item: T) => unknown,
  group: DateGroup,
  timeZone: string,
): boolean {
  if (!canReadTimeZone(group.timeZone ?? timeZone)) return false;
  let before: number | undefined;
  for (const item of items) {
    const span = bucketSpan(group, at(item), timeZone);
    if (!span) continue;
    if (before !== undefined && before !== span.from) return false;
    before = span.to;
  }
  return true;
}

/** Epoch milliseconds, written as digits. */
const DIGITS = /^-?\d+$/;

/** A bucket starting at `ms`, written as `sample`'s key was. */
function keyLike(
  sample: { key: unknown; instant: DateInstant },
  ms: number,
): unknown {
  const { key, instant } = sample;
  if (typeof key !== 'string') return key instanceof Date ? new Date(ms) : ms;
  const written = key.trim();
  if (DIGITS.test(written)) return String(ms);
  const iso = new Date(ms).toISOString();
  if (!instant.wallClock) return iso;
  if (instant.dayOnly) return iso.slice(0, 10);
  // `2026-09-18T09:30`, `2026-09-18 09:30:00.000000`: the same separator
  // and as many digits of the time as the sample wrote.
  const time = `${iso.slice(11, 23)}000000`.slice(0, written.length - 11);
  return `${iso.slice(0, 10)}${written[10]}${time}`;
}

/**
 * The host's zone, which is the engine's unless the host configured another
 * (`runtime/environment.ts`); a caller that knows the engine's passes it.
 */
export function hostTimeZone(): string {
  return Intl.DateTimeFormat().resolvedOptions().timeZone;
}
