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

import { ViewStoreError, type ReadFreshness } from '@ahoo-wang/wow-view-engine';

/** From the freshness that says the least is missing to the one that says the most is. */
const PRECEDENCE: readonly ReadFreshness[] = [
  'current',
  'unknown',
  'rebuilding',
  'behind',
];

/** The worse of what one read was told of two answers; `b` when `a` is the first. */
export function worseFreshness(
  a: ReadFreshness | undefined,
  b: ReadFreshness,
): ReadFreshness {
  return a !== undefined && PRECEDENCE.indexOf(a) > PRECEDENCE.indexOf(b)
    ? a
    : b;
}

/** Tracks the worst freshness across reads and reports it once on completion. */
export function freshnessTracker(): {
  readonly onFreshness: (reported: ReadFreshness) => void;
  readonly resolved: () => ReadFreshness;
} {
  let observed: ReadFreshness | undefined;
  return {
    onFreshness: reported => {
      observed = worseFreshness(observed, reported);
    },
    resolved: () => observed ?? 'unknown',
  };
}

/**
 * Refuses, as `UNAVAILABLE` from a service that was reached, to take `what`
 * was read for all there is while the snapshots are known to miss some: what
 * is missing would read as never written, at revision `'0'`. A freshness the
 * service cannot tell (`unknown`) refuses nothing.
 */
export function requireCompleteFreshness(
  freshness: ReadFreshness,
  what: string,
): void {
  if (freshness !== 'rebuilding' && freshness !== 'behind') return;
  throw new ViewStoreError(
    'UNAVAILABLE',
    `${what} may be missing: the view store's snapshots are ${freshness}. Try again once they caught up.`,
    { reachable: true },
  );
}
