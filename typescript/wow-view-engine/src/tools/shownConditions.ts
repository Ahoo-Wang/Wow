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
 * The conditions a tool shows the assistant, their values masked where the
 * field's are. A value a condition holds on a withheld field came from a
 * reader or, by a press on a group, from the data itself: shown beside rows
 * that mask it, it would tell what they do not. One rule, by the field alone,
 * for every place a condition is shown (a filter's state, a summary of what
 * is in force, a metric's or an element's own filter, 「只保留」, the name of a
 * view opened from a press); who wrote the value is not known, so a value
 * the assistant set is masked like any other.
 */

import type { ToolJsonObject, ToolJsonValue } from '@ahoo-wang/wow-client/dsl';
import {
  describeFilter,
  isFilterGroup,
  isFilterNode,
  type FieldKind,
  type FieldKindDescription,
  type FieldKindRegistry,
} from '../filter/index.js';
import { OPERATOR_TEXT } from '../filter/operatorWords.js';
import type {
  DataViewConfig,
  DataViewDefinition,
  FieldDefinition,
  FilterTree,
} from '../model/index.js';
import type {
  CrossFilterOutcome,
  DashboardRuntime,
  ViewEngine,
  ViewRuntime,
} from '../runtime/index.js';
import { isWithheldIn, withheldFilterReason } from './lookupModes.js';
import {
  isSensitiveFieldDefinition,
  maskedOrNull,
  REDACTED_VALUE,
} from './redact.js';
import { isRecordObject, toToolJson } from './text.js';

/** Whether the values of a field are withheld from the assistant. */
export type Withholds = (field: FieldDefinition) => boolean;

/** What a view withholds: a sensitive field, and one its access masks. */
export function withheldInView(definition: DataViewDefinition): Withholds {
  return field => isWithheldIn(definition, field);
}

/** What a board withholds: a filter, by the panels' fields it is wired to. */
export function withheldOnBoard(
  runtime: DashboardRuntime,
  engine: ViewEngine,
): Withholds {
  return field => withheldFilterReason(field, runtime, engine) !== null;
}

/** A condition's reading without its value: the field and what is asked. */
function withoutValue(
  said: FieldKindDescription,
  field: FieldDefinition,
  operator: keyof typeof OPERATOR_TEXT,
): FieldKindDescription {
  // 「为空」 and a value the kind cannot read hold nothing to mask.
  const valueless =
    said.items === undefined &&
    (said.value.kind === 'none' || said.value.kind === 'blank');
  return valueless
    ? said
    : {
        text: `${field.label} ${OPERATOR_TEXT[said.operator ?? operator]} ${REDACTED_VALUE}`,
        value: { kind: 'text', value: REDACTED_VALUE },
      };
}

/**
 * `kinds`, each reading a condition on a withheld field without its value.
 * The registry a kind is handed is this one too, so a condition inside a
 * predicate is read by the same rule.
 */
function maskingKinds(
  kinds: FieldKindRegistry,
  withholds: Withholds,
): FieldKindRegistry {
  return new Map(
    [...kinds].map(([id, kind]): [typeof id, FieldKind] => [
      id,
      Object.assign(Object.create(kind) as FieldKind, {
        describe: (context: Parameters<FieldKind['describe']>[0]) => {
          const said = kind.describe(context);
          return withholds(context.field)
            ? withoutValue(said, context.field, context.leaf.operator)
            : said;
        },
      }),
    ]),
  );
}

/** The conditions of `tree` in words, one a line, withheld values masked. */
export function conditionLines(
  fields: readonly FieldDefinition[],
  tree: FilterTree | null | undefined,
  kinds: FieldKindRegistry,
  withholds: Withholds,
): string[] {
  return tree
    ? describeFilter(fields, tree, maskingKinds(kinds, withholds)).map(
        item => item.text,
      )
    : [];
}

/**
 * `tree` as a tool hands it over whole (a metric's own filter). A withheld
 * condition has no `value`, and says so: sent back as it is, it is refused as
 * unfinished rather than run over the mask.
 */
function shownTree(
  tree: FilterTree,
  fields: ReadonlyMap<string, FieldDefinition>,
  withholds: Withholds,
): ToolJsonValue {
  return {
    op: tree.op,
    children: tree.children.map((node): ToolJsonValue => {
      if (!isFilterNode(node)) return null;
      if (isFilterGroup(node)) return shownTree(node, fields, withholds);
      const { value, ...rest } = node;
      const field = fields.get(node.field);
      const withheld = field
        ? withholds(field)
        : isSensitiveFieldDefinition(undefined, node.field);
      if (value === undefined || value === null) return toToolJson(node);
      if (withheld)
        return { ...(toToolJson(rest) as ToolJsonObject), withheld: true };
      return {
        ...(toToolJson(rest) as ToolJsonObject),
        // A predicate over an array's elements holds conditions of its own.
        value:
          isRecordObject(value) && Array.isArray(value.children)
            ? shownTree(
                value as unknown as FilterTree,
                new Map([
                  ...fields,
                  ...(field?.elements ?? []).map(
                    (element): [string, FieldDefinition] => {
                      const name = `${node.field}.${element.name}`;
                      return [name, { ...element, name }];
                    },
                  ),
                ]),
                withholds,
              )
            : toToolJson(value),
      };
    }),
  };
}

/** An analysis's metrics as a tool hands them over, their filters masked. */
export function shownMetrics(
  metrics: readonly object[],
  fields: ReadonlyMap<string, FieldDefinition>,
  withholds: Withholds,
): ToolJsonValue {
  return metrics.map((metric): ToolJsonValue => {
    const said = toToolJson(metric) as ToolJsonObject;
    const { filter } = metric as { readonly filter?: FilterTree };
    return filter
      ? { ...said, filter: shownTree(filter, fields, withholds) }
      : said;
  });
}

/** The operands of a 「只保留」 condition, whichever its type. */
const OPERANDS: ReadonlySet<string> = new Set([
  'value',
  'values',
  'lower',
  'upper',
]);

/**
 * A 「只保留」 as a tool hands it over: no operand of a withheld metric's.
 * `aliases` is each alias by the field its values are masked as.
 */
export function shownHaving(
  having: unknown,
  aliases: ReadonlyMap<string, FieldDefinition>,
  withholds: Withholds,
): ToolJsonValue {
  if (Array.isArray(having))
    return having.map(each => shownHaving(each, aliases, withholds));
  if (!isRecordObject(having)) return toToolJson(having);
  const alias = typeof having.metric === 'string' ? having.metric : undefined;
  const field = alias === undefined ? undefined : aliases.get(alias);
  const withheld =
    alias !== undefined &&
    (isSensitiveFieldDefinition(field, alias) ||
      (field !== undefined && withholds(field)));
  const shown: Record<string, ToolJsonValue> = {};
  for (const [key, value] of Object.entries(having))
    if (!withheld || !OPERANDS.has(key))
      shown[key] = shownHaving(value, aliases, withholds);
  return withheld ? { ...shown, withheld: true } : shown;
}

/** The values of a board's filters by name, the withheld ones masked. */
export function shownFilterValues(
  runtime: DashboardRuntime,
  engine: ViewEngine,
): Record<string, ToolJsonValue> {
  const withholds = withheldOnBoard(runtime, engine);
  const fields = new Map(runtime.fields.map(field => [field.name, field]));
  return Object.fromEntries(
    Object.entries(runtime.getSnapshot().filters.values).map(
      ([name, value]): [string, ToolJsonValue] => {
        const field = fields.get(name);
        return [
          name,
          field && withholds(field) ? maskedOrNull(value) : toToolJson(value),
        ];
      },
    ),
  );
}

/**
 * What a view is called to the assistant. One never saved and opened from a
 * group is named by the group (「订单 · 华南」): where what narrows it holds a
 * withheld value, it goes by its definition's name.
 */
export function shownTitle(runtime: ViewRuntime<DataViewConfig>): string {
  const { definition, scopeFilter, kinds } = runtime;
  const { saved, title, applied } = runtime.getSnapshot();
  if (saved) return title;
  const withholds = withheldInView(definition);
  const names = [applied.filter, scopeFilter].some(tree =>
    conditionLines(definition.fields, tree, kinds, withholds).some(line =>
      line.includes(REDACTED_VALUE),
    ),
  );
  return names ? definition.title : title;
}

/**
 * What a press on a board did, as a tool hands it over: a withheld filter
 * without the values it declares.
 */
export function shownOutcome(
  outcome: CrossFilterOutcome,
  withholds: Withholds,
): ToolJsonValue {
  if (outcome.kind === 'none' || !withholds(outcome.filter))
    return toToolJson(outcome);
  const filter: Partial<typeof outcome.filter> = { ...outcome.filter };
  delete filter.options;
  delete filter.default;
  return toToolJson({ ...outcome, filter });
}

/** Whether a value given is the mask a withheld value is shown as. */
export function isShownMask(value: unknown): boolean {
  return Array.isArray(value)
    ? value.some(isShownMask)
    : value === REDACTED_VALUE;
}
