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

import { type RequestOptions, WowHeaders } from './http.js';

/**
 * How fresh the data behind a query answer is, carried in the `Wow-Freshness`
 * response header:
 *
 * - `'current'`: projections or sinks feeding the read are caught up within the
 *   lag window with no parked entries.
 * - `'rebuilding'`: the read model is rebuilding, backfilling, or cold-starting.
 * - `'behind'`: the read is lagging past the lag window or holds parked entries.
 * - `'unknown'`: freshness could not be verified (replica read, outside table,
 *   application-provided backend, unrun sink, or no fresh sample yet).
 */
export type ReadFreshness = 'current' | 'rebuilding' | 'behind' | 'unknown';

const KNOWN_FRESHNESS: ReadonlySet<string> = new Set<ReadFreshness>([
  'current',
  'rebuilding',
  'behind',
  'unknown',
]);

/**
 * Parses a `Wow-Freshness` header value into a {@link ReadFreshness}. Missing,
 * blank, or unrecognized values answer `'unknown'` (fail closed).
 */
export function parseReadFreshness(
  value: string | null | undefined,
): ReadFreshness {
  if (typeof value !== 'string') return 'unknown';
  const trimmed = value.trim();
  return KNOWN_FRESHNESS.has(trimmed) ? (trimmed as ReadFreshness) : 'unknown';
}

/**
 * Options for a query method on {@link QueryModelClient}: every request option
 * plus an optional {@link onFreshness} observer called once per successful
 * answer (including `single()` 404 no-match and `describe()` 304) with the
 * parsed `Wow-Freshness` header, and by a stream again when it resumes from an
 * answer less fresh than any before it.
 */
export interface QueryOptions extends RequestOptions {
  /**
   * Called once per successful query answer with the parsed `Wow-Freshness`
   * header (`'unknown'` when absent), before the value or stream is returned.
   * A stream that resumes calls it again only for an answer worse than the
   * worst it told so far (`'current' < 'unknown' < 'rebuilding' < 'behind'`),
   * before that answer's records; what it throws then errors the stream.
   */
  readonly onFreshness?: (freshness: ReadFreshness) => void;
}

const errorFreshness = new WeakMap<object, ReadFreshness>();

/** Parses `Wow-Freshness` from a Fetch `Response` (internal). */
export function readFreshnessOf(response: Response): ReadFreshness {
  return parseReadFreshness(response.headers.get(WowHeaders.FRESHNESS));
}

/** Each freshness by how bad it is, in the order the view engine reports the worst in. */
const FRESHNESS_RANK: Readonly<Record<ReadFreshness, number>> = {
  current: 0,
  unknown: 1,
  rebuilding: 2,
  behind: 3,
};

/**
 * Tells the freshness of the responses one stream is read from, in turn
 * (internal): the first one's, then each that is worse than all before it.
 * Records already read are as old as the worst answer said, so one that is
 * fresher again changes nothing.
 */
export function worseningFreshness(
  tell: (freshness: ReadFreshness) => void,
): (response: Response) => void {
  let worst = -1;
  return response => {
    const freshness = readFreshnessOf(response);
    if (FRESHNESS_RANK[freshness] <= worst) return;
    worst = FRESHNESS_RANK[freshness];
    tell(freshness);
  };
}

/** Records a failing response's `Wow-Freshness` on its thrown error (internal). */
export function attachErrorFreshness(
  error: unknown,
  response: Response | undefined,
): void {
  if (response !== undefined && typeof error === 'object' && error !== null) {
    errorFreshness.set(error, readFreshnessOf(response));
  }
}

/** Reads the `Wow-Freshness` recorded on a thrown error, else `'unknown'` (internal). */
export function freshnessOfError(error: unknown): ReadFreshness {
  if (typeof error === 'object' && error !== null) {
    return errorFreshness.get(error) ?? 'unknown';
  }
  return 'unknown';
}

/** Returns `options` without `onFreshness` for internal descriptor prefetches (internal). */
export function withoutFreshness<T extends QueryOptions>(
  options: T | undefined,
): Omit<T, 'onFreshness'> | undefined {
  if (options === undefined || options.onFreshness === undefined) {
    return options;
  }
  const rest = { ...options } as Omit<T, 'onFreshness'> & {
    onFreshness?: unknown;
  };
  delete rest.onFreshness;
  return rest;
}
