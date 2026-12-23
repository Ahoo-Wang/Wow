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
  FilterExpression,
  QueryModelDescriptor,
} from '@ahoo-wang/wow-client/dsl';
import { DEFAULT_MAX_OUTPUT_BYTES, toToolJsonValue } from '../core/budget.js';
import type {
  ToolJsonObject,
  ToolJsonValue,
  WowTool,
} from '../core/contract.js';
import {
  buildFieldLookup,
  buildFilterValidationFeedback,
  foldDeletionFilter,
  parseDeletionState,
  parseModelTarget,
  sampleProjectableFields,
  sampleSortableFields,
  validateFilterExpression,
  validateProjection,
  validateSortList,
} from './descriptorValidation.js';
import { enrichClientError } from './errorHints.js';
import { executeModelQueryMode } from './queryCollectionModes.js';
import {
  DEFAULT_MAX_PAGE_SIZE,
  DEFAULT_MAX_TRACE_COMMITS,
  DEFAULT_PAGE_SIZE,
  VALID_MODES,
  validatePaginationInput,
  validateStateOptionsInput,
  WOW_QUERY_PARAMETERS,
} from './querySchema.js';
import { executeDirectStateMode } from './queryStateModes.js';
import { unreadQueryArguments } from './readArguments.js';
import { confidentialPathsOf } from './redact.js';
import { withUncheckedWarning } from './registryErrors.js';
import {
  formatClientError,
  isAccessAllowed,
  type ListedModel,
  modelAccessSubject,
  rejectForbiddenArgs,
  type ServiceRegistry,
  toolError,
} from './serviceRegistry.js';
import type {
  WowCatalogAccessSubject,
  WowQueryLimits,
  WowQueryMode,
} from './types.js';

export function createWowQueryTool(
  registry: ServiceRegistry,
  options?: {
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

  return {
    name: 'wow_query',
    title: 'Query Wow Data',
    description:
      'Read-only Wow queries across snapshots, event streams, datasets, aggregate state, and state traces using V10 FilterExpression and descriptor validation.',
    domain: 'wow',
    safety: 'read',
    risk: 'safe',
    parameters: WOW_QUERY_PARAMETERS,
    async execute(args, ctx): Promise<ToolJsonValue> {
      const forbidden = rejectForbiddenArgs(args);
      if (forbidden) return toToolJsonValue(forbidden);

      const targetParsed = parseModelTarget(args.target);
      if (!targetParsed.ok) {
        return toToolJsonValue(
          toolError('invalid_arguments', targetParsed.message, {
            hints: [
              'Pass target: { kind: "snapshot" | "events" | "dataset", context, name } using exact canonical names from catalog_discover(action: "list").',
            ],
          }),
        );
      }
      const target = targetParsed.target;

      const mode = args.mode;
      if (typeof mode !== 'string' || !VALID_MODES.has(mode)) {
        return toToolJsonValue(
          toolError(
            'invalid_arguments',
            `Invalid mode "${String(mode)}". Expected one of: ${[...VALID_MODES].join(', ')}.`,
            {
              hints: [`Set mode to one of: ${[...VALID_MODES].join(', ')}.`],
            },
          ),
        );
      }
      const queryMode = mode as WowQueryMode;
      const unread = unreadQueryArguments(args, queryMode, target.kind);
      if (unread) return toToolJsonValue(unread);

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
      let listed: Pick<ListedModel, 'unchecked'> = {};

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
          const stateOptsChecked = validateStateOptionsInput(args.stateOptions);
          if (!stateOptsChecked.ok) {
            return toToolJsonValue(
              toolError('validation_failed', stateOptsChecked.message, {
                hints: [stateOptsChecked.hint],
              }),
            );
          }
          const stateOptsRaw = stateOptsChecked.options;
          const model = await registry.findModel(
            serviceName,
            'snapshot',
            target.context,
            target.name,
            ctx.signal,
          );
          listed = model;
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
        const lookup = buildFieldLookup(descriptor);
        const confidential = confidentialPathsOf(descriptor);

        const deletionParsed = parseDeletionState(args.deletion);
        if (!deletionParsed.ok) {
          return toToolJsonValue(
            toolError('validation_failed', deletionParsed.issue, {
              hints: [
                'Set deletion to one of the lowercase values: "active", "deleted", or "all".',
              ],
            }),
          );
        }

        if (args.filter !== undefined) {
          const filterIssues = validateFilterExpression(
            args.filter,
            descriptor,
            lookup,
          );
          if (filterIssues.length > 0) {
            const feedback = buildFilterValidationFeedback(descriptor);
            return toToolJsonValue(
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
            );
          }
        }

        const effectiveFilter = foldDeletionFilter(
          args.filter as FilterExpression | undefined,
          deletionParsed.state,
        );

        const isCursor = queryMode === 'cursor';
        const sortParsed = validateSortList(args.sort, descriptor, lookup);
        if (!sortParsed.ok) {
          const sortable = sampleSortableFields(descriptor, isCursor);
          return toToolJsonValue(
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
          );
        }

        const projParsed = validateProjection(args.projection, lookup);
        if (!projParsed.ok) {
          const projectable = sampleProjectableFields(descriptor);
          const hint =
            projectable.length > 0
              ? `Pass projection as { include?: string[], exclude?: string[] } with non-confidential projectable fields: ${projectable.join(', ')}.`
              : 'Omit projection or inspect projectable fields via catalog_discover(action: "model_descriptor").';
          return toToolJsonValue(
            toolError('validation_failed', projParsed.issues.join(' '), {
              details: {
                issues: [...projParsed.issues],
                ...(projectable.length > 0
                  ? { sampleProjectableFields: [...projectable] }
                  : {}),
              },
              hints: [hint],
            }),
          );
        }

        const paginationChecked = validatePaginationInput(args.pagination);
        if (!paginationChecked.ok) {
          return toToolJsonValue(
            toolError('validation_failed', paginationChecked.message, {
              hints: [paginationChecked.hint],
            }),
          );
        }
        const paginationRaw = paginationChecked.pagination;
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
