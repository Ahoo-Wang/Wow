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

import { issue } from '../filter/index.js';
import type { Issue } from '../model/index.js';
import type { RecordProjection } from '../record/index.js';
import type { ReadFreshness, SourceOptions } from './source.js';

/** Precedence across queries in one view: behind > rebuilding > unknown > current. */
const FRESHNESS_RANK: Readonly<Record<ReadFreshness, number>> = {
  current: 0,
  unknown: 1,
  rebuilding: 2,
  behind: 3,
};

/** The three issue codes emitted when a view's data is not confirmed current. */
export const FRESHNESS_ISSUE_CODES: readonly string[] = [
  'runtime.freshness.behind',
  'runtime.freshness.rebuilding',
  'runtime.freshness.unknown',
];

/**
 * The page query's own freshness, kept beside its projection so a quiet
 * summaries-only refresh (`executeSummaries`) merges the new summary query
 * against the rows on screen rather than against an older summary query's
 * warning.
 */
const pageFreshness = new WeakMap<RecordProjection, ReadFreshness>();

/** Remembers the freshness of the page query that produced `view`. */
export function rememberPageFreshness(
  view: RecordProjection,
  freshness: ReadFreshness,
): void {
  pageFreshness.set(view, freshness);
}

/** Reads the remembered page freshness of `view`, or `null` if unknown. */
export function pageFreshnessOf(view: RecordProjection): ReadFreshness | null {
  return pageFreshness.get(view) ?? null;
}

/** Carries a record projection's page freshness across a drawn-only redraw. */
export function carryPageFreshness(
  from: RecordProjection,
  to: RecordProjection,
): RecordProjection {
  const held = pageFreshness.get(from);
  if (held !== undefined) pageFreshness.set(to, held);
  return to;
}

function normalizeFreshness(value: unknown): ReadFreshness {
  return value === 'current' ||
    value === 'rebuilding' ||
    value === 'behind' ||
    value === 'unknown'
    ? value
    : 'unknown';
}

/** Returns the worse of two freshness levels (`behind > rebuilding > unknown > current`). */
export function mergeFreshness(
  current: ReadFreshness | null,
  next: ReadFreshness,
): ReadFreshness {
  const normalized = normalizeFreshness(next);
  if (current === null) return normalized;
  return FRESHNESS_RANK[normalized] > FRESHNESS_RANK[current]
    ? normalized
    : current;
}

function freshnessFromIssue(found: Issue): ReadFreshness | null {
  switch (found.code) {
    case 'runtime.freshness.behind':
      return 'behind';
    case 'runtime.freshness.rebuilding':
      return 'rebuilding';
    case 'runtime.freshness.unknown':
      return 'unknown';
    default:
      return null;
  }
}

/** Reads the merged freshness represented by `issues` (none means `current`). */
export function freshnessFromIssues(issues: readonly Issue[]): ReadFreshness {
  let merged: ReadFreshness = 'current';
  for (const found of issues) {
    const level = freshnessFromIssue(found);
    if (level !== null) merged = mergeFreshness(merged, level);
  }
  return merged;
}

/** Converts a merged freshness level to its single warning issue, or `null` for `current`. */
export function freshnessIssue(freshness: ReadFreshness | null): Issue | null {
  switch (freshness) {
    case 'behind':
      return issue('runtime.freshness.behind', [], undefined, 'warning');
    case 'rebuilding':
      return issue('runtime.freshness.rebuilding', [], undefined, 'warning');
    case 'unknown':
      return issue('runtime.freshness.unknown', [], undefined, 'warning');
    default:
      return null;
  }
}

/** Replaces any prior freshness issue in `existing` with `next` (`[]` or one issue). */
export function replaceFreshnessIssue(
  existing: readonly Issue[],
  next: readonly Issue[],
): Issue[] {
  return [
    ...existing.filter(found => !FRESHNESS_ISSUE_CODES.includes(found.code)),
    ...next,
  ];
}

/**
 * Merges the freshness reported by every query that answered for one view
 * execution (page, summaries, totals, split rest, kanban lanes and counts).
 *
 * A query that resolves without invoking `options.onFreshness` (for example a
 * hand-written source that reports nothing) records `unknown`. A query that
 * rejects or aborts records nothing: an optional query that failed did not
 * contribute numbers and carries its own failure warning.
 */
export class FreshnessCollector {
  private level: ReadFreshness | null;

  constructor(initial: ReadFreshness | null = null) {
    this.level = initial;
  }

  /** The merged freshness collected so far, or `null` before any query answers. */
  get current(): ReadFreshness | null {
    return this.level;
  }

  /** Records one reported freshness level, keeping the worst seen. */
  record(freshness: ReadFreshness): void {
    this.level = mergeFreshness(this.level, freshness);
  }

  /**
   * Builds `SourceOptions` for one query without adding a Promise hop. Call
   * `settle()` once the query resolves; skip it when the query rejects or
   * aborts so failed secondary queries never poison the collector.
   */
  prepare(signal: AbortSignal | undefined): {
    options: SourceOptions;
    settle: () => ReadFreshness;
  } {
    let reported: ReadFreshness | null = null;
    const options: SourceOptions = {
      ...(signal ? { signal } : {}),
      onFreshness: freshness => {
        reported = mergeFreshness(reported, freshness);
      },
    };
    return {
      options,
      settle: () => {
        const resolved = reported ?? 'unknown';
        this.record(resolved);
        return resolved;
      },
    };
  }

  /**
   * Runs one source query with an `onFreshness` callback wired alongside
   * `signal`. Buffers any reported freshness until `run` resolves so a query
   * that fails or aborts never poisons the view's freshness, and records
   * `unknown` when a resolved query never called `onFreshness`.
   */
  track<T>(
    signal: AbortSignal | undefined,
    run: (options: SourceOptions) => Promise<T>,
    onSettled?: (freshness: ReadFreshness) => void,
  ): Promise<T> {
    const read = this.prepare(signal);
    return run(read.options).then(value => {
      const resolved = read.settle();
      onSettled?.(resolved);
      return value;
    });
  }

  /** The single freshness warning for this execution, or `[]` when `current`. */
  issues(): Issue[] {
    const found = freshnessIssue(this.level);
    return found ? [found] : [];
  }
}
