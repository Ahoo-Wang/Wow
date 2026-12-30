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
  type DeletionState,
  type FilterExpression,
  type QueryModelDescriptor,
} from '@ahoo-wang/wow-client/dsl';
import { fieldLookupOf } from '@ahoo-wang/wow-client/spi';
import { toolTitleOf, type ToolTitleOptions } from '../core/approval.js';
import { DEFAULT_MAX_OUTPUT_BYTES, toToolJsonValue } from '../core/budget.js';
import type {
  ToolJsonObject,
  ToolJsonValue,
  WowTool,
} from '../core/contract.js';
import {
  buildFilterValidationFeedback,
  foldDeletionFilter,
  isPlainObject,
  sampleProjectableFields,
  sampleSortableFields,
  validateFilterExpression,
  validateProjection,
  validateSortList,
} from './descriptorValidation.js';
import { enrichClientError } from './errorHints.js';
import { isNonBlankString } from './fieldLookup.js';
import { filterNumberRefusal } from './operandNumbers.js';
import { executeModelQueryMode } from './queryCollectionModes.js';
import {
  checkStateOptionsBounds,
  DEFAULT_MAX_PAGE_SIZE,
  DEFAULT_MAX_TRACE_COMMITS,
  DEFAULT_PAGE_SIZE,
  PAGINATION_HINT,
  STATE_OPTIONS_HINT,
  WOW_QUERY_PARAMETERS,
  wowQueryParameters,
} from './querySchema.js';
import { executeDirectStateMode } from './queryStateModes.js';
import { unreadQueryArguments } from './readArguments.js';
import { confidentialPathMatcherOf } from './redact.js';
import { withUncheckedWarning } from './registryErrors.js';
import { type ToolArgRule, validateToolArgs } from './schemaIssues.js';
import {
  formatClientError,
  isAccessAllowed,
  type ModelLookupWarnings,
  modelAccessSubject,
  rejectForbiddenArgs,
  type ServiceRegistry,
  toolError,
} from './serviceRegistry.js';
import { CLIENT_TOOL_TITLES } from './titles.js';
import type {
  WowCatalogAccessSubject,
  WowModelTarget,
  WowQueryLimits,
  WowQueryMode,
} from './types.js';

const QUERY_CLAMPED = new Set([
  'pagination.size',
  'stateOptions.limit',
  'sort',
]);

const QUERY_TARGET_HINT =
  'Pass target: { kind: "snapshot" | "events" | "dataset", context, name } using exact canonical names from catalog_discover(action: "list").';

const QUERY_ARG_RULES: Readonly<Record<string, ToolArgRule>> = {
  target: { hint: QUERY_TARGET_HINT },
  mode: {
    hint: 'Set mode to one of: single, list, paged, count, cursor, state, own_state, trace, events.',
  },
  deletion: {
    code: 'validation_failed',
    hint: 'Set deletion to one of the lowercase values: "active", "deleted", or "all".',
  },
  filter: { code: 'validation_failed' },
  sort: {
    code: 'validation_failed',
    hint: 'Pass sort as [{ field, direction: "asc" | "desc" }].',
  },
  projection: {
    code: 'validation_failed',
    hint: 'Pass projection as { include?: string[], exclude?: string[] }.',
  },
  stateOptions: { code: 'validation_failed', hint: STATE_OPTIONS_HINT },
  pagination: { code: 'validation_failed', hint: PAGINATION_HINT },
};

const QUERY_MODES = new Set(
  (
    (WOW_QUERY_PARAMETERS.properties as ToolJsonObject).mode as {
      readonly enum: readonly string[];
    }
  ).enum,
);
const TARGET_KINDS = new Set(['snapshot', 'events', 'dataset']);

const COLLECTION_READ_KEYS = new Set([
  'target',
  'mode',
  'filter',
  'sort',
  'projection',
  'pagination',
  'deletion',
]);
const STATE_OPTION_KEYS = new Set(['version', 'at', 'minVersion']);
const TRACE_OPTION_KEYS = new Set(['fromVersion', 'toVersion', 'limit']);

function queryNullOptions(mode: unknown): {
  readonly passOverNull: readonly string[] | ((key: string) => boolean);
  readonly stripNullIn?: Readonly<Record<string, (key: string) => boolean>>;
} {
  if (mode === 'state' || mode === 'own_state' || mode === 'trace') {
    const readTop = new Set([
      'target',
      'mode',
      'stateOptions',
      ...(mode === 'own_state' ? [] : ['aggregateId']),
      ...(mode === 'trace' ? ['includeState'] : []),
    ]);
    const readState = mode === 'trace' ? TRACE_OPTION_KEYS : STATE_OPTION_KEYS;
    return {
      passOverNull: key => !readTop.has(key),
      stripNullIn: {
        stateOptions: key => !readState.has(key),
        pagination: () => true,
      },
    };
  }
  if (typeof mode === 'string' && QUERY_MODES.has(mode)) {
    return {
      passOverNull: key => !COLLECTION_READ_KEYS.has(key),
      stripNullIn: { stateOptions: () => true },
    };
  }
  return { passOverNull: ['service'] };
}

export function createWowQueryTool(
  registry: ServiceRegistry,
  options?: ToolTitleOptions & {
    readonly maxOutputBytes?: number;
    readonly queryLimits?: WowQueryLimits;
    readonly canAccess?: (subject: WowCatalogAccessSubject) => boolean;
  },
): WowTool {
  const maxBytes = options?.maxOutputBytes ?? DEFAULT_MAX_OUTPUT_BYTES;
  const defaultSize = options?.queryLimits?.defaultSize ?? DEFAULT_PAGE_SIZE;
  const maxSize = options?.queryLimits?.maxSize ?? DEFAULT_MAX_PAGE_SIZE;
  const maxTraceCommits =
    options?.queryLimits?.maxTraceCommits ?? DEFAULT_MAX_TRACE_COMMITS;
  const parameters = wowQueryParameters(maxSize, maxTraceCommits);

  return {
    name: 'wow_query',
    title: toolTitleOf(CLIENT_TOOL_TITLES, 'wow_query', options),
    description:
      'Read-only Wow queries across snapshots, event streams, datasets, aggregate state, and state traces using V10 FilterExpression and descriptor validation.',
    domain: 'wow',
    safety: 'read',
    risk: 'safe',
    parameters,
    async execute(args, ctx): Promise<ToolJsonValue> {
      const forbidden = rejectForbiddenArgs(args);
      if (forbidden) return toToolJsonValue(forbidden);

      if (
        isPlainObject(args.target) &&
        typeof args.target.kind === 'string' &&
        TARGET_KINDS.has(args.target.kind) &&
        typeof args.mode === 'string' &&
        QUERY_MODES.has(args.mode)
      ) {
        const unread = unreadQueryArguments(
          args,
          args.mode as WowQueryMode,
          args.target.kind as WowModelTarget['kind'],
        );
        if (unread) return toToolJsonValue(unread);
      }

      const argErr = validateToolArgs(args, parameters, {
        ...queryNullOptions(args.mode),
        ignoreUpperBound: QUERY_CLAMPED,
        rules: QUERY_ARG_RULES,
      });
      if (argErr) return toToolJsonValue(argErr);

      const target = args.target as unknown as WowModelTarget;
      if (!isNonBlankString(target.context) || !isNonBlankString(target.name)) {
        return toToolJsonValue(
          toolError(
            'invalid_arguments',
            'target.context and target.name must be non-empty strings.',
            { hints: [QUERY_TARGET_HINT] },
          ),
        );
      }
      const queryMode = args.mode as WowQueryMode;

      const serviceResolved = registry.resolve(
        typeof args.service === 'string' ? args.service : undefined,
      );
      if (!serviceResolved.ok) {
        return toToolJsonValue(enrichClientError(serviceResolved.error));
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
                'Caller lacks permission for this model. Do not retry the same call; choose an authorized target from catalog_discover(action: "list").',
              ],
            },
          ),
        );
      }
      const clientOpts = registry.clientOptionsOf(serviceResolved.endpoint);
      let activeDescriptor: QueryModelDescriptor | undefined;
      let listed: ModelLookupWarnings = {};

      try {
        // State and trace modes talk directly to StateClient / OwnStateClient.
        if (
          queryMode === 'state' ||
          queryMode === 'own_state' ||
          queryMode === 'trace'
        ) {
          if (target.kind === 'dataset') {
            return toToolJsonValue(
              toolError(
                'validation_failed',
                `mode="${queryMode}" is only supported on aggregate models, not datasets.`,
                {
                  hints: [
                    'For datasets, use mode: "single", "list", "paged", "count", or "cursor".',
                  ],
                },
              ),
            );
          }
          const stateOptsRaw = args.stateOptions as ToolJsonObject | undefined;
          const stateBoundErr = checkStateOptionsBounds(stateOptsRaw);
          if (stateBoundErr) {
            return toToolJsonValue(
              toolError('validation_failed', stateBoundErr, {
                hints: [STATE_OPTIONS_HINT],
              }),
            );
          }
          const model = await registry.findModel(
            serviceName,
            'snapshot',
            target.context,
            target.name,
            ctx.signal,
          );
          listed = model;
          return await executeDirectStateMode({
            registry,
            serviceName,
            model,
            target,
            queryMode,
            args,
            stateOptsRaw,
            clientOpts,
            signal: ctx.signal,
            maxBytes,
            defaultSize,
            maxTraceCommits,
          });
        }
        // Model query modes: single, list, paged, count, cursor, events.
        const effectiveKind = queryMode === 'events' ? 'events' : target.kind;
        if (queryMode === 'events' && target.kind === 'dataset') {
          return toToolJsonValue(
            toolError(
              'validation_failed',
              'mode="events" is only supported for aggregate event streams, not datasets.',
              {
                hints: [
                  'Use target.kind: "events" or "snapshot" for aggregate event streams, or use mode: "list" / "paged" for datasets.',
                ],
              },
            ),
          );
        }

        const model = await registry.findModel(
          serviceName,
          effectiveKind,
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
        const confidential = confidentialPathMatcherOf(descriptor, lookup);

        if (args.filter !== undefined) {
          const filterIssues = validateFilterExpression(
            args.filter,
            descriptor,
            lookup,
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
                          sampleFilterableFields: [
                            ...feedback.sampleFilterableFields,
                          ],
                        }
                      : {}),
                  },
                  hints: feedback.hints,
                }),
              ) as ToolJsonObject,
              model,
            );
          }
          const refusal = filterNumberRefusal(args.filter, lookup);
          if (refusal !== undefined)
            return withUncheckedWarning(refusal, model);
        }

        const effectiveFilter = foldDeletionFilter(
          args.filter as FilterExpression | undefined,
          args.deletion as DeletionState | undefined,
        );

        const isCursor = queryMode === 'cursor';
        const sortParsed = validateSortList(args.sort, descriptor, lookup);
        if (!sortParsed.ok) {
          const sortable = sampleSortableFields(descriptor, isCursor);
          return withUncheckedWarning(
            toToolJsonValue(
              toolError('validation_failed', sortParsed.issues.join(' '), {
                details: {
                  issues: [...sortParsed.issues],
                  ...(sortable.length > 0
                    ? { sampleSortableFields: [...sortable] }
                    : {}),
                },
                hints: [
                  sortable.length > 0
                    ? `Pass sort as [{ field, direction: "asc" | "desc" }] using ${isCursor ? 'cursor' : 'paged'}-sortable fields: ${sortable.join(', ')}.`
                    : 'Call catalog_discover(action: "model_descriptor") to inspect sortable fields and maxSortFields.',
                ],
              }),
            ) as ToolJsonObject,
            model,
          );
        }

        const projParsed = validateProjection(args.projection, lookup);
        if (!projParsed.ok) {
          const projectable = sampleProjectableFields(descriptor);
          const hint =
            projectable.length > 0
              ? `Pass projection as { include?: string[], exclude?: string[] } with non-confidential projectable fields: ${projectable.join(', ')}.`
              : 'Omit projection or inspect projectable fields via catalog_discover(action: "model_descriptor").';
          return withUncheckedWarning(
            toToolJsonValue(
              toolError('validation_failed', projParsed.issues.join(' '), {
                details: {
                  issues: [...projParsed.issues],
                  ...(projectable.length > 0
                    ? { sampleProjectableFields: [...projectable] }
                    : {}),
                },
                hints: [hint],
              }),
            ) as ToolJsonObject,
            model,
          );
        }

        const paginationRaw = args.pagination as ToolJsonObject | undefined;
        const client = registry
          .queryClientOf(serviceName, model)
          .withDescriptor(descriptor);

        return await executeModelQueryMode({
          queryMode,
          client,
          serviceName,
          target,
          effectiveKind,
          model,
          descriptor,
          effectiveFilter,
          sort: sortParsed.sort,
          projection: projParsed.projection,
          paginationRaw,
          confidential,
          defaultSize,
          maxSize,
          maxBytes,
          signal: ctx.signal,
        });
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
