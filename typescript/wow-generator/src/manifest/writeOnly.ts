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
 * Write-only properties of a Manifest's schemas (#9007): a property the
 * service takes and never gives back, which no read answers, as the Kotlin
 * `SensitiveSchemas.writeOnly` and the query reader tell it.
 */

import { type JsonSchema, isObject, schemaKey } from './document';

/** A property's write-only mark, resolved: `mixed` when its alternatives disagree. */
type Mark = 'marked' | 'unmarked' | 'mixed';

/** Resolves a `$defs` key to its schema. */
export type DefinitionOf = (key: string) => JsonSchema | undefined;

/**
 * Whether the property whose schema is `schema` is write-only: marked
 * `writeOnly` on itself, on what its `$ref` refers to, on a member of its
 * `allOf`, or on each of its alternatives but `null`. Alternatives that
 * disagree are not marked here: the build refuses them.
 */
export function isWriteOnly(
  schema: unknown,
  definitionOf: DefinitionOf,
): boolean {
  return markOf(schema, definitionOf, new Set()) === 'marked';
}

function markOf(
  node: unknown,
  definitionOf: DefinitionOf,
  seen: ReadonlySet<string>,
): Mark {
  if (!isObject(node)) return 'unmarked';
  if (node.writeOnly === true) return 'marked';
  const parts: Mark[] = [];
  const key = typeof node.$ref === 'string' ? schemaKey(node.$ref) : undefined;
  if (key !== undefined && !seen.has(key)) {
    parts.push(
      markOf(definitionOf(key), definitionOf, new Set([...seen, key])),
    );
  }
  if (Array.isArray(node.allOf)) {
    parts.push(...node.allOf.map(part => markOf(part, definitionOf, seen)));
  }
  if (parts.includes('marked')) return 'marked';
  if (parts.includes('mixed')) return 'mixed';
  const branches = [
    ...(Array.isArray(node.anyOf) ? node.anyOf : []),
    ...(Array.isArray(node.oneOf) ? node.oneOf : []),
  ].filter(branch => !isNullAlternative(branch));
  if (branches.length === 0) return 'unmarked';
  const marks = new Set(
    branches.map(branch => markOf(branch, definitionOf, seen)),
  );
  return marks.size === 1 ? [...marks][0] : 'mixed';
}

/** Whether `node` is a null alternative by its `type`: `null`, or a list that names `null` alone. */
export function isNullAlternative(node: unknown): boolean {
  if (!isObject(node)) return false;
  const type = node.type;
  if (type === 'null') return true;
  return (
    Array.isArray(type) && type.length > 0 && type.every(it => it === 'null')
  );
}

/**
 * The names of an object that are write-only: those a part of it marks. Its
 * parts are one object, as the reader merges them: its own `properties`, its
 * `allOf` parts and what its `$ref` refers to, at any depth of them.
 */
export function writeOnlyNames(
  schema: unknown,
  definitionOf: DefinitionOf,
  seen: ReadonlySet<string> = new Set(),
  into: Set<string> = new Set(),
): Set<string> {
  if (!isObject(schema)) return into;
  if (isObject(schema.properties)) {
    for (const [name, property] of Object.entries(schema.properties)) {
      if (isWriteOnly(property, definitionOf)) into.add(name);
    }
  }
  if (Array.isArray(schema.allOf)) {
    for (const part of schema.allOf) {
      writeOnlyNames(part, definitionOf, seen, into);
    }
  }
  const key =
    typeof schema.$ref === 'string' ? schemaKey(schema.$ref) : undefined;
  if (key !== undefined && !seen.has(key)) {
    writeOnlyNames(
      definitionOf(key),
      definitionOf,
      new Set([...seen, key]),
      into,
    );
  }
  return into;
}

/**
 * The names an object declares across its parts (its own `properties`, its
 * `allOf` parts and what its `$ref` refers to), at any depth of them.
 */
export function declaredNames(
  schema: unknown,
  definitionOf: DefinitionOf,
  seen: ReadonlySet<string> = new Set(),
  into: Set<string> = new Set(),
): Set<string> {
  if (!isObject(schema)) return into;
  if (isObject(schema.properties)) {
    Object.keys(schema.properties).forEach(name => into.add(name));
  }
  if (Array.isArray(schema.allOf)) {
    for (const part of schema.allOf) {
      declaredNames(part, definitionOf, seen, into);
    }
  }
  const key =
    typeof schema.$ref === 'string' ? schemaKey(schema.$ref) : undefined;
  if (key !== undefined && !seen.has(key)) {
    declaredNames(
      definitionOf(key),
      definitionOf,
      new Set([...seen, key]),
      into,
    );
  }
  return into;
}
