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

import type { ToolJsonObject } from '../core/contract.js';
import { isEmptyFilter, isFilterLeaf } from '@ahoo-wang/wow-view-engine/spi';
import { FilterOperators } from './wire.js';
import type {
  DataViewDefinition,
  FilterNode,
  FilterTree,
} from '@ahoo-wang/wow-view-engine';
import type { DashboardRuntime, ViewEngine } from '@ahoo-wang/wow-view-engine';
import { scopeNotCarried } from './carriedScope.js';
import { underCurrentNames } from './definitionFields.js';
import { stableFingerprint } from '../core/snapshots.js';
import { shownOffBoard } from './withheldBoard.js';

/**
 * Whether a board holds anything that is not its reader's: a filter its host
 * holds, at a value, or a fixed scope.
 */
export function boardHolds(board: DashboardRuntime): boolean {
  const { applied, filters } = board.getSnapshot();
  return (
    !isEmptyFilter(applied.fixed) ||
    Object.entries(filters.values).some(
      ([name, value]) => value != null && board.holdsFilter?.(name) === true,
    )
  );
}

/**
 * What a board holds (`boardHolds`) over `def`: what its panels of `def` run
 * under, every one's together, those on a tab not shown yet included. An
 * error where no panel says how that narrows `def`, one cannot be read and
 * might, or what is held is withheld on the board and not in `def`.
 */
export function boardScopeOnto(
  board: DashboardRuntime,
  def: DataViewDefinition,
  engine: ViewEngine,
): { readonly scope: FilterTree | null } | { readonly error: ToolJsonObject } {
  if (!boardHolds(board)) return { scope: null };
  const refused = (why: string) => ({ error: scopeNotCarried(def.id, [why]) });
  const conditions: FilterNode[] = [];
  let over = 0;
  for (const { id, panel } of board.getSnapshot().panels) {
    if (panel.kind !== 'view') continue;
    const shown = board.panelDefinition(id);
    if (!shown)
      return refused(`panel "${id}" cannot be read, and may narrow it`);
    if (shown.id !== def.id) continue;
    over += 1;
    const handed = board.handOver(id);
    if (!handed) return refused(`panel "${id}" cannot be read`);
    const shownThere = shownOffBoard(board, engine, id, handed.scopeFilter);
    if (shownThere.length > 0) {
      return refused(
        `the value held on ${shownThere.join(', ')} is withheld on the dashboard and would be shown in "${def.id}"; only the user can open it, in the interface`,
      );
    }
    // A wire may name a field as it was when the board read the panel.
    if (handed.scopeFilter)
      conditions.push(...underCurrentNames(def, handed.scopeFilter).children);
  }
  return over === 0
    ? refused(
        'no panel of the dashboard shows it, so nothing says how what the dashboard holds narrows it',
      )
    : { scope: allOf(conditions) };
}

/**
 * Conditions that all hold, the same one once. A second one on a field is a
 * group of its own: a fixed scope and a held filter may both narrow it.
 */
function allOf(conditions: readonly FilterNode[]): FilterTree | null {
  const seen = new Set<string>();
  const fields = new Set<string>();
  const children: FilterNode[] = [];
  for (const node of conditions) {
    const key = stableFingerprint(node);
    if (seen.has(key)) continue;
    seen.add(key);
    if (!isFilterLeaf(node) || !fields.has(node.field)) children.push(node);
    else children.push({ op: FilterOperators.AND, children: [node] });
    if (isFilterLeaf(node)) fields.add(node.field);
  }
  return children.length > 0 ? { op: FilterOperators.AND, children } : null;
}
