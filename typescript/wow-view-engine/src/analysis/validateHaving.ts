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
  compareNumbers,
  ComparisonOperators,
  HavingExpressionTypes,
  type AnalysisHavingExpression,
  type AnalysisViewConfig,
  type DataViewDefinition,
  type Issue,
  type IssuePath,
  type RuntimeLimits,
} from '../model/index.js';
import { isNumberValue, issue } from '../filter/index.js';
import { budgetIssues, checkTreeBudget, havingChildren } from './budget.js';
import { aliasesOf } from './validateAliases.js';

const COMPARISON_OPERATORS: ReadonlySet<unknown> = new Set(
  Object.values(ComparisonOperators),
);

export function validateHaving(
  config: AnalysisViewConfig,
  capability: NonNullable<DataViewDefinition['analysis']>,
  limits: RuntimeLimits,
  /**
   * The metrics that are moments (`momentMetrics`). A having compares a
   * metric with a number, and the earliest of a date is no number anybody
   * types, so it is refused as a sample value is.
   */
  moments: ReadonlySet<string> = new Set(),
): Issue[] {
  if (!config.having) return [];
  // Having is a declared capability like expressions; an undeclared one is
  // refused before its shape is even walked.
  if (capability.having !== true)
    return [issue('analysis.having.undeclared', ['having'])];
  // Having filters the grouped rows, so it needs rows to filter: an ungrouped
  // aggregation is one row, and Wow refuses a having over it.
  if (config.groups.length === 0)
    return [issue('analysis.having.requires-group', ['having'])];

  // The budget first, iteratively, so the recursive walk below never sees a
  // tree that could exhaust the stack.
  const overrun = checkTreeBudget(config.having, havingChildren, limits, {
    nodes: 0,
  });
  if (overrun) return budgetIssues('having', overrun, ['having'], limits);

  const { nonAnyMetrics } = aliasesOf(config);
  const typeOf = new Map(
    config.metrics.map(metric => [metric.alias, metric.type] as const),
  );
  const admitted = (type: string) =>
    capability.havingMetrics === undefined ||
    (capability.havingMetrics as readonly string[]).includes(type);

  const checkMetric = (metric: string, path: IssuePath): Issue[] => {
    if (!nonAnyMetrics.has(metric) || moments.has(metric))
      return [
        issue('analysis.having.unknown-metric', [...path, 'metric'], {
          metric,
        }),
      ];
    // The source may compare only some metric types (its descriptor's
    // `having.metrics`).
    const type = typeOf.get(metric);
    return type === undefined || admitted(type)
      ? []
      : [
          issue('analysis.having.metric-unsupported', [...path, 'metric'], {
            metric,
          }),
        ];
  };

  const walk = (
    expression: AnalysisHavingExpression,
    path: IssuePath,
  ): Issue[] => {
    // A having arrives from a store: a number, or a null inside a group's
    // operands, is a finding at its own depth rather than a crash.
    if (typeof expression !== 'object' || expression === null)
      return [issue('analysis.having.malformed', path)];
    switch (expression.type) {
      case HavingExpressionTypes.AND:
      case HavingExpressionTypes.OR:
        // A group whose operands are not a non-empty array cannot be compiled;
        // report it rather than crash inside `aggregation.having.and`/`or`.
        if (
          !Array.isArray(expression.operands) ||
          expression.operands.length === 0
        )
          return [issue('analysis.having.malformed', path)];
        return expression.operands.flatMap((operand, index) =>
          walk(operand, [...path, 'operands', index]),
        );
      case HavingExpressionTypes.CONDITION:
      case HavingExpressionTypes.BETWEEN:
      case HavingExpressionTypes.IN:
      case HavingExpressionTypes.IS_NULL:
        return [
          ...checkMetric(expression.metric, path),
          ...leafShapeIssues(expression, path),
        ];
      default:
        return [issue('analysis.having.malformed', path)];
    }
  };

  return walk(config.having, ['having']);
}

function leafShapeIssues(
  expression: Exclude<
    AnalysisHavingExpression,
    { operands: AnalysisHavingExpression[] }
  >,
  path: IssuePath,
): Issue[] {
  switch (expression.type) {
    case HavingExpressionTypes.CONDITION: {
      const issues: Issue[] = [];
      if (!COMPARISON_OPERATORS.has(expression.operator))
        issues.push(issue('analysis.having.malformed', [...path, 'operator']));
      if (!isNumberValue(expression.value))
        issues.push(issue('analysis.having.malformed', [...path, 'value']));
      return issues;
    }
    case HavingExpressionTypes.BETWEEN:
      return !isNumberValue(expression.lower) ||
        !isNumberValue(expression.upper) ||
        compareNumbers(expression.lower, expression.upper) > 0
        ? [issue('analysis.having.malformed', path)]
        : [];
    case HavingExpressionTypes.IN:
      return !Array.isArray(expression.values) ||
        expression.values.length === 0 ||
        ![...expression.values].every(isNumberValue)
        ? [issue('analysis.having.malformed', [...path, 'values'])]
        : [];
    case HavingExpressionTypes.IS_NULL:
      return [];
  }
}
