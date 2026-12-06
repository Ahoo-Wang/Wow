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

import { useCallback, useMemo, useRef, useState, type ReactNode } from 'react';
import { isOwnedPanel } from '../../dashboard/index.js';
import type {
  FieldOption,
  ViewInstance,
  ViewScope,
} from '../../model/index.js';
import { mayCreate } from '../../runtime/permissions.js';
import type { DashboardController } from '../../react/index.js';
import type { DashboardRuntime, ViewEngine } from '../../runtime/index.js';
import { panelNames } from './DashboardPanelCard.js';
import type { MessageFormatters } from '../kit/MessagesProvider.js';
import type { MessageKey } from '../kit/messages.js';
import { SaveAsDialog } from '../workbench/SaveAsDialog.js';
import type { DashboardEditExtensions, NewPanelSpot } from './extensions.js';
import { NewAnalysisDialog, type NewAnalysis } from './NewAnalysisDialog.js';
import { PresentationDialog } from './PresentationDialog.js';
import { usePanelSaves } from './panelSaves.js';

/** Options of `useDashboardExtensions`. */
export interface DashboardExtensionsOptions {
  engine: ViewEngine;
  /** The board's runtime, while one is open. */
  runtime: DashboardRuntime | null;
  dashboard: DashboardController;
  /**
   * The wording in force where the board is drawn — the workbench's own,
   * merged over the host's — for what the dialogs announce.
   */
  messages: MessageFormatters;
  /** The tab bar, drawn under the edit bar and over the panels. */
  tabBar?: ReactNode;
  /**
   * The board's one voice (`useAnnouncer`): what a dialog did is said where
   * everything else on the board is, never in a second region of its own.
   */
  say(message: string): void;
  /**
   * The whole list of options behind a `remote` key, where the host has it
   * at hand: the value editor filters it as the reader types, rather than
   * searching the source the engine's `optionSource` answers.
   */
  optionsFor?(remote: string): FieldOption[] | undefined;
}

/** What is open: nothing, or one of the dialogs and what it is for. */
type Open =
  | { kind: 'new'; spot: NewPanelSpot }
  | { kind: 'look'; panelId: string }
  | { kind: 'promote'; panelId: string }
  | { kind: 'share'; panelId: string; view: ViewInstance };

/**
 * The control a dialog was asked for from: the trigger of the menu that is
 * open as its item is pressed (the item goes with the menu), else what has
 * the focus — an empty board's own button.
 */
function opener(): HTMLElement | null {
  if (typeof document === 'undefined') return null;
  const trigger = document.querySelector<HTMLElement>(
    '[aria-haspopup="menu"][aria-expanded="true"]',
  );
  const active = document.activeElement;
  return trigger ?? (active instanceof HTMLElement ? active : null);
}

/**
 * The board's extensions (`DashboardEditExtensions`) as the default
 * workbench fills them: 「新建分析」 opens the dialog a board-owned analysis
 * is made in, 「改这里的展示」 the visualization panel for one panel's look,
 * 「恢复为视图的样子」 puts the view's own look back, 「另存为视图」 the save-as
 * dialog that promotes an owned analysis, 「复制为共享视图并替换」 the same
 * dialog copying a personal view for a shared board, and the tab bar. The edit bar and
 * the panel menu read them (`panelCommands`) and show an entry only while
 * the board is built; here are the commands and the dialogs they open,
 * which the workbench draws beside the board.
 *
 * Every command goes through the board's own edits (`DashboardEditing`),
 * so nothing is written until 保存 saves the board.
 */
export function useDashboardExtensions(options: DashboardExtensionsOptions): {
  extensions: DashboardEditExtensions;
  dialogs: ReactNode;
} {
  const { extensions, dialogs } = useBuilding(options);
  return { extensions, dialogs };
}

/** What `useBuilding` gives the default workbench. */
interface Building {
  extensions: DashboardEditExtensions;
  dialogs: ReactNode;
  follow(from: DashboardRuntime, instance: ViewInstance): void;
}

/**
 * `useDashboardExtensions`, with what only the default workbench tells it:
 * a board with no saved instance that it saved as one (`follow`), so the
 * outcomes its panel dialogs hold go with the board to the instance.
 */
export function useBuilding({
  engine,
  runtime: board,
  dashboard,
  messages,
  tabBar,
  optionsFor,
  say,
}: DashboardExtensionsOptions): Building {
  const [open, setOpen] = useState<Open | null>(null);
  // Where the keyboard goes as a dialog closes: the control that asked,
  // noted as it asks. Read through one stable function — the dialog's focus
  // manager re-arms whenever `finalFocus` is a new function, and hands the
  // keyboard back on the way, which would take it out of an open dialog.
  const back = useRef<HTMLElement | null>(null);
  const finalFocus = useCallback(
    () => (back.current?.isConnected ? back.current : true),
    [],
  );
  const ask = useCallback((next: Open) => {
    back.current = opener();
    setOpen(next);
  }, []);
  const saves = usePanelSaves(engine, board, messages);
  const { saving, begin, saveWith, heldLine, follow } = saves;
  const names = panelNames(dashboard.panels, messages);
  const panelOf = (panelId: string | undefined) =>
    dashboard.panels.find(panel => panel.id === panelId) ?? null;

  // Made once per board, so a menu reading them does not change every
  // render; each reads the board when it runs.
  const commands = useMemo<DashboardEditExtensions>(
    () =>
      board
        ? {
            onAddOwnedAnalysis: spot => ask({ kind: 'new', spot }),
            onEditPresentation: panelId => ask({ kind: 'look', panelId }),
            onResetPresentation: panelId =>
              board.setPresentation(panelId, null),
            onSaveOwnedAsView: panelId => {
              begin();
              ask({ kind: 'promote', panelId });
            },
            copyAsShared: {
              // On a system board the copy is a system view (D81), and only
              // an admin can make one: nobody else is offered the entry.
              system: board.getSnapshot().scope === 'system',
              offered: definitionId =>
                board.getSnapshot().scope === 'system'
                  ? mayCreate(engine.permissions(definitionId), 'system')
                  : engine.permissions(definitionId).createShared,
              open: panelId => {
                // The view as it was when asked: the copy lands before the
                // dialog closes, and the panel then shows the copy.
                const view = board.panelRuntime(panelId)?.getSnapshot().saved;
                if (!view) return;
                begin();
                ask({ kind: 'share', panelId, view });
              },
            },
          }
        : {},
    [board, ask, begin, engine],
  );
  const extensions = useMemo<DashboardEditExtensions>(
    () => (tabBar === undefined ? commands : { ...commands, tabBar }),
    [commands, tabBar],
  );

  const add = (analysis: NewAnalysis): boolean => {
    if (!board || open?.kind !== 'new') return false;
    const id = board.addPanel(
      {
        kind: 'view',
        title: analysis.title,
        owned: { definitionId: analysis.definitionId, config: analysis.config },
      },
      open.spot,
    );
    if (id === null) return false;
    say(
      messages.label('label.panel.new-analysis.added', {
        title: analysis.title,
      }),
    );
    return true;
  };

  const close = (next: boolean) => {
    if (!next) setOpen(null);
  };
  const looked = open?.kind === 'look' ? panelOf(open.panelId) : null;
  const promoted = open?.kind === 'promote' ? panelOf(open.panelId) : null;
  const owned =
    promoted?.panel.kind === 'view' && isOwnedPanel(promoted.panel)
      ? promoted.panel.owned
      : null;
  const ownedDefinition = owned
    ? engine.definitions.get(owned.definitionId)
    : undefined;
  const permissions = owned ? engine.permissions(owned.definitionId) : null;
  // The system audience too, where it is granted (D81): a system board's
  // panels may show system views alone.
  const can = permissions ? withSystem(permissions) : NO_AUDIENCE;
  // The saved view a shared board's panel stands on, while it is copied.
  const sharing = open?.kind === 'share' ? open : null;
  // A system board's copy is a system view (D81).
  const toSystem = board?.getSnapshot().scope === 'system';
  const source = sharing?.view ?? null;
  const scope = board?.getSnapshot().scope;
  const boardScope: ViewScope =
    scope === 'personal'
      ? 'personal'
      : scope === 'system' && 'createSystem' in can && can.createSystem
        ? 'system'
        : 'shared';

  const dialogs = board && (
    <>
      <NewAnalysisDialog
        engine={engine}
        open={open?.kind === 'new'}
        onOpenChange={close}
        onAdd={add}
        optionsFor={optionsFor}
        finalFocus={finalFocus}
      />
      <PresentationDialog
        panel={looked}
        name={looked ? (names.get(looked.id) ?? '') : ''}
        editing={board}
        onOpenChange={close}
        finalFocus={finalFocus}
      />
      <SaveAsDialog
        open={owned !== null}
        onOpenChange={close}
        finalFocus={finalFocus}
        intent="promote"
        // The panel's own title or its view's, keys and all — the dialog
        // says them and gives a key left as shown back as the key (D2);
        // only a panel with neither takes the name the board made up.
        title={
          promoted
            ? promoted.title ||
              promoted.runtime?.getSnapshot()?.title ||
              (names.get(promoted.id) ?? '')
            : ''
        }
        description={messages.label('label.panel.save-owned.description', {
          definition: ownedDefinition?.title ?? '',
        })}
        // The board's audience first: a shared board that stood on a
        // personal view would be a panel some of its readers cannot open.
        defaultScope={boardScope}
        held={heldLine(promoted?.id ?? null, () => setOpen(null))}
        commands={{
          can,
          state: saving,
          saveAs: async ({ title, scope }) => {
            if (!promoted) return null;
            return saveWith({
              panelId: promoted.id,
              save: () =>
                engine.saveOwnedView(board, promoted.id, { title, scope }),
              saved: sayLanded(
                say,
                messages,
                'label.panel.save-owned.saved',
                title,
              ),
            });
          },
        }}
      />
      <SaveAsDialog
        open={source !== null}
        onOpenChange={close}
        finalFocus={finalFocus}
        intent={toSystem ? 'share-system' : 'share'}
        held={heldLine(sharing?.panelId ?? null, () => setOpen(null))}
        title={source?.title ?? ''}
        description={messages.label(
          toSystem
            ? 'label.panel.copy-system.description'
            : 'label.panel.copy-shared.description',
          {
            view: source?.title ?? '',
            definition: source
              ? (engine.definitions.get(source.definitionId)?.title ?? '')
              : '',
          },
        )}
        commands={{
          can: source
            ? withSystem(engine.permissions(source.definitionId))
            : NO_AUDIENCE,
          state: saving,
          saveAs: async ({ title, scope }) => {
            if (!sharing) return null;
            return saveWith({
              panelId: sharing.panelId,
              save: () =>
                engine.copyPanelView(board, sharing.panelId, { title, scope }),
              saved: sayLanded(
                say,
                messages,
                toSystem
                  ? 'label.panel.copy-system.saved'
                  : 'label.panel.copy-shared.saved',
                title,
              ),
            });
          },
        }}
      />
    </>
  );
  return { extensions, dialogs, follow };
}

/**
 * What a panel dialog says once its save landed: `pointedKey`'s sentence
 * when the panel shows the view made, else one naming the view — a retry
 * after the board was left and opened again makes the view and leaves the
 * panel as it was (#8104).
 */
function sayLanded(
  say: (message: string) => void,
  messages: MessageFormatters,
  pointedKey: MessageKey,
  title: string,
) {
  return (instance: ViewInstance, pointed: boolean) =>
    say(
      pointed
        ? messages.label(pointedKey, { title })
        : messages.label('label.panel.save.unpointed', {
            title: instance.title,
          }),
    );
}

/** The audiences offered where nothing is being saved. */
const NO_AUDIENCE = { createPersonal: false, createShared: false };

/** Permissions with the system audience too, where it is granted (D81). */
function withSystem<P extends Parameters<typeof mayCreate>[0]>(
  permissions: P,
): P & { createSystem: boolean } {
  return { ...permissions, createSystem: mayCreate(permissions, 'system') };
}
