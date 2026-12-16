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
  ToolConfirmationLine,
  ToolConfirmationPrompt,
  ToolConfirmDecision,
  ToolJsonObject,
  ToolJsonValue,
  ToolSchemaObject,
  WowTool,
} from '../dsl/toolContract.js';
import { newRequestId } from '../http.js';
import type { Manifest } from '../manifestTypes.js';
import { ServiceRoutes } from '../routes.js';
import {
  DEFAULT_MAX_OUTPUT_BYTES,
  jsonByteLength,
  toToolJsonValue,
  truncateTextToBudget,
} from './budget.js';
import { isPlainObject } from './descriptorValidation.js';
import { redactToolValue } from './redact.js';
import {
  formatClientError,
  isAccessAllowed,
  rejectForbiddenArgs,
  type ResolvedManifestRoute,
  type ServiceRegistry,
  toolError,
} from './serviceRegistry.js';
import {
  ConfirmationSnapshotStore,
  snapshotKeyOf,
  stableFingerprint,
} from './snapshots.js';
import type { WowCatalogAccessSubject, WowRoutePolicy } from './types.js';

interface RouteConfirmationSnapshot {
  readonly service: string;
  readonly context: string;
  readonly route: string;
  readonly method: string;
  readonly payloadFingerprint: string;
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
    out[k] = v;
  }
  return { ok: true, record: out };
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
  },
): WowTool {
  const maxBytes = options?.maxOutputBytes ?? DEFAULT_MAX_OUTPUT_BYTES;
  const now = options?.now ?? Date.now;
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
      }
    | { readonly ok: false; readonly code: string; readonly message: string }
  > => {
    const forbidden = rejectForbiddenArgs(args);
    if (forbidden) {
      return { ok: false, code: forbidden.code, message: forbidden.message };
    }
    const context = args.context;
    const route = args.route;
    if (typeof context !== 'string' || context.trim() === '') {
      return {
        ok: false,
        code: 'invalid_arguments',
        message: '"context" must be a non-empty string.',
      };
    }
    if (typeof route !== 'string' || route.trim() === '') {
      return {
        ok: false,
        code: 'invalid_arguments',
        message: '"route" must be a non-empty string.',
      };
    }

    const routeKey = `${context}:${route}`;
    if (!policy.allowedRoutes.includes(routeKey)) {
      return {
        ok: false,
        code: 'not_allowed',
        message: `Service route "${routeKey}" is not in allowedRoutes.`,
      };
    }

    const pathParsed = parseScalarRecord(args.pathParams, 'pathParams');
    if (!pathParsed.ok) {
      return {
        ok: false,
        code: 'invalid_arguments',
        message: pathParsed.message,
      };
    }
    const queryParsed = parseScalarRecord(args.query, 'query');
    if (!queryParsed.ok) {
      return {
        ok: false,
        code: 'invalid_arguments',
        message: queryParsed.message,
      };
    }
    if (args.body !== undefined && !isPlainObject(args.body)) {
      return {
        ok: false,
        code: 'invalid_arguments',
        message: '"body" must be a JSON object.',
      };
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
      };
    }

    const manifest = await registry.getManifestOrUndefined(
      serviceResolved.name,
      signal,
    );
    if (manifest === undefined) {
      return {
        ok: false,
        code: 'disabled',
        message: `Runtime manifest fetch is disabled for service "${serviceResolved.name}" and no static manifest was provided.`,
      };
    }
    const found = registry.findRoute(
      serviceResolved.name,
      manifest,
      context,
      route,
    );
    if (!found) {
      return {
        ok: false,
        code: 'not_found',
        message: `Service route "${routeKey}" was not found in service "${serviceResolved.name}".`,
      };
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
      return {
        ok: false,
        code: 'forbidden',
        message: `Access denied to service route "${found.key}" in service "${serviceResolved.name}".`,
      };
    }

    if (
      found.route.route.method !== 'GET' &&
      policy.allowWriteMethods !== true
    ) {
      return {
        ok: false,
        code: 'forbidden',
        message: `Service route "${routeKey}" uses ${found.route.route.method}, which requires allowWriteMethods: true.`,
      };
    }

    for (const param of found.route.parameters ?? []) {
      if (param.in === 'path' && param.required) {
        if (pathParsed.record?.[param.name] === undefined) {
          return {
            ok: false,
            code: 'validation_failed',
            message: `Missing required path parameter "${param.name}" for route "${routeKey}".`,
          };
        }
      }
      if (param.in === 'query' && param.required) {
        if (queryParsed.record?.[param.name] === undefined) {
          return {
            ok: false,
            code: 'validation_failed',
            message: `Missing required query parameter "${param.name}" for route "${routeKey}".`,
          };
        }
      }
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
    };
  };

  return {
    name: 'wow_service_route',
    title: 'Call Wow Service Route',
    description:
      'Call an allowlisted custom Wow service route declared in the Manifest via ServiceRoutes.call with explicit user confirmation.',
    domain: 'wow',
    safety: 'write',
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
      const checked = await validateAndResolve(args, ctx.signal);
      if (!checked.ok) {
        return {
          title: 'Service route cannot be called',
          lines: [{ label: 'Reason', value: checked.message }],
          tone: 'danger',
        };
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
          shownAt: now(),
        },
        ctx.signal,
      );

      const summary =
        typeof args.summary === 'string' && args.summary.trim() !== ''
          ? args.summary.trim()
          : undefined;
      const lines: ToolConfirmationLine[] = [
        { label: 'Service', value: checked.service },
        { label: 'Route', value: checked.resolved.key },
        {
          label: 'Endpoint',
          value: `${method} ${checked.resolved.route.route.path}`,
        },
        ...(summary === undefined
          ? []
          : [{ label: 'Summary', value: summary }]),
        ...(checked.body === undefined
          ? []
          : [
              {
                label: 'Body',
                value: truncateTextToBudget(
                  JSON.stringify(redactToolValue(checked.body)),
                  512,
                ),
              },
            ]),
      ];

      return {
        title: `Call service route: ${checked.resolved.key}`,
        lines,
        allowLabel: 'Call route',
        tone: method === 'DELETE' ? 'danger' : 'default',
      };
    },

    async execute(args, ctx): Promise<ToolJsonValue> {
      const forbidden = rejectForbiddenArgs(args);
      if (forbidden) return toToolJsonValue(forbidden);

      if (ctx.confirmedAt === undefined) {
        return toToolJsonValue(
          toolError(
            'confirmation_required',
            'Explicit user confirmation is required before calling a service route.',
          ),
        );
      }

      try {
        const checked = await validateAndResolve(args, ctx.signal);
        if (!checked.ok) {
          return toToolJsonValue(toolError(checked.code, checked.message));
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
            ),
          );
        }

        const matchesSnapshot =
          ctx.confirmedAt >= snapshot.shownAt &&
          snapshot.service === checked.service &&
          snapshot.context === checked.resolved.context.name &&
          snapshot.route === checked.resolved.route.name &&
          snapshot.method === checked.resolved.route.route.method &&
          snapshot.payloadFingerprint === checked.payloadFingerprint;
        if (!matchesSnapshot) {
          return toToolJsonValue(
            toolError(
              'stale_confirmation',
              'Service route arguments changed after user confirmation. Aborting call.',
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
        return toToolJsonValue(formatClientError(error, ctx.signal));
      }
    },
  };
}
