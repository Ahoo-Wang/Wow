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
  type AggregationExpression,
  type AggregationGroup,
  AggregationGroupType,
  type AggregationMetric,
  type AggregationQuery,
  type QueryModelDescriptor,
} from '@ahoo-wang/wow-client/dsl';
import { toToolJsonValue } from '../core/budget.js';
import type { ToolJsonObject } from '../core/contract.js';
import { elementScopesOf } from '../core/elementScope.js';
import {
  isSimpleFilterTree,
  qualifyField,
  toFilterTree,
} from './aggregateVisualFilter.js';
import type { FieldLookup } from './descriptorValidation.js';
import type { WowModelTarget, WowVisualSuggestion } from './types.js';

function recommendChartType(
  groups: readonly AggregationGroup[],
  metrics: readonly AggregationMetric[],
  rowCount: number,
): string {
  if (groups.length === 0) {
    return 'metric';
  }
  const hasDateGroup = groups.some(
    g => g.type === AggregationGroupType.DATE_HISTOGRAM,
  );
  if (hasDateGroup) {
    return 'line';
  }
  if (groups.length === 1 && metrics.length === 1 && rowCount <= 6) {
    return 'pie';
  }
  if (groups.length >= 2 && metrics.length === 1) {
    return 'heatmap';
  }
  return 'bar';
}

function buildSuggestedChart(
  chartType: string,
  groups: readonly AggregationGroup[],
  metrics: readonly AggregationMetric[],
): Record<string, unknown> {
  const firstMetric = metrics[0].alias;
  if (chartType === 'metric') {
    return { type: 'metric', metric: { metric: firstMetric } };
  }
  if (chartType === 'pie') {
    return {
      type: 'pie',
      pie: { category: groups[0].alias, value: firstMetric },
    };
  }
  if (chartType === 'heatmap') {
    return {
      type: 'heatmap',
      heatmap: { x: groups[0].alias, y: groups[1].alias, value: firstMetric },
    };
  }
  return {
    type: chartType,
    cartesian: {
      x: groups[0].alias,
      ...(groups.length >= 2 && metrics.length === 1
        ? { splitBy: groups[1].alias }
        : {}),
      series: metrics.map(metric => ({ metric: metric.alias })),
    },
  };
}

function qualifyExpression(
  expr: AggregationExpression,
  scope: string | undefined,
): AggregationExpression {
  if (!scope) return expr;
  if (expr.type === 'field') {
    return { ...expr, field: qualifyField(expr.field, scope) };
  }
  if (expr.type === 'date-diff') {
    return {
      ...expr,
      from: qualifyField(expr.from, scope),
      to: qualifyField(expr.to, scope),
    };
  }
  if (expr.type === 'binary') {
    return {
      ...expr,
      left: qualifyExpression(expr.left, scope),
      right: qualifyExpression(expr.right, scope),
    };
  }
  return expr;
}

function qualifyFields(
  target: Record<string, unknown>,
  scope: string | undefined,
): void {
  if (!scope) return;
  if (typeof target.field === 'string') {
    target.field = qualifyField(target.field, scope);
  }
  if (typeof target.orderBy === 'string') {
    target.orderBy = qualifyField(target.orderBy, scope);
  }
  if (target.expression !== undefined) {
    target.expression = qualifyExpression(
      target.expression as AggregationExpression,
      scope,
    );
  }
}

function suggestGroup(
  group: AggregationGroup,
  innerScope: string | undefined,
  defaultTimeZone: string,
): Record<string, unknown> {
  const { scope: declaredScope, ...next } = group as Record<string, unknown>;
  qualifyFields(next, declaredScope === 'root' ? undefined : innerScope);
  if (
    (group.type === AggregationGroupType.DATE_HISTOGRAM ||
      group.type === AggregationGroupType.DATE_PART) &&
    group.timeZone === undefined
  ) {
    next.timeZone = defaultTimeZone;
  }
  return next;
}

function suggestMetric(
  metric: AggregationMetric,
  lookup: FieldLookup,
  descriptor: QueryModelDescriptor,
  innerScope: string | undefined,
): Record<string, unknown> {
  // Derived metrics reference aliases (`metric`, `order.field`), never fields.
  if (metric.type === 'derived') {
    return metric as unknown as Record<string, unknown>;
  }
  const next: Record<string, unknown> = { ...metric };
  qualifyFields(next, innerScope);
  if (metric.filter !== undefined) {
    next.filter = toFilterTree(metric.filter, lookup, descriptor, innerScope);
  }
  return next;
}

export function buildVisualSuggestion(
  target: WowModelTarget,
  admitted: AggregationQuery,
  lookup: FieldLookup,
  descriptor: QueryModelDescriptor,
  rowCount: number,
  resolveDefinitionId?: (target: WowModelTarget) => string | null,
): WowVisualSuggestion | undefined {
  const rawGroups = admitted.groupBy ?? [];
  const recommendedChartType = recommendChartType(
    rawGroups,
    admitted.metrics,
    rowCount,
  );
  const definitionId = resolveDefinitionId ? resolveDefinitionId(target) : null;
  const filterTree = toFilterTree(admitted.filter, lookup, descriptor);
  const elementScopes = elementScopesOf(admitted.elements);
  const elements = admitted.elements?.map((elem, index) =>
    elem.filter !== undefined
      ? {
          ...elem,
          filter: toFilterTree(
            elem.filter,
            lookup,
            descriptor,
            elementScopes[index],
          ),
        }
      : elem,
  );
  const innerScope =
    elementScopes.length > 0
      ? elementScopes[elementScopes.length - 1]
      : undefined;
  const defaultTimeZone = descriptor.timeZone || 'UTC';
  const groups = rawGroups.map(group =>
    suggestGroup(group, innerScope, defaultTimeZone),
  );
  const metrics = admitted.metrics.map(metric =>
    suggestMetric(metric, lookup, descriptor, innerScope),
  );
  // A filter a view cannot hold to the same meaning gives no suggestion.
  if (
    filterTree === null ||
    elements?.some(elem => elem.filter === null) === true ||
    metrics.some(metric => metric.filter === null)
  ) {
    return undefined;
  }
  const suggestedAnalysisConfig = toToolJsonValue({
    kind: 'analysis',
    filter: filterTree,
    filterMode: isSimpleFilterTree(filterTree) ? 'simple' : 'advanced',
    refresh: { interval: null },
    ...(elements ? { elements } : {}),
    groups,
    metrics,
    ...(admitted.having ? { having: admitted.having } : {}),
    sort: admitted.sort
      ? admitted.sort.map(entry => ({
          alias: entry.field,
          direction: entry.direction,
        }))
      : [],
    ...(admitted.limit !== undefined ? { limit: admitted.limit } : {}),
    layout: 'chart',
    table: { columns: [] },
    chart: buildSuggestedChart(
      recommendedChartType,
      rawGroups,
      admitted.metrics,
    ),
  }) as ToolJsonObject;

  return {
    definitionId,
    recommendedChartType,
    suggestedAnalysisConfig,
  };
}
