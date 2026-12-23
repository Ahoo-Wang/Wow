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

/** A schema's own keywords, one part of what a value has to meet at its place. */
export type SchemaPart = Readonly<Record<string, unknown>>;

/** How a keyword holds the schemas it holds: one, a list, or one a name. */
const SCHEMA_KEYWORDS: ReadonlyMap<string, 'one' | 'list' | 'named'> = new Map([
  ['items', 'one'],
  ['additionalProperties', 'one'],
  ['propertyNames', 'one'],
  ['prefixItems', 'list'],
  ['allOf', 'list'],
  ['anyOf', 'list'],
  ['oneOf', 'list'],
  ['properties', 'named'],
]);

/** The keywords whose schemas are alternatives of the value they stand at. */
const ALTERNATIVES: ReadonlySet<string> = new Set(['anyOf', 'oneOf']);

/** The formats of a number a double may not hold, which is sent as text. */
export const EXACT_NUMBER_FORMATS: ReadonlySet<string> = new Set([
  'int64',
  'bigint',
  'decimal',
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
 * As the schema of an `'input'`, a `required` names what a caller sends
 * alone ({@link requiredOf}).
 */
export function resolveManifestSchema(
  schema: unknown,
  defs: ManifestDefinitions,
  direction: 'input' | 'output',
): ToolJsonValue {
  let left = MAX_INLINED_DEFINITIONS;

  /** `node` written out; `place` is what a value has to meet where it stands. */
  const resolve = (
    node: unknown,
    open: ReadonlySet<string>,
    place: readonly SchemaPart[] = schemaPartsOf(node, defs),
  ): ToolJsonValue => {
    if (!isPlainObject(node)) return toToolJsonValue(node);
    const written: Record<string, ToolJsonValue> = {};
    for (const [keyword, held] of Object.entries(node)) {
      if (keyword === '$ref' || held === undefined) continue;
      const kept = keyword === 'required' ? askedOf(node, place) : held;
      if (kept === undefined) continue;
      const child = (part: unknown) =>
        keyword === 'allOf'
          ? resolve(part, open, place)
          : ALTERNATIVES.has(keyword)
            ? resolve(part, open, [...place, ...schemaPartsOf(part, defs)])
            : resolve(part, open);
      setOwnKey(written, keyword, resolveHeld(keyword, kept, child));
    }
    if (node.$ref === undefined) return written;
    const key = definitionKeyOf(node);
    const definition = key === undefined ? undefined : ownValue(defs, key);
    if (key === undefined || !definition || open.has(key) || left === 0) {
      return { $ref: toToolJsonValue(node.$ref), ...written };
    }
    left -= 1;
    const named = resolve(definition, new Set(open).add(key), place);
    if (Object.keys(written).length === 0) return named;
    const parts = Array.isArray(written.allOf) ? written.allOf : [];
    return { ...written, allOf: [...parts, named] };
  };

  /** The `required` of `node`; none, as an input, when it asks a caller for nothing. */
  const askedOf = (node: SchemaPart, place: readonly SchemaPart[]): unknown => {
    if (direction === 'output') return node.required;
    const asked = requiredOf(node, place, defs);
    return asked.length === 0 ? undefined : asked;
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

/** A schema that another holds, by the keyword and the name or position it has there. */
export interface HeldSchema {
  readonly keyword: string;
  readonly at: string | number;
  readonly schema: unknown;
}

/** The schemas `schema` holds, in the order it is written in. */
export function heldSchemas(schema: SchemaPart): HeldSchema[] {
  return Object.entries(schema).flatMap(([keyword, held]): HeldSchema[] => {
    const how = SCHEMA_KEYWORDS.get(keyword);
    if (how === 'one') return [{ keyword, at: '', schema: held }];
    if (how === 'list' && Array.isArray(held)) {
      return held.map((item, at) => ({ keyword, at, schema: item }));
    }
    if (how === 'named' && isPlainObject(held)) {
      return Object.entries(held).map(([at, item]) => ({
        keyword,
        at,
        schema: item,
      }));
    }
    return [];
  });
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
): SchemaPart[] {
  if (!isPlainObject(schema)) return [];
  const parts: SchemaPart[] = [schema];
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

/** Whether `property` is computed: written by the service, never read by it. */
export function isComputed(
  property: unknown,
  defs: ManifestDefinitions,
): boolean {
  return schemaPartsOf(property, defs).some(part => part.readOnly === true);
}

/**
 * The names `part` requires of a caller, `place` being the parts that hold
 * together with it, itself among them. A computed property is none (D460):
 * one the part itself has so, or, where the part has none of the name, one
 * every other part that has it has so. A type id that a subtype computes
 * (`EXISTING_PROPERTY`) is asked for all the same, by the part beside the
 * subtype's own that gives it a constant; the subtype a value without a type
 * id is read as (`defaultImpl`) has no such `required`.
 */
export function requiredOf(
  part: SchemaPart,
  place: readonly SchemaPart[],
  defs: ManifestDefinitions,
): unknown[] {
  if (!Array.isArray(part.required)) return [];
  const own = computedNames([part], defs);
  const there = computedNames(place, defs);
  return part.required.filter(name => !own.has(name) && !there.has(name));
}

/** The properties that every one of `parts` that has them says are computed. */
function computedNames(
  parts: readonly SchemaPart[],
  defs: ManifestDefinitions,
): ReadonlySet<unknown> {
  const computed = new Set<unknown>();
  const sent = new Set<unknown>();
  for (const { properties } of parts) {
    if (!isPlainObject(properties)) continue;
    for (const [name, property] of Object.entries(properties)) {
      (isComputed(property, defs) ? computed : sent).add(name);
    }
  }
  for (const name of sent) computed.delete(name);
  return computed;
}
