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
  useCallback,
  useEffect,
  useMemo,
  useRef,
  useState,
  type ReactNode,
} from 'react';
import { isOwnedPanel } from '../../dashboard/index.js';
import type {
  FieldOption,
  ViewInstance,
  ViewScope,
} from '../../model/index.js';
import { mayCreate } from '../../runtime/permissions.js';
import { toIssue } from '../../runtime/failure/issues.js';
import type { DashboardController } from '../../react/index.js';
import { useBoundedPermissions } from '../../react/rolePresetContext.js';
import {
  isViewCommandError,
  isViewWriteError,
  type DashboardRuntime,
  type ViewEngine,
  type WriteState,
} from '../../runtime/index.js';
import { SAVE_FAILED, useHeldCreate, type Saving } from './heldCreate.js';
import { panelNames } from './DashboardPanelCard.js';
import type { MessageFormatters } from '../kit/MessagesProvider.js';
import { SaveAsDialog } from '../workbench/SaveAsDialog.js';
import type { DashboardEditExtensions, NewPanelSpot } from './extensions.js';
import { NewAnalysisDialog, type NewAnalysis } from './NewAnalysisDialog.js';
import { PresentationDialog } from './PresentationDialog.js';

/**
 * Options of `useDashboardExtensions`.
 * @experimental
 */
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
 * Which board dialog is open, its keyboard return target, and whether an
 * in-flight save belongs to the current board and opening (#8178). Switching
 * to another board clears the dialog on the same render frame so it never
 * reappears over — or mutates — the next board.
 */
function useBoardDialog(board: DashboardRuntime | null) {
  const [open, setOpen] = useState<Open | null>(null);
  const [forBoard, setForBoard] = useState(board);
  const switched = forBoard !== board;
  const active = switched ? null : open;
  if (switched) {
    setForBoard(board);
    setOpen(null);
  }
  // Where the keyboard goes as a dialog closes: the control that asked,
  // noted as it asks. Read through one stable function — the dialog's focus
  // manager re-arms whenever `finalFocus` is a new function, and hands the
  // keyboard back on the way, which would take it out of an open dialog.
  const back = useRef<HTMLElement | null>(null);
  const current = useRef<{
    board: DashboardRuntime | null;
    open: Open | null;
  }>({ board, open: active });
  useEffect(() => {
    current.current = { board, open: active };
  }, [board, active]);
  useEffect(() => {
    back.current = null;
  }, [board]);
  const finalFocus = useCallback(
    () => (back.current?.isConnected ? back.current : true),
    [],
  );
  const ask = useCallback((next: Open) => {
    back.current = opener();
    setOpen(next);
  }, []);
  const clear = useCallback(() => setOpen(null), []);
  const staleFor = (opened: Open | null) => () =>
    current.current.board !== board || current.current.open !== opened;
  return { active, switched, ask, clear, finalFocus, staleFor };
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
 * @experimental
 */
export function useDashboardExtensions({
  engine,
  runtime: board,
  dashboard,
  messages,
  tabBar,
  optionsFor,
  say,
}: DashboardExtensionsOptions): {
  extensions: DashboardEditExtensions;
  dialogs: ReactNode;
} {
  const permissionsOf = useBoundedPermissions(engine);
  const { active, switched, ask, clear, finalFocus, staleFor } =
    useBoardDialog(board);
  const { saving, setSaving, holding, sent, blocked, heldLine } = useHeldCreate(
    engine,
    messages,
    active,
    clear,
  );
  if (switched) setSaving({ pending: false, error: null });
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
              setSaving({ pending: false, error: null });
              ask({ kind: 'promote', panelId });
            },
            copyAsShared: {
              // On a system board the copy is a system view (D81), and only
              // an admin can make one: nobody else is offered the entry.
              system: board.getSnapshot().scope === 'system',
              offered: definitionId =>
                board.getSnapshot().scope === 'system'
                  ? mayCreate(permissionsOf(definitionId), 'system')
                  : permissionsOf(definitionId).createShared,
              open: panelId => {
                // The view as it was when asked: the copy lands before the
                // dialog closes, and the panel then shows the copy.
                const view = board.panelRuntime(panelId)?.getSnapshot().saved;
                if (!view) return;
                setSaving({ pending: false, error: null });
                ask({ kind: 'share', panelId, view });
              },
            },
          }
        : {},
    [board, ask, permissionsOf, setSaving],
  );
  const extensions = useMemo<DashboardEditExtensions>(
    () => (tabBar === undefined ? commands : { ...commands, tabBar }),
    [commands, tabBar],
  );

  const add = (analysis: NewAnalysis): boolean => {
    if (!board || active?.kind !== 'new') return false;
    const id = board.addPanel(
      {
        kind: 'view',
        title: analysis.title,
        owned: { definitionId: analysis.definitionId, config: analysis.config },
      },
      active.spot,
    );
    if (id === null) return false;
    say(
      messages.label('label.panel.new-analysis.added', {
        title: analysis.title,
      }),
    );
    return true;
  };

  // Refused while a save dialog holds an `unknown` it would strand (#8104),
  // or while its write is still out (#10674).
  const close = (next: boolean) => {
    if (!next && !holding && !saving.pending) clear();
  };
  const looked = active?.kind === 'look' ? panelOf(active.panelId) : null;
  const promoted = active?.kind === 'promote' ? panelOf(active.panelId) : null;
  const owned =
    promoted?.panel.kind === 'view' && isOwnedPanel(promoted.panel)
      ? promoted.panel.owned
      : null;
  const ownedDefinition = owned
    ? engine.definitions.get(owned.definitionId)
    : undefined;
  const permissions = owned ? permissionsOf(owned.definitionId) : null;
  // The system audience too, where it is granted (D81): a system board's
  // panels may show system views alone.
  const can = permissions ? withSystem(permissions) : NO_AUDIENCE;
  // The saved view a shared board's panel stands on, while it is copied.
  const sharing = active?.kind === 'share' ? active : null;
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
        open={active?.kind === 'new'}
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
        held={heldLine}
        commands={{
          can,
          state: saving,
          saveAs: async ({ title, scope }) => {
            if (!promoted || !owned) return null;
            return saveWith(setSaving, sent, blocked, {
              definitionId: owned.definitionId,
              title,
              save: () =>
                engine.saveOwnedView(board, promoted.id, { title, scope }),
              saved: () =>
                say(messages.label('label.panel.save-owned.saved', { title })),
              stale: staleFor(active),
            });
          },
        }}
      />
      <SaveAsDialog
        open={source !== null}
        onOpenChange={close}
        finalFocus={finalFocus}
        intent={toSystem ? 'share-system' : 'share'}
        held={heldLine}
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
            ? withSystem(permissionsOf(source.definitionId))
            : NO_AUDIENCE,
          state: saving,
          saveAs: async ({ title, scope }) => {
            if (!sharing) return null;
            return saveWith(setSaving, sent, blocked, {
              definitionId: sharing.view.definitionId,
              title,
              save: () =>
                engine.copyPanelView(board, sharing.panelId, { title, scope }),
              saved: () =>
                say(
                  messages.label(
                    toSystem
                      ? 'label.panel.copy-system.saved'
                      : 'label.panel.copy-shared.saved',
                    { title },
                  ),
                ),
              stale: staleFor(active),
            });
          },
        }}
      />
    </>
  );
  return { extensions, dialogs };
}

/**
 * One save from a dialog: pending while it runs, `saved` told once it
 * landed, and the error it ended in kept for the dialog to say, answered
 * as `null`. What the write came to in the engine, where it went out, is
 * handed to `sent`. If `stale()` holds by the time the promise settles (the
 * board switched away or a different dialog opened), UI state and the
 * announcer are left untouched (#8178).
 */
async function saveWith<T>(
  setSaving: (saving: Saving) => void,
  sent: (saved: () => void) => (state: WriteState) => void,
  blocked: (definitionId: string, title: string) => void,
  {
    definitionId,
    title,
    save,
    saved,
    stale,
  }: {
    definitionId: string;
    title: string;
    save(): Promise<T>;
    saved(): void;
    stale(): boolean;
  },
): Promise<T | null> {
  setSaving({ pending: true, error: null });
  try {
    const instance = await save();
    if (stale()) return null;
    setSaving({ pending: false, error: null });
    saved();
    return instance;
  } catch (error) {
    if (stale()) return null;
    if (isViewWriteError(error)) sent(saved)(error.state);
    else if (
      isViewCommandError(error) &&
      error.issue.code === 'view.write.unknown-pending'
    )
      blocked(definitionId, title.trim());
    setSaving({ pending: false, error: toIssue(error, SAVE_FAILED) });
    return null;
  }
}

/** The audiences offered where nothing is being saved. */
const NO_AUDIENCE = { createPersonal: false, createShared: false };

/** Permissions with the system audience too, where it is granted (D81). */
function withSystem<P extends Parameters<typeof mayCreate>[0]>(
  permissions: P,
): P & { createSystem: boolean } {
  return { ...permissions, createSystem: mayCreate(permissions, 'system') };
}
