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
 * Where a panel may sit on a board's grid (#9925): the one rule admission
 * reports against (`validateLayout`) and placement asks (`fitsGrid`), so
 * nothing placed can come back from admission as an error, and the panels a
 * placement is made among (`fitting`).
 */

import {
  DASHBOARD_GRID_COLUMNS,
  type Issue,
  type IssuePath,
  type PanelLayout,
} from '../model/index.js';
import { isPlainObject, issue } from '../filter/index.js';

/**
 * The rows a board has (#9925): far more than a board laid out by hand
 * reaches. A backstop: placing a panel still walks the rows, so a board
 * near the limit is slow to arrange until placement jumps between rows.
 */
const GRID_ROWS = 10_000;

/**
 * What is wrong with one panel's geometry. `fitsGrid` asks the same thing,
 * so a placement the runtime makes is never one this reports. `id` names
 * the panel where a finding says which one passes the last row.
 */
export function validateLayout(
  layout: PanelLayout | undefined,
  path: IssuePath,
  columns: number,
  id = '',
): Issue[] {
  if (!layout) return [issue('dashboard.layout.missing', path)];

  const issues: Issue[] = [];
  for (const axis of ['x', 'y'] as const)
    if (!isNonNegativeInteger(layout[axis]))
      issues.push(issue('dashboard.layout.invalid', [...path, axis]));
  for (const size of ['w', 'h'] as const)
    if (!isPositiveInteger(layout[size]))
      issues.push(issue('dashboard.layout.invalid', [...path, size]));
  // Left out on every board saved before a panel could say (D68).
  if (
    layout.fixedHeight !== undefined &&
    typeof layout.fixedHeight !== 'boolean'
  )
    issues.push(issue('dashboard.layout.invalid', [...path, 'fixedHeight']));

  // A panel reaching past the last column wraps or disappears in the adapter.
  if (issues.length === 0 && layout.x + layout.w > columns)
    issues.push(issue('dashboard.layout.out-of-grid', path, { columns }));
  if (issues.length === 0 && layout.y + layout.h > GRID_ROWS)
    issues.push(
      issue('dashboard.layout.out-of-rows', path, { id, rows: GRID_ROWS }),
    );
  return issues;
}

/**
 * Whether a layout is one admission accepts: `x` and `y` non-negative
 * integers, `w` and `h` positive ones, `x + w` inside the grid and
 * `y + h` inside its rows (#9925). The same rule `validateDashboard`
 * reports against, so nothing placed here can come back from it as an error.
 */
export function fitsGrid(
  layout: unknown,
  columns: number = DASHBOARD_GRID_COLUMNS,
): layout is PanelLayout {
  return (
    isPlainObject(layout) &&
    validateLayout(layout as unknown as PanelLayout, [], columns).length === 0
  );
}

/**
 * The panels a placement is made among: those admission takes (`fitsGrid`),
 * and the one being placed. A stored panel past the grid or its last row
 * takes no part, so a gesture never walks the rows down to it (#9925).
 */
export function fitting<P extends PanelLayout>(
  panels: readonly P[],
  columns: number,
  id?: string,
): P[] {
  return panels.filter(
    panel =>
      (id !== undefined && 'id' in panel && panel.id === id) ||
      fitsGrid(panel, columns),
  );
}

function isNonNegativeInteger(value: number): boolean {
  return Number.isInteger(value) && value >= 0;
}

function isPositiveInteger(value: number): boolean {
  return Number.isInteger(value) && value > 0;
}
