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

import type { RouteParameterManifest } from '@ahoo-wang/wow-client';
import type { ToolJsonValue, ToolSchemaObject } from '../core/contract.js';
import { setOwnKey } from '../core/ownKeys.js';
import { snapshotKeyOf } from '../core/snapshots.js';
import { isPlainObject } from './descriptorValidation.js';
import { normalizeModelName } from './registryErrors.js';

export interface RouteConfirmationSnapshot {
  readonly service: string;
  readonly context: string;
  readonly route: string;
  readonly method: string;
  readonly payloadFingerprint: string;
  /** What the prompt showed of the request: its target and body. */
  readonly shown: string;
  readonly shownAt: number;
}

export const WOW_ROUTE_PARAMETERS: ToolSchemaObject = {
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
      description:
        'Path variable values filling `{name}` placeholders. Pass a wide id or integer, and the digits of every int64/bigint/decimal value, as a string ("42").',
    },
    query: {
      type: 'object',
      additionalProperties: { type: ['string', 'number', 'boolean'] },
      description:
        'Optional query string parameters. Pass a wide id or integer, and the digits of every int64/bigint/decimal value, as a string ("42").',
    },
    body: {
      type: 'object',
      description:
        'Optional JSON request body for non-GET routes. Pass the digits of every int64/bigint/decimal value, or integer without a format where no text may stand too, as a string ("19.90").',
    },
    summary: {
      type: 'string',
      maxLength: 200,
      description: 'Short user-facing summary of the intent for confirmation.',
    },
  },
};

export const ROUTES_DISCOVER_HINT =
  'Call catalog_discover(action: "routes") to verify { context, route } and parameters.';

export function failRoute(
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

export function parseScalarRecord(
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
export function undeclaredKeys(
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

export function normalizeRouteName(context: string, route: string): string {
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

export function routeSnapshotKey(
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
