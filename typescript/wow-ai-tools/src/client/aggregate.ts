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

import type { ReadFreshness } from '@ahoo-wang/wow-client';
import {
  aggregation,
  type AggregationGroup,
  type AggregationMetric,
  type AggregationQuery,
  type DeletionState,
  type FieldSort,
  type FilterExpression,
  type HavingExpression,
  type QueryModelDescriptor,
} from '@ahoo-wang/wow-client/dsl';
import { fieldLookupOf } from '@ahoo-wang/wow-client/spi';
import { toolTitleOf, type ToolTitleOptions } from '../core/approval.js';
import {
  DEFAULT_MAX_OUTPUT_BYTES,
  toToolJsonValue,
  truncateListToBudget,
} from '../core/budget.js';
import type {
  ToolJsonObject,
  ToolJsonValue,
  WowTool,
} from '../core/contract.js';
import {
  DEFAULT_AGGREGATE_LIMIT,
  HARD_AGGREGATE_LIMIT,
  WOW_AGGREGATE_PARAMETERS,
} from './aggregateSchema.js';
import {
  buildEffectiveConfidentialPaths,
  normalizeGroupByMissingKeys,
  validateAggregationAgainstDescriptor,
  validateAggregationInputs,
} from './aggregateValidation.js';
import { buildVisualSuggestion } from './aggregateVisualSuggestion.js';
import {
  buildFilterValidationFeedback,
  foldDeletionFilter,
  validateFilterExpression,
} from './descriptorValidation.js';
import {
  containsRedactedMarker,
  enrichClientError,
  formatBoundedList,
  freshnessWarning,
} from './errorHints.js';
import { elementScopesOf, innerElementScope } from '../core/elementScope.js';
import { GROUPS_HIDDEN } from '../core/groupsHidden.js';
import {
  isNonBlankString,
  isSensitiveFieldPath,
  isSensitivityAggregatable,
} from './fieldLookup.js';
import { aggregateNumberRefusal } from './operandNumbers.js';
import { unreadAggregateArguments } from './readArguments.js';
import { readOptions } from './readOptions.js';
import {
  confidentialPathsOf,
  REDACTED_VALUE,
  redactToolValue,
} from './redact.js';
import { hasOwnKey } from '../core/ownKeys.js';
import { type ToolArgRule, validateToolArgs } from './schemaIssues.js';
import {
  formatClientError,
  isAccessAllowed,
  type ModelLookupWarnings,
  modelAccessSubject,
  rejectForbiddenArgs,
  type ServiceRegistry,
  toolError,
  withUncheckedWarning,
} from './serviceRegistry.js';
import { CLIENT_TOOL_TITLES } from './titles.js';
import type { WowCatalogAccessSubject, WowModelTarget } from './types.js';

const AGGREGATE_CLAMPED = new Set(['limit']);

const AGGREGATE_TARGET_HINT =
  'Call catalog_discover(action: "list") to get canonical { kind, context, name } target coordinates.';

const AGGREGATE_ARG_RULES: Readonly<Record<string, ToolArgRule>> = {
  target: { hint: AGGREGATE_TARGET_HINT },
  deletion: {
    code: 'validation_failed',
    hint: 'Set "deletion" to "active", "deleted", or "all".',
  },
  filter: { code: 'validation_failed' },
  elements: {
    code: 'validation_failed',
    hint: 'Pass elements as [{ "path": "<arrayField>", "filter"?: ... }] (allowed keys: path, filter).',
  },
  groupBy: {
    code: 'validation_failed',
    hint: 'Use lowercase kebab-case groupBy[].type ("terms", "histogram", "date-histogram", "date-part") with non-empty "alias".',
  },
  metrics: {
    code: 'invalid_arguments',
    hint: 'Provide at least one metric, e.g. [{ "type": "count", "alias": "count" }] or [{ "type": "numeric", "function": "sum", "expression": { "type": "field", "field": "state.amount" }, "alias": "total" }].',
  },
  'metrics.*': {
    code: 'validation_failed',
    hint: 'Provide valid metrics with lowercase kebab-case "type" and non-empty "alias".',
  },
  having: { code: 'validation_failed' },
  sort: {
    code: 'validation_failed',
    hint: 'Pass sort as [{ field, direction: "asc" | "desc" }].',
  },
  limit: {
    code: 'validation_failed',
    hint: `Set "limit" to a positive integer (1..${HARD_AGGREGATE_LIMIT}).`,
  },
};

/**
 * Builds the read-only `wow_aggregate` tool for ad-hoc aggregations with
 * visual chart suggestions.
 */
export function createWowAggregateTool(
  registry: ServiceRegistry,
  options?: ToolTitleOptions & {
    readonly maxOutputBytes?: number;
    readonly resolveDefinitionId?: (target: WowModelTarget) => string | null;
    readonly canAccess?: (subject: WowCatalogAccessSubject) => boolean;
  },
): WowTool {
  const maxBytes = options?.maxOutputBytes ?? DEFAULT_MAX_OUTPUT_BYTES;

  return {
    name: 'wow_aggregate',
    title: toolTitleOf(CLIENT_TOOL_TITLES, 'wow_aggregate', options),
    description:
      'Execute ad-hoc V10 aggregations over snapshots, event streams, or datasets with descriptor validation, exact-number handling, and suggested chart configuration.',
    domain: 'wow',
    safety: 'read',
    risk: 'safe',
    parameters: WOW_AGGREGATE_PARAMETERS,
    async execute(args, ctx): Promise<ToolJsonValue> {
      const forbidden = rejectForbiddenArgs(args);
      if (forbidden) return toToolJsonValue(forbidden);

      if (
        (!Array.isArray(args.metrics) || args.metrics.length === 0) &&
        'aggregations' in args
      ) {
        return toToolJsonValue(
          toolError(
            'invalid_arguments',
            'wow_aggregate uses "metrics" (not "aggregations") as a non-empty array of V10 AggregationMetric definitions.',
            {
              hints: [
                'Rename "aggregations" to "metrics", e.g. [{ "type": "count", "alias": "count" }] or [{ "type": "numeric", "function": "sum", "expression": { "type": "field", "field": "state.amount" }, "alias": "total" }].',
              ],
            },
          ),
        );
      }

      const unread = unreadAggregateArguments(args);
      if (unread) return toToolJsonValue(unread);

      const argErr = validateToolArgs(args, WOW_AGGREGATE_PARAMETERS, {
        // Pass over `service: null` and unknown keys carrying `null` (already
        // admitted as no-ops by `unreadAggregateArguments`), while refusing
        // `null` on every read argument of the schema before I/O.
        passOverNull: key =>
          key === 'service' ||
          !hasOwnKey(
            WOW_AGGREGATE_PARAMETERS.properties as ToolJsonObject,
            key,
          ),
        ignoreUpperBound: AGGREGATE_CLAMPED,
        rules: AGGREGATE_ARG_RULES,
      });
      if (argErr) return toToolJsonValue(argErr);

      const rawTarget = args.target as {
        readonly kind: WowModelTarget['kind'];
        readonly context: string;
        readonly name: string;
      };
      if (
        !isNonBlankString(rawTarget.context) ||
        !isNonBlankString(rawTarget.name)
      ) {
        return toToolJsonValue(
          toolError(
            'invalid_arguments',
            'target.context and target.name must be non-empty strings.',
            { hints: [AGGREGATE_TARGET_HINT] },
          ),
        );
      }
      const target = {
        kind: rawTarget.kind,
        context: rawTarget.context,
        name: rawTarget.name,
      };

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
            {
              hints: [
                'Caller lacks access to this model; do not retry the same call. Check catalog_discover(action: "list") for accessible models.',
              ],
            },
          ),
        );
      }

      let activeDescriptor: QueryModelDescriptor | undefined;
      let listed: ModelLookupWarnings = {};
      try {
        const model = await registry.findModel(
          serviceName,
          target.kind,
          target.context,
          target.name,
          ctx.signal,
        );
        listed = model;
        const descriptor = await registry.describe(
          serviceName,
          model,
          ctx.signal,
        );
        activeDescriptor = descriptor;
        const lookup = fieldLookupOf(descriptor);
        const confidential = confidentialPathsOf(descriptor);

        if (args.filter !== undefined) {
          const filterIssues = validateFilterExpression(
            args.filter,
            descriptor,
            lookup,
            undefined,
            { aggregation: true },
          );
          if (filterIssues.length > 0) {
            const feedback = buildFilterValidationFeedback(descriptor);
            return withUncheckedWarning(
              toToolJsonValue(
                toolError('validation_failed', filterIssues.join(' '), {
                  details: {
                    issues: filterIssues,
                    ...(feedback.sampleFilterableFields
                      ? {
                          sampleFilterableFields:
                            feedback.sampleFilterableFields,
                        }
                      : {}),
                  },
                  hints: feedback.hints,
                }),
              ) as ToolJsonObject,
              model,
            );
          }
        }

        const effectiveFilter = foldDeletionFilter(
          args.filter as FilterExpression | undefined,
          args.deletion as DeletionState | undefined,
        );

        const maxAllowedLimit = Math.min(
          HARD_AGGREGATE_LIMIT,
          descriptor.limits.aggregation.maxLimit,
        );
        const requestedLimit =
          typeof args.limit === 'number' ? args.limit : DEFAULT_AGGREGATE_LIMIT;
        const clampedLimit = Math.max(
          1,
          Math.min(maxAllowedLimit, requestedLimit),
        );

        const inputValidation = validateAggregationInputs(
          args.elements,
          args.groupBy,
          args.metrics as readonly unknown[],
          args.sort,
        );
        if (!inputValidation.ok) {
          return withUncheckedWarning(
            toToolJsonValue(
              toolError('validation_failed', inputValidation.issues.join(' '), {
                details: { issues: [...inputValidation.issues] },
                hints: [...inputValidation.hints],
              }),
            ) as ToolJsonObject,
            model,
          );
        }
        const sanitizedElements = inputValidation.elements;
        const normalizedMetrics = inputValidation.metrics;
        const normalizationWarnings = inputValidation.warnings;

        const elementScopes = elementScopesOf(sanitizedElements);
        for (let i = 0; i < (sanitizedElements?.length ?? 0); i += 1) {
          const elem = sanitizedElements![i];
          if (elem.filter !== undefined) {
            const elemFilterIssues = validateFilterExpression(
              elem.filter,
              descriptor,
              lookup,
              elementScopes[i],
              { aggregation: true },
            );
            if (elemFilterIssues.length > 0) {
              const feedback = buildFilterValidationFeedback(descriptor);
              return withUncheckedWarning(
                toToolJsonValue(
                  toolError(
                    'validation_failed',
                    `elements[${i}].filter: ${elemFilterIssues.join(' ')}`,
                    {
                      details: {
                        issues: elemFilterIssues,
                      },
                      hints: feedback.hints,
                    },
                  ),
                ) as ToolJsonObject,
                model,
              );
            }
          }
        }

        const innerScope = innerElementScope(sanitizedElements);
        for (let i = 0; i < normalizedMetrics.length; i += 1) {
          const metricObj = normalizedMetrics[i] as Record<string, unknown>;
          if (metricObj.filter !== undefined) {
            const metricFilterIssues = validateFilterExpression(
              metricObj.filter,
              descriptor,
              lookup,
              innerScope,
              { aggregation: true },
            );
            if (metricFilterIssues.length > 0) {
              const feedback = buildFilterValidationFeedback(descriptor);
              return withUncheckedWarning(
                toToolJsonValue(
                  toolError(
                    'validation_failed',
                    `metrics[${i}].filter: ${metricFilterIssues.join(' ')}`,
                    {
                      details: {
                        issues: metricFilterIssues,
                      },
                      hints: feedback.hints,
                    },
                  ),
                ) as ToolJsonObject,
                model,
              );
            }
          }
        }

        const refusal = aggregateNumberRefusal(
          {
            filter: args.filter,
            elements: sanitizedElements,
            groupBy: args.groupBy,
            metrics: normalizedMetrics,
            having: args.having,
          },
          lookup,
        );
        if (refusal !== undefined) return withUncheckedWarning(refusal, model);

        const { groupBy: sanitizedGroupBy, warnings: missingKeyWarnings } =
          normalizeGroupByMissingKeys(
            args.groupBy,
            lookup,
            descriptor,
            innerScope,
          );
        const allNormalizationWarnings = [
          ...normalizationWarnings,
          ...missingKeyWarnings,
        ];

        const candidate: AggregationQuery = {
          ...(effectiveFilter === undefined ? {} : { filter: effectiveFilter }),
          ...(sanitizedElements ? { elements: sanitizedElements } : {}),
          ...(Array.isArray(sanitizedGroupBy) && sanitizedGroupBy.length > 0
            ? { groupBy: sanitizedGroupBy as unknown as AggregationGroup[] }
            : {}),
          metrics: normalizedMetrics as unknown as [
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
          return withUncheckedWarning(
            toToolJsonValue(
              toolError(
                'validation_failed',
                error instanceof Error ? error.message : String(error),
                {
                  hints: [
                    'Ensure metric/group aliases are unique and follow V10 lowercase kebab-case type names. Example numeric metric: { "type": "numeric", "function": "sum", "expression": { "type": "field", "field": "state.amount" }, "alias": "total" }.',
                  ],
                },
              ),
            ) as ToolJsonObject,
            model,
          );
        }

        const descriptorIssues = validateAggregationAgainstDescriptor(
          admitted,
          descriptor,
          lookup,
        );
        if (descriptorIssues.length > 0) {
          const aggregatableFields = descriptor.fields
            .filter(
              f =>
                isSensitivityAggregatable(f.sensitivity) &&
                !isSensitiveFieldPath(f.path) &&
                ((f.aggregate?.groups.length ?? 0) > 0 ||
                  (f.aggregate?.functions.length ?? 0) > 0),
            )
            .map(f => f.path);
          return withUncheckedWarning(
            toToolJsonValue(
              toolError('validation_failed', descriptorIssues.join(' '), {
                details: { issues: descriptorIssues },
                hints: [
                  aggregatableFields.length > 0
                    ? `Call catalog_discover(action: "model_descriptor") to inspect field-level aggregate capabilities. Sample aggregatable fields: ${formatBoundedList(aggregatableFields)}.`
                    : 'Call catalog_discover(action: "model_descriptor") to inspect allowed group types, metric types, and aggregatable fields.',
                ],
              }),
            ) as ToolJsonObject,
            model,
          );
        }

        const client = registry
          .queryClientOf(serviceName, model)
          .withDescriptor(descriptor);
        let freshness: ReadFreshness = 'unknown';
        const result = await client.aggregate(admitted, {
          ...readOptions(ctx.signal),
          onFreshness: value => {
            freshness = value;
          },
        });
        const effectiveConfidential = buildEffectiveConfidentialPaths(
          admitted,
          confidential,
          lookup,
        );
        const rows = result.rows.map(
          row =>
            redactToolValue(
              toToolJsonValue(row),
              effectiveConfidential,
            ) as ToolJsonObject,
        );
        const visualSuggestion =
          args.suggestChart !== false
            ? buildVisualSuggestion(
                target,
                admitted,
                lookup,
                descriptor,
                rows.length,
                options?.resolveDefinitionId,
              )
            : undefined;

        // Without a sort the service refuses queries with more groups than
        // limit, so returning `limit` rows is complete; only a sorted query
        // can be truncated at `limit`.
        const limitReached =
          (admitted.sort?.length ?? 0) > 0 && rows.length >= clampedLimit;

        const { payload } = truncateListToBudget(
          rows,
          (sliced, outputTruncated) => {
            const warnings: string[] = [...allNormalizationWarnings];
            const freshnessNote = freshnessWarning(freshness);
            if (freshnessNote !== undefined) {
              warnings.push(freshnessNote);
            }
            if (outputTruncated) {
              warnings.push(
                'Output was truncated to fit the response byte budget. Narrow filter, reduce groupBy cardinality, or lower limit.',
              );
            } else if (limitReached) {
              warnings.push(
                `Result reached limit (${clampedLimit}); additional groups may exist. Raise limit (up to ${maxAllowedLimit}) to inspect more.`,
              );
            }
            if (descriptor.analysis.hidesGroups) warnings.push(GROUPS_HIDDEN);
            if (containsRedactedMarker(sliced, REDACTED_VALUE)) {
              warnings.push(
                'Some field values were redacted as [REDACTED] due to sensitivity or access policy.',
              );
            }
            if (args.suggestChart !== false && visualSuggestion === undefined) {
              warnings.push(
                'No chart is suggested: the filter holds a condition an analysis view cannot hold to the same meaning (for example match-none, search, an id, tenant, owner or space filter, a calendar window or an offset from now, a case-insensitive comparison, or a time written without its offset), so a chart of it would show other numbers than these rows.',
              );
            }
            return {
              ok: true,
              service: serviceName,
              target,
              freshness,
              rowCount: rows.length,
              truncated: outputTruncated || limitReached,
              rows: sliced,
              ...(visualSuggestion === undefined
                ? {}
                : {
                    visualSuggestion: toToolJsonValue(
                      visualSuggestion,
                    ) as ToolJsonObject,
                  }),
              outputTruncated,
              ...(warnings.length > 0 ? { warnings } : {}),
            };
          },
          maxBytes,
        );
        return withUncheckedWarning(payload, model);
      } catch (error) {
        return withUncheckedWarning(
          toToolJsonValue(
            enrichClientError(formatClientError(error, ctx.signal), {
              descriptor: activeDescriptor,
            }),
          ) as ToolJsonObject,
          listed,
        );
      }
    },
  };
}
