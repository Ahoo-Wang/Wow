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

import type { ToolJsonObject } from '@ahoo-wang/wow-client/dsl';
import type { TextWords } from '../model/index.js';
import type { DashboardRuntime, ViewEngine } from '../runtime/index.js';
import { resolveText, toolError, toToolJsonObject } from './text.js';

/** Looks up selectable options or value candidates for a dashboard-level global filter. */
export async function lookupFromDashboardFilter(
  runtime: DashboardRuntime,
  engine: ViewEngine,
  filterName: string,
  query: string,
  cursor: string | undefined,
  limit: number,
  signal: AbortSignal,
  words?: TextWords,
  hostWords?: TextWords,
): Promise<ToolJsonObject> {
  const fieldDef = runtime.fields.find(entry => entry.name === filterName);
  if (!fieldDef) {
    return toolError(
      'not_found',
      `Dashboard filter "${filterName}" was not found.`,
      { availableFilters: runtime.fields.map(entry => entry.name) },
    );
  }
  const needle = query.trim().toLowerCase();
  const wired = runtime.wiredOptions(filterName);
  const staticOpts = fieldDef.options ?? wired;
  if (staticOpts && staticOpts.length > 0) {
    const items = staticOpts
      .filter(
        option =>
          needle === '' ||
          resolveText(option.label, words, hostWords, engine)
            .toLowerCase()
            .includes(needle) ||
          String(option.value).toLowerCase().includes(needle),
      )
      .slice(0, limit)
      .map(option => ({
        value: option.value,
        label: resolveText(option.label, words, hostWords, engine),
      }));
    return toToolJsonObject({
      ok: true,
      source: 'dashboard_filter',
      field: filterName,
      mode: 'static_options',
      items,
      nextCursor: null,
    });
  }
  if (fieldDef.remote) {
    let optionSource = runtime.optionSource(fieldDef.remote);
    if (!optionSource) {
      try {
        optionSource = engine.optionSource(fieldDef.remote);
      } catch {
        optionSource = null;
      }
    }
    if (optionSource) {
      const result = await optionSource.search(
        { query, ...(cursor ? { cursor } : {}) },
        { signal },
      );
      return toToolJsonObject({
        ok: true,
        source: 'dashboard_filter',
        field: filterName,
        mode: 'remote_options',
        items: result.items.slice(0, limit),
        nextCursor: result.nextCursor ?? null,
      });
    }
  }
  const candidates = runtime.valueCandidates(filterName);
  if (candidates) {
    const found = await candidates.search(query, { signal });
    return toToolJsonObject({
      ok: true,
      source: 'dashboard_filter',
      field: filterName,
      mode: 'value_candidates',
      complete: found.complete,
      values: found.values.slice(0, limit),
    });
  }
  return toolError(
    'unsupported',
    `Dashboard filter "${filterName}" has no option source or value candidates.`,
  );
}
