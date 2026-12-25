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

/**
 * Read-only properties and input-required resolution of a Manifest's schemas,
 * matching Kotlin `SchemaProperties.readOnly` and `wow-ai-tools`
 * `manifestSchema` (`schemaPartsOf`, `isComputed`, `requiredOf`).
 */

import { type JsonSchema, isObject, schemaKey } from './document';
import type { DefinitionOf } from './writeOnly';

/**
 * Whether a property's schema is read-only: computed, written by the service
 * and never read back, resolved through `$ref` targets, `allOf` parts, and
 * single non-null `anyOf`/`oneOf` alternatives.
 */
export function isReadOnly(
  schema: unknown,
  definitionOf: DefinitionOf,
  seen: Set<string> = new Set(),
): boolean {
  if (!isObject(schema)) return false;
  if (schema.readOnly === true) return true;
  if (typeof schema.$ref === 'string') {
    const key = schemaKey(schema.$ref);
    if (key !== undefined && !seen.has(key)) {
      seen.add(key);
      const target = definitionOf(key);
      if (target !== undefined && isReadOnly(target, definitionOf, seen)) {
        return true;
      }
    }
  }
  if (
    Array.isArray(schema.allOf) &&
    schema.allOf.some(part => isReadOnly(part, definitionOf, seen))
  ) {
    return true;
  }
  for (const keyword of ['anyOf', 'oneOf'] as const) {
    const alternatives = schema[keyword];
    if (!Array.isArray(alternatives)) continue;
    const nonNull = alternatives.filter(alt => !isNullAlternative(alt));
    if (nonNull.length === 1 && isReadOnly(nonNull[0], definitionOf, seen)) {
      return true;
    }
  }
  return false;
}

/** Whether `node` is a null alternative by its `type`: `null`, or a list that names `null` alone. */
function isNullAlternative(node: unknown): boolean {
  if (!isObject(node)) return false;
  const type = node.type;
  if (type === 'null') return true;
  return (
    Array.isArray(type) && type.length > 0 && type.every(it => it === 'null')
  );
}

/**
 * The schema parts that hold together at `schema`: itself, its `$ref` targets
 * and its `allOf` parts, with cycle protection.
 */
export function schemaParts(
  schema: JsonSchema,
  definitionOf: DefinitionOf,
  met: Set<string> = new Set(),
  into: JsonSchema[] = [],
): JsonSchema[] {
  into.push(schema);
  if (typeof schema.$ref === 'string') {
    const key = schemaKey(schema.$ref);
    if (key !== undefined && !met.has(key)) {
      met.add(key);
      const target = definitionOf(key);
      if (target !== undefined) schemaParts(target, definitionOf, met, into);
    }
  }
  if (Array.isArray(schema.allOf)) {
    for (const part of schema.allOf) {
      if (isObject(part)) schemaParts(part, definitionOf, met, into);
    }
  }
  return into;
}

/**
 * The property names that every one of `parts` declaring them marks read-only.
 * A name declared non-read-only by any part (such as a subtype's
 * `EXISTING_PROPERTY` discriminator beside its class's `readOnly: true`
 * property) is excluded so it stays required in inputs.
 */
export function computedNames(
  parts: readonly JsonSchema[],
  definitionOf: DefinitionOf,
): ReadonlySet<string> {
  const computed = new Set<string>();
  const sent = new Set<string>();
  for (const part of parts) {
    if (!isObject(part.properties)) continue;
    for (const [name, property] of Object.entries(part.properties)) {
      (isReadOnly(property, definitionOf) ? computed : sent).add(name);
    }
  }
  for (const name of sent) computed.delete(name);
  return computed;
}

/**
 * The property names required across `place` at `position`: all `required`
 * names for `output`/`read`, and for `input` omitting any name that a part
 * itself marks read-only or that every part of `place` declaring it marks
 * read-only (preserving `EXISTING_PROPERTY` discriminators).
 */
export function requiredNames(
  place: readonly JsonSchema[],
  position: 'output' | 'input' | 'read',
  definitionOf: DefinitionOf,
): Set<string> {
  if (position !== 'input') {
    const names = new Set<string>();
    for (const part of place) {
      if (!Array.isArray(part.required)) continue;
      for (const name of part.required) {
        if (typeof name === 'string') names.add(name);
      }
    }
    return names;
  }
  const there = computedNames(place, definitionOf);
  const names = new Set<string>();
  for (const part of place) {
    if (!Array.isArray(part.required)) continue;
    const own = computedNames([part], definitionOf);
    for (const name of part.required) {
      if (typeof name === 'string' && !own.has(name) && !there.has(name)) {
        names.add(name);
      }
    }
  }
  return names;
}
