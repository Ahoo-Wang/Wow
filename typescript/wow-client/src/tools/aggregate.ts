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
  aggregation,
  type AggregationElement,
  type AggregationExpression,
  type AggregationGroup,
  AggregationGroupType,
  type AggregationMetric,
  AggregationMetricType,
  type AggregationQuery,
  type HavingExpression,
  WindowFunction,
} from '../dsl/aggregation/index.js';
import type { QueryModelDescriptor } from '../dsl/descriptor.js';
import type { FilterExpression } from '../dsl/filter/index.js';
import type { FieldSort } from '../dsl/sort.js';
import type {
  ToolJsonObject,
  ToolJsonValue,
  ToolSchemaObject,
  WowTool,
} from '../dsl/toolContract.js';
import {
  DEFAULT_MAX_OUTPUT_BYTES,
  toToolJsonValue,
  truncateListToBudget,
} from './budget.js';
import {
  buildFieldLookup,
  checkAggregatableField,
  collectExpressionFields,
  type FieldLookup,
  foldDeletionFilter,
  isPlainObject,
  parseDeletionState,
  parseModelTarget,
  validateFilterExpression,
} from './descriptorValidation.js';
import { confidentialPathsOf, redactToolValue } from './redact.js';
import {
  formatClientError,
  isAccessAllowed,
  modelAccessSubject,
  rejectForbiddenArgs,
  type ServiceRegistry,
  toolError,
} from './serviceRegistry.js';
import type {
  WowCatalogAccessSubject,
  WowModelTarget,
  WowVisualSuggestion,
} from './types.js';

const DEFAULT_AGGREGATE_LIMIT = 50;
const HARD_AGGREGATE_LIMIT = 500;

const WOW_AGGREGATE_PARAMETERS: ToolSchemaObject = {
  type: 'object',
  additionalProperties: false,
  required: ['target', 'metrics'],
  properties: {
    service: {
      type: 'string',
      description: 'Optional logical service name in a multi-service setup.',
    },
    target: {
      type: 'object',
      additionalProperties: false,
      required: ['kind', 'context', 'name'],
      properties: {
        kind: { type: 'string', enum: ['snapshot', 'events', 'dataset'] },
        context: { type: 'string' },
        name: { type: 'string' },
      },
      description: 'Target snapshot, event stream, or dataset model.',
    },
    filter: {
      type: 'object',
      description:
        'Optional Wow V10 FilterExpression with lowercase kebab-case "op".',
    },
    deletion: {
      type: 'string',
      enum: ['active', 'deleted', 'all'],
      description:
        'Optional V10 lowercase DeletionState folded into filter.deletion(...).',
    },
    elements: {
      type: 'array',
      maxItems: 5,
      items: { type: 'object' },
      description:
        'Optional array element expansion chain (AggregationElement[]).',
    },
    groupBy: {
      type: 'array',
      maxItems: 8,
      items: { type: 'object' },
      description:
        'Grouping definitions using V10 lowercase kebab-case types: "terms" | "histogram" | "date-histogram" | "date-part".',
    },
    metrics: {
      type: 'array',
      minItems: 1,
      maxItems: 16,
      items: { type: 'object' },
      description:
        'Metric definitions using V10 lowercase kebab-case types: "count" | "numeric" | "distinct-count" | "percentile" | "any" | "first" | "last" | "derived".',
    },
    having: {
      type: 'object',
      description: 'Optional post-aggregation HavingExpression.',
    },
    sort: {
      type: 'array',
      maxItems: 8,
      items: {
        type: 'object',
        additionalProperties: false,
        required: ['field', 'direction'],
        properties: {
          field: { type: 'string' },
          direction: { type: 'string', enum: ['asc', 'desc'] },
        },
      },
    },
    limit: {
      type: 'integer',
      minimum: 1,
      maximum: 500,
      description: 'Maximum grouped rows to return (defaults to 50).',
    },
    suggestChart: {
      type: 'boolean',
      description:
        'When true (default), includes a visualSuggestion with suggestedAnalysisConfig for interactive chart rendering.',
    },
  },
};

function validateAggregationAgainstDescriptor(
  query: AggregationQuery,
  descriptor: QueryModelDescriptor,
  lookup: FieldLookup,
): string[] {
  const issues: string[] = [];
  const innerScope =
    query.elements && query.elements.length > 0
      ? query.elements[query.elements.length - 1].path
      : undefined;

  for (const elem of query.elements ?? []) {
    if (elem.filter !== undefined) {
      issues.push(
        ...validateFilterExpression(elem.filter, descriptor, lookup, elem.path),
      );
    }
  }

  for (const group of query.groupBy ?? []) {
    const scope = group.scope === 'root' ? undefined : innerScope;
    if (typeof group.field === 'string') {
      const protectedIssue = checkAggregatableField(group.field, lookup, scope);
      if (protectedIssue) {
        issues.push(protectedIssue);
      } else {
        const desc = lookup.resolve(group.field, scope);
        if (desc) {
          const allowedGroups = desc.aggregate?.groups ?? [];
          if (!allowedGroups.includes(group.type)) {
            issues.push(
              `Group type "${group.type}" is not supported on field "${group.field}".`,
            );
          }
        }
      }
    }
    if ('expression' in group && group.expression !== undefined) {
      const groupFields: string[] = [];
      collectExpressionFields(group.expression, groupFields);
      for (const f of groupFields) {
        const protectedIssue = checkAggregatableField(f, lookup, scope);
        if (protectedIssue) issues.push(protectedIssue);
      }
    }
    if (
      group.type === AggregationGroupType.DATE_HISTOGRAM &&
      descriptor.analysis.dateUnits.length > 0 &&
      !descriptor.analysis.dateUnits.includes(group.unit)
    ) {
      issues.push(
        `Date unit "${group.unit}" is not supported. Allowed units: ${descriptor.analysis.dateUnits.join(', ')}.`,
      );
    }
    if (
      group.type === AggregationGroupType.DATE_PART &&
      descriptor.analysis.dateParts.length > 0 &&
      !descriptor.analysis.dateParts.includes(group.part)
    ) {
      issues.push(
        `Date part "${group.part}" is not supported. Allowed parts: ${descriptor.analysis.dateParts.join(', ')}.`,
      );
    }
  }

  for (const metric of query.metrics) {
    if (
      descriptor.analysis.metrics.length > 0 &&
      !descriptor.analysis.metrics.includes(metric.type)
    ) {
      issues.push(
        `Metric type "${metric.type}" is not supported by this model. Allowed metrics: ${descriptor.analysis.metrics.join(', ')}.`,
      );
    }
    if ('field' in metric && typeof metric.field === 'string') {
      const protectedIssue = checkAggregatableField(
        metric.field,
        lookup,
        innerScope,
      );
      if (protectedIssue) issues.push(protectedIssue);
    }
    if ('orderBy' in metric && typeof metric.orderBy === 'string') {
      const protectedIssue = checkAggregatableField(
        metric.orderBy,
        lookup,
        innerScope,
      );
      if (protectedIssue) issues.push(protectedIssue);
    }
    if ('expression' in metric) {
      const exprFields: string[] = [];
      collectExpressionFields(
        metric.expression as AggregationExpression,
        exprFields,
      );
      for (const f of exprFields) {
        const protectedIssue = checkAggregatableField(f, lookup, innerScope);
        if (protectedIssue) issues.push(protectedIssue);
      }
    }
    if (metric.type === AggregationMetricType.DERIVED) {
      const windows = descriptor.analysis.windows ?? [];
      const windowNames = collectDerivedWindows(metric.expression);
      for (const fn of windowNames) {
        if (!windows.includes(fn)) {
          issues.push(
            `Window function "${fn}" is not supported by this model.`,
          );
        }
      }
    }
    if ('filter' in metric && metric.filter !== undefined) {
      issues.push(
        ...validateFilterExpression(
          metric.filter,
          descriptor,
          lookup,
          innerScope,
        ),
      );
    }
  }

  if (
    query.having !== undefined &&
    descriptor.analysis.having.metrics.length === 0
  ) {
    issues.push('This model does not support "having" clauses.');
  }

  return issues;
}

const WINDOW_TYPES: ReadonlySet<string> = new Set(
  Object.values(WindowFunction),
);

function collectDerivedWindows(expr: unknown): string[] {
  if (!isPlainObject(expr)) return [];
  if (typeof expr.type === 'string' && WINDOW_TYPES.has(expr.type)) {
    return [expr.type];
  }
  if (expr.type === 'binary') {
    return [
      ...collectDerivedWindows(expr.left),
      ...collectDerivedWindows(expr.right),
    ];
  }
  return [];
}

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

function buildVisualSuggestion(
  target: WowModelTarget,
  admitted: AggregationQuery,
  rowCount: number,
  resolveDefinitionId?: (target: WowModelTarget) => string | null,
): WowVisualSuggestion {
  const groups = admitted.groupBy ?? [];
  const recommendedChartType = recommendChartType(
    groups,
    admitted.metrics,
    rowCount,
  );
  const definitionId = resolveDefinitionId ? resolveDefinitionId(target) : null;
  const suggestedAnalysisConfig = toToolJsonValue({
    kind: 'analysis',
    ...(admitted.elements ? { elements: admitted.elements } : {}),
    ...(admitted.filter ? { filter: admitted.filter } : {}),
    groups,
    metrics: admitted.metrics,
    ...(admitted.having ? { having: admitted.having } : {}),
    ...(admitted.sort
      ? {
          sort: admitted.sort.map(entry => ({
            alias: entry.field,
            direction: entry.direction,
          })),
        }
      : {}),
    ...(admitted.limit !== undefined ? { limit: admitted.limit } : {}),
    layout: 'chart',
    chart: { type: recommendedChartType },
  }) as ToolJsonObject;

  return {
    definitionId,
    recommendedChartType,
    suggestedAnalysisConfig,
  };
}

/**
 * Builds the read-only `wow_aggregate` tool for ad-hoc aggregations with
 * visual chart suggestions.
 */
export function createWowAggregateTool(
  registry: ServiceRegistry,
  options?: {
    readonly maxOutputBytes?: number;
    readonly resolveDefinitionId?: (target: WowModelTarget) => string | null;
    readonly canAccess?: (subject: WowCatalogAccessSubject) => boolean;
  },
): WowTool {
  const maxBytes = options?.maxOutputBytes ?? DEFAULT_MAX_OUTPUT_BYTES;

  return {
    name: 'wow_aggregate',
    title: 'Run Wow Aggregation',
    description:
      'Execute ad-hoc V10 aggregations over snapshots, event streams, or datasets with descriptor validation, exact-number handling, and suggested chart configuration.',
    domain: 'wow',
    safety: 'read',
    parameters: WOW_AGGREGATE_PARAMETERS,
    async execute(args, ctx): Promise<ToolJsonValue> {
      const forbidden = rejectForbiddenArgs(args);
      if (forbidden) return toToolJsonValue(forbidden);

      const targetParsed = parseModelTarget(args.target);
      if (!targetParsed.ok) {
        return toToolJsonValue(
          toolError('invalid_arguments', targetParsed.message),
        );
      }
      const target = targetParsed.target;

      if (!Array.isArray(args.metrics) || args.metrics.length === 0) {
        return toToolJsonValue(
          toolError(
            'invalid_arguments',
            '"metrics" must be a non-empty array of V10 AggregationMetric definitions.',
          ),
        );
      }

      const serviceResolved = registry.resolve(
        typeof args.service === 'string' ? args.service : undefined,
      );
      if (!serviceResolved.ok) {
        return toToolJsonValue(serviceResolved.error);
      }
      const serviceName = serviceResolved.name;
      if (
        !isAccessAllowed(
          options?.canAccess,
          modelAccessSubject(serviceName, target),
        )
      ) {
        return toToolJsonValue(
          toolError(
            'forbidden',
            `Access denied to ${target.kind} model "${target.context}.${target.name}" in service "${serviceName}".`,
          ),
        );
      }

      try {
        const descriptor = await registry.getDescriptor(
          serviceName,
          target.kind,
          target.context,
          target.name,
          ctx.signal,
        );
        const lookup = buildFieldLookup(descriptor);
        const confidential = confidentialPathsOf(descriptor);

        const deletionParsed = parseDeletionState(args.deletion);
        if (!deletionParsed.ok) {
          return toToolJsonValue(
            toolError('validation_failed', deletionParsed.issue),
          );
        }

        if (args.filter !== undefined) {
          const filterIssues = validateFilterExpression(
            args.filter,
            descriptor,
            lookup,
          );
          if (filterIssues.length > 0) {
            return toToolJsonValue(
              toolError('validation_failed', filterIssues.join(' '), {
                details: { issues: filterIssues },
              }),
            );
          }
        }

        const effectiveFilter = foldDeletionFilter(
          args.filter as FilterExpression | undefined,
          deletionParsed.state,
        );

        const maxAllowedLimit = Math.min(
          HARD_AGGREGATE_LIMIT,
          descriptor.limits.aggregation.maxLimit,
        );
        const requestedLimit =
          typeof args.limit === 'number' && Number.isFinite(args.limit)
            ? Math.trunc(args.limit)
            : DEFAULT_AGGREGATE_LIMIT;
        const clampedLimit = Math.max(
          1,
          Math.min(maxAllowedLimit, requestedLimit),
        );

        const candidate: AggregationQuery = {
          ...(effectiveFilter === undefined ? {} : { filter: effectiveFilter }),
          ...(Array.isArray(args.elements) && args.elements.length > 0
            ? { elements: args.elements as unknown as AggregationElement[] }
            : {}),
          ...(Array.isArray(args.groupBy) && args.groupBy.length > 0
            ? { groupBy: args.groupBy as unknown as AggregationGroup[] }
            : {}),
          metrics: args.metrics as unknown as [
            AggregationMetric,
            ...AggregationMetric[],
          ],
          ...(args.having !== undefined
            ? { having: args.having as unknown as HavingExpression }
            : {}),
          ...(Array.isArray(args.sort) && args.sort.length > 0
            ? { sort: args.sort as unknown as FieldSort[] }
            : {}),
          limit: clampedLimit,
        };

        let admitted: AggregationQuery;
        try {
          admitted = aggregation.query(candidate);
        } catch (error) {
          return toToolJsonValue(
            toolError(
              'validation_failed',
              error instanceof Error ? error.message : String(error),
              {
                hints: [
                  'Ensure metric/group aliases are unique and follow V10 lowercase kebab-case type names.',
                ],
              },
            ),
          );
        }

        const descriptorIssues = validateAggregationAgainstDescriptor(
          admitted,
          descriptor,
          lookup,
        );
        if (descriptorIssues.length > 0) {
          return toToolJsonValue(
            toolError('validation_failed', descriptorIssues.join(' '), {
              details: { issues: descriptorIssues },
            }),
          );
        }

        const client = registry
          .queryClientOf(serviceName, target.kind, target.context, target.name)
          .withDescriptor(descriptor);
        const result = await client.aggregate(admitted, { signal: ctx.signal });
        const rows = result.rows.map(
          row =>
            redactToolValue(
              toToolJsonValue(row),
              confidential,
            ) as ToolJsonObject,
        );
        const visualSuggestion =
          args.suggestChart !== false
            ? buildVisualSuggestion(
                target,
                admitted,
                rows.length,
                options?.resolveDefinitionId,
              )
            : undefined;

        const { payload } = truncateListToBudget(
          rows,
          (sliced, outputTruncated) => ({
            ok: true,
            service: serviceName,
            target,
            rowCount: rows.length,
            truncated: outputTruncated || rows.length >= clampedLimit,
            rows: sliced,
            ...(visualSuggestion === undefined
              ? {}
              : {
                  visualSuggestion: toToolJsonValue(
                    visualSuggestion,
                  ) as ToolJsonObject,
                }),
            outputTruncated,
          }),
          maxBytes,
        );
        return payload;
      } catch (error) {
        return toToolJsonValue(formatClientError(error, ctx.signal));
      }
    },
  };
}
