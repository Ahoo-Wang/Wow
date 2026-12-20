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
 * What a query patch does to the conditions whose values the assistant is not
 * shown (`shownConditions.ts`): one sent back as it was shown keeps what it
 * holds, one just set is said to be set, and one that is gone is named, since
 * the assistant cannot put it back.
 */

import type {
  AnalysisViewConfig,
  DataViewConfig,
  FilterLeaf,
} from '../model/index.js';
import {
  shownHaving,
  shownMetrics,
  withheldLeaves,
  type WithholdsPath,
} from './shownConditions.js';
import { stableFingerprint } from './snapshots.js';
import { formatBoundedList } from './text.js';

const isSame = (one: unknown, other: unknown): boolean =>
  stableFingerprint(one) === stableFingerprint(other);

/**
 * An `analysis` argument with each metric, and the 「只保留」, that is exactly
 * what a tool showed of the one in force put back as it is: the only way to
 * change one metric beside another whose own filter is withheld.
 */
export function withHeldParts(
  analysisArg: Record<string, unknown>,
  current: AnalysisViewConfig,
  withholds: WithholdsPath,
): Record<string, unknown> {
  const { metrics, having } = analysisArg;
  const shown = shownMetrics(current.metrics, withholds);
  return {
    ...analysisArg,
    ...(Array.isArray(metrics)
      ? {
          metrics: metrics.map((metric: unknown) => {
            const at = shown.findIndex(each => isSame(each, metric));
            return at < 0 ? metric : current.metrics[at];
          }),
        }
      : {}),
    ...(having !== undefined &&
    having !== null &&
    current.having &&
    isSame(shownHaving(current, withholds), having)
      ? { having: current.having }
      : {}),
  };
}

const fieldsOf = (leaves: readonly FilterLeaf[]): string[] => [
  ...new Set(leaves.map(leaf => leaf.field)),
];

/** The leaves of `some` that `others` does not hold, each counted once. */
function beyond(
  some: readonly FilterLeaf[],
  others: readonly FilterLeaf[],
): readonly FilterLeaf[] {
  const left = [...others];
  return some.filter(leaf => {
    const at = left.findIndex(other => isSame(other, leaf));
    if (at >= 0) left.splice(at, 1);
    return at < 0;
  });
}

/**
 * What a patch from `before` to `after` is answered with: `said`, what else
 * there is to warn of, and what became of the withheld conditions.
 */
export function withheldChanges(
  before: DataViewConfig,
  after: DataViewConfig,
  withholds: WithholdsPath,
  said: readonly string[],
): { readonly note?: string; readonly warnings?: readonly string[] } {
  const had = withheldLeaves(before, withholds);
  const has = withheldLeaves(after, withholds);
  const set = fieldsOf(beyond(has, had));
  const dropped = fieldsOf(beyond(had, has));
  const warnings =
    dropped.length > 0
      ? [
          ...said,
          `The condition in force on ${formatBoundedList(dropped)} was taken off, and held a value that is not shown: it cannot be put back from here. Tell the user the view is no longer narrowed by it.`,
        ]
      : said;
  return {
    ...(set.length > 0
      ? {
          note: `The condition on ${formatBoundedList(set)} is set as given; its value is not shown back.`,
        }
      : {}),
    ...(warnings.length > 0 ? { warnings } : {}),
  };
}
