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

import {
  filter as filterDsl,
  type FilterExpression,
  type Projection,
} from '@ahoo-wang/wow-client/dsl';
import type { ViewSource } from './source.js';

/**
 * A mandatory filter injected into every query of a {@link scopedSource},
 * either static or evaluated per call. Returning `undefined` leaves the
 * caller's filter unchanged; throwing rejects the query before it runs.
 * @experimental
 */
export type SourceScope =
  FilterExpression | (() => FilterExpression | undefined);

function mergeScope(
  mandatory: FilterExpression | undefined,
  own: FilterExpression | undefined,
): FilterExpression | undefined {
  if (!mandatory) return own;
  return own ? filterDsl.and([mandatory, own]) : mandatory;
}

function resolveScope(scope: SourceScope): FilterExpression | undefined {
  return typeof scope === 'function' ? scope() : scope;
}

/**
 * The optional members of the port that `base` has, bound to it: a source
 * that wraps another answers each as its base does and leaves out what its
 * base leaves out, so wrapping takes nothing the base says of itself — its
 * descriptor, the paths it reads a number at exactly (#9118). A wrapper's
 * queries still reach the base, so what the base reads exactly holds for
 * them as it is.
 */
function forwarded(
  base: ViewSource,
): Pick<ViewSource, 'describe' | 'readsNumberExactly'> {
  const describe = base.describe?.bind(base);
  const readsNumberExactly = base.readsNumberExactly?.bind(base);
  return {
    ...(describe ? { describe } : {}),
    ...(readsNumberExactly ? { readsNumberExactly } : {}),
  };
}

/**
 * Wraps a {@link ViewSource} so every `paged`, `cursor`, and `aggregate` call
 * is constrained by an immutable mandatory filter that never enters the view's
 * editable filter bar or saved config.
 * @experimental
 */
export function scopedSource(base: ViewSource, scope: SourceScope): ViewSource {
  return {
    paged: async (query, options) => {
      const merged = mergeScope(resolveScope(scope), query.filter);
      return base.paged(
        merged === undefined ? query : { ...query, filter: merged },
        options,
      );
    },
    cursor: async (query, options) => {
      const merged = mergeScope(resolveScope(scope), query.filter);
      return base.cursor(
        merged === undefined ? query : { ...query, filter: merged },
        options,
      );
    },
    aggregate: async (query, options) => {
      const merged = mergeScope(resolveScope(scope), query.filter);
      return base.aggregate(
        merged === undefined ? query : { ...query, filter: merged },
        options,
      );
    },
    ...forwarded(base),
  };
}

/**
 * Options for {@link snapshotSource}.
 * @experimental
 */
export interface SnapshotSourceOptions<T extends object = object> {
  /**
   * When `true`, omits `projection` on `paged` and `cursor` queries so full
   * records are returned (useful when row or batch actions inspect fields
   * outside the visible columns).
   */
  readonly fullRecords?: boolean;
  /**
   * Additional field paths appended to `projection.include` on `paged` and
   * `cursor` queries (ignored when `fullRecords` is `true` or when the query
   * has no `projection.include`).
   */
  readonly extraFields?: readonly string[];
  /**
   * Optional record normalizer applied to every item returned by `paged` and
   * `cursor`.
   */
  readonly normalizeRecord?: (record: T) => T;
}

function adjustProjection(
  projection: Projection | undefined,
  fullRecords: boolean,
  extraFields: readonly string[] | undefined,
): Projection | undefined {
  if (fullRecords) return undefined;
  if (!projection || !extraFields?.length || !projection.include) {
    return projection;
  }
  const merged = [...new Set([...projection.include, ...extraFields])];
  return { ...projection, include: merged };
}

/**
 * Wraps a snapshot {@link ViewSource} with optional projection control
 * (`fullRecords`, `extraFields`) and a per-record `normalizeRecord` hook.
 * @experimental
 */
export function snapshotSource<T extends object = object>(
  base: ViewSource,
  options: SnapshotSourceOptions<T> = {},
): ViewSource {
  const { fullRecords = false, extraFields, normalizeRecord } = options;
  const normalizeList = (list: readonly object[]): object[] =>
    normalizeRecord
      ? list.map(item => normalizeRecord(item as T))
      : (list as object[]);

  return {
    paged: async ({ projection, ...rest }, callOptions) => {
      const next = adjustProjection(projection, fullRecords, extraFields);
      const result = await base.paged(
        next ? { ...rest, projection: next } : rest,
        callOptions,
      );
      return normalizeRecord
        ? { ...result, list: normalizeList(result.list) }
        : result;
    },
    cursor: async ({ projection, ...rest }, callOptions) => {
      const next = adjustProjection(projection, fullRecords, extraFields);
      const result = await base.cursor(
        next ? { ...rest, projection: next } : rest,
        callOptions,
      );
      return normalizeRecord
        ? { ...result, list: normalizeList(result.list) }
        : result;
    },
    aggregate: (query, callOptions) => base.aggregate(query, callOptions),
    ...forwarded(base),
  };
}
