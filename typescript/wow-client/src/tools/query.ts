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

import { cursorQuery } from '../dsl/cursorQuery.js';
import {
  filter as filterBuilders,
  type FilterExpression,
} from '../dsl/filter/index.js';
import {
  listQuery,
  pagedQuery,
  singleQuery,
  type TotalMode,
} from '../dsl/queryable.js';
import type {
  ToolJsonObject,
  ToolJsonValue,
  ToolSchemaObject,
  WowTool,
} from '../dsl/toolContract.js';
import {
  OwnStateClient,
  StateClient,
  type StateReadOptions,
} from '../state.js';
import {
  DEFAULT_MAX_OUTPUT_BYTES,
  jsonByteLength,
  toToolJsonValue,
  truncateListToBudget,
  truncateTextToBudget,
} from './budget.js';
import {
  buildFieldLookup,
  foldDeletionFilter,
  isPlainObject,
  parseDeletionState,
  parseModelTarget,
  validateFilterExpression,
  validateProjection,
  validateSortList,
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
  WowQueryLimits,
  WowQueryMode,
} from './types.js';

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
        'Wow V10 FilterExpression using lowercase kebab-case "op" and "field"/"value" or "operands".',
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
): ToolJsonObject {
  const envelope: ToolJsonObject = {
    ok: true,
    ...base,
    data,
    outputTruncated: false,
  };
  if (jsonByteLength(envelope) <= maxBytes) {
    return envelope;
  }
  return {
    ok: true,
    ...base,
    data: truncateTextToBudget(
      JSON.stringify(data),
      Math.max(256, maxBytes - 512),
    ),
    outputTruncated: true,
  };
}

async function loadConfidentialPaths(
  registry: ServiceRegistry,
  serviceName: string,
  kind: 'snapshot' | 'events',
  context: string,
  name: string,
  signal: AbortSignal,
): Promise<ReadonlySet<string> | undefined> {
  const cached = registry.peekDescriptor(serviceName, kind, context, name);
  if (cached !== undefined) {
    return confidentialPathsOf(cached);
  }
  try {
    const descriptor = await registry.getDescriptor(
      serviceName,
      kind,
      context,
      name,
      signal,
    );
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
      rest[key] = entry;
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
    parameters: WOW_QUERY_PARAMETERS,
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

      const mode = args.mode;
      if (typeof mode !== 'string' || !VALID_MODES.has(mode)) {
        return toToolJsonValue(
          toolError(
            'invalid_arguments',
            `Invalid mode "${String(mode)}". Expected one of: ${[...VALID_MODES].join(', ')}.`,
          ),
        );
      }
      const queryMode = mode as WowQueryMode;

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
      const clientOpts = registry.clientOptionsOf(serviceResolved.endpoint);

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
              ),
            );
          }
          const stateOptsRaw = isPlainObject(args.stateOptions)
            ? args.stateOptions
            : undefined;
          const confidential = await loadConfidentialPaths(
            registry,
            serviceName,
            'snapshot',
            target.context,
            target.name,
            ctx.signal,
          );

          if (queryMode === 'own_state') {
            const readOpts = buildStateReadOptions(stateOptsRaw, ctx.signal);
            if (!readOpts.ok) {
              return toToolJsonValue(
                toolError('validation_failed', readOpts.message),
              );
            }
            const client = new OwnStateClient(
              { context: target.context, name: target.name },
              clientOpts,
            );
            const snapshot = await client.findOwn(readOpts.options);
            const redacted =
              snapshot === undefined
                ? null
                : redactToolValue(toToolJsonValue(snapshot), confidential);
            return fitSinglePayload(
              { service: serviceName, target, mode: queryMode },
              redacted,
              maxBytes,
            );
          }

          const aggregateId = args.aggregateId;
          if (typeof aggregateId !== 'string' || aggregateId.trim() === '') {
            return toToolJsonValue(
              toolError(
                'invalid_arguments',
                `mode="${queryMode}" requires a non-empty "aggregateId".`,
              ),
            );
          }
          const client = new StateClient(
            { context: target.context, name: target.name },
            clientOpts,
          );

          if (queryMode === 'state') {
            const readOpts = buildStateReadOptions(stateOptsRaw, ctx.signal);
            if (!readOpts.ok) {
              return toToolJsonValue(
                toolError('validation_failed', readOpts.message),
              );
            }
            const snapshot = await client.find(aggregateId, readOpts.options);
            const redacted =
              snapshot === undefined
                ? null
                : redactToolValue(toToolJsonValue(snapshot), confidential);
            return fitSinglePayload(
              { service: serviceName, target, mode: queryMode },
              redacted,
              maxBytes,
            );
          }

          const eventConfidential = await loadConfidentialPaths(
            registry,
            serviceName,
            'events',
            target.context,
            target.name,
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
            (sliced, outputTruncated) => ({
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
              outputTruncated,
            }),
            maxBytes,
          );
          return payload;
        }

        // Model query modes: single, list, paged, count, cursor, events.
        const effectiveKind = queryMode === 'events' ? 'events' : target.kind;
        if (queryMode === 'events' && target.kind === 'dataset') {
          return toToolJsonValue(
            toolError(
              'validation_failed',
              'mode="events" is only supported for aggregate event streams, not datasets.',
            ),
          );
        }

        const descriptor = await registry.getDescriptor(
          serviceName,
          effectiveKind,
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

        const isCursor = queryMode === 'cursor';
        const sortParsed = validateSortList(
          args.sort,
          descriptor,
          lookup,
          isCursor,
        );
        if (!sortParsed.ok) {
          return toToolJsonValue(
            toolError('validation_failed', sortParsed.issues.join(' '), {
              details: { issues: [...sortParsed.issues] },
            }),
          );
        }

        const projParsed = validateProjection(args.projection, lookup);
        if (!projParsed.ok) {
          return toToolJsonValue(
            toolError('validation_failed', projParsed.issues.join(' '), {
              details: { issues: [...projParsed.issues] },
            }),
          );
        }

        const paginationRaw = isPlainObject(args.pagination)
          ? args.pagination
          : undefined;
        const client = registry
          .queryClientOf(
            serviceName,
            effectiveKind,
            target.context,
            target.name,
          )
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
          return {
            ok: true,
            service: serviceName,
            target,
            mode: queryMode,
            data: toToolJsonValue(countRes),
            outputTruncated: false,
          };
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
          return fitSinglePayload(
            { service: serviceName, target, mode: queryMode },
            redacted,
            maxBytes,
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
            (sliced, outputTruncated) => ({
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
              outputTruncated,
            }),
            maxBytes,
          );
          return payload;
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
            (sliced, outputTruncated) => ({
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
              outputTruncated,
            }),
            maxBytes,
          );
          return payload;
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
          (sliced, outputTruncated) => ({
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
