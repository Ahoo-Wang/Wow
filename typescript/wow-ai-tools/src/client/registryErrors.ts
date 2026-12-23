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
  type AggregateManifest,
  type CommandManifest,
  CommandResultStatus,
  type ContextManifest,
  type DatasetEntry,
  FrameworkErrorCodes,
  httpStatusOf,
  isCommandFailedError,
  isCommandRejectedError,
  isNotFoundProblem,
  isWowProblemError,
  problemOf,
  type RefusedResult,
  requestIdOf,
  type ServiceRouteManifest,
  Stage,
  violationsMessage,
} from '@ahoo-wang/wow-client';
import type { QueryModelDescriptor } from '@ahoo-wang/wow-client/dsl';
import { toToolJsonValue } from '../core/budget.js';
import type {
  ToolJsonObject,
  ToolJsonValue,
  WowCatalogModelKind,
  WowToolErrorCode,
} from '../core/contract.js';
import { editDistance } from '../core/textUtils.js';
import { findForbiddenOverrideKeys } from './redact.js';
import type { WowCatalogDegradedItem, WowToolErrorOutput } from './types.js';

/** Deterministic command safety classification derived from the Manifest. */
export type CommandSafetyClass = 'create' | 'mutate' | 'destructive' | 'system';

/** Resolved command entry from a full Manifest. */
export interface ResolvedManifestCommand {
  readonly service: string;
  readonly context: ContextManifest;
  readonly aggregate?: AggregateManifest;
  readonly command: CommandManifest;
  readonly fullName: string;
  readonly safetyClass: CommandSafetyClass;
  readonly destructive: boolean;
}

/** Result of looking up a command in a Manifest. */
export type FindCommandResult =
  | { readonly status: 'found'; readonly match: ResolvedManifestCommand }
  | { readonly status: 'not_found' }
  | {
      readonly status: 'ambiguous';
      readonly candidates: readonly string[];
      readonly matches: readonly ResolvedManifestCommand[];
    };

/** Resolved custom service route entry from a full Manifest. */
export interface ResolvedManifestRoute {
  readonly service: string;
  readonly context: ContextManifest;
  readonly route: ServiceRouteManifest;
  readonly key: string;
}

/**
 * A query model as the service lists it: its context and name as its
 * Manifest or dataset list spells them and, for a dataset, its entry there.
 * Only a model the service lists, or one named while nothing can be checked
 * (no Manifest injected and its fetch turned off), becomes one.
 */
export interface ListedModel {
  readonly kind: WowCatalogModelKind;
  readonly context: string;
  readonly name: string;
  /** The dataset's entry in the service's dataset list. */
  readonly entry?: DatasetEntry;
  /** Why the names were not held to a list: its read failed. */
  readonly unchecked?: UncheckedLookup;
}

/** A Manifest or dataset list read that failed, so a model's names went unchecked. */
export interface UncheckedLookup {
  readonly source: 'manifest' | 'dataset list';
  /** The failed read's tool error code. */
  readonly code: string;
  /** Its HTTP status, when it has one. */
  readonly status?: number;
}

/**
 * The statuses of a Manifest or dataset list read that say the list endpoint
 * is absent or unimplemented, which a later read would answer alike. Auth
 * refusals (`401`/`403`) are not cached as lasting because tokens refresh and
 * callers change.
 */
export const LASTING_LOOKUP_REFUSALS: ReadonlySet<number> = new Set([404, 501]);

/** `answer` with the warning of a model whose names went unchecked, if they did. */
export function withUncheckedWarning(
  answer: ToolJsonObject,
  model: Pick<ListedModel, 'unchecked'>,
): ToolJsonObject {
  if (model.unchecked === undefined) return answer;
  const warnings = Array.isArray(answer.warnings) ? answer.warnings : [];
  return {
    ...answer,
    warnings: [...warnings, uncheckedWarning(model.unchecked)],
  };
}

/** The warning a read whose model's names went unchecked carries. */
function uncheckedWarning(unchecked: UncheckedLookup): string {
  const answer =
    unchecked.status === undefined
      ? unchecked.code
      : `${unchecked.code} (HTTP ${unchecked.status})`;
  return `The model's names were not checked against the service's ${unchecked.source}: reading it failed with ${answer}. They were sent as given, and the service decided.`;
}

export interface DescriptorCacheEntry {
  readonly version?: string;
  readonly descriptor: QueryModelDescriptor;
}

/** A whole dataset list; one that misses a service is not kept. */
export interface DatasetListCacheEntry {
  readonly version?: string;
  readonly datasets: readonly DatasetEntry[];
}

/** Builds a structured {@link WowToolErrorOutput} object. */
export function toolError(
  code: WowToolErrorCode,
  message: string,
  extra?: Partial<Omit<WowToolErrorOutput, 'ok' | 'code' | 'message'>>,
): WowToolErrorOutput {
  return {
    ok: false,
    code,
    message,
    ...(extra?.details === undefined ? {} : { details: extra.details }),
    ...(extra?.hints === undefined ? {} : { hints: extra.hints }),
    ...(extra?.requestId === undefined ? {} : { requestId: extra.requestId }),
    ...(extra?.retry === undefined ? {} : { retry: extra.retry }),
    ...(extra?.retryAfterMs === undefined
      ? {}
      : { retryAfterMs: extra.retryAfterMs }),
  };
}

/**
 * Checks raw tool arguments for forbidden override keys and returns a
 * structured error when any are present.
 */
export function rejectForbiddenArgs(
  args: Record<string, unknown>,
): WowToolErrorOutput | undefined {
  const forbidden = findForbiddenOverrideKeys(args);
  if (forbidden.length === 0) return undefined;
  return toolError(
    'forbidden_argument',
    `Forbidden override parameter(s): ${forbidden.join(', ')}. Caller headers, tenant, scope, and space cannot be overridden by tool arguments.`,
    {
      details: { forbiddenKeys: forbidden },
      hints: [
        'Remove forbidden override keys (headers, targetTenant, targetScope, space); caller identity and routing scope are injected by the host.',
      ],
    },
  );
}

function errorCodeForHttpStatus(
  error: unknown,
  status: number | undefined,
): WowToolErrorCode {
  if (isNotFoundProblem(error)) return 'not_found';
  if (status === 403) return 'forbidden';
  if (status === 409) return 'conflict';
  if (status === 400) return 'validation_failed';
  return 'failed';
}

export class LocalModelNotFoundError extends Error {
  readonly status = 404;
  readonly hints?: readonly string[];
  readonly details?: ToolJsonValue;

  constructor(
    message: string,
    options?: {
      readonly hints?: readonly string[];
      readonly details?: ToolJsonValue;
    },
  ) {
    super(message);
    this.name = 'LocalModelNotFoundError';
    this.hints = options?.hints;
    this.details = options?.details;
  }
}

/** A dataset a service does not list while its listing misses others: it may exist. */
export class UnlistedDatasetError extends Error {
  constructor(service: string, name: string, missing: readonly string[]) {
    super(
      `Dataset "${name}" is not among those service "${service}" lists, but ${missing.map(each => `"${each}"`).join(', ')} gave no listing: it may be one of theirs.`,
    );
  }
}

/**
 * Strips a redundant `${context}.` prefix from a model or dataset name (for
 * example `context: 'crm', name: 'crm.sales_pipeline_funnel'` ->
 * `'sales_pipeline_funnel'`) while keeping unprefixed and cross-context names
 * unchanged.
 */
export function normalizeModelName(context: string, name: string): string {
  const trimmedContext = context.trim();
  const trimmedName = name.trim();
  const prefix = `${trimmedContext}.`;
  if (
    trimmedContext !== '' &&
    trimmedName.startsWith(prefix) &&
    trimmedName.length > prefix.length
  ) {
    return trimmedName.slice(prefix.length);
  }
  return trimmedName;
}

function singularizeToken(value: string): string {
  if (value.length > 4 && value.endsWith('ies')) {
    return `${value.slice(0, -3)}y`;
  }
  if (value.length > 4 && /(?:ses|xes|zes|ches|shes)$/.test(value)) {
    return value.slice(0, -2);
  }
  if (value.length > 3 && value.endsWith('s') && !value.endsWith('ss')) {
    return value.slice(0, -1);
  }
  return value;
}

function canonicalToken(value: string): string {
  return singularizeToken(value.toLowerCase().replace(/[-_\s]+/g, ''));
}

interface ModelCandidate {
  readonly context: string;
  readonly name: string;
}

export function buildMissingModelError(
  serviceName: string,
  kind: WowCatalogModelKind,
  context: string,
  name: string,
  candidates: readonly ModelCandidate[],
): LocalModelNotFoundError {
  const needle = canonicalToken(name);
  const scored: {
    readonly candidate: ModelCandidate;
    readonly score: number;
  }[] = [];
  for (const candidate of candidates) {
    const token = canonicalToken(candidate.name);
    const sameContext = candidate.context === context;
    let score: number | undefined;
    if (token === needle) {
      score = sameContext ? 0 : 1;
    } else if (
      needle.length >= 2 &&
      (token.includes(needle) || needle.includes(token))
    ) {
      score = sameContext ? 2 : 3;
    } else {
      const dist = editDistance(needle, token);
      if (dist <= 3) {
        score = (sameContext ? 2 : 4) + dist;
      }
    }
    if (score !== undefined) {
      scored.push({ candidate, score });
    }
  }
  scored.sort(
    (left, right) =>
      left.score - right.score ||
      left.candidate.context.localeCompare(right.candidate.context) ||
      left.candidate.name.localeCompare(right.candidate.name),
  );
  const top = scored.slice(0, 3).map(entry => entry.candidate);
  const formatSuggestion = (entry: ModelCandidate): string =>
    entry.context === context
      ? `"${entry.name}"`
      : `"${entry.context}.${entry.name}"`;

  const hints: string[] = [];
  let message = `Model "${context}.${name}" (${kind}) was not found in service "${serviceName}".`;
  if (top.length > 0) {
    const suggestionText = top.map(formatSuggestion).join(', ');
    message = `${message} Did you mean ${suggestionText}?`;
    hints.push(`Did you mean ${suggestionText}?`);
  }
  const inContext = candidates.filter(entry => entry.context === context);
  const listed = (inContext.length > 0 ? inContext : candidates).slice(0, 10);
  if (listed.length > 0) {
    const label = kind === 'dataset' ? 'datasets' : 'aggregates';
    const scopeLabel =
      inContext.length > 0
        ? `in context "${context}"`
        : `in service "${serviceName}"`;
    hints.push(
      `Available ${label} ${scopeLabel}: ${listed
        .map(entry =>
          inContext.length > 0 ? entry.name : `${entry.context}.${entry.name}`,
        )
        .join(', ')}.`,
    );
  }
  return new LocalModelNotFoundError(message, {
    ...(hints.length > 0 ? { hints } : {}),
    details: toToolJsonValue({
      availableTargets: listed.map(entry => ({
        kind,
        context: entry.context,
        name: entry.name,
      })),
    }),
  });
}

/**
 * Whether an error represents a degradable gateway/service access denial or
 * missing endpoint (`HTTP 403`, `HTTP 404`, or a Wow not-found problem).
 */
export function isDegradableCatalogError(error: unknown): boolean {
  if (error instanceof LocalModelNotFoundError) return true;
  const status = httpStatusOf(error);
  return status === 403 || status === 404 || isNotFoundProblem(error);
}

/**
 * Builds a structured {@link WowCatalogDegradedItem} from a failed catalog
 * discovery request.
 */
export function buildDegradedItem(
  service: string,
  source: WowCatalogDegradedItem['source'],
  error: unknown,
  target?: string,
): WowCatalogDegradedItem {
  const status =
    error instanceof LocalModelNotFoundError
      ? error.status
      : httpStatusOf(error);
  const formatted = formatClientError(error);
  const reason: WowCatalogDegradedItem['reason'] =
    status === 403
      ? 'forbidden'
      : status === 404 || isNotFoundProblem(error)
        ? 'not_found'
        : 'error';
  return {
    service,
    source,
    reason,
    ...(status === undefined ? {} : { status }),
    ...(target === undefined ? {} : { target }),
    message: formatted.message,
  };
}

/** What `error` holds of the command it answers: its result and its code. */
function answeredBy(error: unknown): {
  readonly result?: RefusedResult;
  readonly code?: string;
} {
  return isWowProblemError(error) ||
    isCommandRejectedError(error) ||
    isCommandFailedError(error)
    ? error
    : {};
}

/**
 * Whether the command may have been carried out for all `error` says: a
 * subscription parked, which held the command back or failed after it
 * committed, or what failed or was rejected lies past the command's own
 * commit, a handler's hop or a command that a saga derived from it, whose
 * `commandId` is not the `correlationId`. A wait that ran out there, or an
 * unknown outcome, is told as such.
 */
export function mayBeCarriedOut(error: unknown): boolean {
  const { result, code } = answeredBy(error);
  if (
    code === FrameworkErrorCodes.WAIT_TIMEOUT ||
    code === FrameworkErrorCodes.COMMAND_UNKNOWN
  )
    return false;
  return (
    code === FrameworkErrorCodes.SUBSCRIPTION_PARKED ||
    (result !== undefined &&
      (result.status === CommandResultStatus.FAILED ||
        result.status === CommandResultStatus.REJECTED) &&
      (result.hop?.stage === Stage.HANDLED ||
        // One of no correlation id says nothing of a saga.
        (result.correlationId ?? result.commandId) !== result.commandId))
  );
}

/**
 * What a command that {@link mayBeCarriedOut} tells: that it failed, never
 * that it was rejected, where, and one hint, which holds over any other the
 * code has (`enrichClientError`). The state is asked for at the version the
 * result names: a parked snapshot answers an older one. Its request id is
 * left to who sent it, a derived command's result naming its own.
 */
function perhapsCarriedOut(error: unknown): WowToolErrorOutput {
  const { result, code } = answeredBy(error);
  const { ref, version, hop } = result ?? {};
  const aggregate = ref && {
    context: ref.type.context,
    name: ref.type.name,
    id: ref.id,
  };
  const look =
    aggregate?.id != null && typeof version === 'number'
      ? `wow_query(target: { kind: "snapshot", context: "${aggregate.context}", name: "${aggregate.name}" }, mode: "state", aggregateId: "${aggregate.id}", stateOptions: { minVersion: ${version} }); without minVersion it may answer an older state.`
      : 'wow_query(mode: "state"); a state that does not show it proves nothing yet.';
  return toolError(
    'failed',
    violationsMessage(error) ??
      result?.error?.message ??
      (error instanceof Error ? error.message : String(error)),
    {
      hints: [
        `The command may have been carried out, or may still run: what failed came after it, or held it back (details.hop, details.aggregate). Do not send it again. Check first with ${look}`,
      ],
      details: toToolJsonValue({
        errorCode: code,
        violations: result?.error?.violations ?? [],
        mayBeCarriedOut: true,
        ...(hop ? { hop } : {}),
        ...(typeof version === 'number' ? { version } : {}),
        ...(aggregate ? { aggregate } : {}),
      }),
    },
  );
}

/**
 * Evaluates an optional host `canAccess` predicate against a catalog/protocol
 * subject, returning `true` when no predicate is configured.
 */

export function formatClientError(
  error: unknown,
  signal?: AbortSignal,
): WowToolErrorOutput {
  if (signal?.aborted) {
    return toolError('aborted', 'The operation was cancelled.');
  }
  if (error instanceof LocalModelNotFoundError) {
    return toolError('not_found', error.message, {
      hints: error.hints,
      details: error.details,
    });
  }
  if (error instanceof UnlistedDatasetError) {
    return toolError('failed', error.message, {
      hints: [
        'Do not say that the dataset does not exist. Try again later, or use one that is listed.',
      ],
    });
  }
  if (mayBeCarriedOut(error)) return perhapsCarriedOut(error);
  if (isCommandRejectedError(error)) {
    const violationText = violationsMessage(error);
    return toolError(
      'rejected',
      violationText ?? error.error.message ?? error.message,
      {
        requestId: error.requestId,
        details: toToolJsonValue({
          errorCode: error.code,
          violations: error.violations,
        }),
      },
    );
  }
  if (isCommandFailedError(error)) {
    const violationText = violationsMessage(error);
    return toolError(
      'failed',
      violationText ?? error.error?.message ?? error.message,
      {
        requestId: error.requestId,
        details: toToolJsonValue({
          errorCode: error.code,
          violations: error.violations,
        }),
      },
    );
  }
  if (isWowProblemError(error)) {
    const status = error.status;
    const code = errorCodeForHttpStatus(error, status);
    const violationText = violationsMessage(error);
    return toolError(
      code,
      violationText ?? error.problem.detail ?? error.message,
      {
        requestId: error.requestId,
        retry: error.retry,
        retryAfterMs: error.retryAfterMs,
        details: toToolJsonValue({
          status,
          problemCode: error.code,
          violations: error.violations,
        }),
      },
    );
  }
  const problem = problemOf(error);
  if (problem !== undefined) {
    const status = httpStatusOf(error) ?? problem.status;
    return toolError(
      errorCodeForHttpStatus(error, status),
      violationsMessage(error) ?? problem.detail ?? problem.title,
      {
        requestId: requestIdOf(error),
        details: toToolJsonValue({
          status,
          problemCode: problem.code,
          violations: problem.violations ?? [],
        }),
      },
    );
  }
  const status = httpStatusOf(error);
  return toolError(
    errorCodeForHttpStatus(error, status),
    error instanceof Error ? error.message : String(error),
    {
      requestId: requestIdOf(error),
      ...(status === undefined ? {} : { details: toToolJsonValue({ status }) }),
    },
  );
}

/** Classifies a Manifest command's safety level and whether it is destructive. */
