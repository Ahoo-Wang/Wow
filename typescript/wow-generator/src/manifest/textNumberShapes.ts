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

// The shapes TextNumbers reads a Manifest's schemas into, and how the shapes
// one value has are combined: by `allOf`, and by a union's alternatives.

/** A number a schema admits: its format, and whether it is read exactly. */
export interface NumberShape {
  readonly exact: boolean;
  readonly format: string;
}

/**
 * What a schema says of its numbers, plain ones included so that two
 * alternatives can be found to disagree: its own number, its members' (`'*'`
 * for items and map values), the cases a member chooses, or a reference to a
 * type whose shape is still being read (recursion).
 */
export interface Shape {
  readonly number?: NumberShape;
  readonly members?: Readonly<Record<string, Shape>>;
  readonly by?: {
    readonly name: string;
    readonly cases: Record<string, Shape>;
  };
  readonly ref?: string;
  /** What else is said of a {@link ref}'s value, beside its type (`allOf`). */
  readonly beside?: Shape;
  /**
   * The names of an object's own properties where its other keys are a
   * map's (`'*'`, `additionalProperties`): each is read by its own marks,
   * none when it has no exact number, never by the map's (#9030).
   */
  readonly declared?: readonly string[];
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
    const members = ownRecord<Shape>(left.members);
    for (const [name, shape] of Object.entries(right.members ?? {})) {
      members[name] = all([members[name], shape])!;
    }
    const by = left.by ?? right.by;
    const declared = declaredOf(left, right);
    return {
      ...(number === undefined ? {} : { number }),
      ...(by === undefined
        ? Object.keys(members).length === 0
          ? {}
          : { members, ...(declared === undefined ? {} : { declared }) }
        : {
            // Members said beside the cases hold in every case.
            by: {
              name: by.name,
              cases: Object.fromEntries(
                Object.entries(by.cases).map(([value, case_]) => [
                  value,
                  all([case_, { members }])!,
                ]),
              ),
            },
          }),
    };
  }, undefined);
}

/**
 * The declared properties of a value either of two shapes describes: those
 * either declares, but for a name the other's map may hold as a key, which
 * its `'*'` reads as `main` did. `undefined` when none is left.
 */
export function declaredOfEither(
  left: Shape,
  right: Shape,
): readonly string[] | undefined {
  const names = new Set([...(left.declared ?? []), ...(right.declared ?? [])]);
  for (const side of [left, right]) {
    if (side.members === undefined || !Object.hasOwn(side.members, '*')) {
      continue;
    }
    for (const name of names) {
      if (!side.declared?.includes(name)) names.delete(name);
    }
  }
  return names.size === 0 ? undefined : [...names];
}

/** The declared properties of two shapes of one value, `undefined` when neither declares any. */
function declaredOf(left: Shape, right: Shape): readonly string[] | undefined {
  if (left.declared === undefined) return right.declared;
  if (right.declared === undefined) return left.declared;
  return [...new Set([...left.declared, ...right.declared])];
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
