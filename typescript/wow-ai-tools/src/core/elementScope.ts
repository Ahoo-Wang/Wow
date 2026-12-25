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
 * Computes the cumulative element scope for each step in an aggregation's
 * `elements` chain: each entry's `path` is resolved relative to the preceding
 * cumulative scope (`[{ path: 'state.orders' }, { path: 'items' }]` yields
 * `['state.orders', 'state.orders.items']`).
 */
export function elementScopesOf(
  elements: readonly unknown[] | undefined,
): readonly (string | undefined)[] {
  if (!elements || elements.length === 0) return [];
  const scopes: (string | undefined)[] = [];
  let current: string | undefined;
  for (const elem of elements) {
    const path =
      elem !== null &&
      typeof elem === 'object' &&
      !Array.isArray(elem) &&
      typeof (elem as { path?: unknown }).path === 'string'
        ? (elem as { path: string }).path
        : '';
    if (path.length > 0) {
      current = current ? `${current}.${path}` : path;
    }
    scopes.push(current);
  }
  return scopes;
}

/**
 * Returns the cumulative scope of the innermost element in `elements`, or
 * `undefined` when no element scope is present.
 */
export function innerElementScope(
  elements: readonly unknown[] | undefined,
): string | undefined {
  const scopes = elementScopesOf(elements);
  return scopes.length > 0 ? scopes[scopes.length - 1] : undefined;
}
