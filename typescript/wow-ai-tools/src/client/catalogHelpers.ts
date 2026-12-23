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
  jsonByteLength,
  toToolJsonValue,
  truncateTextToBudget,
} from '../core/budget.js';
import type {
  ToolJsonObject,
  ToolJsonValue,
  WowCatalogScope,
} from '../core/contract.js';
import { isPlainObject } from './descriptorValidation.js';
import { mayBe, takesDigits } from './exactNumbers.js';
import { type HeldSchema, heldSchemas } from './manifestSchema.js';
import type { ServiceRegistry } from './serviceRegistry.js';
import type { WowCatalogAccessSubject } from './types.js';

export function commandAccessSubject(
  service: string,
  context: string,
  fullName: string,
  aggregate?: string,
): WowCatalogAccessSubject {
  return {
    kind: 'command',
    service,
    context,
    ...(aggregate === undefined ? {} : { aggregate }),
    name: fullName,
    id: fullName,
  };
}

export const VALID_CATALOG_SCOPES: ReadonlySet<string> =
  new Set<WowCatalogScope>([
    'contexts',
    'aggregates',
    'commands',
    'datasets',
    'routes',
    'all',
  ]);

export const DEFAULT_LIST_LIMIT = 30;
export const MAX_LIST_LIMIT = 100;

export function matchesKeyword(
  keyword: string | undefined,
  ...parts: (string | readonly string[] | null | undefined)[]
): boolean {
  if (!keyword) return true;
  const needle = keyword.toLowerCase();
  for (const part of parts) {
    if (typeof part === 'string' && part.toLowerCase().includes(needle)) {
      return true;
    }
    if (
      Array.isArray(part) &&
      part.some(item => item.toLowerCase().includes(needle))
    ) {
      return true;
    }
  }
  return false;
}

export function clampLimit(limit: number | undefined): number {
  if (typeof limit !== 'number' || !Number.isFinite(limit)) {
    return DEFAULT_LIST_LIMIT;
  }
  return Math.max(1, Math.min(MAX_LIST_LIMIT, Math.trunc(limit)));
}

/**
 * Where `schema`, its definitions written out, holds a number a double may
 * not: `a.b`, `a[]` for each item, `a[1]` for the item at a position and
 * `a{}` for each value of a map, as the Manifest's tools mark them.
 *
 * @param text - Whether a text may stand at `path` too, in this schema or in
 *   another alternative of the place
 */
export function exactNumberPathsFromSchema(
  schema: ToolJsonValue,
  path = '',
  seen: Set<string> = new Set(),
  text = mayBe(['string'], [schema], {}),
): string[] {
  if (!isPlainObject(schema)) return [];
  const out: string[] = [];
  if (path !== '' && takesDigits(schema, text) && !seen.has(path)) {
    seen.add(path);
    out.push(path);
  }
  for (const held of heldSchemas(schema)) {
    const at = heldPath(path, held);
    out.push(
      ...exactNumberPathsFromSchema(
        held.schema as ToolJsonValue,
        at,
        seen,
        at === path ? text : undefined,
      ),
    );
  }
  return out;
}

function heldPath(path: string, { keyword, at }: HeldSchema): string {
  switch (keyword) {
    case 'properties':
      return path === '' ? `${at}` : `${path}.${at}`;
    case 'items':
      return `${path}[]`;
    case 'prefixItems':
      return `${path}[${at}]`;
    case 'additionalProperties':
      return `${path}{}`;
    default:
      return path;
  }
}

export function fitCommandSchemaPayload(
  base: ToolJsonObject,
  resolvedSchema: ToolJsonValue,
  maxBytes: number,
): ToolJsonObject {
  const full: ToolJsonObject = {
    ...base,
    schema: resolvedSchema,
    outputTruncated: false,
  };
  if (jsonByteLength(full) <= maxBytes) {
    return full;
  }
  const baseBytes = jsonByteLength({
    ...base,
    schema: '',
    warnings: [
      'Command JSON Schema was truncated to fit the output byte budget.',
    ],
    outputTruncated: true,
  });
  const schemaBudget = Math.max(128, maxBytes - baseBytes);
  return {
    ...base,
    schema: truncateTextToBudget(JSON.stringify(resolvedSchema), schemaBudget),
    warnings: [
      'Command JSON Schema was truncated to fit the output byte budget.',
    ],
    outputTruncated: true,
  };
}

/** Resolves the target service name(s) for a catalog query. */
export function resolveCatalogServices(
  registry: ServiceRegistry,
  service?: string,
):
  | { readonly ok: true; readonly names: readonly string[] }
  | { readonly ok: false; readonly error: ToolJsonObject } {
  if (service !== undefined) {
    const resolved = registry.resolve(service);
    if (!resolved.ok) {
      return {
        ok: false,
        error: toToolJsonValue(resolved.error) as ToolJsonObject,
      };
    }
    return { ok: true, names: [resolved.name] };
  }
  return { ok: true, names: registry.serviceNames };
}
