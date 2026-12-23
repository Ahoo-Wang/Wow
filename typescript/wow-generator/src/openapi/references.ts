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

import type { Reference } from '@ahoo-wang/fetcher-openapi';
import { GeneratorError } from '../api/errors';

export function isReference(schema: unknown): schema is Reference {
  return !!(schema && typeof schema === 'object' && '$ref' in schema);
}

/**
 * Refuses a part of the document that is a reference where the generator
 * reads only a part written in place. Read on, it would look like a part that
 * holds nothing.
 *
 * @param part - The part, as the document holds it
 * @param what - What the part is, for the message
 * @throws GeneratorError naming the reference
 */
export function refuseReference(part: unknown, what: string): void {
  // A map may hold an entry named `$ref`, whose value is no text.
  if (isReference(part) && typeof part.$ref === 'string') {
    throw new GeneratorError(
      'specification',
      `Unsupported ${what} reference: ${part.$ref}. Write the ${what} in place, or bundle the document if it is external, before generation.`,
    );
  }
}

/**
 * The keys a local JSON pointer leads through, unescaped:
 * `#/paths/~1items/x%5B0%5D` gives `paths`, `/items` and `x[0]`.
 *
 * @param ref - The `$ref` value, starting with `#`
 */
export function pointerKeys(ref: string): string[] {
  let pointer = ref.slice(1);
  try {
    pointer = decodeURIComponent(pointer);
  } catch {
    // Not percent-encoded after all; read it as written.
  }
  if (pointer === '') return [];
  return pointer
    .slice(1)
    .split('/')
    .map(token => token.replace(/~1/g, '/').replace(/~0/g, '~'));
}

/**
 * Resolves a local JSON pointer (`#/components/schemas/Item`) in a document.
 *
 * @param document - The document the pointer points into
 * @param ref - The `$ref` value, starting with `#`
 * @returns The value it points at, or undefined when there is none
 */
export function resolveLocalPointer(document: unknown, ref: string): unknown {
  let current: unknown = document;
  for (const key of pointerKeys(ref)) {
    if (current === null || typeof current !== 'object') return undefined;
    if (!Object.hasOwn(current, key)) return undefined;
    current = (current as Record<string, unknown>)[key];
  }
  return current;
}

/** JSON Schema keywords that hold literal JSON values, never subschemas. */
const SCHEMA_VALUE_KEYS = new Set([
  'const',
  'enum',
  'default',
  'examples',
  'example',
  'dependentRequired',
]);

/** JSON Schema keywords whose object maps arbitrary names to subschemas. */
const SCHEMA_NAMED_MAP_KEYS = new Set([
  'properties',
  'patternProperties',
  'dependentSchemas',
  'dependencies',
  '$defs',
  'definitions',
]);

/** OpenAPI wrapper keywords that hold literal JSON values, not Reference Objects. */
const OPENAPI_VALUE_KEYS = new Set(['example', 'value', 'default']);

function escapePointerToken(token: string): string {
  return token.replace(/~/g, '~0').replace(/\//g, '~1');
}

function isPlainObject(value: unknown): value is Record<string, unknown> {
  return value !== null && typeof value === 'object' && !Array.isArray(value);
}

/**
 * Finds every reference to a component (`#/components/...`) that points at
 * nothing, so that a run lists them all at once, each with where it is.
 *
 * Value-holding keywords (`const`, `enum`, `default`, `examples`, `example`,
 * `dependentRequired`, `x-wow-*` inside schemas; `example`, `value`,
 * `default`, `x-wow-*` on OpenAPI wrappers) are skipped so literal payloads
 * that happen to contain a `$ref` key are never treated as references, while
 * named subschema maps (`properties`, `$defs`, ...) still check every member
 * schema even when a property is named like a keyword.
 * Other references are left alone: one that leads to another place, in the
 * document or out of it, is refused where it is read. A part nothing reads may
 * hold one, and a schema may carry JSON Schema `definitions` it references
 * relative to itself (`#/definitions/...`), as Wow 8.11 writes its filter
 * schema.
 *
 * @param document - The parsed OpenAPI document
 * @returns Each dangling reference with the JSON path of the object holding it
 */
export function findDanglingReferences(
  document: unknown,
): { ref: string; location: string }[] {
  const dangling: { ref: string; location: string }[] = [];
  const seen = new Set<object>();

  const checkRef = (record: Record<string, unknown>, location: string) => {
    const ref = record.$ref;
    if (
      typeof ref === 'string' &&
      ref.startsWith('#/components/') &&
      resolveLocalPointer(document, ref) === undefined
    ) {
      dangling.push({ ref, location: location || '/' });
    }
  };

  const visitSchema = (value: unknown, location: string) => {
    if (value === null || typeof value !== 'object' || seen.has(value)) return;
    seen.add(value);
    if (Array.isArray(value)) {
      value.forEach((item, index) => visitSchema(item, `${location}/${index}`));
      return;
    }
    const record = value as Record<string, unknown>;
    checkRef(record, location);
    for (const [key, child] of Object.entries(record)) {
      if (key === '$ref') continue;
      if (SCHEMA_VALUE_KEYS.has(key) || key.startsWith('x-wow-')) continue;
      const childLocation = `${location}/${escapePointerToken(key)}`;
      if (SCHEMA_NAMED_MAP_KEYS.has(key) && isPlainObject(child)) {
        for (const [name, subschema] of Object.entries(child)) {
          visitSchema(
            subschema,
            `${childLocation}/${escapePointerToken(name)}`,
          );
        }
      } else {
        visitSchema(child, childLocation);
      }
    }
  };

  const visitOpenApi = (value: unknown, location: string) => {
    if (value === null || typeof value !== 'object' || seen.has(value)) return;
    seen.add(value);
    if (Array.isArray(value)) {
      value.forEach((item, index) =>
        visitOpenApi(item, `${location}/${index}`),
      );
      return;
    }
    const record = value as Record<string, unknown>;
    checkRef(record, location);
    for (const [key, child] of Object.entries(record)) {
      if (key === '$ref') continue;
      const childLocation = `${location}/${escapePointerToken(key)}`;
      if (
        location === '/components' &&
        key === 'schemas' &&
        isPlainObject(child)
      ) {
        for (const [name, schema] of Object.entries(child)) {
          visitSchema(schema, `${childLocation}/${escapePointerToken(name)}`);
        }
      } else if (key === 'schema') {
        visitSchema(child, childLocation);
      } else if (OPENAPI_VALUE_KEYS.has(key) || key.startsWith('x-wow-')) {
        continue;
      } else {
        visitOpenApi(child, childLocation);
      }
    }
  };

  visitOpenApi(document, '');
  return dangling;
}
