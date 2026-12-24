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
 * Adding, retyping, and removing dashboard filters, plus the shared
 * `mapFilter` helper; kept separate from the filter-property setters in
 * `filterEdit.ts` so `./spi` stays small.
 */

import {
  DASHBOARD_FILTER_KINDS,
  MAX_DASHBOARD_FILTERS,
  filterTypeOf,
  type DashboardField,
  type DashboardFilterType,
  type DashboardViewConfig,
} from '../model/index.js';
import { filterFields, isFilterGroup } from '../filter/index.js';
import { filtersOf as fieldsOf } from './filters.js';
import { freshId, isViewPanel } from './panels.js';
import { unbindPanels } from './bind.js';

/** A filter as it is added: its type and its name on the bar. */
export interface NewFilter {
  type: DashboardFilterType;
  label: string;
}

/**
 * The board with one more filter, last on the bar, and its name — the first
 * `filter-n` not taken, by a filter or by the fixed scope — or `null` when the board holds as many as it may.
 * A new filter holds nothing, takes one value, and is wired to no panel yet.
 * @experimental
 */
export function addFilter(
  config: DashboardViewConfig,
  filter: NewFilter,
): { config: DashboardViewConfig; name: string } | null {
  const fields = fieldsOf(config);
  if (fields.length >= MAX_DASHBOARD_FILTERS) return null;
  // A name the fixed scope still holds would take on what it says there.
  const fixed = isFilterGroup(config.fixed) ? filterFields(config.fixed) : [];
  const name = freshId(
    [...fields.map(field => field.name), ...fixed],
    'filter',
  );
  const field: DashboardField = {
    name,
    label: filter.label.trim(),
    kind: DASHBOARD_FILTER_KINDS[filter.type][0],
  };
  return { config: { ...config, fields: [...fields, field] }, name };
}

/**
 * A filter of another type. What it held and what it started at were of
 * the old type, so both go, and so do its list and its source; its wires go
 * too — each was to a field of the old type. The same type keeps it as it
 * is.
 */
const RETYPE_CLEARED = new Set([
  'default',
  'options',
  'remote',
  'oneDay',
  'required',
  'multiple',
]);

/** @experimental */
export function retypeFilter(
  config: DashboardViewConfig,
  name: string,
  type: DashboardFilterType,
): DashboardViewConfig {
  const field = fieldsOf(config).find(entry => entry.name === name);
  if (!field || filterTypeOf(field.kind) === type) return config;
  const kept = Object.fromEntries(
    Object.entries(field).filter(([key]) => !RETYPE_CLEARED.has(key)),
  );
  const retyped: DashboardField = {
    ...kept,
    name: field.name,
    label: field.label,
    kind: DASHBOARD_FILTER_KINDS[type][0],
    ...(field.multiple &&
    (type === 'text' || type === 'id' || type === 'number')
      ? { multiple: true as const }
      : {}),
  };
  return unwire(
    mapFilter(config, name, () => retyped),
    name,
  );
}

/**
 * The board without a filter, and without every wire to it.
 * @experimental
 */
export function removeFilter(
  config: DashboardViewConfig,
  name: string,
): DashboardViewConfig {
  const fields = fieldsOf(config);
  if (!fields.some(field => field.name === name)) return config;
  return unwire(
    { ...config, fields: fields.filter(field => field.name !== name) },
    name,
  );
}

export function mapFilter(
  config: DashboardViewConfig,
  name: string,
  change: (field: DashboardField) => DashboardField,
): DashboardViewConfig {
  const field = fieldsOf(config).find(entry => entry.name === name);
  if (!field) return config;
  const next = change(field);
  return next === field
    ? config
    : {
        ...config,
        fields: config.fields.map(entry => (entry === field ? next : entry)),
      };
}

/** Every wire to one filter taken off the panels. */
function unwire(
  config: DashboardViewConfig,
  name: string,
): DashboardViewConfig {
  const ids = config.panels.flatMap(panel =>
    isViewPanel(panel) ? [panel.id] : [],
  );
  return unbindPanels(config, name, ids, { byHand: false });
}
