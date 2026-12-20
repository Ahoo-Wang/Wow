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
  isFilterLeaf,
  isFilterNode,
  type FieldKind,
  type FieldKindDescription,
  type FieldKindRegistry,
} from '../filter/index.js';
import { OPERATOR_TEXT } from '../filter/operatorWords.js';
import {
  AggregationMetricTypes,
  type AnalysisMetric,
  type AnalysisViewConfig,
  type DataViewConfig,
  type DataViewDefinition,
  type FieldDefinition,
  type FilterLeaf,
  type FilterTree,
  type Issue,
} from '../model/index.js';
import type {
  CrossFilterOutcome,
  DashboardRuntime,
  ViewEngine,
  ViewRuntime,
} from '../runtime/index.js';
import {
  collectDerivedMetricRefs,
  metricSourceFields,
} from './exploreExport.js';
import {
  hasUnreadWire,
  isWithheldIn,
  withheldFilterReason,
} from './lookupModes.js';
import {
  isSensitiveFieldDefinition,
  maskedOrNull,
  REDACTED_VALUE,
} from './redact.js';
import { collectDefinitionFields } from './resolveLabels.js';
import { isRecordObject, toToolJson } from './text.js';

/** Whether the values of a field are withheld from the assistant. */
export type Withholds = (field: FieldDefinition) => boolean;

/** The same by a field's path; one the definition has not is withheld. */
export type WithholdsPath = (path: string) => boolean;

/** What a view withholds: a sensitive field, and one its access masks. */
export function withheldInView(definition: DataViewDefinition): Withholds {
  return field => isWithheldIn(definition, field);
}

/** `withheldInView`, asked by the path a condition or a metric names. */
export function withheldPaths(definition: DataViewDefinition): WithholdsPath {
  const fields = new Map<string, FieldDefinition>();
  collectDefinitionFields(definition.fields, '', fields);
  return path => {
    const field = fields.get(path);
    return field === undefined || isWithheldIn(definition, field);
  };
}

/**
 * What a board withholds: a filter, by the panels' fields it is or was wired
 * to. While one of them cannot be read it may be withheld, so it is.
 */
export function withheldOnBoard(
  runtime: DashboardRuntime,
  engine: ViewEngine,
): Withholds {
  return field =>
    withheldFilterReason(field, runtime, engine) !== null ||
    hasUnreadWire(field.name, runtime);
}

/** Whether a condition holds nothing to mask. */
function holdsNothing(value: unknown): boolean {
  return (
    value === undefined ||
    value === null ||
    value === '' ||
    (Array.isArray(value) && value.length === 0)
  );
}

/** A condition's reading without its value: the field and what is asked. */
function withoutValue(
  said: FieldKindDescription,
  field: FieldDefinition,
  leaf: FilterLeaf,
): FieldKindDescription {
  if (holdsNothing(leaf.value)) return said;
  const asked = `${field.label} ${OPERATOR_TEXT[said.operator ?? leaf.operator]}`;
  // 「为空」 over a value left behind asks nothing with it: the words of the
  // kind are not repeated, for they may say it.
  return said.items === undefined && said.value.kind === 'none'
    ? { text: asked, value: { kind: 'none' } }
    : {
        text: `${asked} ${REDACTED_VALUE}`,
        value: { kind: 'text', value: REDACTED_VALUE },
      };
}

/**
 * `kinds`, each reading a condition on a withheld field without its value.
 * The registry a kind is handed is this one too, so a condition inside a
 * predicate is read by the same rule. A kind is a host's own object, frozen
 * or of a class with private members: it is asked, never copied.
 */
function maskingKinds(
  kinds: FieldKindRegistry,
  withholds: Withholds,
): FieldKindRegistry {
  return new Map(
    [...kinds].map(([id, kind]): [typeof id, FieldKind] => {
      const describe: FieldKind['describe'] = context => {
        const said = kind.describe(context);
        return withholds(context.field)
          ? withoutValue(said, context.field, context.leaf)
          : said;
      };
      const masking = new Proxy({} as FieldKind, {
        has: (_target, key) => key in kind,
        get: (_target, key) => {
          if (key === 'describe') return describe;
          const member: unknown = Reflect.get(kind, key, kind);
          return typeof member === 'function'
            ? (member.bind(kind) as unknown)
            : member;
        },
      });
      return [id, masking];
    }),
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
 * `tree` as a tool hands it over whole (a metric's own filter): a withheld
 * condition has no `value`, and says so.
 */
function shownTree(tree: unknown, withholds: WithholdsPath): ToolJsonValue {
  // What is no tree of conditions asks nothing: an empty object is said.
  if (!isFilterGroup(tree))
    return isRecordObject(tree) && Object.keys(tree).length === 0 ? {} : null;
  return {
    op: tree.op,
    children: tree.children.map((node): ToolJsonValue => {
      if (!isFilterNode(node)) return null;
      if (isFilterGroup(node)) return shownTree(node, withholds);
      const { value, ...rest } = node;
      if (value === undefined || value === null) return toToolJson(node);
      const said = toToolJson(rest) as ToolJsonObject;
      if (withholds(node.field)) return { ...said, withheld: true };
      // A predicate over an array's elements holds conditions of its own.
      return {
        ...said,
        value: isFilterGroup(value)
          ? shownTree(value, withholds)
          : toToolJson(value),
      };
    }),
  };
}

/** An analysis's metrics as a tool hands them over, their filters masked. */
export function shownMetrics(
  metrics: readonly object[],
  withholds: WithholdsPath,
): ToolJsonObject[] {
  return metrics.map(metric => {
    const said = toToolJson(metric) as ToolJsonObject;
    const { filter } = metric as { readonly filter?: unknown };
    return filter === undefined
      ? said
      : { ...said, filter: shownTree(filter, withholds) };
  });
}

/**
 * Whether the values under an alias of `config` are a withheld field's: a
 * group's or a metric's own field, and those a derived metric is worked out
 * from. An alias the config has not is withheld.
 */
function withheldAliases(
  config: Pick<AnalysisViewConfig, 'metrics'>,
  withholds: WithholdsPath,
): (alias: string) => boolean {
  const metrics = new Map(
    config.metrics.map((metric): [string, AnalysisMetric] => [
      metric.alias,
      metric,
    ]),
  );
  const judge = (alias: string, above: ReadonlySet<string>): boolean => {
    const metric = metrics.get(alias);
    if (!metric || above.has(alias)) return true;
    if (isSensitiveFieldDefinition(undefined, alias)) return true;
    if (metric.type !== AggregationMetricTypes.DERIVED)
      return metricSourceFields(metric).some(withholds);
    const refs: string[] = [];
    collectDerivedMetricRefs(metric.expression, refs);
    return refs.some(ref => judge(ref, new Set([...above, alias])));
  };
  return alias => judge(alias, new Set());
}

/** The operands of a 「只保留」 condition, whichever its type. */
const OPERANDS: ReadonlySet<string> = new Set([
  'value',
  'values',
  'lower',
  'upper',
]);

/** A 「只保留」 as a tool hands it over: no operand of a withheld metric's. */
export function shownHaving(
  config: Pick<AnalysisViewConfig, 'metrics' | 'having'>,
  withholds: WithholdsPath,
): ToolJsonValue {
  const isWithheld = withheldAliases(config, withholds);
  const said = (having: unknown): ToolJsonValue => {
    if (Array.isArray(having)) return having.map(said);
    if (!isRecordObject(having)) return toToolJson(having);
    const hides =
      typeof having.metric === 'string' && isWithheld(having.metric);
    const shown: Record<string, ToolJsonValue> = {};
    for (const [key, value] of Object.entries(having)) {
      if (hides && OPERANDS.has(key)) shown.withheld = true;
      else shown[key] = said(value);
    }
    return shown;
  };
  return said(config.having ?? null);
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
          !field || withholds(field) ? maskedOrNull(value) : toToolJson(value),
        ];
      },
    ),
  );
}

/**
 * An issue's parameters as a tool shows them: where it was found on a
 * condition whose value is withheld, the field alone, for the others quote
 * the value. The view's own filter is judged at paths of its own, and a
 * predicate's conditions at paths that leave its `value` out.
 */
export function shownParams(
  found: Issue,
  config: DataViewConfig,
  withholds: WithholdsPath,
): Issue['params'] {
  if (!found.params) return undefined;
  let at: unknown = found.path[0] === 'children' ? config.filter : config;
  let field: string | undefined;
  for (const step of found.path) {
    const holder = isFilterLeaf(at) && step === 'children' ? at.value : at;
    if (holder === null || typeof holder !== 'object') break;
    at = (holder as unknown as Record<string | number, unknown>)[step];
    if (isFilterLeaf(at)) field = at.field;
  }
  if (field === undefined || !withholds(field)) return found.params;
  return 'field' in found.params ? { field: found.params.field } : {};
}

/** The conditions of a config that hold a withheld value, wherever they are. */
export function withheldLeaves(
  config: DataViewConfig,
  withholds: WithholdsPath,
): readonly FilterLeaf[] {
  const found: FilterLeaf[] = [];
  const walk = (tree: unknown): void => {
    if (!isFilterGroup(tree)) return;
    for (const node of tree.children) {
      if (!isFilterNode(node)) continue;
      if (isFilterGroup(node)) walk(node);
      else if (holdsNothing(node.value)) continue;
      else if (withholds(node.field)) found.push(node);
      else walk(node.value);
    }
  };
  walk(config.filter);
  if (config.kind === 'analysis') {
    for (const entry of [...(config.elements ?? []), ...config.metrics])
      if (isRecordObject(entry)) walk(entry.filter);
  }
  return found;
}

/**
 * What a view is called to the assistant. One never saved and opened from a
 * group is named by the group (「订单 · 华南」): where what it was opened with
 * narrows it by a withheld value, it goes by its definition's name, whatever
 * has been taken off since.
 */
export function shownTitle(runtime: ViewRuntime<DataViewConfig>): string {
  const { definition, scopeFilter } = runtime;
  const { saved, title, applied } = runtime.getSnapshot();
  if (saved) return title;
  const withholds = withheldPaths(definition);
  const opened = runtime.opened ?? applied;
  const named = [
    opened,
    { ...opened, filter: scopeFilter ?? opened.filter },
  ].some(config => withheldLeaves(config, withholds).length > 0);
  return named ? definition.title : title;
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
