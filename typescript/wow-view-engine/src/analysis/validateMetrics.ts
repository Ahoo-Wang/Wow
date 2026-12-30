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

import {
  SensitivityLevel,
  sensitivityLevelOf,
  type AggregationMetricType,
} from '@ahoo-wang/wow-client/dsl';
import {
  DERIVED_FORMAT_STYLES,
  MAX_DERIVED_DECIMALS,
  dateDiffUnitsOf,
  isFieldlessKind,
  isValueMetric,
  isWithheldField,
  type AnalysisMetric,
  type AnalysisViewConfig,
  type DataViewDefinition,
  type DerivedFormat,
  type Issue,
  type IssuePath,
  type RuntimeLimits,
  AggregationExpressionTypes,
  AggregationFunctions,
  AggregationMetricTypes,
} from '../model/index.js';
import {
  filterFields,
  issue,
  safeText,
  type FieldKindRegistry,
} from '../filter/index.js';
import {
  outOfScopeNames,
  unknownOrOutside,
  withOutOfScope,
  type AnalysisScope,
} from './capability.js';
import type { BudgetCounter } from './budget.js';
import { derivedOperands, isMoneyExpression } from './currency.js';
import {
  budgetedDerivedIssues,
  budgetedExpressionIssues,
} from './expressions.js';
import { queryFilterIssues } from './queryFilter.js';
import { displayNameIssues } from './validateAliases.js';
import {
  derivedOperandFormat,
  metricFormats,
  momentMetrics,
} from './metricFormat.js';
import { metricsMoney } from './derivedMoney.js';
import { isCrossed, rowMoneyOf } from './formulaMoney.js';

const NUMERIC_FUNCTIONS: ReadonlySet<unknown> = new Set(
  Object.values(AggregationFunctions),
);

const BUDGET_CODES: ReadonlySet<string> = new Set([
  'filter.tree.too-deep',
  'filter.tree.too-many-nodes',
]);

/**
 * Whether a scalar, non-fieldless field in `scope.fields` may appear in a
 * metric's own condition.
 *
 * If the field has an entry in `scope.aggregations`, `inMetricFilter !== false`
 * decides. If `narrowDefinition` dropped the field's aggregation entry
 * (`capability.analysis.field-unavailable` in `definition.narrowing.findings`),
 * it is refused (#9910) so narrowing cannot accidentally widen a field whose
 * `inMetricFilter: false` entry was removed. Otherwise, any non-sensitive
 * filterable scalar field in `scope.fields` is admitted.
 */
export function allowsMetricFilterField(
  definition: Pick<DataViewDefinition, 'narrowing'> | undefined,
  scope: Pick<AnalysisScope, 'aggregations' | 'fields'>,
  field: string,
): boolean {
  const entry = scope.aggregations.get(field);
  if (entry !== undefined) return entry.inMetricFilter !== false;
  if (
    definition?.narrowing?.findings.some(
      finding =>
        finding.code === 'capability.analysis.field-unavailable' &&
        finding.params?.field === field,
    )
  )
    return false;
  const declared = scope.fields.get(field);
  const sensitivity = declared?.sensitivity;
  if (sensitivity === undefined) return true;
  if (sensitivity.comparable !== true) return false;
  if (isWithheldField(declared)) {
    return (
      sensitivityLevelOf(sensitivity.level) === SensitivityLevel.DISPLAY &&
      (sensitivity.aggregationFilterable === true ||
        sensitivity.aggregatable === true)
    );
  }
  return sensitivity.aggregatable !== false;
}

export function validateMetrics(
  config: AnalysisViewConfig,
  capability: NonNullable<DataViewDefinition['analysis']>,
  scope: AnalysisScope,
  kinds: FieldKindRegistry,
  limits: RuntimeLimits,
  definition?: Pick<DataViewDefinition, 'narrowing'>,
): Issue[] {
  const issues: Issue[] = [];
  // Wow refuses `metrics must not be empty.`; an aggregation with nothing to
  // compute is caught here rather than by the server.
  if (config.metrics.length === 0)
    issues.push(issue('analysis.metrics.empty', ['metrics']));

  // DERIVED may only reach metrics declared before it, which rules out both
  // forward references and cycles by construction.
  const earlier = new Set<string>();
  const expressionsAllowed = capability.expressions === true;
  const units = dateDiffUnitsOf(capability);
  // One node budget over every aggregate expression and another over every
  // derived one, as Wow counts them.
  const expressionNodes: BudgetCounter = { nodes: 0 };
  const derivedNodes: BudgetCounter = { nodes: 0 };
  const moments = momentMetrics(config.metrics, scope.fields);

  const checks: MetricChecks = {
    config,
    capability,
    definition,
    scope,
    kinds,
    limits,
    earlier,
    expressionsAllowed,
    units,
    expressionNodes,
    derivedNodes,
    moments,
  };

  config.metrics.forEach((metric, index) => {
    const path: IssuePath = ['metrics', index];
    issues.push(
      ...displayNameIssues(metric, path),
      ...metricFilterIssues(metric, path, checks),
      ...metricTypeIssues(metric, path, checks),
    );

    // A derived metric reads numbers computed over the group; Wow lets none
    // read a record's value (ANY, FIRST, LAST).
    if (!isValueMetric(metric)) earlier.add(metric.alias);
  });

  return issues;
}

/** What every metric's checks read, and the node budgets they share. */
interface MetricChecks {
  config: AnalysisViewConfig;
  capability: NonNullable<DataViewDefinition['analysis']>;
  definition: Pick<DataViewDefinition, 'narrowing'> | undefined;
  scope: AnalysisScope;
  kinds: FieldKindRegistry;
  limits: RuntimeLimits;
  /** The aliases a derived metric may reach: those declared before it. */
  earlier: Set<string>;
  expressionsAllowed: boolean;
  units: ReturnType<typeof dateDiffUnitsOf>;
  expressionNodes: BudgetCounter;
  derivedNodes: BudgetCounter;
  moments: ReturnType<typeof momentMetrics>;
}

function metricFilterIssues(
  metric: AnalysisMetric,
  path: IssuePath,
  { definition, scope, kinds, limits }: MetricChecks,
): Issue[] {
  // A metric's own filter was compiled and never admitted, so it could name
  // a field that does not exist and reach `compileFilter`, which answers
  // that by throwing.
  //
  // `DERIVED` is the exception. It carries no filter in the protocol and
  // `compileMetric` never emits one, but a stored config can still hold a
  // stale `filter` from before the metric was switched to `DERIVED`.
  // Refusing it would block a config over a property that changes nothing.
  if (
    metric.type === AggregationMetricTypes.DERIVED ||
    !('filter' in metric) ||
    !metric.filter
  )
    return [];
  const filterIssues = queryFilterIssues({
    tree: metric.filter,
    fields: withOutOfScope(scope, scope.fields),
    outOfScope: outOfScopeNames(scope, scope.fields),
    kinds,
    limits,
    position: 'metric',
    path: [...path, 'filter'],
  });
  if (filterIssues.some(found => BUDGET_CODES.has(found.code)))
    return filterIssues;
  return [
    ...filterIssues,
    ...filterFields(metric.filter)
      .filter(field => {
        const declared = scope.fields.get(field);
        const kind = declared && kinds.get(declared.kind);
        if (
          !declared ||
          !kind ||
          kind.scalar === false ||
          isFieldlessKind(declared.kind, kind)
        )
          return false;
        return !allowsMetricFilterField(definition, scope, field);
      })
      .map(field =>
        issue('analysis.metric.filter-field-unsupported', [...path, 'filter'], {
          field,
        }),
      ),
  ];
}

function metricTypeIssues(
  metric: AnalysisMetric,
  path: IssuePath,
  checks: MetricChecks,
): Issue[] {
  const {
    config,
    capability,
    scope,
    limits,
    earlier,
    expressionsAllowed,
    units,
    expressionNodes,
    derivedNodes,
    moments,
  } = checks;
  const issues: Issue[] = [];
  const declared = (field: string) => scope.aggregations.get(field);
  switch (metric.type) {
    case AggregationMetricTypes.COUNT:
      if (!capability.count)
        issues.push(issue('analysis.count.undeclared', path));
      break;
    case AggregationMetricTypes.NUMERIC: {
      issues.push(
        ...budgetedExpressionIssues(
          metric.expression,
          scope,
          [...path, 'expression'],
          expressionsAllowed,
          limits,
          expressionNodes,
          units,
        ),
      );
      if (metric.expression?.type === AggregationExpressionTypes.FIELD) {
        const entry = declared(metric.expression.field);
        if (entry && !entry.functions.includes(metric.function))
          issues.push(
            issue('analysis.function.unsupported', [...path, 'function'], {
              field: metric.expression.field,
              fn: metric.function,
            }),
          );
      } else if (!NUMERIC_FUNCTIONS.has(metric.function)) {
        issues.push(issue('analysis.config.malformed', [...path, 'function']));
      }
      break;
    }
    case AggregationMetricTypes.ANY: {
      const entry = declared(metric.field);
      if (!entry)
        issues.push(
          issue(unknownOrOutside(scope, metric.field), [...path, 'field'], {
            field: metric.field,
          }),
        );
      else if (!entry.any)
        issues.push(
          issue('analysis.any.undeclared', path, { field: metric.field }),
        );
      break;
    }
    case AggregationMetricTypes.FIRST:
    case AggregationMetricTypes.LAST: {
      const entry = declared(metric.field);
      if (!entry)
        issues.push(
          issue(unknownOrOutside(scope, metric.field), [...path, 'field'], {
            field: metric.field,
          }),
        );
      else if (!entry.firstLast)
        issues.push(
          issue('analysis.first-last.undeclared', path, {
            field: metric.field,
          }),
        );
      // The earliest and the latest are by a time the records carry: the
      // model's event time at the root when none is named, but an
      // element has no event time of its own, so it must name one.
      if (metric.orderBy === undefined) {
        if (scope.elements.length > 0)
          issues.push(
            issue('analysis.first-last.order-by-required', [
              ...path,
              'orderBy',
            ]),
          );
      } else if (!scope.fields.has(metric.orderBy))
        issues.push(
          issue(unknownOrOutside(scope, metric.orderBy), [...path, 'orderBy'], {
            field: metric.orderBy,
          }),
        );
      break;
    }
    case AggregationMetricTypes.DISTINCT_COUNT: {
      issues.push(
        ...budgetedExpressionIssues(
          metric.expression,
          scope,
          [...path, 'expression'],
          expressionsAllowed,
          limits,
          expressionNodes,
          units,
        ),
      );
      if (metric.expression?.type === AggregationExpressionTypes.FIELD) {
        const entry = declared(metric.expression.field);
        if (entry && !entry.distinctCount)
          issues.push(
            issue('analysis.distinctCount.undeclared', path, {
              field: metric.expression.field,
            }),
          );
      }
      break;
    }
    case AggregationMetricTypes.PERCENTILE: {
      issues.push(
        ...budgetedExpressionIssues(
          metric.expression,
          scope,
          [...path, 'expression'],
          expressionsAllowed,
          limits,
          expressionNodes,
          units,
        ),
      );
      if (metric.expression?.type === AggregationExpressionTypes.FIELD) {
        const entry = declared(metric.expression.field);
        if (entry && !entry.percentile)
          issues.push(
            issue('analysis.percentile.undeclared', path, {
              field: metric.expression.field,
            }),
          );
      }
      // Wow accepts the open interval only.
      if (
        !Number.isFinite(metric.percentile) ||
        metric.percentile <= 0 ||
        metric.percentile >= 100
      )
        issues.push(
          issue('analysis.percentile.out-of-range', [...path, 'percentile']),
        );
      break;
    }
    case AggregationMetricTypes.DERIVED: {
      if (!expressionsAllowed)
        issues.push(issue('analysis.expressions.undeclared', path));
      const expressionIssues = budgetedDerivedIssues(
        metric.expression,
        earlier,
        [...path, 'expression'],
        limits,
        derivedNodes,
        moments,
      );
      issues.push(...expressionIssues);
      if (
        'format' in metric &&
        metric.format !== undefined &&
        !expressionIssues.some(
          found => found.code === 'analysis.expression.malformed',
        )
      )
        issues.push(
          ...derivedFormatIssues(metric, config, scope, [...path, 'format']),
        );
      break;
    }
    default:
      // A type this version does not know is a finding, not a fall-through:
      // `compileMetric` has no mapping for it and must never be reached.
      issues.push(
        issue('analysis.metric.type-unknown', [...path, 'type'], {
          type: safeText((metric as { type: unknown }).type),
        }),
      );
  }
  return issues;
}

/**
 * A derived metric's `format` (D38), as a store hands it: one of the three
 * styles, a whole number of decimals from 0 to `MAX_DERIVED_DECIMALS`, and a
 * currency the runtime knows. A money format that names no currency takes
 * its operands' one currency, and where they are in none or in two it has to
 * be said: a guessed currency is a wrong number. A fixed currency beside the
 * one each record holds is two, whichever the format would find first.
 */
function derivedFormatIssues(
  metric: Extract<
    AnalysisMetric,
    { type: typeof AggregationMetricType.DERIVED }
  >,
  config: AnalysisViewConfig,
  scope: AnalysisScope,
  path: IssuePath,
): Issue[] {
  const format = metric.format as unknown;
  if (
    typeof format !== 'object' ||
    format === null ||
    !(DERIVED_FORMAT_STYLES as readonly unknown[]).includes(
      (format as { style?: unknown }).style,
    )
  )
    return [issue('analysis.derived.format-invalid', path)];
  const { decimals, currency } = format as {
    decimals?: unknown;
    currency?: unknown;
  };
  if (
    decimals !== undefined &&
    (typeof decimals !== 'number' ||
      !Number.isInteger(decimals) ||
      decimals < 0 ||
      decimals > MAX_DERIVED_DECIMALS)
  )
    return [
      issue('analysis.derived.decimals', [...path, 'decimals'], {
        max: MAX_DERIVED_DECIMALS,
      }),
    ];
  if ((format as DerivedFormat).style !== 'currency') return [];
  if (currency !== undefined)
    return typeof currency === 'string' && isCurrency(currency)
      ? []
      : [issue('analysis.derived.currency-invalid', [...path, 'currency'])];
  const fieldOf = (name: string) => scope.fields.get(name);
  const before = config.metrics.slice(0, config.metrics.indexOf(metric));
  const money = metricsMoney([...before, metric], fieldOf).get(metric.alias);
  if (money && isCrossed(money))
    return [issue('analysis.derived.currency-unknown', [...path, 'currency'])];
  const formats = metricFormats(before, fieldOf);
  if (derivedOperandFormat(metric.expression, alias => formats.get(alias)))
    return [];
  // An operand in the currency each record holds is read row by row
  // (`currencyCompanions`, D50): that is a currency, just not one per field.
  // A formula is such an operand where its number is an amount in one.
  const byAlias = new Map(config.metrics.map(one => [one.alias, one]));
  const rowMoneyAliases = new Set(
    derivedOperands(metric, byAlias).filter(alias => {
      const operand = byAlias.get(alias);
      return operand && rowMoneyOf(operand, scope.fields)?.power === 1;
    }),
  );
  return isMoneyExpression(metric, byAlias, rowMoneyAliases)
    ? []
    : [issue('analysis.derived.currency-unknown', [...path, 'currency'])];
}

/** Whether the runtime writes numbers in this currency. */
function isCurrency(code: string): boolean {
  if (!/^[A-Za-z]{3}$/.test(code)) return false;
  try {
    new Intl.NumberFormat('en', { style: 'currency', currency: code });
    return true;
  } catch {
    return false;
  }
}
