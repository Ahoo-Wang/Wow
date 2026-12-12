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
 * Keeps the workbench title bar mounted while switching from one opened view
 * to the next (#8965): while the incoming view opens, the header holds its
 * place with `data-switching="true"`, reads the incoming view's title, kind
 * and scope from `workbench.list.items` where available, and keeps its write
 * and editor controls inert without touching a disposed runtime.
 */

import { createContext, useContext, useState } from 'react';
import {
  audienceOf,
  type ViewConfig,
  type ViewInstance,
  type ViewInstanceSummary,
  type ViewKind,
  type ViewScope,
} from '../../model/index.js';
import type {
  RefreshController,
  SaveAbilities,
  SaveCommands,
  WorkbenchController,
} from '../../react/index.js';
import type { ViewHeaderState } from './ViewHeader.js';

interface LastHeader {
  definitionId: string;
  title: string;
  scope: ViewScope;
  saved: ViewInstance | null;
  config: ViewConfig;
  kind: ViewKind;
  currentId: string | null;
  editorLabel: string | undefined;
  hasEditorModes: boolean;
  saveCan: SaveAbilities;
  refreshIntervals: readonly number[];
}

export interface HeldHeader {
  state: ViewHeaderState;
  kind: ViewKind;
  currentId: string | null;
  editorLabel: string | undefined;
  hasEditorModes: boolean;
  commands: SaveCommands;
  refresh: RefreshController;
}

export interface StableHeader {
  /** True while switching from a previously opened view to a loading one. */
  switching: boolean;
  /** The header snapshot shown while `switching` is true, else `null`. */
  held: HeldHeader | null;
}

const NOT_SWITCHING: StableHeader = { switching: false, held: null };

/**
 * Whether the enclosing title bar is holding place during a view switch.
 * Private to `/ui` so `SaveActions` disables its controls without changing its
 * public props.
 */
export const HeaderSwitchingContext = createContext(false);

export function useHeaderSwitching(): boolean {
  return useContext(HeaderSwitchingContext);
}

/**
 * Tracks the last opened view's header chrome using render-time state
 * adjustment (React Compiler-safe) so switching views keeps `[data-slot="view-header-block"]`
 * mounted instead of unmounting it for a skeleton.
 */
export function useStableHeader({
  workbench,
  definitionId,
  open,
  none,
  editorLabel,
  hasEditorModes,
}: {
  workbench: WorkbenchController;
  /** The definition the shell is currently drawing, when known. */
  definitionId?: string;
  open: boolean;
  none: boolean;
  editorLabel: string | undefined;
  hasEditorModes: boolean;
}): StableHeader {
  const [last, setLast] = useState<LastHeader | null>(null);
  const { list, opened, runtime, state, unopenable } = workbench;

  const sameDefinition =
    last !== null &&
    (definitionId !== undefined
      ? definitionId === last.definitionId
      : list.items.length === 0 ||
        list.items[0]?.definitionId === last.definitionId);

  if (open && runtime !== null && state !== null) {
    const next: LastHeader = {
      definitionId: runtime.definition.id,
      title: state.title,
      scope: state.scope,
      saved: state.saved,
      config: state.saved?.config ?? state.draft,
      kind: runtime.kind,
      currentId: state.saved?.id ?? null,
      editorLabel,
      hasEditorModes,
      saveCan: workbench.commands.can,
      refreshIntervals: workbench.refresh.intervals,
    };
    if (headerChanged(last, next)) setLast(next);
  } else if (
    last !== null &&
    (unopenable !== null || none || !sameDefinition)
  ) {
    setLast(null);
  }

  const switching =
    !open && !unopenable && opened.status === 'loading' && sameDefinition;

  if (!switching || last === null) return NOT_SWITCHING;

  const incoming =
    workbench.openId === null
      ? undefined
      : list.items.find(item => item.id === workbench.openId);
  const shownKind = incoming?.kind ?? last.kind;
  const shownState: ViewHeaderState = incoming
    ? {
        title: incoming.title,
        scope: incoming.scope,
        saved: savedPlaceholder(incoming, last.config),
        dirty: false,
        draft: last.config,
      }
    : {
        title: last.title,
        scope: last.scope,
        saved: last.saved,
        dirty: false,
        draft: last.config,
      };

  return {
    switching: true,
    held: {
      state: shownState,
      kind: shownKind,
      currentId: incoming?.id ?? workbench.openId ?? last.currentId,
      editorLabel: shownKind === 'dashboard' ? undefined : last.editorLabel,
      hasEditorModes: shownKind === 'record' ? last.hasEditorModes : false,
      // `workbench.runtime` is `null` while switching, so `workbench.commands`
      // and `workbench.refresh` already bind every handler to safe no-ops;
      // keep only the button visibility and interval ladder from `last`.
      commands: {
        ...workbench.commands,
        can: { ...last.saveCan, revert: false },
        state: {
          pending: false,
          error: null,
          write: null,
          dirty: false,
          blocked: true,
          hasErrors: false,
          audience: audienceOf(shownState.scope),
          isNew: shownState.saved === null,
          applies: false,
          lastSavedAt: null,
        },
      },
      refresh: {
        ...workbench.refresh,
        intervals: last.refreshIntervals,
      },
    },
  };
}

function savedPlaceholder(
  incoming: ViewInstanceSummary,
  config: ViewConfig,
): ViewInstance {
  return {
    id: incoming.id,
    definitionId: incoming.definitionId,
    title: incoming.title,
    scope: incoming.scope,
    revision: '0',
    config,
  };
}

function headerChanged(last: LastHeader | null, next: LastHeader): boolean {
  if (last === null) return true;
  return (
    last.definitionId !== next.definitionId ||
    last.title !== next.title ||
    last.scope !== next.scope ||
    last.saved?.id !== next.saved?.id ||
    last.kind !== next.kind ||
    last.currentId !== next.currentId ||
    last.editorLabel !== next.editorLabel ||
    last.hasEditorModes !== next.hasEditorModes ||
    !sameSaveCan(last.saveCan, next.saveCan) ||
    !sameNumbers(last.refreshIntervals, next.refreshIntervals)
  );
}

function sameSaveCan(left: SaveAbilities, right: SaveAbilities): boolean {
  return (
    left.save === right.save &&
    left.saveAs === right.saveAs &&
    left.rename === right.rename &&
    left.changeAudience === right.changeAudience &&
    left.delete === right.delete &&
    left.createPersonal === right.createPersonal &&
    left.createShared === right.createShared &&
    left.createSystem === right.createSystem &&
    left.local === right.local
  );
}

function sameNumbers(
  left: readonly number[],
  right: readonly number[],
): boolean {
  return (
    left.length === right.length &&
    left.every((value, index) => value === right[index])
  );
}
