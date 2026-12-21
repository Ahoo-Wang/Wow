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
  AnalysisViewConfig,
  DataViewConfig,
  Issue,
} from '@ahoo-wang/wow-view-engine';
import { DASHBOARD_FILTER_TYPES } from '@ahoo-wang/wow-view-engine/spi';
import { stableFingerprint } from '../core/snapshots.js';
import { validationIssueHint } from './normalizeDateValue.js';
import { REDACTED_VALUE } from './redact.js';
import { formatBoundedList, isRecordObject, toolError } from './text.js';
import {
  entriesOf,
  HAVING_OPERANDS,
  heldConditions,
  heldHaving,
  isWithheldToken,
  shownParams,
  withheldAliases,
  type HeldCondition,
  type WithholdsPath,
} from './withheldConditions.js';

type Members = Readonly<Record<string, unknown>>;

/** Whether `value` is, or contains at any depth, the `[REDACTED]` mask. */
export function holdsShownMask(value: unknown): boolean {
  if (typeof value === 'string') return value.trim() === REDACTED_VALUE;
  if (Array.isArray(value)) return value.some(holdsShownMask);
  return isRecordObject(value) && Object.values(value).some(holdsShownMask);
}

function maskedName(
  input: unknown,
  withholds: WithholdsPath,
): string | undefined {
  if (Array.isArray(input)) {
    for (const entry of input) {
      const found = maskedName(entry, withholds);
      if (found !== undefined) return found;
    }
    return undefined;
  }
  if (!isRecordObject(input)) return undefined;
  const { field, metric } = input;
  const name = typeof field === 'string' ? field : metric;
  if (
    typeof name === 'string' &&
    (isWithheldToken(input) ||
      (typeof field === 'string' &&
        holdsShownMask(input) &&
        withholds(field)) ||
      (typeof field !== 'string' &&
        [...HAVING_OPERANDS].some(key => holdsShownMask(input[key]))))
  ) {
    return name;
  }
  return maskedName(Object.values(input), withholds);
}

/**
 * Refuses any condition in `inputs` that passes `[REDACTED]` on a withheld
 * field or carries an unresolved `{ withheld: true }` token.
 */
export function shownMaskRefusal(
  withholds: WithholdsPath,
  ...inputs: readonly unknown[]
): ToolJsonObject | undefined {
  const name = maskedName(inputs, withholds);
  return name === undefined
    ? undefined
    : toolError(
        'invalid_arguments',
        `The condition on "${name}" was given the mask its value is shown as, not a value. Nothing was changed.`,
        {
          hint: 'A condition in force keeps its value: to change the others, use filter.mode "merge" and leave that field out, or send back a metric or a having with its withheld conditions as view_inspect shows them. To replace it, pass the value the user gives.',
        },
      );
}

/** Refusal when `search` on a withheld search field is given `[REDACTED]`. */
export const MASKED_SEARCH: ToolJsonObject = toolError(
  'invalid_arguments',
  'The search was given the mask its text is shown as, not a text to look for.',
  {
    hint: 'Leave search out to keep the one in force, or pass the text the user gives.',
  },
);

/**
 * Refuses a `manage_filter` edit of what a filter that hides its value
 * holds by default: `defaultValue` (`null` included), `multiple` (which
 * trims a default to one value) and `retype` (which clears it). The mask is
 * no value; any other default is the user's to set, refused in the same
 * words whatever it is. A new filter (`add`) is the tool's own.
 */
export function hiddenDefaultRefusal(
  args: ToolJsonObject,
  hides: (name: string) => boolean,
  typeOf: (name: string) => string | undefined,
): ToolJsonObject | undefined {
  const spec = args.filterSpec;
  if (
    !isRecordObject(spec) ||
    spec.op === 'add' ||
    typeof spec.name !== 'string'
  )
    return undefined;
  // A type there is not is told as such; the type it has changes nothing.
  const retyped =
    spec.op === 'retype' &&
    typeof spec.type === 'string' &&
    (DASHBOARD_FILTER_TYPES as readonly string[]).includes(spec.type) &&
    spec.type !== typeOf(spec.name);
  if (
    !(
      spec.defaultValue !== undefined ||
      retyped ||
      (spec.op === 'update' && typeof spec.multiple === 'boolean')
    ) ||
    !hides(spec.name)
  )
    return undefined;
  return holdsShownMask(spec.defaultValue)
    ? toolError(
        'invalid_arguments',
        'filterSpec.defaultValue was given the mask a withheld value is shown as, not a value.',
        { hint: 'Leave defaultValue out to keep the one set.' },
      )
    : toolError(
        'forbidden',
        `Filter "${spec.name}" hides its value: its default, and whether it takes several values or which type it is, are the user's to set.`,
        {
          hint: 'Leave defaultValue, multiple and the type as they are, or ask the user to change them in the interface.',
        },
      );
}

/** Refuses drilling or pressing a row whose withheld group value is `[REDACTED]`. */
export function maskedGroupRefusal(
  aliases: readonly string[],
  ...rows: readonly (Readonly<Record<string, unknown>> | null)[]
): ToolJsonObject | undefined {
  const masked = aliases.filter(alias =>
    rows.some(row => row !== null && holdsShownMask(row[alias])),
  );
  return masked.length === 0
    ? undefined
    : toolError(
        'forbidden',
        `The row's group ${formatBoundedList(masked)} is withheld: the mask shown in its place does not say which group it is.`,
        {
          hint: 'Ask the user to press the group in the interface, or group by a field that is not withheld.',
        },
      );
}

function restored(
  input: unknown,
  heldBy: (given: Members) => object | undefined,
): unknown {
  if (Array.isArray(input)) return input.map(each => restored(each, heldBy));
  if (!isRecordObject(input)) return input;
  if (isWithheldToken(input)) return heldBy(input) ?? input;
  return Object.fromEntries(
    Object.entries(input).map(([key, value]) => [key, restored(value, heldBy)]),
  );
}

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
    const same = others
      .map(held => held.condition as Members)
      .filter(asks(given));
    return new Set(same.map(stableFingerprint)).size === 1
      ? same[0]
      : undefined;
  };
}

/**
 * Restores live held conditions in `analysisArg` wherever `{ withheld: true }`
 * tokens were round-tripped in `metrics[].filter` or `having`.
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

function namedIn(given: unknown): ReadonlySet<string> {
  if (Array.isArray(given)) {
    return new Set(given.flatMap(entry => [...namedIn(entry)]));
  }
  if (!isRecordObject(given) || isWithheldToken(given)) return new Set();
  const { field, metric } = given;
  return new Set([
    ...[field, metric].filter(
      (name): name is string => typeof name === 'string',
    ),
    ...namedIn(Object.values(given)),
  ]);
}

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
 * Summarizes withheld condition changes across a query patch: emits `note`
 * when a withheld condition was set and appends a warning when one was dropped.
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
    readonly given: unknown;
  },
): { readonly note?: string; readonly warnings?: readonly string[] } {
  const had = heldConditions(before, withholds);
  const has = heldConditions(after, withholds);
  const named = namedIn(given);
  const set = [
    ...new Set([
      ...namesOf(has).filter(name => named.has(name)),
      ...namesOf(beyond(has, had)),
    ]),
  ];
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

/** Projects validation issues with operand params stripped on withheld conditions. */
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

function keeps(having: unknown, held: object): boolean {
  if (Array.isArray(having)) return having.some(each => keeps(each, held));
  return (
    isRecordObject(having) && (having === held || keeps(having.operands, held))
  );
}

/**
 * Refuses an analysis patch that keeps a live withheld `having` condition
 * while reassigning its metric alias to a non-withheld metric.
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
