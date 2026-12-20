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

import type { ToolJsonObject } from '@ahoo-wang/wow-client/dsl';
import type {
  AnalysisViewConfig,
  DataViewConfig,
  Issue,
} from '../model/index.js';
import {
  entriesOf,
  heldConditions,
  heldHaving,
  shownParams,
  withheldAliases,
  type HeldCondition,
  type WithholdsPath,
} from './shownConditions.js';
import { validationIssueHint } from './normalizeDateValue.js';
import { stableFingerprint } from './snapshots.js';
import { formatBoundedList, isRecordObject, toolError } from './text.js';

type Members = Readonly<Record<string, unknown>>;

/**
 * `input` with each condition marked withheld given the value `heldBy` finds
 * for it; one it finds none for is left as it is, for its reader to refuse.
 */
function restored(
  input: unknown,
  heldBy: (given: Members) => object | undefined,
): unknown {
  if (Array.isArray(input)) return input.map(each => restored(each, heldBy));
  if (!isRecordObject(input)) return input;
  if (input.withheld === true) return heldBy(input) ?? input;
  return Object.fromEntries(
    Object.entries(input).map(([key, value]) => [key, restored(value, heldBy)]),
  );
}

/** Takes, once each, the held condition that asks what a given one does. */
function taking(
  own: readonly HeldCondition[],
  others: readonly HeldCondition[] = [],
): (given: Members) => object | undefined {
  const left = own.map(held => held.condition as Members);
  const asks = (given: Members) => (held: Members) =>
    ['field', 'metric', 'type', 'operator'].every(
      key => held[key] === given[key],
    );
  return given => {
    const at = left.findIndex(asks(given));
    if (at >= 0) return left.splice(at, 1)[0];
    // Of another metric, where they all hold the same: a metric renamed.
    const same = others
      .map(held => held.condition as Members)
      .filter(asks(given));
    return new Set(same.map(stableFingerprint)).size === 1
      ? same[0]
      : undefined;
  };
}

/**
 * An `analysis` argument with the values its withheld conditions hold put
 * back: those of its metrics' own filters, by the metric's alias, and those of
 * 「只保留」. So one part is edited beside another whose value is not shown.
 */
export function withHeldParts(
  analysisArg: Members,
  current: AnalysisViewConfig,
  withholds: WithholdsPath,
): Record<string, unknown> {
  const { metrics, having } = analysisArg;
  const own = entriesOf(current.metrics);
  const heldIn = (entries: AnalysisViewConfig['metrics'][number][]) =>
    entries.flatMap(metric =>
      'filter' in metric && metric.filter
        ? heldConditions(
            { kind: 'record', filter: metric.filter } as DataViewConfig,
            withholds,
          )
        : [],
    );
  return {
    ...analysisArg,
    ...(Array.isArray(metrics)
      ? {
          metrics: metrics.map((given: unknown) => {
            const alias = isRecordObject(given) ? given.alias : undefined;
            return restored(
              given,
              taking(
                heldIn(own.filter(each => each.alias === alias)),
                heldIn(own),
              ),
            );
          }),
        }
      : {}),
    ...(having === undefined
      ? {}
      : {
          having: restored(having, taking(heldHaving(current, withholds))),
        }),
  };
}

const namesOf = (held: readonly HeldCondition[]): string[] => [
  ...new Set(held.map(each => each.name)),
];

/** The fields and metrics a call gives a condition of; not one it sends back. */
function namedIn(given: unknown): ReadonlySet<string> {
  if (Array.isArray(given)) return new Set(given.flatMap(e => [...namedIn(e)]));
  if (!isRecordObject(given) || given.withheld === true) return new Set();
  const { field, metric } = given;
  return new Set([
    ...[field, metric].filter(name => typeof name === 'string'),
    ...namedIn(Object.values(given)),
  ]);
}

/** The conditions of `some` that `others` does not hold, each counted once. */
function beyond(
  some: readonly HeldCondition[],
  others: readonly HeldCondition[],
): readonly HeldCondition[] {
  const left = others.map(stableFingerprint);
  return some.filter(held => {
    const at = left.indexOf(stableFingerprint(held));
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
  {
    said,
    given,
  }: {
    readonly said: readonly string[];
    /** The call's own arguments, for the conditions it names. */
    readonly given: unknown;
  },
): { readonly note?: string; readonly warnings?: readonly string[] } {
  const had = heldConditions(before, withholds);
  const has = heldConditions(after, withholds);
  // Said of each the call names: said of those that changed alone, it would
  // tell whether a value given is the one held.
  const named = namedIn(given);
  const set = [
    ...new Set([
      ...namesOf(has).filter(name => named.has(name)),
      ...namesOf(beyond(has, had)),
    ]),
  ];
  // One given another value is replaced: it narrows the view all the same.
  const dropped = namesOf(beyond(had, has)).filter(name => !set.includes(name));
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

/** The issues a patched `config` is refused with, as a tool answers them. */
export function issuesShown(
  issues: readonly Issue[],
  config: DataViewConfig,
  withholds: WithholdsPath,
) {
  return issues.map(found => {
    const hint = validationIssueHint(found.code, found.params);
    return {
      severity: found.severity,
      code: found.code,
      path: found.path.join('.'),
      params: shownParams(found, config, withholds),
      ...(hint ? { hint } : {}),
    };
  });
}

/** Whether the condition `held` stands in a 「只保留」 as it was. */
function keeps(having: unknown, held: object): boolean {
  if (Array.isArray(having)) return having.some(each => keeps(each, held));
  return (
    isRecordObject(having) && (having === held || keeps(having.operands, held))
  );
}

/**
 * The refusal of a patch that keeps a 「只保留」 as it was, its operand with it,
 * while the alias it names stops naming a metric over a withheld field: nothing
 * would say any more that the operand is withheld. Only the very condition in
 * force counts, kept or sent back as it was shown: one the call gives a value
 * of its own is never compared, for the answer would tell whether it is equal.
 */
export function unmaskedHavingRefusal(
  before: AnalysisViewConfig,
  after: AnalysisViewConfig,
  withholds: WithholdsPath,
): ToolJsonObject | undefined {
  const named = new Set(entriesOf(after.metrics).map(metric => metric.alias));
  const isWithheld = withheldAliases(after, withholds);
  const lost = heldHaving(before, withholds).filter(
    ({ name, condition }) =>
      !(named.has(name) && isWithheld(name)) && keeps(after.having, condition),
  );
  return lost.length === 0
    ? undefined
    : toolError(
        'forbidden',
        `The having on "${lost[0].name}" holds a value over a withheld field, and after this edit that alias would not name one: nothing would say any more that the value is withheld. Nothing was changed.`,
        {
          hint: 'Give the new metric another alias and leave the one the having names as it is, or pass a new analysis.having (null to take it off) in the same call.',
        },
      );
}
