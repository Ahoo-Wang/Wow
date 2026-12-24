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

import { FilterOperators } from '../model/index.js';
import type {
  AnalysisViewConfig,
  FilterNode,
  FilterTree,
} from '../model/index.js';
import {
  isFilterGroup,
  isFilterLeaf,
  readInstant,
  resolveDateTimeBound,
  resolveDateTimeRange,
  type DateTimeFilterValue,
} from '../filter/index.js';
import { bucketRange, canReadTimeZone, wallClockAt } from './buckets.js';
import type { DateGroup } from './timeAxis.js';

/**
 * The window the question's applied conditions pin on `field`: `config.filter`
 * joined with the own conditions of every expanded element (`config.elements`)
 * that holds `field`, whether a leaf names it by its full path or relative to
 * its element.
 */
export function configWindow(
  config: AnalysisViewConfig,
  field: string,
  now: Date,
  timeZone: string,
): { from: number | null; to: number | null } {
  let { from, to } = appliedWindow(config.filter, field, now, timeZone);
  if (!config.elements?.length) return { from, to };
  let prefix = '';
  for (const entry of config.elements) {
    prefix = prefix === '' ? entry.path : `${prefix}.${entry.path}`;
    if (!entry.filter || !field.startsWith(`${prefix}.`)) continue;
    const relative = field.slice(prefix.length + 1);
    for (const candidate of [field, relative]) {
      const narrowed = appliedWindow(entry.filter, candidate, now, timeZone);
      if (narrowed.from !== null)
        from = from === null ? narrowed.from : Math.max(from, narrowed.from);
      if (narrowed.to !== null)
        to = to === null ? narrowed.to : Math.min(to, narrowed.to);
    }
  }
  return { from, to };
}

/**
 * The window the applied conditions pin on `field`: the latest lower bound
 * and the earliest upper bound among the conditions the tree ANDs together
 * at any depth — a condition under an OR is one alternative, not a bound —
 * as instants `[from, to)`, each `null` where nothing bounds that side.
 * Relative and named dates resolve at `now` in `timeZone`, as they did when
 * the question compiled.
 */
export function appliedWindow(
  filter: FilterTree,
  field: string,
  now: Date,
  timeZone: string,
): { from: number | null; to: number | null } {
  let from: number | null = null;
  let to: number | null = null;
  const narrow = (lower: number | null, upper: number | null) => {
    if (lower !== null) from = from === null ? lower : Math.max(from, lower);
    if (upper !== null) to = to === null ? upper : Math.min(to, upper);
  };
  // An edge read as `end` is the last moment inside it; `to` is the first
  // moment past the window.
  const bound = (value: DateTimeFilterValue, edge: 'start' | 'end') =>
    instant(resolveDateTimeBound(value, now, timeZone, edge));
  const past = (at: number | null) => (at === null ? null : at + 1);
  for (const leaf of andedLeaves(filter)) {
    if (leaf.field !== field) continue;
    const value = leaf.value as DateTimeFilterValue | null | undefined;
    if (!value || typeof value !== 'object' || !('type' in value)) continue;
    switch (leaf.operator) {
      case FilterOperators.BETWEEN: {
        const range = resolveDateTimeRange(value, now, timeZone);
        narrow(
          instant(range.from),
          range.to === undefined ? null : past(instant(range.to)),
        );
        break;
      }
      // "After the 1st" starts where the 1st ends; "before the 1st" ends
      // where it starts. The inclusive operators take the day whole.
      case FilterOperators.GT:
        narrow(past(bound(value, 'end')), null);
        break;
      case FilterOperators.GTE:
        narrow(bound(value, 'start'), null);
        break;
      case FilterOperators.LT:
        narrow(null, bound(value, 'start'));
        break;
      case FilterOperators.LTE:
        narrow(null, past(bound(value, 'end')));
        break;
      default:
        break;
    }
  }
  return { from, to };
}

/** The leaves the tree ANDs together at any depth; an OR or a NOR is skipped whole. */
function* andedLeaves(
  node: FilterNode,
): Generator<Extract<FilterNode, { field: string }>> {
  if (isFilterGroup(node)) {
    if (node.op !== 'and') return;
    for (const child of node.children) yield* andedLeaves(child);
    return;
  }
  if (isFilterLeaf(node)) yield node;
}

function instant(iso: string): number | null {
  const at = Date.parse(iso);
  return Number.isFinite(at) ? at : null;
}

/**
 * The bucket `key` starts, as the moments it runs from and to, stepped in
 * the zone `withoutHoles` steps in: a wall-clock key at UTC, where
 * `readInstant` reads it, anything else in the group's zone or the engine's
 * — the zone its `from` and `to` read in (`zone`).
 * `ended` says whether it was over at `now`: a wall-clock key names a day
 * and no zone, so it is over once the clock in that zone has passed its end;
 * `left` is how long it still ran from `now`, where it had not ended.
 *
 * With a `window` — the instants the question's conditions pin on the
 * axis's field (`configWindow`) — the span is the part of the bucket inside
 * it, and `clipped` says the window cut the bucket short: a month bucket
 * under a filter of one day holds that day, and is over when the day is.
 * A window that misses the bucket altogether cuts nothing; no row of the
 * answer stands there.
 *
 * Undefined for a key that names no moment — the missing-value sentinel.
 */
export function bucketSpan(
  group: DateGroup,
  key: unknown,
  timeZone: string,
  now?: Date,
  window?: { from: number | null; to: number | null },
):
  | {
      from: number;
      to: number;
      ended: boolean;
      left?: number;
      clipped?: true;
      startCut?: true;
      future?: true;
      zone: string;
    }
  | undefined {
  const instant = readInstant(key);
  if (!instant) return undefined;
  const cut = group.timeZone ?? timeZone;
  if (!canReadTimeZone(cut)) return undefined;
  const zone = instant.wallClock ? 'UTC' : cut;
  const onAxis = (ms: number) =>
    instant.wallClock ? wallClockAt(ms, cut) : ms;
  const whole = {
    from: instant.ms,
    to: bucketRange(group.unit, instant.ms, zone).to,
  };
  const lower =
    window?.from == null
      ? whole.from
      : Math.max(whole.from, onAxis(window.from));
  const at = now === undefined ? undefined : onAxis(now.getTime());
  // A window that ends where the clock stood when it was asked — 「本月至
  // 今」 — ends nothing: the bucket is under way, and says so, rather than
  // cut at a time of day.
  const upTo = window?.to == null ? null : onAxis(window.to);
  const endsNow = upTo !== null && at !== undefined && Math.abs(upTo - at) <= 1;
  const upper = upTo === null || endsNow ? whole.to : Math.min(whole.to, upTo);
  const inside = upper > lower;
  const from = inside ? lower : whole.from;
  const to = inside ? upper : whole.to;
  const clipped = from !== whole.from || to !== whole.to;
  const startCut = from !== whole.from;
  const future = at !== undefined && from > at;
  const span = {
    from,
    to,
    ...(clipped ? { clipped: true as const } : {}),
    ...(startCut ? { startCut: true as const } : {}),
    ...(future ? { future: true as const } : {}),
    zone,
  };
  return at === undefined || at >= to
    ? { ...span, ended: true }
    : { ...span, ended: false, left: to - at };
}
