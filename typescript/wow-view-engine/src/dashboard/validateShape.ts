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
  DASHBOARD_GRID_COLUMNS,
  type DashboardTimeGrouping,
  type DashboardViewConfig,
  type Issue,
} from '../model/index.js';
import { isPlainObject, issue } from '../filter/index.js';
import { shape } from './shape.js';

/**
 * The parts every later check reads without asking: the grid the layouts
 * are written in, the three arrays, and each field entry, which the shared
 * config check maps by name before this kernel's own rules get to look at
 * it.
 *
 * A grid other than this engine's is refused rather than drawn: its numbers
 * mean other cells. A config that does not say its grid is refused the
 * same way, since nothing says which cells its numbers mean.
 */
export function validateShape(config: DashboardViewConfig): Issue[] {
  const issues: Issue[] = [];
  if (config.columns !== DASHBOARD_GRID_COLUMNS)
    issues.push(
      issue('dashboard.grid.unsupported', ['columns'], {
        columns: DASHBOARD_GRID_COLUMNS,
      }),
    );
  if (!Array.isArray(config.tabs)) issues.push(shape(['tabs'], 'array'));
  if (!Array.isArray(config.fields)) issues.push(shape(['fields'], 'array'));
  else
    config.fields.forEach((field, index) => {
      if (!isPlainObject(field) || typeof field.name !== 'string')
        issues.push(shape(['fields', index], 'object'));
    });
  if (!Array.isArray(config.panels)) issues.push(shape(['panels'], 'array'));
  return issues;
}

/**
 * The board's time grouping as the filters read it: one whose `units` is a
 * list, else none. A stored grouping of another shape is refused by
 * admission (`dashboard.shape.invalid`, `validateTimeGrouping`); until then
 * nothing reads it as a grouping.
 */
export function timeGroupingOf(
  config: DashboardViewConfig,
): DashboardTimeGrouping | undefined {
  const grouping: unknown = config.timeGrouping;
  return isPlainObject(grouping) && Array.isArray(grouping.units)
    ? (grouping as unknown as DashboardTimeGrouping)
    : undefined;
}
