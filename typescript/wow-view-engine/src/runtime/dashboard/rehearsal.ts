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

import type {
  DashboardViewConfig,
  DataViewDefinition,
} from '../../model/index.js';
import type { DataPanelSource } from '../../dashboard/index.js';
import { issue } from '../../filter/index.js';
import { ViewCommandError } from '../write.js';
import type { BoardReading } from './canonical.js';
import type { DashboardRuntime, DashboardRuntimeState } from './contract.js';
import type {
  BoardEdits,
  DashboardEditing,
  DashboardFilterEditing,
} from './editing.js';
import { NO_HISTORY } from './history.js';

/** What an edit of a board is made through: the open one, or a rehearsal. */
export type EditableBoard = DashboardEditing &
  DashboardFilterEditing &
  Pick<DashboardRuntime, 'getSnapshot' | 'setBuilding' | 'revert'>;

/**
 * A board to try edits on: the same commands over the board as it now is,
 * worked out by the same code and put in force nowhere. No panel runs, no
 * subscriber is told, and the history of the board itself stays as it is. So
 * what an edit would leave can be judged before it is made.
 */
export interface BoardRehearsal extends EditableBoard {
  /** The definition of the view a panel shows; `null` while it is not known. */
  definitionOf(panel: DataPanelSource): DataViewDefinition | null;
  /** Whether a panel waits for a definition the engine has not registered. */
  awaitsDefinition(panel: DataPanelSource): boolean;
}

/** A runtime whose edits can be tried (`rehearsalOf`). */
interface Rehearsing {
  rehearsal(): BoardRehearsal;
}

/** The board of `runtime`, to try edits on. */
export function rehearsalOf(runtime: DashboardRuntime): BoardRehearsal {
  const own = runtime as DashboardRuntime & Partial<Rehearsing>;
  if (!own.rehearsal)
    throw new ViewCommandError(issue('view.runtime.not-owned', []));
  return own.rehearsal();
}

/** What a rehearsal needs of the runtime whose board it starts from. */
interface RehearsalHost extends Pick<
  BoardRehearsal,
  'definitionOf' | 'awaitsDefinition'
> {
  readonly state: DashboardRuntimeState;
  readonly edits: BoardEdits;
  readonly canonical: BoardReading;
  /** What the filters would hold on a board (`FilterValues.on`). */
  filtersOn(config: DashboardViewConfig): DashboardRuntimeState['filters'];
}

export function boardRehearsal(host: RehearsalHost): BoardRehearsal {
  let { state } = host;
  const left = (
    draft: DashboardViewConfig,
    applied: DashboardViewConfig,
    history: DashboardRuntimeState['history'],
  ): void => {
    const shown = host.canonical(applied);
    state = {
      ...state,
      draft: host.canonical(draft),
      applied: shown,
      filters: host.filtersOn(shown),
      history,
    };
  };
  return {
    ...host.edits.rehearse({
      building: () => state.building,
      draft: () => state.draft,
      applied: () => state.applied,
      seed: () => undefined,
      commit: left,
    }),
    getSnapshot: () => state,
    setBuilding(building) {
      state = { ...state, building };
    },
    revert() {
      const { saved } = state;
      if (!saved) return;
      const config = saved.config as DashboardViewConfig;
      left(config, config, NO_HISTORY);
    },
    definitionOf: panel => host.definitionOf(panel),
    awaitsDefinition: panel => host.awaitsDefinition(panel),
  };
}
