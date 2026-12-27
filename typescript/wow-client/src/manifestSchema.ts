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
 * Shared JSON Schema 2020-12 walker for Wow Manifest `$defs`: resolves `$ref`,
 * `allOf`, single non-null `anyOf`/`oneOf` alternatives, `readOnly` (computed)
 * properties, and input-required property names so `wow-generator` and
 * `wow-ai-tools` agree with Kotlin `SchemaProperties.readOnly`.
 */

/**
 * A JSON Schema object node of a Wow Manifest.
 *
 * @experimental
 */
export type ManifestSchemaObject = Readonly<Record<string, unknown>>;

/**
 * A Manifest's `$defs` table or a lookup function resolving `$defs` keys.
 *
 * @experimental
 */
export type ManifestSchemaDefs =
  | Readonly<Record<string, ManifestSchemaObject>>
  | ((key: string) => ManifestSchemaObject | undefined);

const DEFS_PREFIX = '#/$defs/';

function isRecord(value: unknown): value is ManifestSchemaObject {
  return typeof value === 'object' && value !== null && !Array.isArray(value);
}

function definitionKey(schema: ManifestSchemaObject): string | undefined {
  const ref = schema.$ref;
  return typeof ref === 'string' && ref.startsWith(DEFS_PREFIX)
    ? ref.slice(DEFS_PREFIX.length)
    : undefined;
}

function resolveDefinition(
  defs: ManifestSchemaDefs,
  key: string,
): ManifestSchemaObject | undefined {
  if (typeof defs === 'function') return defs(key);
  return Object.prototype.hasOwnProperty.call(defs, key)
    ? defs[key]
    : undefined;
}

/**
 * Whether `node` is a JSON Schema `null` alternative: `type: 'null'`, or a
 * non-empty `type` array whose entries are all `'null'`.
 *
 * @experimental
 */
export function isNullAlternative(node: unknown): boolean {
  if (!isRecord(node)) return false;
  const type = node.type;
  if (type === 'null') return true;
  return (
    Array.isArray(type) && type.length > 0 && type.every(it => it === 'null')
  );
}

function collectSchemaParts(
  schema: unknown,
  defs: ManifestSchemaDefs,
  met: Set<string>,
): ManifestSchemaObject[] {
  if (!isRecord(schema)) return [];
  const parts: ManifestSchemaObject[] = [schema];
  const key = definitionKey(schema);
  if (key !== undefined && !met.has(key)) {
    met.add(key);
    parts.push(...collectSchemaParts(resolveDefinition(defs, key), defs, met));
  }
  if (Array.isArray(schema.allOf)) {
    for (const part of schema.allOf) {
      parts.push(...collectSchemaParts(part, defs, met));
    }
  }
  return parts;
}

/**
 * Every schema part that holds together at `schema`: itself, its `#/$defs/`
 * `$ref` target, and each of its `allOf` parts, with cycle protection.
 *
 * @experimental
 */
export function schemaPartsOf(
  schema: unknown,
  defs: ManifestSchemaDefs,
): ManifestSchemaObject[] {
  return collectSchemaParts(schema, defs, new Set());
}

function isComputedInner(
  schema: unknown,
  defs: ManifestSchemaDefs,
  seen: ReadonlySet<string>,
): boolean {
  if (!isRecord(schema)) return false;
  if (schema.readOnly === true) return true;
  const key = definitionKey(schema);
  if (key !== undefined && !seen.has(key)) {
    const nextSeen = new Set(seen);
    nextSeen.add(key);
    const target = resolveDefinition(defs, key);
    if (target !== undefined && isComputedInner(target, defs, nextSeen)) {
      return true;
    }
  }
  if (
    Array.isArray(schema.allOf) &&
    schema.allOf.some(part => isComputedInner(part, defs, seen))
  ) {
    return true;
  }
  for (const keyword of ['anyOf', 'oneOf'] as const) {
    const alternatives = schema[keyword];
    if (!Array.isArray(alternatives)) continue;
    const nonNull = alternatives.filter(alt => !isNullAlternative(alt));
    if (nonNull.length === 1 && isComputedInner(nonNull[0], defs, seen)) {
      return true;
    }
  }
  return false;
}

/**
 * Whether a property's schema is computed (`readOnly: true`): written by the
 * service and never read back, resolved through `$ref`, `allOf`, and a single
 * non-null `anyOf` or `oneOf` alternative (matching Kotlin
 * `SchemaProperties.readOnly`).
 *
 * @experimental
 */
export function isComputed(schema: unknown, defs: ManifestSchemaDefs): boolean {
  return isComputedInner(schema, defs, new Set());
}

/**
 * The property names that every one of `parts` declaring them marks computed
 * ({@link isComputed}). A name declared non-computed by any part (such as a
 * subtype's `EXISTING_PROPERTY` discriminator beside its class's `readOnly`
 * property) is excluded so it stays required in inputs.
 *
 * @experimental
 */
export function computedNames(
  parts: readonly ManifestSchemaObject[],
  defs: ManifestSchemaDefs,
): ReadonlySet<string> {
  const computed = new Set<string>();
  const sent = new Set<string>();
  for (const part of parts) {
    if (!isRecord(part.properties)) continue;
    for (const [name, property] of Object.entries(part.properties)) {
      (isComputed(property, defs) ? computed : sent).add(name);
    }
  }
  for (const name of sent) computed.delete(name);
  return computed;
}

/**
 * The property names `part` requires of a caller sending an input, where
 * `place` holds the schema parts applying together at `part` (including `part`
 * itself). Omits any name that `part` itself marks computed or that every part
 * in `place` declaring it marks computed.
 *
 * @experimental
 */
export function requiredInputNames(
  part: ManifestSchemaObject,
  place: readonly ManifestSchemaObject[],
  defs: ManifestSchemaDefs,
): string[] {
  if (!Array.isArray(part.required)) return [];
  const own = computedNames([part], defs);
  const there = computedNames(place, defs);
  return part.required.filter(
    (name): name is string =>
      typeof name === 'string' && !own.has(name) && !there.has(name),
  );
}
