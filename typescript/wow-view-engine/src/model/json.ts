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

/** Any value a saved configuration may hold: configs are plain JSON. */
export type JsonValue =
  string | number | boolean | null | JsonValue[] | { [key: string]: JsonValue };

/**
 * Replaces enum members with their string values and leaves everything else
 * untouched, so a Wow protocol type can be reused in a configuration without
 * dragging its enums into stored data.
 */
export type LiteralEnums<T> = T extends string
  ? `${T}`
  : T extends object
    ? { [K in keyof T]: LiteralEnums<T[K]> }
    : T;

/**
 * The object without one optional member: what "unset" writes. A config
 * stays plain JSON, so a setting taken back leaves no `undefined` behind for
 * a comparison to trip over.
 */
export function without<T extends object, K extends keyof T>(
  value: T,
  key: K,
): Omit<T, K> {
  const next = { ...value };
  delete next[key];
  return next;
}

/**
 * The object with `patch` laid over it, where a member the patch gives as
 * `undefined` is taken out rather than set to it — for the same reason as
 * `without`: a member that is not there and one that is `undefined` are the
 * same JSON but not the same object, and a comparison against what was
 * saved would call the two different.
 */
export function overlaid<T extends object>(value: T, patch: Partial<T>): T {
  const next: T = { ...value, ...patch };
  for (const key of Object.keys(patch) as (keyof T)[])
    if (patch[key] === undefined) delete next[key];
  return next;
}

/**
 * Whether two plain JSON values say the same, whatever order their object
 * keys came in — a member that is `undefined` reads as one not there, as
 * JSON reads it. What a board's filters hold, one filter's value, a panel's
 * look against its view's.
 */
export function sameJson(a: unknown, b: unknown): boolean {
  return canonicalJson(a) === canonicalJson(b);
}

/**
 * A plain JSON value as one string, its object keys in one order: two
 * values `sameJson` holds equal give the same string. For a value kept as a
 * key, compared at every render.
 */
export function canonicalJson(value: unknown): string {
  return JSON.stringify(keysInOrder(value));
}

/** A JSON value with its object keys in one order, for `canonicalJson`. */
function keysInOrder(value: unknown): unknown {
  if (Array.isArray(value)) return value.map(keysInOrder);
  if (value === null || typeof value !== 'object') return value;
  return Object.fromEntries(
    Object.entries(value)
      .sort(([a], [b]) => (a < b ? -1 : 1))
      .map(([key, entry]) => [key, keysInOrder(entry)]),
  );
}
