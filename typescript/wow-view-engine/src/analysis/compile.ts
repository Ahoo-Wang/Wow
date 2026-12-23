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

import type { HavingExpressionType } from '@ahoo-wang/wow-client/dsl';
import {
  aggregation,
  AggregationExpressionType,
  AggregationGroupScope,
  AggregationGroupType,
  AggregationMetricType,
  SortDirection,
  type AggregationElement,
  type AggregationExpression,
  type AggregationGroup,
  type AggregationMetric,
  type AggregationQuery,
  type DerivedExpression,
  type DerivedExpressionDsl,
  type FieldSort,
  type FilterExpression,
  type HavingExpression,
} from '@ahoo-wang/wow-client/dsl';
import type {
  AnalysisDerivedExpression,
  AnalysisHavingExpression,
  AnalysisExpression,
  AnalysisGroup,
  AnalysisMetric,
  AnalysisViewConfig,
  DataViewDefinition,
  FilterTree,
  RuntimeLimits,
} from '../model/index.js';
import { DEFAULT_RUNTIME_LIMITS } from '../model/index.js';
import {
  AggregationExpressionOperators,
  AggregationExpressionTypes,
  AggregationGroupTypes,
  AggregationMetricTypes,
  ComparisonOperators,
  DerivedExpressionTypes,
  HavingExpressionTypes,
  SortDirections,
} from '../model/index.js';
import {
  compileFilter,
  type FieldKindRegistry,
  type FilterCompileContext,
} from '../filter/index.js';
import {
  analysisScope,
  elementFilterFields,
  innermostElement,
  isRootGroup,
  relativeFields,
  relativeName,
  relativeTree,
  scopePrefix,
  type AnalysisScope,
} from './capability.js';
import {
  checkedMoney,
  companionMetrics,
  currencyCompanions,
} from './currency.js';
import { limitBounds } from './limitBounds.js';
import { movingWindow } from './derived.js';
import { momentMetrics } from './metricFormat.js';
import { countedSums, hiddenMetricRoom, recordCounts } from './askedBeside.js';
import { hiddenMetrics } from './serverLines.js';
import { topRankMetric, withTopHaving } from './top.js';

/**
 * How `compileAnalysis` compiles a config, beside the config itself.
 */
export interface CompileAnalysisOptions {
  /** The field kinds conditions are compiled with. */
  kinds: FieldKindRegistry;
  /** The moment and the zone a relative condition is read in. */
  context: FilterCompileContext;
  /** The runtime's limits, over `DEFAULT_RUNTIME_LIMITS`. */
  limits?: Partial<RuntimeLimits>;
}

/**
 * Compilation is a mapping, not a translation: the configuration is
 * isomorphic to the Wow aggregation protocol and differs only in storing enum
 * values as literals and filters as trees. Admission happened in
 * `validateAnalysis`, so anything invalid here is a programming error.
 */
export function compileAnalysis(
  definition: DataViewDefinition,
  config: AnalysisViewConfig,
  options: CompileAnalysisOptions,
): AggregationQuery {
  const { kinds, context } = options;
  const limits = { ...DEFAULT_RUNTIME_LIMITS, ...options.limits };
  const scope = scopeOf(definition, config);
  const query = baseQuery(definition, scope, config, kinds, context);
  const inner = innerPrefix(scope);
  // The lines the source computes over every group, and a metric card's same
  // period a year earlier, fitted into the remaining `maxMetrics` room (#8014).
  const money = checkedMoney(definition, config);
  const room = hiddenMetricRoom(
    config,
    money.size * 2 + countedSums(definition, config, money.size).length,
    definition.analysis?.limits?.maxMetrics,
  );
  const lines = hiddenMetrics(
    definition.analysis?.windows ?? [],
    config,
    line => movingWindow(config, line),
    momentMetrics(config.metrics, scope.fields),
    money,
    room,
  );
  // The per-group top N's rank (D89), kept by the having beside 「只保留」.
  const top = config.top;
  if (top) lines.push(topRankMetric(config, top));
  const having = config.having ? compileHaving(config.having) : undefined;
  return {
    ...query,
    ...(lines.length > 0
      ? { metrics: [...query.metrics, ...lines] as typeof query.metrics }
      : {}),
    ...(config.groups.length > 0
      ? {
          groupBy: rootGroupsFirst(config.groups, scope).map(group => ({
            ...compileGroup(group, context.timeZone, inner),
            ...(isRootGroup(scope, group.field)
              ? { scope: AggregationGroupScope.ROOT }
              : {}),
          })),
        }
      : {}),
    ...(top
      ? { having: withTopHaving(config, top, having) }
      : having
        ? { having }
        : {}),
    // Without a sort of its own, a grouped view still asks for its first
    // groups in key order, the cut it says it shows (`analysis.result.at-limit`):
    // Wow refuses an unsorted aggregation with more groups than its limit.
    ...(config.sort.length > 0
      ? { sort: compileSort(config) }
      : config.groups.length > 0
        ? { sort: keyOrder(rootGroupsFirst(config.groups, scope)) }
        : {}),
    limit: analysisProbeLimit(definition, config, limits),
  };
}

/**
 * The row count the grouped query asks for: one more than the configured
 * limit.
 *
 * An aggregation answers at most `limit` rows and says nothing about what it
 * left out, so a table that came back exactly full used to be reported as
 * "may have been cut short" — a grouping of exactly that size and a larger
 * one cut down to it look the same. Asking for one row more turns the guess
 * into an answer: the probe row either comes back, and there are more groups,
 * or it does not, and there are not. `projectAnalysis` drops it again, so the
 * reader still sees the `limit` rows they asked for.
 *
 * The extra row never passes a ceiling — the capability's own `maxLimit`,
 * the runtime's `maxAnalysisRows` (what the server admits, D42) and Wow's
 * `AGGREGATION_LIMITS.MAX_LIMIT`, the least of which `limitBounds` reads —
 * because a query beyond any is refused rather than answered, and trading the whole result for a probe is
 * not a trade worth making. A configured limit already sitting on that
 * ceiling therefore gets no probe at all: there is no row left to ask for,
 * and that one case keeps the old "may have been cut short".
 *
 * An analysis with no grouping asks one question and gets one row, so there
 * is nothing a ceiling could cut and nothing to probe for.
 */
export function analysisProbeLimit(
  definition: DataViewDefinition,
  config: AnalysisViewConfig,
  limits?: Pick<RuntimeLimits, 'maxAnalysisRows'>,
): number {
  const limit = config.limit;
  // The limit is read as the untrusted number it is: `validateAnalysis`
  // refuses anything but a positive integer, but this is exported and a host
  // may compile a config nothing admitted. Passing it through unchanged
  // leaves that refusal to Wow, where it already was.
  if (config.groups.length === 0 || !Number.isInteger(limit) || limit < 1)
    return limit;
  return Math.min(limit + 1, limitBounds(definition.analysis, limits).max);
}

/**
 * Whether a config asks for its whole — the ungrouped answer — beside its
 * groups: when its table draws a totals row, or when its chart is a metric
 * card over a trend read as the whole (`MetricTrend.headline: 'whole'`).
 * Read as its last period — the default — the card's headline is one of
 * the buckets, and the whole is not asked.
 *
 * Without it that card added up its buckets, and those are only the groups
 * that fit the limit: a card over the first twenty days of a month said the
 * month was smaller than it was (the 2026-09-23 audit; the user chose a
 * second query over a sum labelled as partial). It is asked only when
 * something draws it, so a bar chart or a plain table costs one query as
 * before, and a dashboard of them no more than it did.
 */
/** Reports whether `config` asks for whole-series totals or shares. */
export function asksForWhole(config: AnalysisViewConfig): boolean {
  // Without a dimension the answer is already the whole — one row over
  // every record in the range — and asking again would be the same query.
  if (config.groups.length === 0) return false;
  if (config.table.totals) return true;
  return (
    config.chart.type === 'metric' &&
    config.chart.metric?.trend?.headline === 'whole'
  );
}

/**
 * Totals run their own ungrouped query. Deriving them from the grouped rows
 * would be wrong for AVG, DISTINCT_COUNT and percentile.
 */
export function compileAnalysisTotals(
  definition: DataViewDefinition,
  config: AnalysisViewConfig,
  kinds: FieldKindRegistry,
  context: FilterCompileContext,
): AggregationQuery | null {
  if (!asksForWhole(config)) return null;
  return baseQuery(
    definition,
    scopeOf(definition, config),
    config,
    kinds,
    context,
    true,
  );
}

function scopeOf(
  definition: DataViewDefinition,
  config: AnalysisViewConfig,
): AnalysisScope {
  const capability = definition.analysis;
  if (!capability)
    throw new Error(
      `Definition ${definition.id} declares no analysis capability`,
    );
  return analysisScope(definition, capability, config);
}

/**
 * The prefix a dimension, a metric or a metric filter loses on its way out.
 *
 * With `elements`, Wow reads those names relative to the innermost expanded
 * element — the counting unit — while the config spells them out from the
 * query-model root. Without `elements` the two spellings are the same one.
 */
function innerPrefix(scope: AnalysisScope): string {
  return scopePrefix(innermostElement(scope.elements)?.absolute ?? '');
}

function baseQuery(
  definition: DataViewDefinition,
  scope: AnalysisScope,
  config: AnalysisViewConfig,
  kinds: FieldKindRegistry,
  context: FilterCompileContext,
  ungrouped = config.groups.length === 0,
): AggregationQuery {
  const inner = innerPrefix(scope);
  const innerFields = relativeFields([...scope.fields.values()], inner);

  // A metric's filter decides, per record, whether that record counts, and a
  // record here is one entry of the innermost element, so it is written in
  // that element's names. The root filter runs before any expansion and keeps
  // the absolute ones.
  const compileTree = (tree: FilterTree): FilterExpression =>
    compileFilter(innerFields, relativeTree(tree, inner), kinds, context);

  // Money in a currency each record holds asks, beside itself, which
  // currencies its records are in (`currencyCompanions`), so the answer can
  // tell one currency from several. And a sum asks how many records it read,
  // so its `null` can tell no records from none with a value (`countedSums`).
  const companions = currencyCompanions(definition, config).companions;
  const sums = countedSums(definition, config, companions.length, ungrouped);
  const metrics = [
    ...config.metrics,
    ...companionMetrics(config, companions),
    ...recordCounts(sums),
  ].map(metric => compileMetric(metric, compileTree, inner));

  return {
    filter: compileFilter(scope.rootFields, config.filter, kinds, context),
    ...(config.elements && config.elements.length > 0
      ? {
          elements: config.elements.map((element, index) =>
            compileElement(element, index, scope, kinds, context),
          ),
        }
      : {}),
    metrics: metrics as [AggregationMetric, ...AggregationMetric[]],
  };
}

/**
 * One level of the expansion chain. Its `path` is already relative to the
 * level above it, as Wow reads it; its gate filter is relative to the element
 * itself, so the fields and the tree both shed that element's prefix.
 */
function compileElement(
  element: NonNullable<AnalysisViewConfig['elements']>[number],
  index: number,
  scope: AnalysisScope,
  kinds: FieldKindRegistry,
  context: FilterCompileContext,
): AggregationElement {
  if (!element.filter) return { path: element.path };
  const prefix = scopePrefix(scope.elements[index]?.absolute ?? '');
  return {
    path: element.path,
    filter: compileFilter(
      relativeFields(elementFilterFields(scope, index), prefix),
      relativeTree(element.filter, prefix),
      kinds,
      context,
    ) as never,
  };
}

/**
 * The dimensions in the order they are sent: those over a root field first.
 * Wow reads the root records' keys before their elements' and refuses a ROOT
 * group that sorts after an element group; the rows are keyed by alias, so
 * the order changes nothing else. `validateSort` refuses a sort that would
 * put an element dimension first.
 */
function rootGroupsFirst(
  groups: readonly AnalysisGroup[],
  scope: AnalysisScope,
): AnalysisGroup[] {
  const root = groups.filter(group => isRootGroup(scope, group.field));
  return root.length === 0
    ? [...groups]
    : [...root, ...groups.filter(group => !root.includes(group))];
}

/**
 * A date histogram is cut in the engine's zone unless the group names one.
 * That is the zone "today" is evaluated in and the one the keys are shown in;
 * left to the backend, a day ran midnight to midnight UTC, which for most of
 * the world starts and ends mid-afternoon or mid-morning.
 */
function compileGroup(
  group: AnalysisGroup,
  timeZone: string,
  prefix: string,
): AggregationGroup {
  // A band of a computed number reads its expression, not a field (N3).
  if (group.field === undefined)
    return {
      type: AggregationGroupType.HISTOGRAM,
      expression: compileExpression(group.expression, prefix),
      alias: group.alias,
      interval: group.interval,
    };
  const field = relativeName(group.field, prefix);
  switch (group.type) {
    case AggregationGroupTypes.TERMS:
      return {
        type: AggregationGroupType.TERMS,
        field,
        alias: group.alias,
        ...(group.missingKey === undefined
          ? {}
          : { missingKey: group.missingKey }),
      };
    case AggregationGroupTypes.HISTOGRAM:
      return {
        type: AggregationGroupType.HISTOGRAM,
        field,
        alias: group.alias,
        interval: group.interval,
      };
    case AggregationGroupTypes.DATE_HISTOGRAM:
      return {
        type: AggregationGroupType.DATE_HISTOGRAM,
        field,
        alias: group.alias,
        unit: group.unit,
        timeZone: group.timeZone ?? timeZone,
        ...(group.dense === undefined ? {} : { dense: group.dense }),
      };
    case AggregationGroupTypes.DATE_PART:
      // Read on the same clock a date histogram is cut by: the weekday of an
      // order placed at 23:30 in Shanghai is the Shanghai one.
      return {
        type: AggregationGroupType.DATE_PART,
        field,
        alias: group.alias,
        part: group.part,
        timeZone: group.timeZone ?? timeZone,
        ...(group.dense === undefined ? {} : { dense: group.dense }),
      };
  }
}

function compileExpression(
  expression: AnalysisExpression,
  prefix: string,
): AggregationExpression {
  switch (expression.type) {
    case AggregationExpressionTypes.FIELD:
      return {
        type: AggregationExpressionType.FIELD,
        field: relativeName(expression.field, prefix),
      };
    case AggregationExpressionTypes.CONSTANT:
      return {
        type: AggregationExpressionType.CONSTANT,
        value: expression.value,
      };
    case AggregationExpressionTypes.BINARY:
      return {
        type: AggregationExpressionType.BINARY,
        operator: expression.operator,
        left: compileExpression(expression.left, prefix),
        right: compileExpression(expression.right, prefix),
      };
    case AggregationExpressionTypes.DATE_DIFF:
      return aggregation.dateDiff(
        relativeName(expression.from, prefix),
        relativeName(expression.to, prefix),
        expression.unit,
      );
  }
}

/**
 * The derived arithmetic, built through wow-client's `DerivedExpressionDsl`
 * so each node is Wow's own type rather than a literal cast to it.
 */
function compileDerived(
  expression: AnalysisDerivedExpression,
  d: DerivedExpressionDsl,
): DerivedExpression {
  switch (expression.type) {
    case DerivedExpressionTypes.METRIC_REF:
      return d.ref(expression.metric);
    case DerivedExpressionTypes.CONSTANT:
      return d.constant(expression.value);
    case DerivedExpressionTypes.BINARY: {
      const left = compileDerived(expression.left, d);
      const right = compileDerived(expression.right, d);
      switch (expression.operator) {
        case AggregationExpressionOperators.ADD:
          return d.add(left, right);
        case AggregationExpressionOperators.SUBTRACT:
          return d.subtract(left, right);
        case AggregationExpressionOperators.MULTIPLY:
          return d.multiply(left, right);
        case AggregationExpressionOperators.DIVIDE:
          return d.divide(left, right);
      }
    }
  }
}

function compileMetric(
  metric: AnalysisMetric,
  compileTree: (tree: FilterTree) => FilterExpression,
  prefix: string,
): AggregationMetric {
  // A DERIVED metric carries no filter in the protocol, and validation lets a
  // stale one through on the promise that it changes nothing. Compiling it
  // anyway would break that promise: `compileFilter` throws on a field the
  // scope no longer has, and the query would carry a filter Wow never reads.
  const predicate =
    metric.type !== AggregationMetricTypes.DERIVED && metric.filter
      ? { filter: compileTree(metric.filter) }
      : {};

  switch (metric.type) {
    case AggregationMetricTypes.COUNT:
      return {
        type: AggregationMetricType.COUNT,
        alias: metric.alias,
        ...predicate,
      };
    case AggregationMetricTypes.NUMERIC:
      return {
        type: AggregationMetricType.NUMERIC,
        function: metric.function,
        expression: compileExpression(metric.expression, prefix),
        alias: metric.alias,
        ...predicate,
      };
    case AggregationMetricTypes.ANY:
      return {
        type: AggregationMetricType.ANY,
        field: relativeName(metric.field, prefix),
        alias: metric.alias,
        ...predicate,
      };
    case AggregationMetricTypes.FIRST:
    case AggregationMetricTypes.LAST:
      // Without `orderBy` the source orders by the model's event time, which
      // is only there at the root; admission asks an element's to name one.
      return {
        type:
          metric.type === AggregationMetricTypes.FIRST
            ? AggregationMetricType.FIRST
            : AggregationMetricType.LAST,
        field: relativeName(metric.field, prefix),
        ...(metric.orderBy === undefined
          ? {}
          : { orderBy: relativeName(metric.orderBy, prefix) }),
        alias: metric.alias,
        ...predicate,
      };
    case AggregationMetricTypes.DISTINCT_COUNT:
      return {
        type: AggregationMetricType.DISTINCT_COUNT,
        expression: compileExpression(metric.expression, prefix),
        alias: metric.alias,
        ...predicate,
      };
    case AggregationMetricTypes.PERCENTILE:
      return {
        type: AggregationMetricType.PERCENTILE,
        expression: compileExpression(metric.expression, prefix),
        percentile: metric.percentile,
        alias: metric.alias,
        ...predicate,
      };
    case AggregationMetricTypes.DERIVED:
      return aggregation.derived(
        d => compileDerived(metric.expression, d),
        metric.alias,
      );
    default:
      // Admission refuses a type this version does not know, so reaching
      // here is a programming error. Falling off the switch instead would put
      // an `undefined` into `metrics` and let Wow report the hole.
      throw new Error(
        `Unknown analysis metric type ${String((metric as { type: unknown }).type)}`,
      );
  }
}

/**
 * The having, built through `aggregation.having`: the stored literals become
 * Wow's `HavingExpression` node by node rather than by a cast, and a number
 * Wow would refuse is refused here, with Wow's message.
 */
function compileHaving(having: AnalysisHavingExpression): HavingExpression {
  const build = aggregation.having;
  switch (having.type) {
    case HavingExpressionTypes.CONDITION:
      return COMPARISONS[having.operator](having.metric, having.value);
    case HavingExpressionTypes.BETWEEN:
      return build.between(having.metric, having.lower, having.upper);
    case HavingExpressionTypes.IN:
      return build.isIn(having.metric, having.values);
    case HavingExpressionTypes.IS_NULL:
      return having.negated
        ? build.isNotNull(having.metric)
        : build.isNull(having.metric);
    case HavingExpressionTypes.AND:
      return build.and(having.operands.map(compileHaving));
    case HavingExpressionTypes.OR:
      return build.or(having.operands.map(compileHaving));
  }
}

/** Each stored comparison, by the `aggregation.having` builder that makes it. */
const COMPARISONS: Record<
  Extract<
    AnalysisHavingExpression,
    { type: typeof HavingExpressionType.CONDITION }
  >['operator'],
  (metric: string, value: number | string) => HavingExpression
> = {
  [ComparisonOperators.EQ]: aggregation.having.eq,
  [ComparisonOperators.NE]: aggregation.having.ne,
  [ComparisonOperators.GT]: aggregation.having.gt,
  [ComparisonOperators.GTE]: aggregation.having.gte,
  [ComparisonOperators.LT]: aggregation.having.lt,
  [ComparisonOperators.LTE]: aggregation.having.lte,
};

/** Every group ascending, in the order the query groups by: Wow's key order. */
function keyOrder(groups: readonly { alias: string }[]): FieldSort[] {
  return groups.map(group => ({
    field: group.alias,
    direction: SortDirection.ASC,
  }));
}

function compileSort(config: AnalysisViewConfig): FieldSort[] {
  return config.sort.map(sort => ({
    field: sort.alias,
    direction:
      sort.direction === SortDirections.DESC
        ? SortDirection.DESC
        : SortDirection.ASC,
  }));
}
