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

import { type Manifest, newRequestId } from '@ahoo-wang/wow-client';
import {
  type ServiceRouteNumbers,
  ServiceRoutes,
} from '@ahoo-wang/wow-client/routes';
import {
  DEFAULT_MAX_OUTPUT_BYTES,
  jsonByteLength,
  toToolJsonValue,
  truncateTextToBudget,
} from '../core/budget.js';
import {
  type ConfirmedPlanOutcome,
  defineConfirmedTool,
} from '../core/confirmedTool.js';
import type {
  ToolJsonObject,
  ToolJsonValue,
  WowTool,
  WowToolErrorCode,
} from '../core/contract.js';
import { ownValue } from '../core/ownKeys.js';
import { stableFingerprint } from '../core/snapshots.js';
import {
  confirmationBodyBound,
  routeSent,
  shownRequest,
} from './confirmationContent.js';
import { isPlainObject } from './descriptorValidation.js';
import {
  answerNumbers,
  parameterIssue,
  sentNumbers,
  sentText,
} from './exactNumbers.js';
import { enrichClientError, suggestClosestNames } from './errorHints.js';
import { readOptions } from './readOptions.js';
import { redactToolValue } from './redact.js';
import { findManifestRoute } from './registryPolicies.js';
import {
  failRoute,
  normalizeRouteName,
  parseScalarRecord,
  type RouteConfirmationSnapshot,
  ROUTES_DISCOVER_HINT,
  routeSnapshotKey,
  undeclaredKeys,
  WOW_ROUTE_PARAMETERS,
} from './routeHelpers.js';
import {
  formatClientError,
  isAccessAllowed,
  rejectForbiddenArgs,
  type ResolvedManifestRoute,
  type ServiceRegistry,
  toolError,
} from './serviceRegistry.js';
import { SentWrites } from './sentWrites.js';
import {
  buildRouteConfirmationPrompt,
  buildRouteUnavailablePrompt,
  type ToolLocale,
} from './titles.js';
import type { WowCatalogAccessSubject, WowRoutePolicy } from './types.js';

/** Scalars as a URL writes them: `5` and `"5"` are one. */
function asSent(
  params: Readonly<Record<string, string | number | boolean>> = {},
): Record<string, string> {
  return Object.fromEntries(
    Object.entries(params).map(([name, value]) => [name, String(value)]),
  );
}

interface ValidatedRoute {
  readonly ok: true;
  readonly service: string;
  readonly manifest: Manifest;
  readonly resolved: ResolvedManifestRoute;
  readonly pathParams?: Record<string, string | number | boolean>;
  readonly query?: Record<string, string | number | boolean>;
  readonly body?: ToolJsonObject;
  /** Which text goes out as the number it spells, and which number comes back as its text. */
  readonly numbers: ServiceRouteNumbers;
  readonly payloadFingerprint: string;
  readonly sent: Extract<ReturnType<typeof routeSent>, { ok: true }>;
}

type FrozenRoute = Omit<RouteConfirmationSnapshot, 'shownAt'>;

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
  const locale: ToolLocale = options?.locale ?? 'en';
  const maxBodyBytes = confirmationBodyBound(policy.maxConfirmationBodyBytes);

  const validateAndResolve = async (
    args: ToolJsonObject,
    signal?: AbortSignal,
  ): Promise<
    | ValidatedRoute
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
    const found = findManifestRoute(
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

    for (const param of declared) {
      const [record, label] =
        param.in === 'path'
          ? [pathParsed.record, 'pathParams']
          : [queryParsed.record, 'query'];
      const issue = parameterIssue(
        record && ownValue(record, param.name),
        param.schema,
        manifest.$defs,
        `${label}.${param.name}`,
      );
      if (issue)
        return failRoute('validation_failed', issue, ROUTES_DISCOVER_HINT);
    }
    const given = ownValue(
      serviceResolved.endpoint.routeNumbers ?? {},
      `${found.context.name}.${found.route.name}`,
    );
    const request = sentNumbers(
      body ?? {},
      found.route.request,
      manifest.$defs,
      given?.request,
    );
    if (!request.ok) {
      return failRoute(
        'validation_failed',
        request.issues.join(' '),
        ROUTES_DISCOVER_HINT,
        { issues: [...request.issues] },
      );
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
      numbers: {
        request: request.marks,
        response:
          given?.response ??
          answerNumbers(found.route.response, manifest.$defs),
      },
      payloadFingerprint,
      sent,
    };
  };

  const writes = new SentWrites();

  return defineConfirmedTool<ToolJsonObject, ValidatedRoute, FrozenRoute>({
    name: 'wow_service_route',
    title: 'Call Wow Service Route',
    description:
      'Call an allowlisted custom Wow service route declared in the Manifest via ServiceRoutes.call with explicit user confirmation.',
    domain: 'wow',
    risk: 'confirm',
    parameters: WOW_ROUTE_PARAMETERS,
    now: options?.now,
    ttlMs: options?.confirmationTtlMs,
    abortedMessage: 'Service route call was aborted.',
    abortedHint: 'Request was cancelled by the caller.',
    confirmationRequiredMessage:
      'Explicit user confirmation is required before calling a service route.',
    confirmationRequiredHint:
      'Present the confirmation prompt to the user first and execute only after confirmation succeeds.',
    staleMissingMessage:
      'Confirmation snapshot is missing or expired. Request confirmation again.',
    staleMissingHint:
      'Request a fresh confirmation prompt with the intended route arguments before calling execute.',
    staleChangedMessage:
      'Service route arguments changed after user confirmation. Aborting call.',
    staleHint:
      'Re-run confirmation with the exact updated arguments and obtain fresh user approval.',

    beforeExecute: args => {
      const forbidden = rejectForbiddenArgs(args);
      return forbidden
        ? (toToolJsonValue(forbidden) as ToolJsonObject)
        : undefined;
    },

    plan: async (
      args,
      ctx,
      phase,
    ): Promise<ConfirmedPlanOutcome<ValidatedRoute>> => {
      let checked: Awaited<ReturnType<typeof validateAndResolve>>;
      try {
        checked = await validateAndResolve(args, ctx.signal);
      } catch (error) {
        const formatted = formatClientError(error, ctx.signal);
        if (phase === 'execute') {
          return {
            ok: false,
            code: formatted.code,
            message: formatted.message,
            error: toToolJsonValue(
              enrichClientError(formatted),
            ) as ToolJsonObject,
          };
        }
        return {
          ok: false,
          code: formatted.code,
          message: formatted.message,
        };
      }
      if (!checked.ok) {
        return {
          ok: false,
          code: checked.code as WowToolErrorCode,
          message: checked.message,
          error: toToolJsonValue(
            toolError(checked.code as WowToolErrorCode, checked.message, {
              hints: checked.hints,
              details: checked.details,
            }),
          ) as ToolJsonObject,
        };
      }
      return { ok: true, plan: checked };
    },

    fallbackKey: (_args, checked, ctx) =>
      routeSnapshotKey(
        ctx,
        checked.service,
        checked.resolved.context.name,
        checked.resolved.route.name,
        checked.payloadFingerprint,
      ),

    freeze: checked => ({
      service: checked.service,
      context: checked.resolved.context.name,
      route: checked.resolved.route.name,
      method: checked.resolved.route.route.method,
      payloadFingerprint: checked.payloadFingerprint,
      shown: shownRequest(checked.sent),
    }),

    matches: (snapshot, checked) =>
      snapshot.service === checked.service &&
      snapshot.context === checked.resolved.context.name &&
      snapshot.route === checked.resolved.route.name &&
      snapshot.method === checked.resolved.route.route.method &&
      snapshot.payloadFingerprint === checked.payloadFingerprint &&
      snapshot.shown === shownRequest(checked.sent),

    prompt: (checked, args) => {
      const summary =
        typeof args.summary === 'string' && args.summary.trim() !== ''
          ? args.summary.trim()
          : undefined;
      return buildRouteConfirmationPrompt(locale, {
        service: checked.service,
        routeKey: checked.resolved.key,
        method: checked.resolved.route.route.method,
        target: checked.sent.target,
        summary,
        body: checked.sent.body,
      });
    },

    unavailablePrompt: reason => buildRouteUnavailablePrompt(locale, reason),

    execute: async (_args, ctx, checked) => {
      try {
        const endpoint = registry.resolve(checked.service);
        if (!endpoint.ok) {
          return toToolJsonValue(endpoint.error) as ToolJsonObject;
        }

        const routesClient = new ServiceRoutes(
          registry.clientOptionsOf(
            endpoint.endpoint,
            endpoint.endpoint.routesBasePath,
          ),
          {
            manifest: checked.manifest,
            textNumbers: {
              [`${checked.resolved.context.name}.${checked.resolved.route.name}`]:
                checked.numbers,
            },
          },
        );
        const call = async (requestId: string): Promise<ToolJsonObject> => {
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
            { ...readOptions(ctx.signal), requestId },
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
        };
        // A read has no outcome to lose.
        if (checked.resolved.route.route.method === 'GET')
          return await call(newRequestId());
        return await writes.send({
          kind: 'route',
          identity: {
            conversation: ctx.conversationId,
            service: checked.service,
            route: checked.resolved.key,
            pathParams: asSent(checked.pathParams),
            query: asSent(checked.query),
            body:
              checked.body &&
              sentText(checked.body, checked.numbers.request ?? {}),
          },
          signal: ctx.signal,
          call: async requestId => ({
            output: await call(requestId),
            decided: true,
          }),
        });
      } catch (error) {
        return toToolJsonValue(
          enrichClientError(formatClientError(error, ctx.signal)),
        ) as ToolJsonObject;
      }
    },
  });
}
