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

import { compareNames } from '../naming/order';
import { isObject, type JsonSchema, schemaKey } from './document';
import type { EnumWordingModel } from './model';
import { errorConstantName } from './names';
import type { Position, SchemaTypes } from './schemaTypes';

/**
 * Collects every string enumeration wording key reachable from a context's
 * declared `$defs` types:
 *
 * - named string-enum types under `<TypeName>` (e.g. `TaskStatus`, `ViewKind`);
 * - inline string-enum properties under `<TypeName>.<property>` (nested
 *   through inline objects, nullable unions, arrays, and inline `allOf`
 *   branches, e.g. `OrderState.status`, `SalesBillingState.afterSales.refundStatus`,
 *   `DatasetDefinition.joins.kind`).
 *
 * Non-inlined `$ref` properties stop traversal so extracted named schemas
 * report only under their own type name (making schema refactors fail at
 * TypeScript compile time instead of runtime).
 */
export function collectEnumWordings(
  types: SchemaTypes,
  keys: readonly string[],
  sent: ReadonlySet<string>,
): EnumWordingModel[] {
  const entries = new Map<string, readonly string[]>();
  const record = (wordingKey: string, values: readonly string[]): void => {
    if (!entries.has(wordingKey)) entries.set(wordingKey, values);
  };

  for (const key of [...keys].sort(compareNames)) {
    const typeName = types.names.get(key);
    const schema = types.schemaOf(key);
    if (typeName === undefined || schema === undefined) continue;
    const position: Position = sent.has(key) ? 'output' : 'read';
    const unwrapped = unwrapNullable(schema);
    const topValues = stringEnumValues(unwrapped);
    if (topValues !== undefined) {
      record(typeName, topValues);
      continue;
    }
    walkInlineObject(
      unwrapped,
      typeName,
      position,
      types,
      new Set([key]),
      record,
    );
  }

  const taken = new Set<string>();
  return [...entries.entries()]
    .sort(([left], [right]) => compareNames(left, right))
    .map(([key, values]) => {
      const base = errorConstantName(key);
      let constant = base;
      for (let index = 2; taken.has(constant); index += 1) {
        constant = `${base}${index}`;
      }
      taken.add(constant);
      return { constant, key, values };
    });
}

function walkInlineObject(
  schema: JsonSchema,
  path: string,
  position: Position,
  types: SchemaTypes,
  seen: ReadonlySet<string>,
  record: (wordingKey: string, values: readonly string[]) => void,
  inheritedRemoved?: ReadonlySet<string>,
): void {
  const ownRemoved =
    position === 'read' ? types.writeOnlyNames(schema) : undefined;
  const removed =
    inheritedRemoved === undefined
      ? ownRemoved
      : ownRemoved === undefined
        ? inheritedRemoved
        : new Set([...inheritedRemoved, ...ownRemoved]);

  if (isObject(schema.properties)) {
    for (const [name, property] of Object.entries(schema.properties)) {
      if (removed?.has(name)) continue;
      walkProperty(property, `${path}.${name}`, position, types, seen, record);
    }
  }
  if (Array.isArray(schema.allOf)) {
    for (const branch of schema.allOf) {
      if (!isObject(branch)) continue;
      const resolved = resolveInlineTarget(branch, types, seen);
      if (resolved === undefined) continue;
      walkInlineObject(
        unwrapNullable(resolved.schema),
        path,
        position,
        types,
        resolved.seen,
        record,
        removed,
      );
    }
  }
}

function walkProperty(
  node: unknown,
  path: string,
  position: Position,
  types: SchemaTypes,
  seen: ReadonlySet<string>,
  record: (wordingKey: string, values: readonly string[]) => void,
): void {
  if (!isObject(node)) return;
  const unwrapped = unwrapNullable(node);
  const resolved = resolveInlineTarget(unwrapped, types, seen);
  if (resolved === undefined) return;
  const schema = unwrapNullable(resolved.schema);

  if (schema.items !== undefined) {
    walkProperty(schema.items, path, position, types, resolved.seen, record);
    return;
  }
  const values = stringEnumValues(schema);
  if (values !== undefined) {
    record(path, values);
    return;
  }
  if (isObject(schema.properties) || Array.isArray(schema.allOf)) {
    walkInlineObject(schema, path, position, types, resolved.seen, record);
  }
}

/**
 * Resolves an inline schema node: passes through plain schemas and follows
 * inlined parameterized `$ref`s (with cycle guard), returning `undefined` when
 * the node references a declared named `$defs` type.
 */
function resolveInlineTarget(
  schema: JsonSchema,
  types: SchemaTypes,
  seen: ReadonlySet<string>,
):
  | { readonly schema: JsonSchema; readonly seen: ReadonlySet<string> }
  | undefined {
  if (typeof schema.$ref !== 'string') {
    return { schema, seen };
  }
  const refKey = schemaKey(schema.$ref);
  if (refKey === undefined || seen.has(refKey) || !types.inlined(refKey)) {
    return undefined;
  }
  const target = types.schemaOf(refKey);
  if (target === undefined) return undefined;
  return resolveInlineTarget(target, types, new Set([...seen, refKey]));
}

/**
 * Unwraps a nullable `anyOf`/`oneOf` union (`T | null`) to its single non-null
 * schema branch, returning `schema` unchanged otherwise.
 */
function unwrapNullable(schema: JsonSchema): JsonSchema {
  for (const keyword of ['anyOf', 'oneOf'] as const) {
    const branches = schema[keyword];
    if (!Array.isArray(branches) || branches.length < 2) continue;
    const nonNull = branches.filter(branch => !isNullBranch(branch));
    if (nonNull.length === 1 && nonNull.length < branches.length) {
      const candidate = nonNull[0];
      if (isObject(candidate)) return unwrapNullable(candidate);
    }
  }
  return schema;
}

function isNullBranch(branch: unknown): boolean {
  return (
    isObject(branch) &&
    branch.type === 'null' &&
    branch.$ref === undefined &&
    branch.enum === undefined &&
    branch.properties === undefined
  );
}

/**
 * Extracts deduplicated non-null string literal values from an `enum` schema,
 * or `undefined` when the schema is not a string enumeration.
 */
function stringEnumValues(schema: JsonSchema): readonly string[] | undefined {
  if (!Array.isArray(schema.enum) || schema.enum.length === 0) {
    return undefined;
  }
  const nonNull = schema.enum.filter(value => value !== null);
  if (
    nonNull.length === 0 ||
    !nonNull.every((value): value is string => typeof value === 'string')
  ) {
    return undefined;
  }
  return [...new Set(nonNull)];
}
