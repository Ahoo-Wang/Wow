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

import type { ToolJsonObject, ToolJsonValue } from '../core/contract.js';
import type {
  AnalysisMetric,
  DashboardRuntime,
  AnalysisViewConfig,
  DataViewConfig,
  DataViewDefinition,
  FieldDefinition,
  FieldKindRegistry,
  FilterLeaf,
  FilterTree,
  Issue,
  ViewEngine,
  ViewRuntime,
  ViewRuntimeState,
} from '@ahoo-wang/wow-view-engine';
import {
  describeFilter,
  groupFieldsOf,
  isFilterGroup,
  isFilterLeaf,
  isFilterNode,
  targetFieldOf,
  wordReferences,
} from '@ahoo-wang/wow-view-engine/spi';
import {
  collectDefinitionFields,
  collectDerivedMetricRefs,
  currencyPathAt,
  currentPath,
  fieldsByPath,
  metricSourceFields,
  namedPaths,
} from './definitionFields.js';
import {
  hiddenFilterReason,
  isMaskedFieldInDefinition,
  isWithheldIn,
  withholdsAnywhere,
} from './lookupModes.js';
import { isSensitiveFieldDefinition, REDACTED_VALUE } from './redact.js';
import { isRecordObject, toolError, toToolJson } from './text.js';
import { AggregationMetricTypes } from './wire.js';

/**
 * Opaque placeholder token standing for a withheld condition value in
 * projected tool payloads (`question.metrics`, `question.having`, schema
 * metrics). Round-tripping the containing condition back into `view_query`
 * restores the live held value without revealing it to the assistant.
 *
 * @experimental
 */
export interface WithheldToken {
  readonly withheld: true;
}

/**
 * Type guard recognizing a {@link WithheldToken} marker on a condition object.
 *
 * @experimental
 */
export function isWithheldToken(value: unknown): value is WithheldToken {
  return isRecordObject(value) && value.withheld === true;
}

/** Predicate deciding whether a field's values are withheld from the assistant. */
export type Withholds = (field: FieldDefinition) => boolean;

/** Predicate deciding whether a qualified field path is withheld. */
export type WithholdsPath = (path: string) => boolean;

/** Whether a filter value carries no concrete operand. */
export function holdsNothing(value: unknown): boolean {
  if (value === undefined || value === null) return true;
  if (typeof value === 'string') return value.trim() === '';
  if (Array.isArray(value)) return value.length === 0;
  return false;
}

/** Returns the field-level withholding predicate for `definition`. */
export function withheldInView(definition: DataViewDefinition): Withholds {
  return field => isWithheldIn(definition, field);
}

/**
 * The questions a view's answer on hand is masked by, where either masks it:
 * first the one it ran as, which `applied` leaves behind as soon as the next is
 * asked, for good where that fails; then `applied`, whose fields alone take the
 * names a source's descriptor gives them.
 */
export function questionsOf<C>({
  result,
  applied,
}: Pick<ViewRuntimeState<C>, 'result' | 'applied'>): readonly [C, C] {
  return [result?.config ?? applied, applied];
}

/** Returns the path-level withholding predicate for `definition` (covering sensitivity, access `maskedColumns`/`joinMasks`, nested element paths, and search fields). */
export function withheldPaths(
  definition: DataViewDefinition,
  reachable?: ReadonlyMap<string, FieldDefinition>,
): WithholdsPath {
  const byPath = fieldsByPath(definition, reachable);
  const isWithheld = (path: string) => {
    const field = byPath.get(path);
    return field
      ? isWithheldIn(definition, field)
      : isMaskedFieldInDefinition(definition, path) ||
          isSensitiveFieldDefinition(undefined, path);
  };
  return path => isWithheld(path) || isWithheld(currentPath(definition, path));
}

/** {@link withheldPaths}, and each path `definition` names nowhere: it may be another name of one. */
export function withheldOrUnnamed(
  definition: DataViewDefinition,
  reachable?: ReadonlyMap<string, FieldDefinition>,
): WithholdsPath {
  const withholds = withheldPaths(definition, reachable);
  const isNamed = namedPaths(definition, reachable);
  return path => withholds(path) || !isNamed(path);
}

/** The aliases of the groups of `config` that read a field {@link withheldOrUnnamed}. */
export function withheldGroups(
  definition: DataViewDefinition,
  config: Pick<AnalysisViewConfig, 'groups'>,
  reachable?: ReadonlyMap<string, FieldDefinition>,
): ReadonlySet<string> {
  const withholds = withheldOrUnnamed(definition, reachable);
  return new Set(
    entriesOf(config.groups)
      .filter(group => groupFieldsOf(group).some(withholds))
      .map(group => group.alias),
  );
}

/**
 * Returns the alias-level withholding predicate for an analysis result over
 * `definition` and `config`, resolving group fields, metric source fields, and
 * arbitrary-order transitive derived-metric references with cycle protection.
 * A column asked beside a metric and named after it (`total__share`) is judged
 * by that metric, and by its currency.
 */
export function withheldAnalysisAliases(
  definition: DataViewDefinition,
  config: Pick<AnalysisViewConfig, 'groups' | 'metrics'>,
  reachable?: ReadonlyMap<string, FieldDefinition>,
): WithholdsPath {
  const fieldWithholds = withheldPaths(definition, reachable);
  const sourceWithheld = withheldOrUnnamed(definition, reachable);
  const metricWithheld = withheldAliases(config, sourceWithheld);
  const currencyWithheld = withheldCurrencies(definition, config, reachable);
  const withheldGroupAliases = withheldGroups(definition, config, reachable);
  const metricAliases = entriesOf(config.metrics).map(metric => metric.alias);
  return path => {
    const root = path.split('.')[0] ?? path;
    if (withheldGroupAliases.has(root)) return true;
    if (metricAliases.includes(root)) return metricWithheld(root);
    const beside = metricAliases.filter(alias => root.startsWith(`${alias}__`));
    return (
      fieldWithholds(path) ||
      beside.some(alias => metricWithheld(alias) || currencyWithheld(alias))
    );
  };
}

/**
 * Whether the currency an analysis's column is in is withheld, by its alias:
 * whether it reads, or is derived from, money kept beside such a field
 * (`FieldNumeric.currencyField`). A column `config` does not name is not its.
 */
export function withheldCurrencies(
  definition: DataViewDefinition,
  config: Pick<AnalysisViewConfig, 'metrics'>,
  reachable?: ReadonlyMap<string, FieldDefinition>,
): (alias: string) => boolean {
  const withholds = withheldPaths(definition, reachable);
  const fields = fieldsByPath(definition, reachable);
  const isWithheld = withheldAliases(config, named => {
    const path = currentPath(definition, named);
    const currency = currencyPathAt(path, fields.get(path));
    return currency !== undefined && withholds(currency);
  });
  return alias =>
    entriesOf(config.metrics).some(metric => metric.alias === alias) &&
    isWithheld(alias);
}

/**
 * Whether the condition an analysis's metric counts under holds a withheld
 * value, by its column: its own, or, for one computed from other metrics, that
 * of any of the analysis.
 */
export function withheldMetricConditions(
  definition: DataViewDefinition,
  config: Pick<AnalysisViewConfig, 'metrics'>,
  reachable?: ReadonlyMap<string, FieldDefinition>,
): (column: object) => boolean {
  const withholds = withheldOrUnnamed(definition, reachable);
  const metrics = entriesOf(config.metrics);
  const holds = (metric: AnalysisMetric): boolean => {
    const { filter } = metric as { readonly filter?: unknown };
    return filter !== undefined && leavesIn(filter, withholds).length > 0;
  };
  const hidden = metrics.filter(holds).map(metric => metric.alias);
  return column => {
    const alias = 'alias' in column ? column.alias : undefined;
    const derived = metrics.some(
      metric =>
        metric.alias === alias &&
        metric.type === AggregationMetricTypes.DERIVED,
    );
    return derived ? hidden.length > 0 : hidden.some(name => name === alias);
  };
}

/** Describes `tree` into one line per root condition with withheld values masked. */
export function conditionLines(
  fields: readonly FieldDefinition[],
  tree: FilterTree | null | undefined,
  kinds: FieldKindRegistry,
  withholds: Withholds,
): string[] {
  if (!tree) return [];
  return describeFilter(fields, tree, kinds, {
    maskLeaf: (field, leaf) => withholds(field) && !holdsNothing(leaf.value),
    redactedText: REDACTED_VALUE,
  }).map(item => item.text);
}

/** Describes a runtime's locked scope filter with withheld values masked. */
export function scopeLines(
  runtime: Pick<
    ViewRuntime<DataViewConfig>,
    'definition' | 'scopeFilter' | 'kinds'
  >,
  onPanel: ReadonlySet<string> = new Set(),
): string[] {
  const withholds = withheldInView(runtime.definition);
  return conditionLines(
    runtime.definition.fields,
    runtime.scopeFilter,
    runtime.kinds,
    field => withholds(field) || onPanel.has(field.name),
  );
}

/** Projects a filter tree with withheld leaves carrying `{ withheld: true }` instead of `value`. */
function maskTree(tree: unknown, withholds: WithholdsPath): ToolJsonValue {
  if (!isFilterGroup(tree)) {
    return isRecordObject(tree) && Object.keys(tree).length === 0 ? {} : null;
  }
  return {
    op: tree.op,
    children: tree.children.map((node): ToolJsonValue => {
      if (!isFilterNode(node)) return null;
      if (isFilterGroup(node)) return maskTree(node, withholds);
      const { value, ...rest } = node;
      if (value === undefined || value === null) return toToolJson(node);
      const said = toToolJson(rest) as ToolJsonObject;
      if (withholds(node.field)) return { ...said, withheld: true };
      return {
        ...said,
        value: isFilterGroup(value)
          ? maskTree(value, withholds)
          : toToolJson(value),
      };
    }),
  };
}

/** Projects analysis metrics with withheld metric filters masked via `WithheldToken`. */
export function maskMetrics(
  metrics: readonly object[],
  withholds: WithholdsPath,
): ToolJsonObject[] {
  return metrics.map(metric => {
    const said = toToolJson(metric) as ToolJsonObject;
    const { filter } = metric as { readonly filter?: unknown };
    return filter === undefined
      ? said
      : { ...said, filter: maskTree(filter, withholds) };
  });
}

/**
 * Strips literal metric-condition values from derived metric labels while
 * keeping the metric reference structure readable.
 */
export function maskMetricLabel(label: string): string {
  return wordReferences(label, (fn, named, condition) =>
    [`${fn}(${named}`, ...(condition ? ['with a condition'] : [])]
      .join(', ')
      .concat(')'),
  );
}

/** Safely extracts object entries from a possibly malformed stored array. */
export function entriesOf<T>(list: readonly T[] | undefined): T[] {
  return Array.isArray(list) ? (list.filter(isRecordObject) as T[]) : [];
}

/** Returns whether an analysis alias reads from (or derives from) any withheld field. */
export function withheldAliases(
  config: Pick<AnalysisViewConfig, 'metrics'>,
  withholds: WithholdsPath,
): (alias: string) => boolean {
  const metrics = entriesOf(config.metrics);
  const judge = (alias: string, above: ReadonlySet<string>): boolean => {
    const named = metrics.filter(metric => metric.alias === alias);
    if (named.length === 0 || above.has(alias)) return true;
    if (isSensitiveFieldDefinition(undefined, alias)) return true;
    return named.some(metric => judgeOne(metric, above));
  };
  const judgeOne = (
    metric: AnalysisMetric,
    above: ReadonlySet<string>,
  ): boolean => {
    if (metric.type !== AggregationMetricTypes.DERIVED) {
      return metricSourceFields(metric).some(withholds);
    }
    if (!isRecordObject(metric.expression)) return true;
    const refs: string[] = [];
    collectDerivedMetricRefs(metric.expression, refs);
    return refs.some(ref => judge(ref, new Set([...above, metric.alias])));
  };
  return alias => judge(alias, new Set());
}

export const HAVING_OPERANDS: ReadonlySet<string> = new Set([
  'value',
  'values',
  'lower',
  'upper',
]);

/** Projects an analysis `having` expression with operands over withheld metrics masked. */
export function maskHaving(
  config: Pick<AnalysisViewConfig, 'metrics' | 'having'>,
  withholds: WithholdsPath,
): ToolJsonValue {
  const isWithheld = withheldAliases(config, withholds);
  const walk = (having: unknown): ToolJsonValue => {
    if (Array.isArray(having)) return having.map(walk);
    if (!isRecordObject(having)) return toToolJson(having);
    const hides =
      typeof having.metric === 'string' && isWithheld(having.metric);
    const shown: Record<string, ToolJsonValue> = {};
    for (const [key, value] of Object.entries(having)) {
      if (hides && HAVING_OPERANDS.has(key)) shown.withheld = true;
      else shown[key] = walk(value);
    }
    return shown;
  };
  return walk(config.having ?? null);
}

/**
 * Strips operand values from validation issue `params` on withheld
 * conditions; an issue under `having` keeps its metric and type alone.
 */
export function shownParams(
  found: Issue,
  config: DataViewConfig,
  withholds: WithholdsPath,
): Issue['params'] {
  if (!found.params) return undefined;
  if (found.path[0] === 'having') {
    return Object.fromEntries(
      Object.entries(found.params).filter(
        ([name]) => name === 'metric' || name === 'type',
      ),
    );
  }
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

/** Collects all filter leaves in `tree` that hold a non-empty value on a matching field. */
export function leavesIn(tree: unknown, asked: WithholdsPath): FilterLeaf[] {
  if (!isFilterGroup(tree)) return [];
  return tree.children.flatMap(node => {
    if (!isFilterNode(node)) return [];
    if (isFilterGroup(node)) return leavesIn(node, asked);
    if (holdsNothing(node.value)) return [];
    return asked(node.field) ? [node] : leavesIn(node.value, asked);
  });
}

/** A live condition holding a withheld value. */
export interface HeldCondition {
  readonly name: string;
  readonly condition: object;
}

export const asHeld = (leaf: FilterLeaf): HeldCondition => ({
  name: leaf.field,
  condition: leaf,
});

/** Collects all withheld `having` conditions in `config`. */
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
      Object.keys(having).some(key => HAVING_OPERANDS.has(key))
      ? [{ name: having.metric, condition: having }]
      : walk(having.operands);
  };
  return walk(config.having);
}

/** Collects every condition in `config` holding a withheld value. */
export function heldConditions(
  config: DataViewConfig,
  withholds: WithholdsPath,
): HeldCondition[] {
  const trees: unknown[] = [config.filter];
  if (config.kind === 'analysis') {
    for (const entry of [
      ...entriesOf<object>(config.elements),
      ...entriesOf<object>(config.metrics),
    ]) {
      trees.push((entry as { readonly filter?: unknown }).filter);
    }
  }
  return [
    ...trees.flatMap(tree => leavesIn(tree, withholds)).map(asHeld),
    ...(config.kind === 'analysis' ? heldHaving(config, withholds) : []),
  ];
}

/**
 * Returns a predicate identifying fields that are withheld in `source` but
 * would map onto a non-withheld field in `target`. A field whose entries
 * have fields of their own is such a field where any withheld path under it
 * would land on a path that is not withheld there.
 */
export function shownAcross(
  source: DataViewDefinition,
  target: DataViewDefinition,
): WithholdsPath {
  const sourceWithholds = withheldPaths(source);
  const targetWithholds = withheldPaths(target);
  const bySource = new Map(source.fields.map(field => [field.name, field]));
  const paths = new Map<string, FieldDefinition>();
  collectDefinitionFields(source.fields, '', paths);
  return name => {
    const field = bySource.get(name);
    const mapped = field ? targetFieldOf(field, target.fields) : undefined;
    if (mapped === undefined) return false;
    return [...paths.keys()].some(
      path =>
        (path === name || path.startsWith(`${name}.`)) &&
        sourceWithholds(path) &&
        !targetWithholds(`${mapped.name}${path.slice(name.length)}`),
    );
  };
}

/**
 * Wraps a `mapFilterAcross` admission predicate so a non-empty condition on a
 * field withheld in `source` is never carried onto a non-withheld field in
 * `target`.
 */
export function admitsUnshown(
  admits: (leaf: FilterLeaf) => boolean,
  source: DataViewDefinition,
  target: DataViewDefinition,
): (leaf: FilterLeaf) => boolean {
  const exposes = shownAcross(source, target);
  const exposedTargets = new Set<string>();
  for (const field of source.fields) {
    if (!exposes(field.name)) continue;
    const mapped = targetFieldOf(field, target.fields);
    if (mapped) exposedTargets.add(mapped.name);
  }
  return leaf => {
    if (exposedTargets.has(leaf.field) && !holdsNothing(leaf.value)) {
      return false;
    }
    return admits(leaf);
  };
}

/** Explains why each unmapped source field could not be carried onto `target`. */
export function whyNotCarried(
  unmapped: readonly string[],
  filter: FilterTree | null,
  source: DataViewDefinition,
  target: DataViewDefinition,
): string[] {
  const exposes = shownAcross(source, target);
  const heldFields = new Set(leavesIn(filter, exposes).map(leaf => leaf.field));
  return unmapped.map(field =>
    heldFields.has(field)
      ? `${field} is withheld in "${source.id}" and would be shown in "${target.id}"; only the user can open it, in the interface`
      : `${field} has no field there that admits it`,
  );
}

/** Whether a filter of `board` holds a value, a default or a fixed condition its rule withholds. */
function boardHoldsWithheld(
  board: DashboardRuntime,
  engine: ViewEngine,
): boolean {
  if (!withholdsAnywhere(engine)) return false;
  const { draft, filters } = board.getSnapshot();
  return board.fields.some(
    field =>
      (!holdsNothing(filters.values[field.name]) ||
        !holdsNothing((field as { readonly default?: unknown }).default) ||
        leavesIn(draft.fixed, at => at === field.name).length > 0) &&
      hiddenFilterReason(field, board, engine) !== null,
  );
}

/** Whether a view's own conditions or scope hold a value it withholds. */
function viewHoldsWithheld(view: ViewRuntime<DataViewConfig>): boolean {
  const withholds = withheldOrUnnamed(view.definition);
  return (
    heldConditions(view.getSnapshot().applied, withholds).length > 0 ||
    leavesIn(view.scopeFilter, withholds).length > 0
  );
}

/**
 * Executes an async source read and sanitizes thrown errors whenever the
 * active view or dashboard may have sent a withheld value in the query, so a
 * backend error message cannot echo withheld filter values to the assistant.
 *
 * @experimental
 */
export async function withheldSafeError<T>(
  read: () => Promise<T>,
  target:
    | { readonly view: ViewRuntime<DataViewConfig> }
    | {
        readonly boardOf: ViewEngine;
        readonly board?: DashboardRuntime;
        /** The panel read, whose own view may hold a withheld condition. */
        readonly panel?: ViewRuntime<DataViewConfig> | null;
      },
  signal?: AbortSignal,
): Promise<
  { readonly ok: true; readonly value: T } | { readonly error: ToolJsonObject }
> {
  try {
    return { ok: true, value: await read() };
  } catch (error) {
    if (signal?.aborted) throw error;
    const holdsWithheld =
      'boardOf' in target
        ? target.board
          ? boardHoldsWithheld(target.board, target.boardOf) ||
            (target.panel != null && viewHoldsWithheld(target.panel))
          : withholdsAnywhere(target.boardOf)
        : viewHoldsWithheld(target.view);
    if (!holdsWithheld) throw error;
    return {
      error: toolError('failed', 'The source refused or failed the read.', {
        hint: 'Check the filters and parameters, or ask the user to retry in the interface.',
      }),
    };
  }
}
