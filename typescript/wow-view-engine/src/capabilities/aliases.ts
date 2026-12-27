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

import type {
  CountAggregationMetric,
  FilterExpression,
  SemanticMetricDescriptor,
} from '@ahoo-wang/wow-client/dsl';
import {
  canonicalFieldPath,
  sameJson,
  AggregationExpressionTypes,
  AggregationMetricTypes,
  FilterOperators,
  type ViewInstance,
  type AnalysisElement,
  type AnalysisExpression,
  type AnalysisGroup,
  type AnalysisMetric,
  type DataViewConfig,
  type FilterNode,
  type FilterTree,
  type FilterValue,
  type RecordViewConfig,
} from '../model/index.js';
import {
  configRequiresIssues,
  durationFrom,
  isPlainObject,
} from '../filter/index.js';

/**
 * A config with every field it names by an alias renamed to the field's
 * canonical path (#3519): the source answers, projects and reports under
 * the canonical path, so a view has to ask by it to read what comes back.
 * Returns the config itself when it names no alias, and when it requires what
 * this release does not understand: which of its members name a field is then
 * not known.
 *
 * Every field name is resolved through `canonicalFieldPath` — its own entry
 * or its longest renamed prefix with the tail kept, as the server does — so
 * names below a renamed array or object move with it. That covers conditions
 * (the view's, an element match's predicate, an expanded element's and a
 * metric's), the sort, columns, cards, kanban lane, summaries, dimensions,
 * metrics and expanded paths (each resolved by its full path and written back
 * relative to the level above).
 */
export function withCanonicalNames<C extends DataViewConfig>(
  config: C,
  renamed: Readonly<Record<string, string>>,
): C {
  if (Object.keys(renamed).length === 0) return config;
  if (configRequiresIssues(config).length > 0) return config;
  const name = (field: string) => canonicalFieldPath(field, renamed);
  if (config.kind === 'record') {
    const next = renamedRecord(config, name) as C;
    return sameJson(next, config) ? config : next;
  }
  const base = { ...config, filter: renamedTree(config.filter, name) };
  const next = {
    ...base,
    kind: 'analysis' as const,
    groups: config.groups.map((group): AnalysisGroup =>
      group.field === undefined
        ? {
            ...group,
            expression: renamedExpression(group.expression, name),
          }
        : { ...group, field: name(group.field) },
    ),
    metrics: config.metrics.map(metric => renamedMetric(metric, name)) as [
      AnalysisMetric,
      ...AnalysisMetric[],
    ],
    ...(Array.isArray(config.elements)
      ? {
          elements: renamedElements(config.elements, name),
        }
      : {}),
  };
  return sameJson(next, config) ? config : next;
}

/**
 * Renames an expansion chain by each level's full path and writes each path
 * back relative to the level above, renaming each level's gate filter too.
 */
function renamedElements(
  elements: readonly AnalysisElement[],
  name: (field: string) => string,
): AnalysisElement[] {
  let rawParent = '';
  let canonicalParent = '';
  return elements.map(element => {
    if (!isPlainObject(element) || typeof element.path !== 'string')
      return element;
    const rawFull =
      rawParent === '' ? element.path : `${rawParent}.${element.path}`;
    const canonical = name(rawFull);
    const path =
      canonicalParent === ''
        ? canonical
        : canonical.startsWith(`${canonicalParent}.`)
          ? canonical.slice(canonicalParent.length + 1)
          : element.path;
    rawParent = rawFull;
    canonicalParent = canonical;
    return {
      ...element,
      path,
      ...(element.filter ? { filter: renamedTree(element.filter, name) } : {}),
    };
  });
}

/**
 * A definition's starting record config (`record.defaults`, a partial one)
 * with every field it names by an alias renamed to the path, as a saved
 * config is read (`withCanonicalNames`): a view created from it asks by the
 * path from the start. Returns the defaults themselves when they name no
 * alias.
 */
export function withCanonicalDefaults(
  defaults: Partial<RecordViewConfig>,
  renamed: Readonly<Record<string, string>>,
): Partial<RecordViewConfig> {
  if (Object.keys(renamed).length === 0) return defaults;
  const next = renamedRecord(defaults, name =>
    canonicalFieldPath(name, renamed),
  );
  return sameJson(next, defaults) ? defaults : next;
}

/** The record members that name a field, each renamed where present. */
function renamedRecord<R extends Partial<RecordViewConfig>>(
  config: R,
  name: (field: string) => string,
): R {
  const next: R = { ...config };
  if (config.filter) next.filter = renamedTree(config.filter, name);
  if (config.sort)
    next.sort = config.sort.map(entry => ({
      ...entry,
      field: name(entry.field),
    }));
  if (config.table)
    next.table = {
      ...config.table,
      columns: config.table.columns.map(column => ({
        ...column,
        field: name(column.field),
      })),
    };
  if (config.card)
    next.card = {
      ...config.card,
      title: name(config.card.title),
      fields: config.card.fields.map(name),
      ...(config.card.image === undefined
        ? {}
        : { image: name(config.card.image) }),
    };
  if (config.kanban && typeof config.kanban.lane === 'string')
    next.kanban = {
      ...config.kanban,
      lane: name(config.kanban.lane),
    };
  if (config.summaries)
    next.summaries = config.summaries.map(summary => ({
      ...summary,
      field: name(summary.field),
    }));
  return next;
}

/** A metric its source predefines (`DataViewDefinition.metrics`), under the paths. */
export function withCanonicalMetric(
  entry: SemanticMetricDescriptor,
  renamed: Readonly<Record<string, string>>,
): SemanticMetricDescriptor {
  const name = (field: string) => canonicalFieldPath(field, renamed);
  // A count stands for every type: its filter is all that is read here.
  const { filter, ...metric } = entry.metric as CountAggregationMetric;
  return {
    ...entry,
    metric: {
      ...(renamedMetric(metric, name) as CountAggregationMetric),
      ...(filter ? { filter: renamedCondition(filter, name) } : {}),
    },
  };
}

/** A metric's filter as Wow takes it: it holds no search and no element match. */
function renamedCondition(
  filter: FilterExpression,
  name: (field: string) => string,
): FilterExpression {
  if ('operands' in filter)
    return {
      ...filter,
      operands: filter.operands.map(each => renamedCondition(each, name)),
    };
  if ('expression' in filter)
    return {
      ...filter,
      expression: renamedExpression(filter.expression, name),
    };
  return 'field' in filter ? { ...filter, field: name(filter.field) } : filter;
}

function renamedMetric(
  metric: AnalysisMetric,
  name: (field: string) => string,
): AnalysisMetric {
  let next: AnalysisMetric = metric;
  if (metric.type === AggregationMetricTypes.ANY)
    next = { ...metric, field: name(metric.field) };
  else if (
    metric.type === AggregationMetricTypes.FIRST ||
    metric.type === AggregationMetricTypes.LAST
  )
    next = {
      ...metric,
      field: name(metric.field),
      ...(metric.orderBy === undefined
        ? {}
        : { orderBy: name(metric.orderBy) }),
    };
  else if (
    'expression' in metric &&
    metric.type !== AggregationMetricTypes.DERIVED
  )
    next = {
      ...metric,
      expression: renamedExpression(metric.expression, name),
    };
  if ('filter' in next && next.filter)
    next = {
      ...next,
      filter: renamedTree(next.filter, name),
    };
  return next;
}

function renamedExpression(
  expression: AnalysisExpression,
  name: (field: string) => string,
): AnalysisExpression {
  // Past the skeleton a stored config holds anything (#9068): what is no
  // expression is left as it is, for admission to say.
  if (!isPlainObject(expression)) return expression;
  if (expression.type === AggregationExpressionTypes.FIELD)
    return { ...expression, field: name(expression.field) };
  if (expression.type === AggregationExpressionTypes.BINARY)
    return {
      ...expression,
      left: renamedExpression(expression.left, name),
      right: renamedExpression(expression.right, name),
    };
  if (expression.type === AggregationExpressionTypes.DATE_DIFF)
    return {
      ...expression,
      from: name(expression.from),
      to: name(expression.to),
    };
  return expression;
}

function renamedTree(
  tree: FilterTree,
  name: (field: string) => string,
): FilterTree {
  return renamedNode(tree, name) as FilterTree;
}

function renamedNode(
  node: FilterNode,
  name: (field: string) => string,
): FilterNode {
  // A tree from a store may hold anything: an entry that is no node is
  // left as it is, for admission to say (`filter.node.invalid`, #9068).
  const held: unknown = node;
  if (typeof held !== 'object' || held === null) return node;
  if ('children' in node && Array.isArray(node.children))
    return {
      ...node,
      children: node.children.map(child => renamedNode(child, name)),
    };
  if ('field' in node && typeof node.field === 'string') {
    const from = durationFrom(node);
    const value =
      from !== undefined
        ? ({ ...(node.value as object), from: name(from) } as FilterValue)
        : node.operator === FilterOperators.ELEMENT_MATCH &&
            isPlainObject(node.value) &&
            Array.isArray(node.value.children)
          ? (renamedTree(
              node.value as unknown as FilterTree,
              name,
            ) as unknown as FilterValue)
          : node.value;
    return {
      ...node,
      field: name(node.field),
      ...(value === node.value ? {} : { value }),
    };
  }
  return node;
}

/**
 * A view's draft, applied config and saved baseline under the paths a
 * narrowing renames aliases to, as a patch; `null` when nothing names an
 * alias. The baseline moves with them, so the view is not left dirty. A
 * config `renames` declines (`readState`: one that is no config of its kind)
 * is left as it is.
 */
export function withCanonicalState<C extends DataViewConfig>(
  state: { draft: C; applied: C; saved: ViewInstance | null },
  renamed: Readonly<Record<string, string>>,
  renames: (config: DataViewConfig) => boolean,
): { draft: C; applied: C; saved?: ViewInstance } | null {
  const { draft, applied, saved } = state;
  const named = <T extends DataViewConfig>(config: T): T =>
    renames(config) ? withCanonicalNames(config, renamed) : config;
  const nextDraft = named(draft);
  const nextApplied = named(applied);
  const savedConfig =
    saved && saved.config.kind !== 'dashboard'
      ? named(saved.config)
      : saved?.config;
  if (
    nextDraft === draft &&
    nextApplied === applied &&
    savedConfig === saved?.config
  )
    return null;
  return {
    draft: nextDraft,
    applied: nextApplied,
    ...(saved && savedConfig && savedConfig !== saved.config
      ? { saved: { ...saved, config: savedConfig } }
      : {}),
  };
}
