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
import type { ViewEngine, ViewRuntime } from '../runtime/index.js';
import {
  collectDefinitionFields,
  collectDerivedMetricRefs,
  metricSourceFields,
} from './definitionFields.js';
import { isWithheldIn, withholdsAny } from './lookupModes.js';
import { isSensitiveFieldDefinition, REDACTED_VALUE } from './redact.js';
import { wordReferences } from '../analysis/formula.js';
import { targetFieldOf } from '../analysis/mapAcross.js';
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
 * The fields withheld in `source` that a tool would carry onto a field shown
 * in `target`: a value held on one stays where it is. A condition that holds
 * none (「为空」) tells what it tells here, and is carried.
 */
export function shownAcross(
  source: DataViewDefinition,
  target: DataViewDefinition,
): WithholdsPath {
  if (source.id === target.id) return () => false;
  const shown = new Set(
    source.fields
      .filter(field => {
        const onto = targetFieldOf(field, target.fields);
        return (
          onto !== undefined &&
          isWithheldIn(source, field) &&
          !isWithheldIn(target, onto)
        );
      })
      .map(field => field.name),
  );
  return name => shown.has(name);
}

/** `admits`, for conditions that carry no withheld value where it is shown. */
export function admitsUnshown(
  admits: (leaf: FilterLeaf) => boolean,
  source: DataViewDefinition,
  target: DataViewDefinition,
): (carried: FilterLeaf, leaf: FilterLeaf) => boolean {
  const isShown = shownAcross(source, target);
  const withheldHere = withheldPaths(source);
  const withheldThere = withheldPaths(target);
  // A predicate's conditions name their array, which is another there.
  const there = (carried: FilterLeaf, leaf: FilterLeaf, path: string) =>
    path.startsWith(`${leaf.field}.`)
      ? `${carried.field}${path.slice(leaf.field.length)}`
      : path;
  return (carried, leaf) =>
    admits(carried) &&
    (holdsNothing(leaf.value) || !isShown(leaf.field)) &&
    leavesIn(
      leaf.value,
      path =>
        source.id !== target.id &&
        withheldHere(path) &&
        !withheldThere(there(carried, leaf, path)),
    ).length === 0;
}

/** Why the fields a scope could not be carried on refuse it, one a line. */
export function whyNotCarried(
  unmapped: readonly string[],
  scope: FilterTree | null,
  source: DataViewDefinition,
  target: DataViewDefinition,
): string[] {
  const isShown = shownAcross(source, target);
  const withholds = withheldPaths(source);
  // Of its own, or of a predicate it holds.
  const held = new Set(
    leavesIn(scope, () => true)
      .filter(
        leaf =>
          isShown(leaf.field) || leavesIn(leaf.value, withholds).length > 0,
      )
      .map(leaf => leaf.field),
  );
  return unmapped.map(field =>
    held.has(field)
      ? `the value held on ${field} is withheld in "${source.id}" and would be shown in "${target.id}"; only the user can open it, in the interface`
      : `${field} has no field there that admits it`,
  );
}

/** Whether a condition holds nothing to mask. */
export function holdsNothing(value: unknown): boolean {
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
 * The scope a view runs under, in words; `onPanel` are the fields its board
 * hands withheld values on (`withheldOnPanel`).
 */
export function scopeLines(
  { definition, scopeFilter, kinds }: ViewRuntime<DataViewConfig>,
  onPanel: ReadonlySet<string> = new Set(),
): string[] {
  const withholds = withheldInView(definition);
  return conditionLines(
    definition.fields,
    scopeFilter,
    kinds,
    field => withholds(field) || onPanel.has(field.name),
  );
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

/**
 * A definition's own metrics as a tool hands them over: in Wow's words, where
 * a condition names its field beside its operands.
 */
export function shownExpression(
  said: unknown,
  withholds: WithholdsPath,
): ToolJsonValue {
  if (Array.isArray(said))
    return said.map(each => shownExpression(each, withholds));
  if (!isRecordObject(said)) return toToolJson(said);
  const isCondition = typeof said.op === 'string';
  const hides =
    isCondition && typeof said.field === 'string' && withholds(said.field);
  const shown: Record<string, ToolJsonValue> = {};
  for (const [key, value] of Object.entries(said)) {
    if (hides && EXPRESSION_OPERANDS.has(key)) shown.withheld = true;
    else shown[key] = shownExpression(value, withholds);
  }
  return shown;
}

const EXPRESSION_OPERANDS: ReadonlySet<string> = new Set([
  'value',
  'values',
  'lowerBound',
  'upperBound',
]);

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
 * A column's or a series' name as a tool hands it over. One worked out from
 * other metrics names each, and the value its own condition keeps with it
 * (`metricReferenceText`): that it has a condition is said here, and what the
 * condition is, by the metric's own filter (`shownMetrics`).
 */
export function shownLabel(label: string): string {
  return wordReferences(label, (fn, named, condition) =>
    [`${fn}(${named}`, ...(condition ? ['with a condition'] : [])]
      .join(', ')
      .concat(')'),
  );
}

/** The entries of a stored list that are read at all: what is no list has none. */
export function entriesOf<T>(list: readonly T[] | undefined): T[] {
  return Array.isArray(list) ? (list.filter(isRecordObject) as T[]) : [];
}

/**
 * Whether the values under an alias of `config` are a withheld field's: a
 * group's or a metric's own field, and those a derived metric is worked out
 * from. One that cannot be read is withheld, and so is an alias the config has
 * not.
 */
export function withheldAliases(
  config: Pick<AnalysisViewConfig, 'metrics'>,
  withholds: WithholdsPath,
): (alias: string) => boolean {
  const metrics = entriesOf(config.metrics);
  const judge = (alias: string, above: ReadonlySet<string>): boolean => {
    const named = metrics.filter(metric => metric.alias === alias);
    if (named.length === 0 || above.has(alias)) return true;
    if (isSensitiveFieldDefinition(undefined, alias)) return true;
    // Two of one alias are refused before they run, and read as stored.
    return named.some(metric => judgeOne(metric, above));
  };
  const judgeOne = (
    metric: AnalysisMetric,
    above: ReadonlySet<string>,
  ): boolean => {
    if (metric.type !== AggregationMetricTypes.DERIVED)
      return metricSourceFields(metric).some(withholds);
    if (!isRecordObject(metric.expression)) return true;
    const refs: string[] = [];
    collectDerivedMetricRefs(metric.expression, refs);
    return refs.some(ref => judge(ref, new Set([...above, metric.alias])));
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

/**
 * An issue's parameters as a tool shows them: where it was found on a
 * condition whose value is withheld, the field and the operator alone, for
 * the others quote the value. The view's own filter is judged at paths of its own, and a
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
  return Object.fromEntries(
    Object.entries(found.params).filter(
      ([name]) => name === 'field' || name === 'operator',
    ),
  );
}

/** The conditions in `tree` that hold a value on a field `asked`, at any depth. */
export function leavesIn(tree: unknown, asked: WithholdsPath): FilterLeaf[] {
  if (!isFilterGroup(tree)) return [];
  return tree.children.flatMap(node => {
    if (!isFilterNode(node)) return [];
    if (isFilterGroup(node)) return leavesIn(node, asked);
    if (holdsNothing(node.value)) return [];
    return asked(node.field) ? [node] : leavesIn(node.value, asked);
  });
}

/** A condition that holds a withheld value: the field or metric, and itself. */
export interface HeldCondition {
  readonly name: string;
  readonly condition: object;
}

const asHeld = (leaf: FilterLeaf): HeldCondition => ({
  name: leaf.field,
  condition: leaf,
});

/** The withheld conditions of a 「只保留」, each by its metric. */
export function heldHaving(
  config: Pick<AnalysisViewConfig, 'metrics' | 'having'>,
  withholds: WithholdsPath,
): HeldCondition[] {
  const isWithheld = withheldAliases(config, withholds);
  const walk = (having: unknown): HeldCondition[] => {
    if (Array.isArray(having)) return having.flatMap(walk);
    if (!isRecordObject(having)) return [];
    return typeof having.metric === 'string' &&
      isWithheld(having.metric) &&
      Object.keys(having).some(key => OPERANDS.has(key))
      ? [{ name: having.metric, condition: having }]
      : walk(having.operands);
  };
  return walk(config.having);
}

/** The conditions of a config that hold a withheld value, wherever they are. */
export function heldConditions(
  config: DataViewConfig,
  withholds: WithholdsPath,
): HeldCondition[] {
  const trees: unknown[] = [config.filter];
  if (config.kind === 'analysis')
    for (const entry of [
      ...entriesOf<object>(config.elements),
      ...entriesOf<object>(config.metrics),
    ])
      trees.push((entry as { readonly filter?: unknown }).filter);
  return [
    ...trees.flatMap(tree => leavesIn(tree, withholds)).map(asHeld),
    ...(config.kind === 'analysis' ? heldHaving(config, withholds) : []),
  ];
}

/** The titles the tools gave the views they opened, by engine. */
const givenTitles = new WeakMap<ViewEngine, Set<string>>();

/** Keeps a title a tool opens a view under: it names no withheld value. */
export function titledByTool(engine: ViewEngine, title: string): void {
  const given = givenTitles.get(engine) ?? new Set();
  givenTitles.set(engine, given.add(title));
}

/**
 * What a view is called to the assistant. One never saved may be named by the
 * group it was opened from (「订单 · 华南」), or by the group of a view before
 * it, and nothing of it says which: where its data withholds any field it goes
 * by its definition's name, unless a tool gave the title. A saved one goes by
 * its title, unless that repeats a value the view holds.
 */
export function shownTitle(
  runtime: ViewRuntime<DataViewConfig>,
  engine: ViewEngine,
): string {
  const { definition, scopeFilter } = runtime;
  const { saved, title, applied } = runtime.getSnapshot();
  const withholds = withheldPaths(definition);
  if (saved) {
    const held = [
      ...heldConditions(applied, withholds),
      ...leavesIn(scopeFilter, withholds).map(asHeld),
    ];
    return saysHeld(title, held, definition) ? definition.title : title;
  }
  if (givenTitles.get(engine)?.has(title)) return title;
  return withholdsAny(definition) ? definition.title : title;
}

/**
 * Whether `title`, which a person gave or kept, repeats a value held: as it is
 * held, as its field's option is called, or a number with its digits grouped.
 */
function saysHeld(
  title: string,
  held: readonly HeldCondition[],
  definition: DataViewDefinition,
): boolean {
  const ungrouped = title.replace(/(?<=\d)[,_\s](?=\d{3})/g, '');
  const options = definition.fields.flatMap(field => field.options ?? []);
  const says = (value: unknown): boolean => {
    if (typeof value === 'string' || typeof value === 'number')
      return (
        String(value).trim() !== '' &&
        (title.includes(String(value)) ||
          ungrouped.includes(String(value)) ||
          options.some(
            option => option.value === value && title.includes(option.label),
          ))
      );
    if (Array.isArray(value)) return value.some(says);
    return isRecordObject(value) && Object.values(value).some(says);
  };
  return held.some(({ condition }) =>
    Object.entries(condition).some(
      ([key, value]) => OPERANDS.has(key) && says(value),
    ),
  );
}
