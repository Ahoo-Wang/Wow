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
  ToolConfirmationPrompt,
  ToolConfirmDecision,
  ToolJsonObject,
  ToolJsonValue,
  ToolSchemaObject,
  WowTool,
} from '../core/contract.js';
import { newRequestId } from '@ahoo-wang/wow-client';
import type { Manifest, RouteParameterManifest } from '@ahoo-wang/wow-client';
import { ServiceRoutes } from '@ahoo-wang/wow-client/routes';
import {
  DEFAULT_MAX_OUTPUT_BYTES,
  jsonByteLength,
  toToolJsonValue,
  truncateTextToBudget,
} from '../core/budget.js';
import { isPlainObject } from './descriptorValidation.js';
import { enrichClientError, suggestClosestNames } from './errorHints.js';
import {
  confirmationBodyBound,
  routeSent,
  shownRequest,
} from './confirmationContent.js';
import { redactToolValue } from './redact.js';
import {
  formatClientError,
  isAccessAllowed,
  normalizeModelName,
  rejectForbiddenArgs,
  type ResolvedManifestRoute,
  type ServiceRegistry,
  toolError,
} from './serviceRegistry.js';
import {
  ConfirmationSnapshotStore,
  snapshotKeyOf,
  stableFingerprint,
} from '../core/snapshots.js';
import {
  buildRouteConfirmationPrompt,
  buildRouteUnavailablePrompt,
  type ToolLocale,
} from './titles.js';
import type { WowCatalogAccessSubject, WowRoutePolicy } from './types.js';
import { ownValue, setOwnKey } from '../core/ownKeys.js';

interface RouteConfirmationSnapshot {
  readonly service: string;
  readonly context: string;
  readonly route: string;
  readonly method: string;
  readonly payloadFingerprint: string;
  /** What the prompt showed of the request: its target and body. */
  readonly shown: string;
  readonly shownAt: number;
}

const WOW_ROUTE_PARAMETERS: ToolSchemaObject = {
  type: 'object',
  additionalProperties: false,
  required: ['context', 'route'],
  properties: {
    service: {
      type: 'string',
      description: 'Optional logical service name in a multi-service setup.',
    },
    context: {
      type: 'string',
      description: 'Bounded context name owning the service route.',
    },
    route: {
      type: 'string',
      description: 'Route name declared in the service Manifest.',
    },
    pathParams: {
      type: 'object',
      additionalProperties: { type: ['string', 'number', 'boolean'] },
      description: 'Path variable values filling `{name}` placeholders.',
    },
    query: {
      type: 'object',
      additionalProperties: { type: ['string', 'number', 'boolean'] },
      description: 'Optional query string parameters.',
    },
    body: {
      type: 'object',
      description: 'Optional JSON request body for non-GET routes.',
    },
    summary: {
      type: 'string',
      maxLength: 200,
      description: 'Short user-facing summary of the intent for confirmation.',
    },
  },
};

const ROUTES_DISCOVER_HINT =
  'Call catalog_discover(action: "routes") to verify { context, route } and parameters.';

function failRoute(
  code: string,
  message: string,
  hint: string,
  details?: ToolJsonValue,
): {
  readonly ok: false;
  readonly code: string;
  readonly message: string;
  readonly hints: readonly string[];
  readonly details?: ToolJsonValue;
} {
  return {
    ok: false,
    code,
    message,
    hints: [hint],
    ...(details === undefined ? {} : { details }),
  };
}

function parseScalarRecord(
  raw: unknown,
  label: string,
):
  | {
      readonly ok: true;
      readonly record: Record<string, string | number | boolean> | undefined;
    }
  | { readonly ok: false; readonly message: string } {
  if (raw === undefined) return { ok: true, record: undefined };
  if (!isPlainObject(raw)) {
    return { ok: false, message: `"${label}" must be a plain JSON object.` };
  }
  const out: Record<string, string | number | boolean> = {};
  for (const [k, v] of Object.entries(raw)) {
    if (
      typeof v !== 'string' &&
      typeof v !== 'number' &&
      typeof v !== 'boolean'
    ) {
      return {
        ok: false,
        message: `"${label}.${k}" must be a string, number, or boolean.`,
      };
    }
    setOwnKey(out, k, v);
  }
  return { ok: true, record: out };
}

/**
 * The keys of `record` that the route declares no `where` parameter for,
 * spelled `<label>.<key>`.
 */
function undeclaredKeys(
  record: Record<string, string | number | boolean> | undefined,
  declared: readonly RouteParameterManifest[],
  where: 'path' | 'query',
  label: string,
): string[] {
  return Object.keys(record ?? {})
    .filter(
      key => !declared.some(param => param.in === where && param.name === key),
    )
    .map(key => `${label}.${key}`);
}

function normalizeRouteName(context: string, route: string): string {
  const trimmedContext = context.trim();
  const trimmedRoute = route.trim();
  const colonPrefix = `${trimmedContext}:`;
  if (
    trimmedContext !== '' &&
    trimmedRoute.startsWith(colonPrefix) &&
    trimmedRoute.length > colonPrefix.length
  ) {
    return trimmedRoute.slice(colonPrefix.length);
  }
  return normalizeModelName(trimmedContext, trimmedRoute);
}

function routeSnapshotKey(
  ctx: { readonly turnId?: string; readonly callId?: string },
  service: string,
  context: string,
  route: string,
  payloadFingerprint: string,
): string {
  return snapshotKeyOf(
    ctx,
    `${service}:${context}:${route}:${payloadFingerprint}`,
  );
}

/**
 * Builds the P2 `wow_service_route` tool over allowlisted Manifest custom
 * service routes using {@link ServiceRoutes.call} with static user confirmation
 * and anti-TOCTOU snapshots.
 */
export function createWowServiceRouteTool(
  registry: ServiceRegistry,
  policy: WowRoutePolicy,
  options?: {
    readonly maxOutputBytes?: number;
    readonly confirmationTtlMs?: number;
    readonly now?: () => number;
    readonly canAccess?: (subject: WowCatalogAccessSubject) => boolean;
    readonly locale?: ToolLocale;
  },
): WowTool {
  const maxBytes = options?.maxOutputBytes ?? DEFAULT_MAX_OUTPUT_BYTES;
  const now = options?.now ?? Date.now;
  const locale: ToolLocale = options?.locale ?? 'en';
  const maxBodyBytes = confirmationBodyBound(policy.maxConfirmationBodyBytes);
  const snapshots = new ConfirmationSnapshotStore<RouteConfirmationSnapshot>({
    ttlMs: options?.confirmationTtlMs,
    now,
  });

  const validateAndResolve = async (
    args: ToolJsonObject,
    signal?: AbortSignal,
  ): Promise<
    | {
        readonly ok: true;
        readonly service: string;
        readonly manifest: Manifest;
        readonly resolved: ResolvedManifestRoute;
        readonly pathParams?: Record<string, string | number | boolean>;
        readonly query?: Record<string, string | number | boolean>;
        readonly body?: ToolJsonObject;
        readonly payloadFingerprint: string;
        readonly sent: Extract<ReturnType<typeof routeSent>, { ok: true }>;
      }
    | {
        readonly ok: false;
        readonly code: string;
        readonly message: string;
        readonly hints?: readonly string[];
        readonly details?: ToolJsonValue;
      }
  > => {
    const forbidden = rejectForbiddenArgs(args);
    if (forbidden) {
      return {
        ok: false,
        code: forbidden.code,
        message: forbidden.message,
        hints: forbidden.hints,
        details: forbidden.details,
      };
    }
    const context = args.context;
    const rawRoute = args.route;
    if (typeof context !== 'string' || context.trim() === '') {
      return failRoute(
        'invalid_arguments',
        '"context" must be a non-empty string.',
        ROUTES_DISCOVER_HINT,
      );
    }
    if (typeof rawRoute !== 'string' || rawRoute.trim() === '') {
      return failRoute(
        'invalid_arguments',
        '"route" must be a non-empty string.',
        ROUTES_DISCOVER_HINT,
      );
    }

    const normalizedContext = context.trim();
    const route = normalizeRouteName(normalizedContext, rawRoute);
    const routeKey = `${normalizedContext}:${route}`;
    if (!policy.allowedRoutes.includes(routeKey)) {
      const suggestions = suggestClosestNames(routeKey, policy.allowedRoutes);
      return failRoute(
        'not_allowed',
        `Service route "${routeKey}" is not in allowedRoutes.`,
        suggestions.length > 0
          ? `Route is not allowlisted. Allowed routes: ${suggestions.join(', ')}.`
          : 'Route is not allowlisted by routePolicy; do not retry.',
        suggestions.length > 0
          ? { allowedRoutes: [...suggestions] }
          : undefined,
      );
    }

    const pathParsed = parseScalarRecord(args.pathParams, 'pathParams');
    if (!pathParsed.ok) {
      return failRoute(
        'invalid_arguments',
        pathParsed.message,
        ROUTES_DISCOVER_HINT,
      );
    }
    const queryParsed = parseScalarRecord(args.query, 'query');
    if (!queryParsed.ok) {
      return failRoute(
        'invalid_arguments',
        queryParsed.message,
        ROUTES_DISCOVER_HINT,
      );
    }
    if (args.body !== undefined && !isPlainObject(args.body)) {
      return failRoute(
        'invalid_arguments',
        '"body" must be a JSON object.',
        ROUTES_DISCOVER_HINT,
      );
    }
    const body = args.body as ToolJsonObject | undefined;

    const serviceResolved = registry.resolve(
      typeof args.service === 'string' ? args.service : undefined,
    );
    if (!serviceResolved.ok) {
      return {
        ok: false,
        code: serviceResolved.error.code,
        message: serviceResolved.error.message,
        hints: serviceResolved.error.hints,
        details: serviceResolved.error.details,
      };
    }

    const manifest = await registry.getManifestOrUndefined(
      serviceResolved.name,
      signal,
    );
    if (manifest === undefined) {
      return failRoute(
        'disabled',
        `Runtime manifest fetch is disabled for service "${serviceResolved.name}" and no static manifest was provided.`,
        'No manifest is configured for this service; do not retry.',
      );
    }
    const found = registry.findRoute(
      serviceResolved.name,
      manifest,
      normalizedContext,
      route,
    );
    if (!found) {
      return failRoute(
        'not_found',
        `Service route "${routeKey}" was not found in service "${serviceResolved.name}".`,
        ROUTES_DISCOVER_HINT,
      );
    }
    if (
      !isAccessAllowed(options?.canAccess, {
        kind: 'route',
        service: serviceResolved.name,
        context: found.context.name,
        name: found.route.name,
        id: found.key,
        method: found.route.route.method,
      })
    ) {
      return failRoute(
        'forbidden',
        `Access denied to service route "${found.key}" in service "${serviceResolved.name}".`,
        'Caller lacks permission for this route; do not retry.',
      );
    }

    if (
      found.route.route.method !== 'GET' &&
      policy.allowWriteMethods !== true
    ) {
      return failRoute(
        'forbidden',
        `Service route "${routeKey}" uses ${found.route.route.method}, which requires allowWriteMethods: true.`,
        'Non-GET routes are disabled by routePolicy; do not retry.',
      );
    }

    const declared = found.route.parameters ?? [];
    if (declared.length > 0) {
      const undeclared = [
        ...undeclaredKeys(pathParsed.record, declared, 'path', 'pathParams'),
        ...undeclaredKeys(queryParsed.record, declared, 'query', 'query'),
      ];
      if (undeclared.length > 0) {
        return failRoute(
          'validation_failed',
          `Route "${routeKey}" declares no parameter ${undeclared.join(', ')}.`,
          `Pass only the parameters the route declares: ${declared
            .map(param => `${param.name} (${param.in})`)
            .join(', ')}.`,
          { undeclared },
        );
      }
    }

    for (const param of declared) {
      if (param.in === 'path' && param.required) {
        if (
          pathParsed.record === undefined ||
          ownValue(pathParsed.record, param.name) === undefined
        ) {
          return failRoute(
            'validation_failed',
            `Missing required path parameter "${param.name}" for route "${routeKey}".`,
            ROUTES_DISCOVER_HINT,
          );
        }
      }
      if (param.in === 'query' && param.required) {
        if (
          queryParsed.record === undefined ||
          ownValue(queryParsed.record, param.name) === undefined
        ) {
          return failRoute(
            'validation_failed',
            `Missing required query parameter "${param.name}" for route "${routeKey}".`,
            ROUTES_DISCOVER_HINT,
          );
        }
      }
    }

    const sent = routeSent({
      context: found.context.name,
      name: found.route.name,
      route: found.route.route,
      pathParams: pathParsed.record,
      query: queryParsed.record,
      body,
      client: registry.clientOptionsOf(
        serviceResolved.endpoint,
        serviceResolved.endpoint.routesBasePath,
      ),
      maxBodyBytes,
    });
    if (!sent.ok) {
      return failRoute(sent.code, sent.message, ROUTES_DISCOVER_HINT);
    }

    const payloadFingerprint = stableFingerprint(
      toToolJsonValue({
        pathParams: pathParsed.record ?? null,
        query: queryParsed.record ?? null,
        body: body ?? null,
      }),
    );

    return {
      ok: true,
      service: serviceResolved.name,
      manifest,
      resolved: found,
      pathParams: pathParsed.record,
      query: queryParsed.record,
      body,
      payloadFingerprint,
      sent,
    };
  };

  return {
    name: 'wow_service_route',
    title: 'Call Wow Service Route',
    description:
      'Call an allowlisted custom Wow service route declared in the Manifest via ServiceRoutes.call with explicit user confirmation.',
    domain: 'wow',
    safety: 'write',
    risk: 'confirm',
    confirm: 'user',
    parameters: WOW_ROUTE_PARAMETERS,

    async precheck(args, ctx): Promise<ToolConfirmDecision> {
      try {
        const checked = await validateAndResolve(args, ctx?.signal);
        if (!checked.ok) {
          return { allowed: false, reason: checked.message };
        }
        return { allowed: true };
      } catch (error) {
        return {
          allowed: false,
          reason: formatClientError(error, ctx?.signal).message,
        };
      }
    },

    async confirmation(args, ctx): Promise<ToolConfirmationPrompt> {
      let checked: Awaited<ReturnType<typeof validateAndResolve>>;
      try {
        checked = await validateAndResolve(args, ctx.signal);
      } catch (error) {
        return buildRouteUnavailablePrompt(
          locale,
          formatClientError(error, ctx.signal).message,
        );
      }
      if (!checked.ok) {
        return buildRouteUnavailablePrompt(locale, checked.message);
      }
      const method = checked.resolved.route.route.method;
      const key = routeSnapshotKey(
        ctx,
        checked.service,
        checked.resolved.context.name,
        checked.resolved.route.name,
        checked.payloadFingerprint,
      );
      snapshots.put(
        key,
        {
          service: checked.service,
          context: checked.resolved.context.name,
          route: checked.resolved.route.name,
          method,
          payloadFingerprint: checked.payloadFingerprint,
          shown: shownRequest(checked.sent),
          shownAt: now(),
        },
        ctx.signal,
      );

      const summary =
        typeof args.summary === 'string' && args.summary.trim() !== ''
          ? args.summary.trim()
          : undefined;
      return buildRouteConfirmationPrompt(locale, {
        service: checked.service,
        routeKey: checked.resolved.key,
        method,
        target: checked.sent.target,
        summary,
        body: checked.sent.body,
      });
    },

    async discardConfirmation(args, ctx): Promise<void> {
      if (ctx.callId !== undefined && ctx.callId !== '') {
        snapshots.delete(snapshotKeyOf(ctx));
        return;
      }
      const checked = await validateAndResolve(args, ctx.signal);
      if (checked.ok) {
        snapshots.delete(
          routeSnapshotKey(
            ctx,
            checked.service,
            checked.resolved.context.name,
            checked.resolved.route.name,
            checked.payloadFingerprint,
          ),
        );
      }
    },

    async execute(args, ctx): Promise<ToolJsonValue> {
      const forbidden = rejectForbiddenArgs(args);
      if (forbidden) return toToolJsonValue(forbidden);

      if (ctx.confirmedAt === undefined) {
        return toToolJsonValue(
          toolError(
            'confirmation_required',
            'Explicit user confirmation is required before calling a service route.',
            {
              hints: [
                'Present the confirmation prompt to the user first and execute only after confirmation succeeds.',
              ],
            },
          ),
        );
      }

      try {
        const checked = await validateAndResolve(args, ctx.signal);
        if (!checked.ok) {
          return toToolJsonValue(
            toolError(checked.code, checked.message, {
              hints: checked.hints,
              details: checked.details,
            }),
          );
        }

        const key = routeSnapshotKey(
          ctx,
          checked.service,
          checked.resolved.context.name,
          checked.resolved.route.name,
          checked.payloadFingerprint,
        );
        const snapshot = snapshots.consume(key);
        if (!snapshot) {
          return toToolJsonValue(
            toolError(
              'stale_confirmation',
              'Confirmation snapshot is missing or expired. Request confirmation again.',
              {
                hints: [
                  'Request a fresh confirmation prompt with the intended route arguments before calling execute.',
                ],
              },
            ),
          );
        }

        const matchesSnapshot =
          ctx.confirmedAt >= snapshot.shownAt &&
          snapshot.service === checked.service &&
          snapshot.context === checked.resolved.context.name &&
          snapshot.route === checked.resolved.route.name &&
          snapshot.method === checked.resolved.route.route.method &&
          snapshot.payloadFingerprint === checked.payloadFingerprint &&
          snapshot.shown === shownRequest(checked.sent);
        if (!matchesSnapshot) {
          return toToolJsonValue(
            toolError(
              'stale_confirmation',
              'Service route arguments changed after user confirmation. Aborting call.',
              {
                hints: [
                  'Re-run confirmation with the exact updated arguments and obtain fresh user approval.',
                ],
              },
            ),
          );
        }

        const endpoint = registry.resolve(checked.service);
        if (!endpoint.ok) {
          return toToolJsonValue(endpoint.error);
        }

        const routesClient = new ServiceRoutes(
          registry.clientOptionsOf(
            endpoint.endpoint,
            endpoint.endpoint.routesBasePath,
          ),
          {
            manifest: checked.manifest,
            ...(endpoint.endpoint.routeNumbers === undefined
              ? {}
              : { textNumbers: endpoint.endpoint.routeNumbers }),
          },
        );
        const requestId = newRequestId();
        const rawData = await routesClient.call(
          checked.resolved.context.name,
          checked.resolved.route.name,
          {
            ...(checked.pathParams === undefined
              ? {}
              : { path: checked.pathParams }),
            ...(checked.query === undefined ? {} : { query: checked.query }),
            ...(checked.body === undefined ? {} : { body: checked.body }),
          },
          { signal: ctx.signal, requestId },
        );

        const redacted =
          rawData === undefined
            ? null
            : redactToolValue(toToolJsonValue(rawData));
        const envelope: ToolJsonObject = {
          ok: true,
          service: checked.service,
          context: checked.resolved.context.name,
          route: checked.resolved.route.name,
          method: checked.resolved.route.route.method,
          requestId,
          data: redacted,
          outputTruncated: false,
        };
        if (jsonByteLength(envelope) <= maxBytes) {
          return envelope;
        }
        return {
          ok: true,
          service: checked.service,
          context: checked.resolved.context.name,
          route: checked.resolved.route.name,
          method: checked.resolved.route.route.method,
          requestId,
          data: truncateTextToBudget(
            JSON.stringify(redacted),
            Math.max(256, maxBytes - 512),
          ),
          outputTruncated: true,
        };
      } catch (error) {
        return toToolJsonValue(
          enrichClientError(formatClientError(error, ctx.signal)),
        );
      }
    },
  };
}
