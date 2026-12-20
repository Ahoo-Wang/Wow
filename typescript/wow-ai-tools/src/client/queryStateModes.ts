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

import { type ClientOptions, OwnStateClient, StateClient } from '@ahoo-wang/wow-client';
import { jsonByteLength, toToolJsonValue, truncateListToBudget, truncateTextToBudget } from '../core/budget.js';
import type { ToolJsonObject, ToolJsonValue } from '../core/contract.js';
import { setOwnKey } from '../core/ownKeys.js';
import { buildQueryWarnings, containsRedactedMarker } from './errorHints.js';
import { isPlainObject } from './fieldLookup.js';
import { buildStateReadOptions, clampSize } from './querySchema.js';
import { confidentialPathsOf, REDACTED_VALUE, redactToolValue } from './redact.js';
import { type ListedModel, type ServiceRegistry, toolError, withUncheckedWarning } from './serviceRegistry.js';
import type { WowModelTarget, WowQueryMode } from './types.js';

export function fitSinglePayload(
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

export async function loadConfidentialPaths(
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

export function buildTraceConfidentialPaths(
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

export function stripCommitState(commit: ToolJsonValue): ToolJsonValue {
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

/** Executes direct aggregate-state query modes (`own_state`, `state`, `trace`). */
export async function executeDirectStateMode(params: {
  readonly registry: ServiceRegistry;
  readonly serviceName: string;
  readonly model: ListedModel;
  readonly target: WowModelTarget;
  readonly queryMode: WowQueryMode;
  readonly args: ToolJsonObject;
  readonly stateOptsRaw: ToolJsonObject | undefined;
  readonly clientOpts: ClientOptions;
  readonly signal: AbortSignal;
  readonly maxBytes: number;
  readonly defaultSize: number;
  readonly maxTraceCommits: number;
}): Promise<ToolJsonValue> {
  const {
    registry,
    serviceName,
    model,
    target,
    queryMode,
    args,
    stateOptsRaw,
    clientOpts,
    signal,
    maxBytes,
    defaultSize,
    maxTraceCommits,
  } = params;
  const ctx = { signal };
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
