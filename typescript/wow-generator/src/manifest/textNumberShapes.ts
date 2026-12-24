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

import { isObject } from './document';

/** A number a schema admits: its format, and whether it is read exactly. */
export interface NumberShape {
  readonly exact: boolean;
  readonly format: string;
}

/**
 * What a schema says of its numbers, plain ones and strings included so that
 * two alternatives can be found to disagree: its own number, whether it admits
 * a string (`string`), its named members, its array items (`items`), its map
 * values (`map`), its declared property names (`declared`, kept so properties
 * beside a map are not read as map keys), the cases a member chooses (`by`),
 * or a reference to a type whose shape is still being read (`ref`, recursion).
 */
export interface Shape {
  readonly number?: NumberShape;
  readonly string?: true;
  readonly members?: Readonly<Record<string, Shape>>;
  readonly items?: Shape;
  readonly map?: Shape;
  readonly declared?: ReadonlySet<string>;
  readonly by?: {
    readonly name: string;
    readonly cases: Record<string, Shape>;
  };
  readonly ref?: string;
  /** What else is said of a {@link ref}'s value, beside its type (`allOf`). */
  readonly beside?: Shape;
}

/** The shape of a value every one of `parts` describes at once (`allOf`, or a schema and its alternatives). */
export function all(parts: readonly (Shape | undefined)[]): Shape | undefined {
  return parts.reduce<Shape | undefined>((left, right) => {
    if (left === undefined) return right;
    if (right === undefined) return left;
    // A reference keeps what else is said of its value beside it.
    if (left.ref !== undefined || right.ref !== undefined) {
      const [ref, other] =
        left.ref !== undefined ? [left, right] : [right, left];
      return { ref: ref.ref, beside: all([ref.beside, other])! };
    }
    const number =
      left.number?.exact || right.number === undefined
        ? (left.number ?? right.number)
        : right.number;
    const string = left.string || right.string;
    const members = ownRecord<Shape>(left.members);
    for (const [name, shape] of Object.entries(right.members ?? {})) {
      members[name] = all([members[name], shape])!;
    }
    const items = all([left.items, right.items]);
    const map = all([left.map, right.map]);
    const declared = unionOf(left.declared, right.declared);
    const by = left.by ?? right.by;
    const hasMembers = Object.keys(members).length > 0;
    const hasExtra =
      hasMembers ||
      items !== undefined ||
      map !== undefined ||
      declared !== undefined;
    const extra: Shape = {
      ...(hasMembers ? { members } : {}),
      ...(items === undefined ? {} : { items }),
      ...(map === undefined ? {} : { map }),
      ...(declared === undefined ? {} : { declared }),
    };
    return {
      ...(number === undefined ? {} : { number }),
      ...(string ? { string: true } : {}),
      ...(by === undefined
        ? extra
        : {
            // Members, maps, items and declared properties said beside the cases hold in every case.
            by: hasExtra
              ? {
                  name: by.name,
                  cases: Object.fromEntries(
                    Object.entries(by.cases).map(([value, case_]) => [
                      value,
                      all([case_, extra])!,
                    ]),
                  ),
                }
              : by,
          }),
    };
  }, undefined);
}

/**
 * The declared property names kept across two merged union alternatives: a
 * property declared by one alternative is dropped only when the other carries
 * a map that does not also declare that property (so that map may hold the
 * name as a dynamic key).
 */
export function declaredOfEither(
  left: Shape,
  right: Shape,
): ReadonlySet<string> | undefined {
  if (left.declared === undefined && right.declared === undefined) {
    return undefined;
  }
  const kept = new Set<string>();
  for (const name of left.declared ?? []) {
    if (right.map === undefined || right.declared?.has(name)) kept.add(name);
  }
  for (const name of right.declared ?? []) {
    if (left.map === undefined || left.declared?.has(name)) kept.add(name);
  }
  return kept.size === 0 ? undefined : kept;
}

/** Deterministic string identity of a {@link Shape}, preserving {@link Shape.declared} sets. */
export function shapeKeyId(shape: Shape | undefined): string {
  return JSON.stringify(shape, (_key, value: unknown) =>
    value instanceof Set ? [...(value as Set<string>)].sort(asciiOrder) : value,
  );
}

/** ASCII code-point order, independent of the host's locale. */
export function asciiOrder(left: string, right: string): number {
  return left < right ? -1 : left > right ? 1 : 0;
}

/** The constant string value a property schema allows, if it allows one. */
export function constantOf(schema: unknown): string | undefined {
  if (!isObject(schema)) return undefined;
  if (typeof schema.const === 'string') return schema.const;
  return Array.isArray(schema.enum) &&
    schema.enum.length === 1 &&
    typeof schema.enum[0] === 'string'
    ? schema.enum[0]
    : undefined;
}

/**
 * A record with no prototype, holding `from`'s members: a member named
 * `__proto__`, which a plain object's assignment would take as its
 * prototype, is one of its own.
 */
export function ownRecord<T>(
  from: Readonly<Record<string, T>> = {},
): Record<string, T> {
  return Object.assign(Object.create(null) as Record<string, T>, from);
}

function unionOf(
  left: ReadonlySet<string> | undefined,
  right: ReadonlySet<string> | undefined,
): ReadonlySet<string> | undefined {
  if (left === undefined) return right;
  if (right === undefined) return left;
  return new Set([...left, ...right]);
}
