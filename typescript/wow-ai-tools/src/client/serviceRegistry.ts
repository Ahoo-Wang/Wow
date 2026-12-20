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

import { LifecycleCommands } from '@ahoo-wang/wow-client';
import { DatasetClient } from '@ahoo-wang/wow-client';
import type { QueryModelDescriptor } from '@ahoo-wang/wow-client/dsl';
import type {
  ToolJsonObject,
  ToolJsonValue,
  WowCatalogModelKind,
  WowToolErrorCode,
} from '../core/contract.js';
import {
  httpStatusOf,
  isNotFoundProblem,
  problemOf,
  violationsMessage,
} from '@ahoo-wang/wow-client';
import type { WowClientOptions } from '@ahoo-wang/wow-client';
import { fetchManifest } from '@ahoo-wang/wow-client';
import type {
  AggregateManifest,
  CommandManifest,
  ContextManifest,
  Manifest,
  ServiceRouteManifest,
} from '@ahoo-wang/wow-client';
import {
  isCommandFailedError,
  isCommandRejectedError,
  isWowProblemError,
  requestIdOf,
} from '@ahoo-wang/wow-client';
import {
  EventQueryClient,
  type QueryModelClient,
  SnapshotQueryClient,
} from '@ahoo-wang/wow-client';
import type { DatasetEntry } from '@ahoo-wang/wow-client';
import { toToolJsonValue } from '../core/budget.js';
import { findForbiddenOverrideKeys } from './redact.js';
import type {
  WowCatalogAccessSubject,
  WowCatalogDegradedItem,
  WowCommandPolicy,
  WowModelTarget,
  WowRoutePolicy,
  WowServiceEndpoint,
  WowToolErrorOutput,
} from './types.js';
import { ownValue, setOwnKey } from '../core/ownKeys.js';

const LIFECYCLE_COMMAND_SET: ReadonlySet<string> = new Set(
  Object.values(LifecycleCommands),
);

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
 * The statuses of a Manifest or dataset list read that say the list is not
 * there or not for this caller, which a later read would answer alike.
 */
const LASTING_LOOKUP_REFUSALS: ReadonlySet<number> = new Set([
  401, 403, 404, 501,
]);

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

interface DescriptorCacheEntry {
  readonly version?: string;
  readonly descriptor: QueryModelDescriptor;
}

interface DatasetListCacheEntry {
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

class LocalModelNotFoundError extends Error {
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

function editDistance(a: string, b: string): number {
  const m = a.length;
  const n = b.length;
  let prev = Array.from({ length: n + 1 }, (_, j) => j);
  for (let i = 1; i <= m; i += 1) {
    const curr = new Array<number>(n + 1);
    curr[0] = i;
    for (let j = 1; j <= n; j += 1) {
      const cost = a[i - 1] === b[j - 1] ? 0 : 1;
      curr[j] = Math.min(prev[j] + 1, curr[j - 1] + 1, prev[j - 1] + cost);
    }
    prev = curr;
  }
  return prev[n];
}

interface ModelCandidate {
  readonly context: string;
  readonly name: string;
}

function buildMissingModelError(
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

/**
 * Evaluates an optional host `canAccess` predicate against a catalog/protocol
 * subject, returning `true` when no predicate is configured.
 */
export function isAccessAllowed(
  canAccess: ((subject: WowCatalogAccessSubject) => boolean) | undefined,
  subject: WowCatalogAccessSubject,
): boolean {
  return canAccess === undefined ? true : canAccess(subject);
}

/**
 * Builds a canonical {@link WowCatalogAccessSubject} for a snapshot, events,
 * or dataset query model target.
 */
export function modelAccessSubject(
  service: string,
  target: WowModelTarget,
): WowCatalogAccessSubject {
  const normalizedName = normalizeModelName(target.context, target.name);
  if (target.kind === 'dataset') {
    return {
      kind: 'dataset',
      service,
      context: target.context,
      name: normalizedName,
      id: `${target.context}.${normalizedName}`,
    };
  }
  return {
    kind: 'aggregate',
    service,
    context: target.context,
    aggregate: normalizedName,
    name: normalizedName,
    id: `${target.context}.${normalizedName}`,
  };
}

/** Converts a thrown client/network/problem error into a structured tool error. */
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
export function classifyCommand(
  fullName: string,
  command: CommandManifest,
): { readonly safetyClass: CommandSafetyClass; readonly destructive: boolean } {
  const isLifecycle = LIFECYCLE_COMMAND_SET.has(fullName);
  const hasDelete = command.routes.some(route => route.method === 'DELETE');
  if (command.system === true) {
    return { safetyClass: 'system', destructive: true };
  }
  if (isLifecycle || hasDelete) {
    return { safetyClass: 'destructive', destructive: true };
  }
  if (command.creation === 'required') {
    return { safetyClass: 'create', destructive: false };
  }
  return { safetyClass: 'mutate', destructive: false };
}

/** Whether a command is permitted by `commandPolicy`. */
export function isCommandAllowed(
  fullName: string,
  command: CommandManifest,
  policy: WowCommandPolicy | undefined,
): boolean {
  if (!policy?.enabled || command.internal === true) return false;
  if (!policy.allowedCommands.includes(fullName)) return false;
  const { destructive } = classifyCommand(fullName, command);
  return !destructive || policy.allowDestructive === true;
}

/** Whether a service route is permitted by `routePolicy`. */
export function isRouteAllowed(
  contextName: string,
  route: ServiceRouteManifest,
  policy: WowRoutePolicy | undefined,
): boolean {
  if (!policy?.enabled) return false;
  const key = `${contextName}:${route.name}`;
  if (!policy.allowedRoutes.includes(key)) return false;
  return route.route.method === 'GET' || policy.allowWriteMethods === true;
}

/**
 * Recursively resolves `#/$defs/<key>` references inside a Manifest JSON Schema
 * with cycle protection and depth cap.
 */
export function resolveManifestSchema(
  schemaOrRef: unknown,
  defs: Readonly<Record<string, Readonly<Record<string, unknown>>>>,
  seen: ReadonlySet<string> = new Set(),
  depth = 0,
): ToolJsonValue {
  if (depth > 8 || schemaOrRef === null || schemaOrRef === undefined) {
    return null;
  }
  if (typeof schemaOrRef === 'string') {
    return resolveRefString(schemaOrRef, defs, seen, depth);
  }
  if (Array.isArray(schemaOrRef)) {
    return schemaOrRef.map(item =>
      resolveManifestSchema(item, defs, seen, depth + 1),
    );
  }
  if (typeof schemaOrRef === 'object') {
    const obj = schemaOrRef as Record<string, unknown>;
    if (typeof obj.$ref === 'string') {
      const resolved = resolveRefString(obj.$ref, defs, seen, depth);
      if (
        resolved !== null &&
        typeof resolved === 'object' &&
        !Array.isArray(resolved)
      ) {
        const rest: Record<string, ToolJsonValue> = {
          ...(resolved as ToolJsonObject),
        };
        for (const [k, v] of Object.entries(obj)) {
          if (k === '$ref') continue;
          setOwnKey(rest, k, resolveManifestSchema(v, defs, seen, depth + 1));
        }
        return rest;
      }
      return resolved;
    }
    const out: Record<string, ToolJsonValue> = {};
    for (const [key, val] of Object.entries(obj)) {
      if (val === undefined) continue;
      setOwnKey(out, key, resolveManifestSchema(val, defs, seen, depth + 1));
    }
    return out;
  }
  return toToolJsonValue(schemaOrRef);
}

function resolveRefString(
  ref: string,
  defs: Readonly<Record<string, Readonly<Record<string, unknown>>>>,
  seen: ReadonlySet<string>,
  depth: number,
): ToolJsonValue {
  const prefix = '#/$defs/';
  if (!ref.startsWith(prefix)) return ref;
  const key = ref.slice(prefix.length);
  if (seen.has(key)) return { $ref: ref };
  const target = ownValue(defs, key);
  if (!target) return { $ref: ref };
  const nextSeen = new Set(seen);
  nextSeen.add(key);
  return resolveManifestSchema(target, defs, nextSeen, depth + 1);
}

/** The aggregate `context` / `name` as `manifest` lists it, if it does. */
function listedAggregate(
  manifest: Manifest,
  context: string,
  name: string,
): { readonly context: string; readonly name: string } | undefined {
  const ctx = manifest.contexts.find(item => item.name === context);
  const agg = ctx?.aggregates.find(item => item.name === name);
  return ctx === undefined || agg === undefined
    ? undefined
    : { context: ctx.name, name: agg.name };
}

/** The key of a model's cached descriptor, one per model whatever its names hold. */
function descriptorKey(
  serviceName: string,
  kind: WowCatalogModelKind,
  context: string,
  name: string,
): string {
  return JSON.stringify([serviceName, kind, context, name]);
}

/**
 * Shared endpoint resolver and cache layer for full Manifests, dataset lists,
 * and ETag-backed {@link QueryModelDescriptor}s.
 */
export class ServiceRegistry {
  private readonly manifests = new Map<string, Manifest>();
  private readonly descriptors = new Map<string, DescriptorCacheEntry>();
  private readonly datasetLists = new Map<string, DatasetListCacheEntry>();
  /** The host's services by name: a name finds only a service the host configured. */
  private readonly services: ReadonlyMap<string, WowServiceEndpoint>;
  /** The services whose Manifest the host injected, which is never read again. */
  private readonly injected = new Set<string>();
  /** The services whose Manifest read was refused for good, and why. */
  private readonly unreadManifests = new Map<string, UncheckedLookup>();
  /** The services whose dataset list read was refused for good, and why. */
  private readonly unreadDatasetLists = new Map<string, UncheckedLookup>();

  constructor(
    services: Readonly<Record<string, WowServiceEndpoint>>,
    private readonly defaultService?: string,
  ) {
    this.services = new Map(Object.entries(services));
    for (const [name, endpoint] of this.services) {
      if (endpoint.manifest !== undefined) {
        this.manifests.set(name, endpoint.manifest);
        this.injected.add(name);
      }
    }
  }

  /** All configured logical service names. */
  get serviceNames(): readonly string[] {
    return [...this.services.keys()];
  }

  /** The endpoint of the configured service `serviceName`. */
  endpointOf(serviceName: string): WowServiceEndpoint {
    const endpoint = this.services.get(serviceName);
    if (endpoint === undefined) {
      throw new Error(`No service "${serviceName}" is configured.`);
    }
    return endpoint;
  }

  /** Resolves the target service name and endpoint, or returns a structured error. */
  resolve(service?: string):
    | {
        readonly ok: true;
        readonly name: string;
        readonly endpoint: WowServiceEndpoint;
      }
    | { readonly ok: false; readonly error: WowToolErrorOutput } {
    const names = this.serviceNames;
    if (service !== undefined) {
      const endpoint = this.services.get(service);
      if (endpoint === undefined) {
        return {
          ok: false,
          error: toolError(
            'not_found',
            `Unknown service "${service}". Available services: ${names.join(', ')}.`,
            {
              details: { availableServices: [...names] },
              hints: [
                names.length > 0
                  ? `Set "service" to one of the configured services: ${names.join(', ')}.`
                  : 'No Wow services are configured; check host tool registration.',
              ],
            },
          ),
        };
      }
      return { ok: true, name: service, endpoint };
    }
    if (this.defaultService !== undefined) {
      return this.resolve(this.defaultService);
    }
    if (names.length === 1) {
      const only = names[0];
      return { ok: true, name: only, endpoint: this.endpointOf(only) };
    }
    return {
      ok: false,
      error: toolError(
        names.length === 0 ? 'not_found' : 'ambiguous',
        names.length === 0
          ? 'No Wow services are configured.'
          : `Multiple services are configured (${names.join(', ')}); specify the "service" parameter.`,
        {
          details: { availableServices: [...names] },
          hints: [
            names.length === 0
              ? 'Configure at least one service in createWowClientTools({ services }).'
              : `Specify "service" as one of: ${names.join(', ')}.`,
          ],
        },
      ),
    };
  }

  /** Builds {@link WowClientOptions} for a configured endpoint. */
  clientOptionsOf(
    endpoint: WowServiceEndpoint,
    basePathOverride?: string,
  ): WowClientOptions {
    const basePath = basePathOverride ?? endpoint.basePath;
    return {
      fetcher: endpoint.fetcher,
      ...(basePath === undefined ? {} : { basePath }),
      ...(endpoint.defaultWaitMs === undefined
        ? {}
        : { defaultWaitMs: endpoint.defaultWaitMs }),
      ...(endpoint.spaceHeader === undefined
        ? {}
        : { spaceHeader: endpoint.spaceHeader }),
    };
  }

  /** Whether a static or previously fetched Manifest is cached for `serviceName`. */
  hasManifest(serviceName: string): boolean {
    return this.manifests.has(serviceName);
  }

  /**
   * Whether runtime `GET /wow/manifest` is permitted for `serviceName` when no
   * static Manifest was injected.
   */
  canFetchManifest(serviceName: string): boolean {
    const endpoint = this.services.get(serviceName);
    return endpoint !== undefined && endpoint.allowManifestFetch !== false;
  }

  /**
   * Loads and caches the Manifest for `serviceName`, returning `undefined`
   * without issuing any network call when no static Manifest was injected and
   * `allowManifestFetch` is `false`.
   */
  async getManifestOrUndefined(
    serviceName: string,
    signal?: AbortSignal,
  ): Promise<Manifest | undefined> {
    const cached = this.manifests.get(serviceName);
    if (cached !== undefined) return cached;
    const endpoint = this.endpointOf(serviceName);
    if (endpoint.allowManifestFetch === false) {
      return undefined;
    }
    const manifest = await fetchManifest(this.clientOptionsOf(endpoint), {
      signal,
    });
    this.manifests.set(serviceName, manifest);
    return manifest;
  }

  /** Loads and caches the full Manifest for `serviceName`. */
  async getManifest(
    serviceName: string,
    signal?: AbortSignal,
  ): Promise<Manifest> {
    const manifest = await this.getManifestOrUndefined(serviceName, signal);
    if (manifest === undefined) {
      throw new Error(
        `Runtime manifest fetch is disabled for service "${serviceName}" and no static manifest was provided.`,
      );
    }
    return manifest;
  }

  /** Lists datasets for `serviceName` using ETag conditional caching when no tag filter is applied. */
  async listDatasets(
    serviceName: string,
    options?: { readonly tag?: string; readonly signal?: AbortSignal },
  ): Promise<readonly DatasetEntry[]> {
    const client = new DatasetClient(
      this.clientOptionsOf(this.endpointOf(serviceName)),
    );
    if (options?.tag !== undefined) {
      const result = await client.list({
        tag: options.tag,
        signal: options.signal,
      });
      return result.datasets;
    }
    const cached = this.datasetLists.get(serviceName);
    const tagged = await client.listTagged(cached?.version, {
      signal: options?.signal,
    });
    if (tagged.notModified) {
      return cached?.datasets ?? [];
    }
    this.datasetLists.set(serviceName, {
      version: tagged.version,
      datasets: tagged.list.datasets,
    });
    return tagged.list.datasets;
  }

  /**
   * The model `kind` / `context` / `name` as the service lists it: an
   * aggregate held to the service's Manifest (injected, cached, or fetched
   * when its fetch is allowed), a dataset to its dataset list. A cached
   * Manifest the service fetched, or a cached dataset list, is read again
   * once before a name it does not hold is refused: nothing is sent for a
   * model a list that was read does not hold.
   *
   * Where there is no list to hold the names to, they are taken as given,
   * each sent as one encoded path segment of this service's routes, and the
   * service decides: an aggregate when the host injected no Manifest and
   * turned its fetch off, or when the Manifest cannot be read; a dataset
   * when its list cannot be read. A model taken so after a failed read says
   * so ({@link ListedModel.unchecked}). A read answered 401, 403, 404 or 501
   * (not there, or not for this caller) is not tried again for the
   * registry's life; a failure that may pass (the network, a timeout, another
   * 5xx) is tried again on the next call. A cancelled read rejects.
   *
   * @throws an error {@link formatClientError} reports as `not_found` when a
   *   list that was read does not hold the model
   */
  async findModel(
    serviceName: string,
    kind: WowCatalogModelKind,
    context: string,
    name: string,
    signal?: AbortSignal,
  ): Promise<ListedModel> {
    const normalizedName = normalizeModelName(context, name);
    const given = { kind, context, name: normalizedName };
    if (kind === 'dataset') {
      const found = await this.findDataset(
        serviceName,
        context,
        normalizedName,
        signal,
      );
      return 'unchecked' in found
        ? { ...given, unchecked: found.unchecked }
        : {
            kind,
            context: found.entry.context,
            name: found.entry.dataset,
            entry: found.entry,
          };
    }
    const cached = this.manifests.get(serviceName);
    let manifest = cached;
    if (manifest === undefined && this.canFetchManifest(serviceName)) {
      const read = await this.readList(
        this.unreadManifests,
        serviceName,
        'manifest',
        () => this.getManifest(serviceName, signal),
        signal,
      );
      if ('unchecked' in read) return { ...given, unchecked: read.unchecked };
      manifest = read.list;
    }
    if (manifest === undefined) return given;
    let listed = listedAggregate(manifest, context, normalizedName);
    if (
      listed === undefined &&
      cached !== undefined &&
      !this.injected.has(serviceName) &&
      this.canFetchManifest(serviceName)
    ) {
      const again = await this.readList(
        new Map(),
        serviceName,
        'manifest',
        () => this.fetchManifestAgain(serviceName, signal),
        signal,
      );
      if ('list' in again) {
        manifest = again.list;
        listed = listedAggregate(manifest, context, normalizedName);
      }
    }
    if (listed === undefined) {
      throw buildMissingModelError(
        serviceName,
        kind,
        context,
        normalizedName,
        manifest.contexts.flatMap(item =>
          item.aggregates.map(entry => ({
            context: item.name,
            name: entry.name,
          })),
        ),
      );
    }
    return { kind, ...listed };
  }

  /**
   * Reads a service's Manifest or dataset list with `read`, or says why it
   * cannot be had: a refusal remembered in `unread`, or this read's failure,
   * remembered there when it says the list is not there or not for this
   * caller. A cancelled read rejects.
   */
  private async readList<T>(
    unread: Map<string, UncheckedLookup>,
    serviceName: string,
    source: UncheckedLookup['source'],
    read: () => Promise<T>,
    signal?: AbortSignal,
  ): Promise<{ readonly list: T } | { readonly unchecked: UncheckedLookup }> {
    const remembered = unread.get(serviceName);
    if (remembered !== undefined) return { unchecked: remembered };
    try {
      return { list: await read() };
    } catch (error) {
      if (signal?.aborted) throw error;
      const status = httpStatusOf(error);
      const unchecked: UncheckedLookup = {
        source,
        code: formatClientError(error).code,
        ...(status === undefined ? {} : { status }),
      };
      if (status !== undefined && LASTING_LOOKUP_REFUSALS.has(status)) {
        unread.set(serviceName, unchecked);
      }
      return { unchecked };
    }
  }

  /** Reads the Manifest of `serviceName` again, a fetched one gone stale. */
  private async fetchManifestAgain(
    serviceName: string,
    signal?: AbortSignal,
  ): Promise<Manifest> {
    const manifest = await fetchManifest(
      this.clientOptionsOf(this.endpointOf(serviceName)),
      { signal },
    );
    this.manifests.set(serviceName, manifest);
    return manifest;
  }

  private async findDataset(
    serviceName: string,
    context: string,
    dataset: string,
    signal?: AbortSignal,
  ): Promise<
    { readonly entry: DatasetEntry } | { readonly unchecked: UncheckedLookup }
  > {
    const named = (entry: DatasetEntry): boolean =>
      entry.context === context && entry.dataset === dataset;
    const cachedList = this.datasetLists.get(serviceName)?.datasets;
    const cached = cachedList?.find(named);
    if (cached !== undefined) return { entry: cached };
    const read = await this.readList(
      cachedList === undefined ? this.unreadDatasetLists : new Map(),
      serviceName,
      'dataset list',
      () => this.listDatasets(serviceName, { signal }),
      signal,
    );
    let datasets: readonly DatasetEntry[];
    if ('list' in read) datasets = read.list;
    else if (cachedList !== undefined) datasets = cachedList;
    else return read;
    const found = datasets.find(named);
    if (found === undefined) {
      throw buildMissingModelError(
        serviceName,
        'dataset',
        context,
        dataset,
        datasets.map(entry => ({
          context: entry.context,
          name: entry.dataset,
        })),
      );
    }
    return { entry: found };
  }

  /** Creates a query model client for a model the service lists, a dataset's on its listed path. */
  queryClientOf(
    serviceName: string,
    model: ListedModel,
  ): QueryModelClient<Record<string, unknown>> {
    const clientOpts = this.clientOptionsOf(this.endpointOf(serviceName));
    const type = { context: model.context, name: model.name };
    if (model.kind === 'snapshot') {
      return new SnapshotQueryClient(
        type,
        clientOpts,
      ) as unknown as QueryModelClient<Record<string, unknown>>;
    }
    if (model.kind === 'events') {
      return new EventQueryClient(
        type,
        clientOpts,
      ) as unknown as QueryModelClient<Record<string, unknown>>;
    }
    const datasets = new DatasetClient(clientOpts);
    return model.entry === undefined
      ? datasets.dataset(model.context, model.name)
      : datasets.fromEntry(model.entry);
  }

  /**
   * Fetches and caches the {@link QueryModelDescriptor} of the model
   * `kind` / `context` / `name`, found first as the service lists it
   * ({@link findModel}), via `ETag` / `If-None-Match`.
   */
  async getDescriptor(
    serviceName: string,
    kind: WowCatalogModelKind,
    context: string,
    name: string,
    signal?: AbortSignal,
  ): Promise<QueryModelDescriptor> {
    const model = await this.findModel(
      serviceName,
      kind,
      context,
      name,
      signal,
    );
    return this.describe(serviceName, model, signal);
  }

  /** Fetches and caches the {@link QueryModelDescriptor} of a model the service lists. */
  async describe(
    serviceName: string,
    model: ListedModel,
    signal?: AbortSignal,
  ): Promise<QueryModelDescriptor> {
    const cacheKey = descriptorKey(
      serviceName,
      model.kind,
      model.context,
      model.name,
    );
    const cached = this.descriptors.get(cacheKey);
    const client = this.queryClientOf(serviceName, model);
    const result = await client.describe(cached?.version, { signal });
    if (result.notModified) {
      if (cached !== undefined) return cached.descriptor;
      throw new Error(
        'Descriptor endpoint returned 304 without If-None-Match.',
      );
    }
    this.descriptors.set(cacheKey, {
      version: result.version ?? result.descriptor.version,
      descriptor: result.descriptor,
    });
    return result.descriptor;
  }

  /** Returns a cached descriptor without issuing a network request. */
  peekDescriptor(
    serviceName: string,
    kind: WowCatalogModelKind,
    context: string,
    name: string,
  ): QueryModelDescriptor | undefined {
    const normalizedName = normalizeModelName(context, name);
    return this.descriptors.get(
      descriptorKey(serviceName, kind, context, normalizedName),
    )?.descriptor;
  }

  /**
   * Finds a command in a Manifest by full name, alias, or short name, detecting
   * multi-aggregate ambiguity (for example lifecycle commands shared by several
   * aggregates) unless disambiguated by `targetAggregate`.
   */
  findCommand(
    serviceName: string,
    manifest: Manifest,
    commandName: string,
    targetAggregate?: { readonly context: string; readonly name: string },
  ): FindCommandResult {
    const matches: ResolvedManifestCommand[] = [];
    for (const context of manifest.contexts) {
      for (const aggregate of context.aggregates) {
        if (
          targetAggregate !== undefined &&
          (context.name !== targetAggregate.context ||
            aggregate.name !== targetAggregate.name)
        ) {
          continue;
        }
        for (const cmd of aggregate.commands) {
          const fullName = cmd.system
            ? cmd.name
            : `${context.name}.${aggregate.name}.${cmd.name}`;
          if (
            fullName === commandName ||
            cmd.aliases.includes(commandName) ||
            cmd.name === commandName
          ) {
            const { safetyClass, destructive } = classifyCommand(fullName, cmd);
            matches.push({
              service: serviceName,
              context,
              aggregate,
              command: cmd,
              fullName,
              safetyClass,
              destructive,
            });
          }
        }
      }
      if (targetAggregate === undefined) {
        for (const cmd of context.commands ?? []) {
          const fullName = cmd.name;
          if (fullName === commandName || cmd.aliases.includes(commandName)) {
            const { safetyClass, destructive } = classifyCommand(fullName, cmd);
            matches.push({
              service: serviceName,
              context,
              command: cmd,
              fullName,
              safetyClass,
              destructive,
            });
          }
        }
      }
    }
    if (matches.length === 0) return { status: 'not_found' };
    if (matches.length === 1) return { status: 'found', match: matches[0] };
    return {
      status: 'ambiguous',
      candidates: matches.map(m =>
        m.aggregate
          ? `${m.context.name}.${m.aggregate.name} (${m.fullName})`
          : `${m.context.name} (${m.fullName})`,
      ),
      matches,
    };
  }

  /** Finds a custom service route in a Manifest by context and route name. */
  findRoute(
    serviceName: string,
    manifest: Manifest,
    contextName: string,
    routeName: string,
  ): ResolvedManifestRoute | undefined {
    const context = manifest.contexts.find(item => item.name === contextName);
    const route = context?.routes?.find(item => item.name === routeName);
    if (!context || !route) return undefined;
    return {
      service: serviceName,
      context,
      route,
      key: `${context.name}:${route.name}`,
    };
  }
}

/** Formats a resolved descriptor into a concise JSON object for tools. */
export function summarizeDescriptor(
  descriptor: QueryModelDescriptor,
): ToolJsonObject {
  return toToolJsonValue({
    model: descriptor.model,
    version: descriptor.version,
    timeZone: descriptor.timeZone,
    record: descriptor.record,
    limits: descriptor.limits,
    analysis: descriptor.analysis,
    elements: descriptor.elements,
    constraints: descriptor.constraints,
    ...(descriptor.metrics === undefined
      ? {}
      : { metrics: descriptor.metrics }),
    ...(descriptor.access === undefined ? {} : { access: descriptor.access }),
  }) as ToolJsonObject;
}
