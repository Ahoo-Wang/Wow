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

import type { TextResolver } from '@ahoo-wang/wow-view-engine';
import type { ManageEffect } from './manageViewConfirm.js';
import { describeStored, describeWrite } from './manageViewWrite.js';
import { resolveText } from './text.js';
import {
  manageViewWords,
  type ManageViewPromptFacts,
  type ToolLocale,
} from './titles.js';

/** Whether work of `scope` is other people's too: a shared or a system view. */
function isCommon(scope: string | undefined): boolean {
  return scope === 'shared' || scope === 'system';
}

/**
 * Whether the effect is one a prompt marks destructive: it drops or moves
 * work, or writes over work other people see (a save over, a rename or a
 * delete of a shared view, an add to a shared board).
 */
function isDanger(effect: ManageEffect): boolean {
  switch (effect.action) {
    case 'delete':
    case 'publish_as_system':
    case 'change_audience':
      return true;
    case 'resolve_conflict':
      // Every outcome but a retry drops or replaces something; a retry of a
      // delete deletes, and one to or into shared work writes over it.
      return (
        effect.resolution !== 'retry' ||
        effect.write.action === 'delete' ||
        isCommon(effect.view?.scope) ||
        isCommon(effect.write.scope) ||
        isCommon(effect.write.audience) ||
        // A write to a view that cannot be read any more: its audience is not known.
        (effect.write.viewId != null && effect.view === undefined)
      );
    case 'save':
      return effect.runtime.savedId != null && isCommon(effect.runtime.scope);
    case 'rename':
      return isCommon(effect.view.scope);
    case 'add_to_dashboard':
      return isCommon(effect.board.scope);
    case 'set_default':
      return false;
    case 'save_as':
    case 'duplicate':
    case 'save_owned_view':
      return effect.audience === 'shared';
  }
}

/** The facts a confirmation shows of `effect`, in the user's words. */
export function promptFacts(
  effect: ManageEffect,
  resolver: TextResolver,
  locale: ToolLocale,
): ManageViewPromptFacts {
  const words = manageViewWords(locale);
  const say = (text: string) => resolveText(text, resolver);
  const named = (view: { readonly title: string; readonly id: string }) =>
    `${say(view.title)} (${view.id})`;
  const runtime = 'runtime' in effect ? effect.runtime : undefined;
  const shownView = 'view' in effect ? effect.view : undefined;
  const shownBoard = 'board' in effect ? effect.board : undefined;
  const shownPanel = 'panel' in effect ? effect.panel : undefined;
  const shownDef = 'definition' in effect ? effect.definition : undefined;
  const shownNewTitle = 'newTitle' in effect ? effect.newTitle : undefined;
  const shownAudience = 'audience' in effect ? effect.audience : undefined;
  const shownWrite = 'write' in effect ? effect.write : undefined;
  const shownResolution =
    'resolution' in effect ? effect.resolution : undefined;
  const onScreen = runtime
    ? `${say(runtime.title)} (${runtime.savedId ?? words.unsaved})`
    : undefined;
  // A panel's action names the board it is on; any other names the view
  // on screen when it acts on no saved view of its own.
  const board = shownBoard
    ? named(shownBoard)
    : shownPanel
      ? onScreen
      : undefined;
  const view =
    shownView !== undefined && shownView !== null
      ? named(shownView)
      : shownPanel
        ? undefined
        : onScreen;
  const scope = shownView?.scope ?? (shownPanel ? undefined : runtime?.scope);
  const stored = shownWrite ? describeStored(shownWrite, say) : undefined;
  return {
    action: effect.action,
    ...(effect.action === 'set_default'
      ? { defaultView: view ?? words.cleared }
      : view !== undefined
        ? { view }
        : {}),
    ...(scope !== undefined ? { audience: words.audience(scope) } : {}),
    ...(shownDef ? { definition: named(shownDef) } : {}),
    ...(shownPanel ? { panel: named(shownPanel) } : {}),
    ...(shownNewTitle !== undefined ? { newTitle: shownNewTitle } : {}),
    ...(shownAudience !== undefined
      ? { newAudience: words.audience(shownAudience) }
      : {}),
    ...(board !== undefined ? { dashboard: board } : {}),
    ...(shownBoard
      ? { dashboardAudience: words.audience(shownBoard.scope) }
      : {}),
    ...(shownWrite ? { pendingWrite: describeWrite(shownWrite, say) } : {}),
    ...(stored !== undefined ? { stored } : {}),
    ...(shownResolution !== undefined ? { resolution: shownResolution } : {}),
    danger: isDanger(effect),
  };
}
