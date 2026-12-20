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

import type { WowCatalogScope } from '@ahoo-wang/wow-client/dsl';
import {
  jsonByteLength,
  toToolJsonValue,
  truncateTextToBudget,
} from '../core/budget.js';
import type { ToolJsonObject, ToolJsonValue } from '../core/contract.js';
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

export function exactNumberPathsFromSchema(
  schema: ToolJsonValue,
  prefix = '',
  seen: Set<string> = new Set(),
): string[] {
  if (schema === null || typeof schema !== 'object' || Array.isArray(schema)) {
    return [];
  }
  const obj = schema as ToolJsonObject;
  const out: string[] = [];
  const format = obj.format;
  if (
    prefix !== '' &&
    typeof format === 'string' &&
    (format === 'int64' || format === 'bigint' || format === 'decimal') &&
    !seen.has(prefix)
  ) {
    seen.add(prefix);
    out.push(prefix);
  }
  const props = obj.properties;
  if (props !== null && typeof props === 'object' && !Array.isArray(props)) {
    for (const [key, propSchema] of Object.entries(props)) {
      const next = prefix === '' ? key : `${prefix}.${key}`;
      out.push(...exactNumberPathsFromSchema(propSchema, next, seen));
    }
  }
  if (obj.items !== undefined) {
    const itemPrefix = prefix === '' ? '[]' : `${prefix}[]`;
    if (Array.isArray(obj.items)) {
      for (const itemSchema of obj.items) {
        out.push(...exactNumberPathsFromSchema(itemSchema, itemPrefix, seen));
      }
    } else {
      out.push(...exactNumberPathsFromSchema(obj.items, itemPrefix, seen));
    }
  }
  for (const unionKey of ['oneOf', 'anyOf', 'allOf'] as const) {
    const branches = obj[unionKey];
    if (Array.isArray(branches)) {
      for (const branch of branches) {
        out.push(...exactNumberPathsFromSchema(branch, prefix, seen));
      }
    }
  }
  return out;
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
