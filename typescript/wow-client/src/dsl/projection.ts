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

import { queryField } from './field.js';

/**
 * Interface for field projection.
 */
export interface Projection<FIELDS extends string = string> {
  include?: FIELDS[];
  exclude?: FIELDS[];
}

/** The first segment of a dotted path. */
type Head<P extends string> = P extends `${infer H}.${string}` ? H : P;

/** What follows `K.` in the dotted paths of `P`. */
type Tail<P extends string, K extends string> = P extends `${K}.${infer R}`
  ? R
  : never;

/**
 * `T` with only the dotted paths `P` (and the objects that lead to them): an
 * included path keeps its descendants, an array its items' paths, and a
 * nullable or optional value stays so.
 */
export type PickPaths<T, P extends string> = T extends readonly (infer E)[]
  ? PickPaths<E, P>[]
  : T extends object
    ? {
        [K in keyof T as K extends Head<P> ? K : never]: K extends P
          ? T[K]
          : PickPaths<T[K], Tail<P, K & string>>;
      }
    : T;

/**
 * The records of type `R` a query whose projection includes the paths
 * `INCLUDE` returns: `R` narrowed to those paths
 * ({@link PickPaths}), or `R` itself when they are not literal or empty. A
 * query client answers so for a query whose `include` it sees as literal
 * paths, inline or built through {@link projection}, `singleQuery`,
 * `listQuery`, `pagedQuery`, `cursorQuery`, `iterateAll` or `readAllPages`;
 * any other query (an exclusion alone, or a wide `string[]`) answers whole
 * records.
 */
export type Projected<R, INCLUDE extends string> = [INCLUDE] extends [never]
  ? R
  : string extends INCLUDE
    ? R
    : PickPaths<R, INCLUDE>;

/**
 * Creates a {@link Projection} whose literal `include` paths stay narrow, so
 * query factories and query clients narrow the returned records
 * ({@link Projected}).
 */
export function projection<const INCLUDE extends string>(options: {
  readonly include: readonly INCLUDE[];
  exclude?: undefined;
}): Projection<INCLUDE> & { include: INCLUDE[] };
/**
 * Creates a {@link Projection} with both `include` and `exclude` whose literal
 * `include` paths stay narrow ({@link Projected}).
 */
export function projection<
  const INCLUDE extends string,
  EXCLUDE extends string,
>(options: {
  readonly include: readonly INCLUDE[];
  exclude: readonly EXCLUDE[];
}): Projection<INCLUDE | EXCLUDE> & { include: INCLUDE[] };
/**
 * Creates a Projection object with the provided parameters.
 *
 * This function is a factory for creating Projection objects, which represent
 * field projection specifications for queries. It allows specifying which fields
 * to include or exclude in query results.
 *
 * @param options - The projection options. Defaults to none, which includes
 *   every field.
 * @param options.include - Array of field names to include in the projection. Optional.
 * @param options.exclude - Array of field names to exclude from the projection. Optional.
 * @returns A Projection object with the specified parameters
 */
export function projection<FIELDS extends string = string>(
  options?: Projection<FIELDS>,
): Projection<FIELDS>;
export function projection<FIELDS extends string = string>({
  include,
  exclude,
}: {
  readonly include?: readonly FIELDS[];
  readonly exclude?: readonly FIELDS[];
} = {}): Projection<FIELDS> {
  // Kotlin holds these as `QueryField`, which refuses a path its pattern does
  // not match. A projection entry is a path like any other. Both keys stay
  // present whether or not they were given: the shape this factory returns is
  // its own contract, and validating a path is no reason to change it.
  return {
    include: include?.map(queryField),
    exclude: exclude?.map(queryField),
  };
}

/**
 * Interface for objects that support field projection.
 */
export interface ProjectionCapable<FIELDS extends string = string> {
  projection?: Projection<FIELDS>;
}
