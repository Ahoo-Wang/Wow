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

import { toToolJsonValue } from '../core/budget.js';
import type { ToolJsonValue } from '../core/contract.js';
import { ownValue, setOwnKey } from '../core/ownKeys.js';
import { isPlainObject } from './descriptorValidation.js';

/**
 * What this package knows of the dialect a Manifest's `$defs` are written in
 * (`SchemaDialect` of the `manifest` module): which keywords hold schemas,
 * and what a reference is. Every other keyword holds a value, and a value
 * spelled like a reference is that value (#7798).
 */

/** The definitions of a Manifest, by key. */
export type ManifestDefinitions = Readonly<
  Record<string, Readonly<Record<string, unknown>>>
>;

/** How a keyword holds the schemas it holds: one, a list, or one a name. */
const SCHEMA_KEYWORDS: ReadonlyMap<string, 'one' | 'list' | 'named'> = new Map([
  ['items', 'one'],
  ['additionalProperties', 'one'],
  ['prefixItems', 'list'],
  ['allOf', 'list'],
  ['anyOf', 'list'],
  ['oneOf', 'list'],
  ['properties', 'named'],
]);

const DEFS_PREFIX = '#/$defs/';

/**
 * The most definitions written out in one schema, since definitions that name
 * each other twice double at each step down. The largest command of this
 * repository's services writes out ten.
 */
const MAX_INLINED_DEFINITIONS = 256;

/** The `$defs` key `schema` refers to by its `$ref`, if it refers to one. */
export function definitionKeyOf(schema: object): string | undefined {
  const ref = (schema as { readonly $ref?: unknown }).$ref;
  return typeof ref === 'string' && ref.startsWith(DEFS_PREFIX)
    ? ref.slice(DEFS_PREFIX.length)
    : undefined;
}

/**
 * `schema` with each definition it refers to written out in its place, for a
 * reader that has no `$defs`. A keyword beside a `$ref` holds together with
 * the definition, so both are kept, the definition as a part of `allOf`. A
 * reference that cannot be written out (to a definition being written out
 * already, to a missing one, or past the bound) stays as it is.
 *
 * As the schema of an `'input'`, no `required` names a computed property
 * (`readOnly`), which a caller does not send (D460).
 */
export function resolveManifestSchema(
  schema: unknown,
  defs: ManifestDefinitions,
  direction: 'input' | 'output',
): ToolJsonValue {
  let left = MAX_INLINED_DEFINITIONS;

  const resolve = (node: unknown, open: ReadonlySet<string>): ToolJsonValue => {
    if (!isPlainObject(node)) return toToolJsonValue(node);
    const written: Record<string, ToolJsonValue> = {};
    for (const [keyword, held] of Object.entries(node)) {
      if (keyword === '$ref' || held === undefined) continue;
      const kept = keyword === 'required' ? requiredOf(node) : held;
      if (kept !== undefined) {
        setOwnKey(
          written,
          keyword,
          resolveHeld(keyword, kept, child => resolve(child, open)),
        );
      }
    }
    if (node.$ref === undefined) return written;
    const key = definitionKeyOf(node);
    const definition = key === undefined ? undefined : ownValue(defs, key);
    if (key === undefined || !definition || open.has(key) || left === 0) {
      return { $ref: toToolJsonValue(node.$ref), ...written };
    }
    left -= 1;
    const named = resolve(definition, new Set(open).add(key));
    if (Object.keys(written).length === 0) return named;
    const parts = Array.isArray(written.allOf) ? written.allOf : [];
    return { ...written, allOf: [...parts, named] };
  };

  /** The `required` of `node`; none, as an input, when it named computed properties alone. */
  const requiredOf = (node: Readonly<Record<string, unknown>>): unknown => {
    const { required, properties } = node;
    if (direction === 'output' || !Array.isArray(required)) return required;
    const sent = required.filter(
      name =>
        typeof name !== 'string' ||
        !isPlainObject(properties) ||
        !isComputed(ownValue(properties, name), defs),
    );
    return sent.length === 0 && required.length > 0 ? undefined : sent;
  };

  return resolve(schema, new Set());
}

/** What `keyword` holds, each schema in it as `resolve` answers it. */
function resolveHeld(
  keyword: string,
  held: unknown,
  resolve: (schema: unknown) => ToolJsonValue,
): ToolJsonValue {
  const how = SCHEMA_KEYWORDS.get(keyword);
  if (how === 'one') return resolve(held);
  if (how === 'list' && Array.isArray(held)) return held.map(resolve);
  if (how === 'named' && isPlainObject(held)) {
    const named: Record<string, ToolJsonValue> = {};
    for (const [name, schema] of Object.entries(held)) {
      setOwnKey(named, name, resolve(schema));
    }
    return named;
  }
  return toToolJsonValue(held);
}

/**
 * What a value has to meet at the place of `schema`, taken apart: the
 * schema's own keywords, the definition it refers to, and each part of its
 * `allOf`, which all hold together. The keys met are added to `met`, and a
 * definition met already says nothing new.
 */
export function schemaPartsOf(
  schema: unknown,
  defs: ManifestDefinitions,
  met: Set<string> = new Set(),
): Readonly<Record<string, unknown>>[] {
  if (!isPlainObject(schema)) return [];
  const parts: Readonly<Record<string, unknown>>[] = [schema];
  const key = definitionKeyOf(schema);
  if (key !== undefined && !met.has(key)) {
    met.add(key);
    parts.push(...schemaPartsOf(ownValue(defs, key), defs, met));
  }
  if (Array.isArray(schema.allOf)) {
    for (const part of schema.allOf) {
      parts.push(...schemaPartsOf(part, defs, met));
    }
  }
  return parts;
}

/** Whether `property` is computed: written by the service, never sent to it (D460). */
export function isComputed(
  property: unknown,
  defs: ManifestDefinitions,
): boolean {
  return schemaPartsOf(property, defs).some(part => part.readOnly === true);
}
