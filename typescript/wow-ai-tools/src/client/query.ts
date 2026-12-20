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

import { cursorQuery } from '@ahoo-wang/wow-client/dsl';
import type { QueryModelDescriptor } from '@ahoo-wang/wow-client/dsl';
import { SensitivityLevel } from '@ahoo-wang/wow-client/dsl';
import {
  filter as filterBuilders,
  type FilterExpression,
} from '@ahoo-wang/wow-client/dsl';
import {
  listQuery,
  pagedQuery,
  singleQuery,
  type TotalMode,
} from '@ahoo-wang/wow-client/dsl';
import type {
  ToolJsonObject,
  ToolJsonValue,
  ToolSchemaObject,
  WowTool,
} from '../core/contract.js';
import {
  OwnStateClient,
  StateClient,
  type StateReadOptions,
} from '@ahoo-wang/wow-client';
import {
  DEFAULT_MAX_OUTPUT_BYTES,
  jsonByteLength,
  toToolJsonValue,
  truncateListToBudget,
  truncateTextToBudget,
} from '../core/budget.js';
import {
  buildFieldLookup,
  buildFilterValidationFeedback,
  foldDeletionFilter,
  isPlainObject,
  parseDeletionState,
  parseModelTarget,
  sampleProjectableFields,
  sampleSortableFields,
  validateFilterExpression,
  validateProjection,
  validateSortList,
} from './descriptorValidation.js';
import {
  buildQueryWarnings,
  containsRedactedMarker,
  enrichClientError,
  formatBoundedList,
  suggestClosestNames,
} from './errorHints.js';
import {
  confidentialPathsOf,
  REDACTED_VALUE,
  redactToolValue,
} from './redact.js';
import {
  formatClientError,
  isAccessAllowed,
  type ListedModel,
  modelAccessSubject,
  rejectForbiddenArgs,
  type ServiceRegistry,
  toolError,
  withUncheckedWarning,
} from './serviceRegistry.js';
import type {
  WowCatalogAccessSubject,
  WowQueryLimits,
  WowQueryMode,
} from './types.js';
import { setOwnKey } from '../core/ownKeys.js';

const DEFAULT_PAGE_SIZE = 20;
const DEFAULT_MAX_PAGE_SIZE = 100;
const DEFAULT_MAX_TRACE_COMMITS = 50;

const VALID_MODES: ReadonlySet<string> = new Set<WowQueryMode>([
  'single',
  'list',
  'paged',
  'count',
  'cursor',
  'state',
  'own_state',
  'trace',
  'events',
]);

const VALID_TOTAL_MODES: ReadonlySet<string> = new Set<TotalMode>([
  'exact',
  'bounded',
  'none',
]);

const WOW_QUERY_PARAMETERS: ToolSchemaObject = {
  type: 'object',
  additionalProperties: false,
  required: ['target', 'mode'],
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
    mode: {
      type: 'string',
      enum: [
        'single',
        'list',
        'paged',
        'count',
        'cursor',
        'state',
        'own_state',
        'trace',
        'events',
      ],
      description:
        'Query operation: single/list/paged/count/cursor/events run model queries; state/own_state/trace read aggregate state and commit history.',
    },
    aggregateId: {
      type: 'string',
      description:
        'Target aggregate ID required for mode="state" or mode="trace".',
    },
    includeState: {
      type: 'boolean',
      description:
        'For mode="trace": whether to embed each commit\'s full state snapshot (defaults to false for concise commit timelines; set true when per-commit state snapshots are needed).',
    },
    stateOptions: {
      type: 'object',
      additionalProperties: false,
      properties: {
        version: { type: 'integer', minimum: 1 },
        at: { type: 'string' },
        minVersion: { type: 'integer', minimum: 1 },
        fromVersion: { type: 'integer', minimum: 1 },
        toVersion: { type: 'integer', minimum: 1 },
        limit: { type: 'integer', minimum: 1, maximum: 100 },
        includeState: {
          type: 'boolean',
          description:
            'Alias of top-level includeState for mode="trace" (defaults to false).',
        },
      },
      description: 'Optional state read or trace bounds.',
    },
    filter: {
      type: 'object',
      description:
        'Optional Wow V10 FilterExpression with lowercase kebab-case "op", e.g. { "op": "and", "operands": [{ "op": "eq", "field": "state.status", "value": "PAID" }, { "op": "in", "field": "state.region", "values": ["CN", "US"] }, { "op": "between", "field": "state.amount", "lowerBound": 100, "upperBound": 500 }] } (uses "operands", not "children"; "in"/"not-in" use "values" array; "between" uses "lowerBound" and "upperBound", not "value"; "before-today" requires "time": "00:00", or use "before-now").',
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
    projection: {
      type: 'object',
      additionalProperties: false,
      properties: {
        include: { type: 'array', maxItems: 50, items: { type: 'string' } },
        exclude: { type: 'array', maxItems: 50, items: { type: 'string' } },
      },
    },
    pagination: {
      type: 'object',
      additionalProperties: false,
      properties: {
        index: { type: 'integer', minimum: 1 },
        size: { type: 'integer', minimum: 1, maximum: 100 },
        cursor: { type: ['string', 'null'] },
        totalMode: { type: 'string', enum: ['exact', 'bounded', 'none'] },
      },
    },
    deletion: {
      type: 'string',
      enum: ['active', 'deleted', 'all'],
      description:
        'Optional V10 lowercase DeletionState automatically folded into filter.deletion(...).',
    },
  },
};

const VALID_STATE_OPTION_KEYS: ReadonlySet<string> = new Set([
  'version',
  'at',
  'minVersion',
  'fromVersion',
  'toVersion',
  'limit',
  'includeState',
]);

const VALID_PAGINATION_KEYS: ReadonlySet<string> = new Set([
  'index',
  'size',
  'cursor',
  'totalMode',
]);

const STATE_OPTIONS_HINT =
  'stateOptions keys: version, at, minVersion, fromVersion, toVersion, limit (integers >= 1), includeState (boolean).';
const PAGINATION_HINT =
  'pagination keys: index (1-based >= 1), size (>= 1), cursor (string|null), totalMode ("exact"|"bounded"|"none").';

function isPositiveInt(value: unknown): value is number {
  return typeof value === 'number' && Number.isInteger(value) && value >= 1;
}

function validateStateOptionsInput(
  raw: unknown,
):
  | { readonly ok: true; readonly options: ToolJsonObject | undefined }
  | { readonly ok: false; readonly message: string; readonly hint: string } {
  if (raw === undefined) return { ok: true, options: undefined };
  if (!isPlainObject(raw)) {
    return {
      ok: false,
      message: '"stateOptions" must be a JSON object.',
      hint: STATE_OPTIONS_HINT,
    };
  }
  const unknown = Object.keys(raw).filter(k => !VALID_STATE_OPTION_KEYS.has(k));
  if (unknown.length > 0) {
    return {
      ok: false,
      message: `Unsupported stateOptions property "${unknown.join('", "')}".`,
      hint: STATE_OPTIONS_HINT,
    };
  }
  for (const key of [
    'version',
    'minVersion',
    'fromVersion',
    'toVersion',
    'limit',
  ] as const) {
    if (raw[key] !== undefined && !isPositiveInt(raw[key])) {
      return {
        ok: false,
        message: `stateOptions.${key} must be an integer >= 1.`,
        hint: STATE_OPTIONS_HINT,
      };
    }
  }
  if (
    raw.at !== undefined &&
    (typeof raw.at !== 'string' || raw.at.trim() === '')
  ) {
    return {
      ok: false,
      message: 'stateOptions.at must be a non-empty ISO-8601 instant string.',
      hint: STATE_OPTIONS_HINT,
    };
  }
  if (raw.includeState !== undefined && typeof raw.includeState !== 'boolean') {
    return {
      ok: false,
      message: 'stateOptions.includeState must be a boolean.',
      hint: STATE_OPTIONS_HINT,
    };
  }
  if (
    typeof raw.fromVersion === 'number' &&
    typeof raw.toVersion === 'number' &&
    raw.fromVersion > raw.toVersion
  ) {
    return {
      ok: false,
      message: `stateOptions.fromVersion (${raw.fromVersion}) must not exceed toVersion (${raw.toVersion}).`,
      hint: STATE_OPTIONS_HINT,
    };
  }
  return { ok: true, options: raw };
}

function validatePaginationInput(
  raw: unknown,
):
  | { readonly ok: true; readonly pagination: ToolJsonObject | undefined }
  | { readonly ok: false; readonly message: string; readonly hint: string } {
  if (raw === undefined) return { ok: true, pagination: undefined };
  if (!isPlainObject(raw)) {
    return {
      ok: false,
      message: '"pagination" must be a JSON object.',
      hint: PAGINATION_HINT,
    };
  }
  const unknown = Object.keys(raw).filter(k => !VALID_PAGINATION_KEYS.has(k));
  if (unknown.length > 0) {
    return {
      ok: false,
      message: `Unsupported pagination property "${unknown.join('", "')}".`,
      hint: PAGINATION_HINT,
    };
  }
  if (raw.index !== undefined && !isPositiveInt(raw.index)) {
    return {
      ok: false,
      message: `Invalid pagination.index "${String(raw.index)}". Page index is 1-based and must be an integer >= 1.`,
      hint: PAGINATION_HINT,
    };
  }
  if (raw.size !== undefined && !isPositiveInt(raw.size)) {
    return {
      ok: false,
      message: `Invalid pagination.size "${String(raw.size)}". Expected a positive integer >= 1.`,
      hint: PAGINATION_HINT,
    };
  }
  if (
    raw.totalMode !== undefined &&
    (typeof raw.totalMode !== 'string' || !VALID_TOTAL_MODES.has(raw.totalMode))
  ) {
    return {
      ok: false,
      message: `Invalid pagination.totalMode "${String(raw.totalMode)}". Expected "exact", "bounded", or "none".`,
      hint: PAGINATION_HINT,
    };
  }
  if (
    raw.cursor !== undefined &&
    raw.cursor !== null &&
    typeof raw.cursor !== 'string'
  ) {
    return {
      ok: false,
      message: '"pagination.cursor" must be a string or null.',
      hint: PAGINATION_HINT,
    };
  }
  return { ok: true, pagination: raw };
}

function clampSize(
  requested: unknown,
  defaultSize: number,
  maxSize: number,
  descriptorCap: number | null,
): number {
  const effectiveMax =
    descriptorCap === null ? maxSize : Math.min(maxSize, descriptorCap);
  const raw =
    typeof requested === 'number' && Number.isFinite(requested)
      ? Math.trunc(requested)
      : defaultSize;
  return Math.max(1, Math.min(effectiveMax, raw));
}

function buildStateReadOptions(
  raw: ToolJsonObject | undefined,
  signal: AbortSignal,
):
  | {
      readonly ok: true;
      readonly options: StateReadOptions & { readonly ifNoneMatch?: undefined };
    }
  | { readonly ok: false; readonly message: string } {
  if (raw === undefined) return { ok: true, options: { signal } };
  const hasVersion = typeof raw.version === 'number';
  const hasAt = typeof raw.at === 'string';
  const hasMinVersion = typeof raw.minVersion === 'number';
  const selectors = Number(hasVersion) + Number(hasAt) + Number(hasMinVersion);
  if (selectors > 1) {
    return {
      ok: false,
      message:
        'stateOptions accepts at most one of "version", "at", or "minVersion".',
    };
  }
  if (hasVersion) {
    return { ok: true, options: { signal, version: raw.version as number } };
  }
  if (hasAt) {
    return { ok: true, options: { signal, at: raw.at as string } };
  }
  if (hasMinVersion) {
    return {
      ok: true,
      options: { signal, minVersion: raw.minVersion as number },
    };
  }
  return { ok: true, options: { signal } };
}

function fitSinglePayload(
  base: {
    readonly service: string;
    readonly target: {
      readonly kind: 'snapshot' | 'events' | 'dataset';
      readonly context: string;
      readonly name: string;
    };
    readonly mode: WowQueryMode;
  },
  data: ToolJsonValue,
  maxBytes: number,
  redacted = false,
): ToolJsonObject {
  const fullWarnings = buildQueryWarnings({
    outputTruncated: false,
    redacted,
  });
  const envelope: ToolJsonObject = {
    ok: true,
    ...base,
    data,
    ...(fullWarnings.length > 0 ? { warnings: fullWarnings } : {}),
    outputTruncated: false,
  };
  if (jsonByteLength(envelope) <= maxBytes) {
    return envelope;
  }
  const truncatedWarnings = buildQueryWarnings({
    outputTruncated: true,
    redacted,
  });
  return {
    ok: true,
    ...base,
    data: truncateTextToBudget(
      JSON.stringify(data),
      Math.max(256, maxBytes - 512),
    ),
    warnings: truncatedWarnings,
    outputTruncated: true,
  };
}

async function loadConfidentialPaths(
  registry: ServiceRegistry,
  serviceName: string,
  model: ListedModel,
  signal: AbortSignal,
): Promise<ReadonlySet<string> | undefined> {
  const cached = registry.peekDescriptor(
    serviceName,
    model.kind,
    model.context,
    model.name,
  );
  if (cached !== undefined) {
    return confidentialPathsOf(cached);
  }
  try {
    const descriptor = await registry.describe(serviceName, model, signal);
    return confidentialPathsOf(descriptor);
  } catch (error) {
    if (signal.aborted) throw error;
    return undefined;
  }
}

function buildTraceConfidentialPaths(
  snapshotPaths: ReadonlySet<string> | undefined,
  eventPaths: ReadonlySet<string> | undefined,
): ReadonlySet<string> | undefined {
  if (
    (snapshotPaths === undefined || snapshotPaths.size === 0) &&
    (eventPaths === undefined || eventPaths.size === 0)
  ) {
    return undefined;
  }
  const combined = new Set<string>();
  for (const path of snapshotPaths ?? []) {
    combined.add(path);
    const relative = path.startsWith('state.')
      ? path.slice('state.'.length)
      : path;
    combined.add(`events.body.${relative}`);
    combined.add(`body.body.${relative}`);
  }
  for (const path of eventPaths ?? []) {
    combined.add(path);
    if (path.startsWith('events.body.')) {
      combined.add(`body.body.${path.slice('events.body.'.length)}`);
    } else if (path.startsWith('body.body.')) {
      combined.add(`events.body.${path.slice('body.body.'.length)}`);
    } else {
      combined.add(`events.body.${path}`);
      combined.add(`body.body.${path}`);
    }
  }
  return combined;
}

function stripCommitState(commit: ToolJsonValue): ToolJsonValue {
  if (!isPlainObject(commit)) return commit;
  const rest: Record<string, ToolJsonValue> = {};
  for (const [key, entry] of Object.entries(commit)) {
    if (key !== 'state') {
      setOwnKey(rest, key, entry);
    }
  }
  return rest;
}

/**
 * Builds the read-only `wow_query` tool over snapshot, event stream, dataset,
 * and aggregate state clients.
 */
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
          const type = { context: model.context, name: model.name };
          const confidential = await loadConfidentialPaths(
            registry,
            serviceName,
            model,
            ctx.signal,
          );

          if (queryMode === 'own_state') {
            const readOpts = buildStateReadOptions(stateOptsRaw, ctx.signal);
            if (!readOpts.ok) {
              return toToolJsonValue(
                toolError('validation_failed', readOpts.message, {
                  hints: [
                    'Specify at most one selector in stateOptions: version, at, or minVersion.',
                  ],
                }),
              );
            }
            const client = new OwnStateClient(type, clientOpts);
            const snapshot = await client.findOwn(readOpts.options);
            const redacted =
              snapshot === undefined
                ? null
                : redactToolValue(toToolJsonValue(snapshot), confidential);
            return withUncheckedWarning(
              fitSinglePayload(
                { service: serviceName, target, mode: queryMode },
                redacted,
                maxBytes,
                containsRedactedMarker(redacted, REDACTED_VALUE),
              ),
              model,
            );
          }

          const aggregateId = args.aggregateId;
          if (
            typeof aggregateId !== 'string' ||
            aggregateId.trim() === '' ||
            aggregateId === '.' ||
            aggregateId === '..'
          ) {
            return toToolJsonValue(
              toolError(
                'invalid_arguments',
                `mode="${queryMode}" requires a valid non-empty "aggregateId" (cannot be "." or "..").`,
                {
                  hints: [
                    'Provide aggregateId (discover existing IDs first with wow_query(mode: "list" or "paged")).',
                  ],
                },
              ),
            );
          }
          const client = new StateClient(type, clientOpts);

          if (queryMode === 'state') {
            const readOpts = buildStateReadOptions(stateOptsRaw, ctx.signal);
            if (!readOpts.ok) {
              return toToolJsonValue(
                toolError('validation_failed', readOpts.message, {
                  hints: [
                    'Specify at most one selector in stateOptions: version, at, or minVersion.',
                  ],
                }),
              );
            }
            const snapshot = await client.find(aggregateId, readOpts.options);
            const redacted =
              snapshot === undefined
                ? null
                : redactToolValue(toToolJsonValue(snapshot), confidential);
            return withUncheckedWarning(
              fitSinglePayload(
                { service: serviceName, target, mode: queryMode },
                redacted,
                maxBytes,
                containsRedactedMarker(redacted, REDACTED_VALUE),
              ),
              model,
            );
          }

          const eventConfidential = await loadConfidentialPaths(
            registry,
            serviceName,
            { ...model, kind: 'events' },
            ctx.signal,
          );
          const traceConfidential = buildTraceConfidentialPaths(
            confidential,
            eventConfidential,
          );
          const includeState =
            typeof args.includeState === 'boolean'
              ? args.includeState
              : typeof stateOptsRaw?.includeState === 'boolean'
                ? stateOptsRaw.includeState
                : false;
          const traceLimit = clampSize(
            stateOptsRaw?.limit,
            Math.min(defaultSize, maxTraceCommits),
            maxTraceCommits,
            null,
          );
          const trace = await client.trace(aggregateId, {
            signal: ctx.signal,
            ...(typeof stateOptsRaw?.fromVersion === 'number'
              ? { from: stateOptsRaw.fromVersion }
              : {}),
            ...(typeof stateOptsRaw?.toVersion === 'number'
              ? { to: stateOptsRaw.toVersion }
              : {}),
            limit: traceLimit,
          });
          const commits = trace.commits.map(c => {
            const raw = toToolJsonValue(c);
            const shaped = includeState ? raw : stripCommitState(raw);
            return redactToolValue(shaped, traceConfidential);
          });
          const { payload } = truncateListToBudget(
            commits,
            (sliced, outputTruncated) => {
              const warnings = buildQueryWarnings({
                outputTruncated,
                traceOmittedState: !includeState && commits.length > 0,
                redacted: containsRedactedMarker(sliced, REDACTED_VALUE),
              });
              return {
                ok: true,
                service: serviceName,
                target,
                mode: queryMode,
                data: {
                  ref: toToolJsonValue(trace.ref),
                  next: trace.next,
                  includeState,
                  commitCount: commits.length,
                  commits: sliced,
                },
                ...(warnings.length > 0 ? { warnings } : {}),
                outputTruncated,
              };
            },
            maxBytes,
          );
          return withUncheckedWarning(payload, model);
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
            const feedback = buildFilterValidationFeedback(
              args.filter,
              descriptor,
              lookup,
            );
            return toToolJsonValue(
              toolError('validation_failed', filterIssues.join(' '), {
                details: {
                  issues: filterIssues,
                  ...(feedback.allowedOperators
                    ? { allowedOperators: feedback.allowedOperators }
                    : {}),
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
        const sortParsed = validateSortList(
          args.sort,
          descriptor,
          lookup,
          isCursor,
        );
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
          const nonProjectable = projParsed.nonProjectableFields;
          let hint: string;
          if (nonProjectable && nonProjectable.length > 0) {
            const allProjectable = descriptor.fields
              .filter(
                f =>
                  f.sensitivity?.level !== SensitivityLevel.CONFIDENTIAL &&
                  f.project,
              )
              .map(f => f.path);
            const projectableSet = new Set(allProjectable);
            const ancestors: string[] = [];
            for (const field of nonProjectable) {
              const parts = field.split('.');
              for (let len = parts.length - 1; len >= 1; len -= 1) {
                const parent = parts.slice(0, len).join('.');
                if (projectableSet.has(parent) && !ancestors.includes(parent)) {
                  ancestors.push(parent);
                }
              }
            }
            const suggested = [
              ...ancestors,
              ...suggestClosestNames(
                nonProjectable[0],
                allProjectable,
                6,
              ).filter(name => !ancestors.includes(name)),
            ].slice(0, 6);
            const fieldList = formatBoundedList(nonProjectable);
            const suggestionSuffix =
              suggested.length > 0
                ? ` Projectable parent/sibling fields: ${suggested.join(', ')}.`
                : '';
            hint = `Field(s) ${fieldList} do not support projection; omit "projection" or select projectable parent/sibling fields instead.${suggestionSuffix}`;
          } else {
            hint =
              projectable.length > 0
                ? `Pass projection as { include?: string[], exclude?: string[] } with non-confidential projectable fields: ${projectable.join(', ')}.`
                : 'Omit projection or inspect projectable fields via catalog_discover(action: "model_descriptor").';
          }
          return toToolJsonValue(
            toolError('validation_failed', projParsed.issues.join(' '), {
              details: {
                issues: [...projParsed.issues],
                ...(nonProjectable && nonProjectable.length > 0
                  ? { nonProjectableFields: [...nonProjectable] }
                  : {}),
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
        const requestOptions = { signal: ctx.signal };

        if (queryMode === 'count') {
          const countRes = await client.count(
            {
              filter: effectiveFilter ?? filterBuilders.matchAll(),
              ...(typeof paginationRaw?.size === 'number' &&
              Number.isFinite(paginationRaw.size)
                ? { limit: Math.max(1, Math.trunc(paginationRaw.size)) }
                : {}),
            },
            requestOptions,
          );
          return withUncheckedWarning(
            {
              ok: true,
              service: serviceName,
              target,
              mode: queryMode,
              data: toToolJsonValue(countRes),
              outputTruncated: false,
            },
            model,
          );
        }

        if (queryMode === 'single') {
          const record = await client.single(
            singleQuery({
              filter: effectiveFilter,
              sort: sortParsed.sort ? [...sortParsed.sort] : undefined,
              projection: projParsed.projection,
            }),
            requestOptions,
          );
          const redacted =
            record === undefined
              ? null
              : redactToolValue(toToolJsonValue(record), confidential);
          return withUncheckedWarning(
            fitSinglePayload(
              { service: serviceName, target, mode: queryMode },
              redacted,
              maxBytes,
              containsRedactedMarker(redacted, REDACTED_VALUE),
            ),
            model,
          );
        }

        if (queryMode === 'paged') {
          if (
            descriptor.record.paging.length > 0 &&
            !descriptor.record.paging.includes('paged')
          ) {
            return toToolJsonValue(
              toolError(
                'unsupported',
                `Model "${target.context}.${target.name}" does not support paged queries. Supported paging modes: ${descriptor.record.paging.join(', ')}.`,
                {
                  hints: [
                    `Switch mode to one of: ${descriptor.record.paging.join(', ')} (or use mode: "list" / "single" / "count").`,
                  ],
                },
              ),
            );
          }
          const size = clampSize(
            paginationRaw?.size,
            defaultSize,
            maxSize,
            descriptor.limits.maxPageSize,
          );
          const index =
            typeof paginationRaw?.index === 'number' &&
            Number.isFinite(paginationRaw.index)
              ? Math.max(1, Math.trunc(paginationRaw.index))
              : 1;
          const total =
            typeof paginationRaw?.totalMode === 'string' &&
            VALID_TOTAL_MODES.has(paginationRaw.totalMode)
              ? (paginationRaw.totalMode as TotalMode)
              : undefined;
          const page = await client.paged(
            pagedQuery({
              filter: effectiveFilter,
              sort: sortParsed.sort ? [...sortParsed.sort] : undefined,
              projection: projParsed.projection,
              pagination: { index, size },
              total,
            }),
            requestOptions,
          );
          const rows = page.list.map(row =>
            redactToolValue(toToolJsonValue(row), confidential),
          );
          const { payload } = truncateListToBudget(
            rows,
            (sliced, outputTruncated) => {
              const warnings = buildQueryWarnings({
                outputTruncated,
                exact: page.exact,
                redacted: containsRedactedMarker(sliced, REDACTED_VALUE),
              });
              return {
                ok: true,
                service: serviceName,
                target,
                mode: queryMode,
                data: {
                  index,
                  size,
                  total: page.total,
                  exact: page.exact,
                  returnedCount: sliced.length,
                  list: sliced,
                },
                ...(warnings.length > 0 ? { warnings } : {}),
                outputTruncated,
              };
            },
            maxBytes,
          );
          return withUncheckedWarning(payload, model);
        }

        if (queryMode === 'cursor') {
          if (
            descriptor.record.paging.length > 0 &&
            !descriptor.record.paging.includes('cursor')
          ) {
            return toToolJsonValue(
              toolError(
                'unsupported',
                `Model "${target.context}.${target.name}" does not support cursor queries. Supported paging modes: ${descriptor.record.paging.join(', ')}.`,
                {
                  hints: [
                    `Switch mode to one of: ${descriptor.record.paging.join(', ')} (or use mode: "list" / "single" / "count").`,
                  ],
                },
              ),
            );
          }
          const size = clampSize(
            paginationRaw?.size,
            defaultSize,
            maxSize,
            descriptor.limits.maxPageSize,
          );
          const cursor =
            typeof paginationRaw?.cursor === 'string'
              ? paginationRaw.cursor
              : undefined;
          const page = await client.cursor(
            cursorQuery({
              filter: effectiveFilter,
              sort: sortParsed.sort ? [...sortParsed.sort] : undefined,
              projection: projParsed.projection,
              size,
              cursor,
            }),
            requestOptions,
          );
          const rows = page.list.map(row =>
            redactToolValue(toToolJsonValue(row), confidential),
          );
          const { payload } = truncateListToBudget(
            rows,
            (sliced, outputTruncated) => {
              const warnings = buildQueryWarnings({
                outputTruncated,
                redacted: containsRedactedMarker(sliced, REDACTED_VALUE),
              });
              return {
                ok: true,
                service: serviceName,
                target,
                mode: queryMode,
                data: {
                  size,
                  nextCursor: page.nextCursor,
                  returnedCount: sliced.length,
                  list: sliced,
                },
                ...(warnings.length > 0 ? { warnings } : {}),
                outputTruncated,
              };
            },
            maxBytes,
          );
          return withUncheckedWarning(payload, model);
        }

        // mode === 'list' or mode === 'events'
        const limit = clampSize(
          paginationRaw?.size,
          defaultSize,
          maxSize,
          descriptor.limits.maxListSize,
        );
        const listRes = await client.list(
          listQuery({
            filter: effectiveFilter,
            sort: sortParsed.sort ? [...sortParsed.sort] : undefined,
            projection: projParsed.projection,
            limit,
          }),
          requestOptions,
        );
        const rows = listRes.list.map(row =>
          redactToolValue(toToolJsonValue(row), confidential),
        );
        const { payload } = truncateListToBudget(
          rows,
          (sliced, outputTruncated) => {
            const warnings = buildQueryWarnings({
              outputTruncated,
              limited: listRes.limited,
              limit,
              redacted: containsRedactedMarker(sliced, REDACTED_VALUE),
            });
            return {
              ok: true,
              service: serviceName,
              target: { ...target, kind: effectiveKind },
              mode: queryMode,
              data: {
                limit,
                limited: listRes.limited,
                returnedCount: sliced.length,
                list: sliced,
              },
              ...(warnings.length > 0 ? { warnings } : {}),
              outputTruncated,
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
