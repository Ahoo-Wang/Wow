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
  useLayoutEffect,
  useRef,
  useState,
  type ReactNode,
} from 'react';
import { isViewPanel } from '../../dashboard/index.js';
import type { Issue, ViewInstance } from '../../model/index.js';
import { toIssue } from '../../runtime/failure/issues.js';
import { useHeldWrites, type Held } from '../../react/heldWrites.js';
import { blocksNewIntent } from '../../react/writes.js';
import {
  isViewWriteError,
  type DashboardRuntime,
  type ViewEngine,
} from '../../runtime/index.js';
import { OutcomeActions } from '../kit/OutcomeActions.js';
import type { MessageFormatters } from '../kit/MessagesProvider.js';

/**
 * What a dialog says once its save landed: `pointed` is whether the panel
 * now shows the view made (D22 C).
 */
interface Saved {
  (instance: ViewInstance, pointed: boolean): void;
}

/** Where a panel's save was sent from, with the dialog's word for it landing. */
interface Sent {
  /**
   * The board on screen as it was sent. An entry keyed by its runtime
   * follows it to its saved instance once it is first saved.
   */
  board: DashboardRuntime;
  /** The panel the view was saved from, on that board. */
  panelId: string;
  saved: Saved;
}

/** A panel's held outcome, with where it was sent from. */
interface PanelHeld extends Held, Sent {}

/** Where a dialog's save stands, which the dialog says. */
export interface Saving {
  pending: boolean;
  error: Issue | null;
}

/** The create a panel dialog sends. */
interface SaveView {
  (): Promise<ViewInstance>;
}

/** One panel's save, as a dialog sends it. */
interface PanelSave {
  /** The panel the view is saved from: the slot an unknown is held in. */
  panelId: string;
  save(): Promise<ViewInstance>;
  /** Told once it landed, by the first attempt or by the retry. */
  saved: Saved;
}

/** Between a board's part of a key and its panel's: no id holds it. */
const SEP = '\u0000';

/** The board part of a key for its saved instance. */
const savedPart = (id: string) => `saved${SEP}${id}`;

/** The board part of a key for a board's runtime, while it has no saved instance. */
const runtimePart = (id: string) => `runtime${SEP}${id}`;

/**
 * The board part of a held entry's key: the board's saved instance, so the
 * same board opened again finds its panels' outcomes; a board not saved
 * yet is keyed by its runtime, and its entries move to its saved instance
 * when it is first saved.
 */
function boardPart(board: DashboardRuntime): string {
  const saved = board.getSnapshot().saved?.id;
  return saved === undefined ? runtimePart(board.id) : savedPart(saved);
}

/** Where a panel's outcome is held: its board and its id (every board has a `panel-1`). */
function keyOf(board: DashboardRuntime, panelId: string): string {
  return `${boardPart(board)}${SEP}${panelId}`;
}

/**
 * Whether `board` shows the view a save made in `panelId`: a view panel,
 * not owned, on `instance`. The engine points the panel only while the
 * board the write was sent with is open; a retry after that board was left
 * and opened again makes the view and leaves the panel as it was.
 */
function points(
  board: DashboardRuntime | null,
  panelId: string,
  instance: ViewInstance,
): boolean {
  const panel = board
    ?.getSnapshot()
    .draft.panels.find(entry => entry.id === panelId);
  return (
    isViewPanel(panel) &&
    panel.owned === undefined &&
    panel.instanceId === instance.id
  );
}

/**
 * The saves a board's panel dialogs send (另存为视图, 复制为共享视图并替换…,
 * 复制为系统视图并替换…), and the outcome each one leaves (#8104).
 *
 * The create goes out through no runtime (`panelViews.ts`), so the error
 * it rejects with is the only address its outcome has. An `unknown` is
 * held per board and panel, and that panel's dialog shows it with 重试 and
 * 放弃 when it opens again too: on the same board opened again, and on a
 * new board once it is first saved. Its submit waits for it, because
 * another title would be a second create that the first may already have
 * made. A refusal is said in the dialog, and is let go of in the engine
 * after the commit that says it.
 */
export function usePanelSaves(
  engine: ViewEngine,
  board: DashboardRuntime | null,
  messages: MessageFormatters,
) {
  const [saving, setSaving] = useState<Saving>(IDLE);
  // An unknown held for its panel's dialog; a refusal held until the
  // commit that says it has let it go of in the engine. Entries outlive
  // the board on screen.
  const { held, put, replay, abandon } = useHeldWrites<PanelHeld>(engine);
  // The board on screen as a save lands, not the one it was sent from.
  const current = useRef(board);
  useLayoutEffect(() => {
    current.current = board;
  });
  // The instance each board not saved before was saved as (`follow`), by
  // its runtime's id.
  const followed = useRef(new Map<string, string>());
  // A board first saved: what its panels hold under its runtime moves to
  // its saved instance, where its dialogs now look. The board saved in
  // place has a saved instance of its own; the workbench's first save is a
  // copy (`follow`), which it opens as another runtime, so the board saved
  // may never be drawn again. Each entry asks the board it was sent from,
  // after any render in which a board, its saved id or an entry moved.
  const savedId = board?.getSnapshot().saved?.id;
  useLayoutEffect(() => {
    for (const [key, entry] of held) {
      const from = entry.board;
      const moved =
        from.getSnapshot().saved?.id ?? followed.current.get(from.id);
      if (
        moved !== undefined &&
        key === `${runtimePart(from.id)}${SEP}${entry.panelId}`
      ) {
        put(`${savedPart(moved)}${SEP}${entry.panelId}`, entry);
        put(key, null);
      }
    }
  }, [board, savedId, held, put]);

  /**
   * `from`, a board with no saved instance, was saved as `instance`: its
   * panels' outcomes follow it there. A board saved before keeps its own.
   */
  const follow = useCallback(
    (from: DashboardRuntime, instance: ViewInstance) => {
      if (from.getSnapshot().saved === null)
        followed.current.set(from.id, instance.id);
    },
    [],
  );

  const send = useCallback(
    async (
      key: string,
      { board: from, panelId, saved }: Sent,
      save: SaveView,
    ): Promise<ViewInstance | null> => {
      setSaving({ pending: true, error: null });
      try {
        const result = await save();
        put(key, null);
        setSaving(IDLE);
        saved(result, points(current.current, panelId, result));
        return result;
      } catch (error) {
        if (isViewWriteError(error))
          put(key, { state: error.state, board: from, panelId, saved });
        setSaving({
          pending: false,
          error: toIssue(error, 'view.save.failed'),
        });
        return null;
      }
    },
    [put],
  );

  /** A dialog's save, held to its panel's outcome. */
  const saveWith = useCallback(
    ({ panelId, save, saved }: PanelSave): Promise<ViewInstance | null> =>
      current.current
        ? send(
            keyOf(current.current, panelId),
            { board: current.current, panelId, saved },
            save,
          )
        : Promise.resolve(null),
    [send],
  );

  /** Opening a panel's dialog: a fresh question, its held unknown kept. */
  const begin = useCallback(() => setSaving(IDLE), []);

  /**
   * The held unknown of `panelId`, as the line its dialog draws in place
   * of the refusal, with 重试 and 放弃; `null` with none. `close` is the
   * dialog's, for a retry that landed.
   */
  const heldLine = (panelId: string | null, close: () => void): ReactNode => {
    const key = board && panelId !== null ? keyOf(board, panelId) : null;
    const entry = key === null ? undefined : held.get(key);
    if (key === null || !entry || !blocksNewIntent(entry.state)) return null;
    const { state } = entry;
    return (
      <OutcomeActions
        state={state}
        pending={saving.pending}
        what={
          state.payload.action === 'create'
            ? messages.label('label.write.action.saveAsTitled', {
                title: state.payload.input.title,
              })
            : undefined
        }
        actions={{
          retry: () => {
            void send(
              key,
              entry,
              // A create replays to the instance it made.
              () => replay(entry) as Promise<ViewInstance>,
            ).then(landed => landed !== null && close());
          },
          leave: () => {
            abandon(key);
            setSaving(IDLE);
          },
        }}
      />
    );
  };

  return { saving, begin, saveWith, heldLine, follow };
}

const IDLE: Saving = { pending: false, error: null };
