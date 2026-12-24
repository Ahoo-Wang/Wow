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

import { useCallback, useContext, useEffect, useRef, useState } from 'react';
import { isViewPanel } from '../../dashboard/panels.js';
import type { DashboardViewConfig, Issue } from '../../model/index.js';
import type {
  DashboardChoice,
  DashboardListing,
  SaveCommands,
} from '../../react/index.js';
import { usePendingWrites } from '../../react/pendingWrites.js';
import { blocksNewIntent, letGo } from '../../react/writes.js';
import { toIssue } from '../../runtime/failure/issues.js';
import type { ViewEngine, WriteState } from '../../runtime/index.js';
import { AlertTitle } from '../components/alert.js';
import { Button } from '../components/button.js';
import {
  Dialog,
  DialogClose,
  DialogDescription,
  DialogFooter,
  DialogHeader,
  DialogTitle,
} from '../components/dialog.js';
import { Spinner } from '../components/spinner.js';
import { LineAlert } from '../kit/alerts.js';
import { useViewMessages } from '../kit/MessagesProvider.js';
import { DialogContent } from '../kit/popups.js';
import { InReachContext } from './engineInReach.js';
import { HeldWrite, type HeldAnswer } from './HeldWrite.js';

/** A definite answer this opening drew and let go: its sentence alone. */
interface Drawn {
  requestId: string;
  sentence: string;
}

const NO_DRAWN: ReadonlyMap<string, readonly Drawn[]> = new Map();

/**
 * Every unsettled add of `viewId`, board by board, among the writes the
 * ledger holds (`usePendingWrites`). Only `addToDashboard` names an added
 * panel, and the panel it names points at the view it put there — so a
 * board's own save, and another view's add to the same board, are never
 * taken for this one's.
 */
function heldAdds(
  writes: ReadonlyMap<string, WriteState>,
  viewId: string,
): ReadonlyMap<string, readonly WriteState[]> {
  const found = new Map<string, WriteState[]>();
  for (const state of writes.values()) {
    const payload = state.payload;
    if (payload.action !== 'save' || payload.addedPanel === undefined) continue;
    const { panels } = payload.config as DashboardViewConfig;
    const panel = panels?.find(each => each.id === payload.addedPanel);
    if (!panel || !isViewPanel(panel) || panel.instanceId !== viewId) continue;
    found.set(payload.id, [...(found.get(payload.id) ?? []), state]);
  }
  return found;
}

/**
 * Whether the header's add failure is answered: it says an add was left
 * `unknown` (`toIssue`), and the ledger holds no `unknown` add of `viewId`
 * any more — retried to its landing or abandoned, in this header's dialog or
 * through any other entrance. Read from the ledger's writes as the header
 * renders (`usePendingWrites`; `null` with no engine in reach), so a second
 * add still out keeps the line, and a header mounted afresh does not say it
 * again.
 */
export function addAnswered(
  error: Issue | null,
  writes: ReadonlyMap<string, WriteState> | null,
  viewId: string | null,
): boolean {
  if (error?.code !== 'view.addToDashboard.failed.unknown') return false;
  if (!writes || viewId === null) return false;
  for (const states of heldAdds(writes, viewId).values())
    if (states.some(blocksNewIntent)) return false;
  return true;
}

/** What the ledger holds for one board's row, read as the dialog renders. */
interface HeldRow {
  /** The `unknown` add, with its ways out: the board's button is stopped. */
  unknown: WriteState | undefined;
  /** Each definite answer, said once: this opening's copies and the ledger's. */
  said: readonly Drawn[];
}

/**
 * The view's adds the ledger holds, board by board, for an opening of the
 * dialog (#8104). The ledger is read at each render, subscribed
 * (`usePendingWrites`): a write held or settled through any entrance draws
 * the dialog again. A definite answer drawn — on a listed board or on one the list no longer
 * offers — is let go in the effect after the commit that drew it, and only
 * its sentence is kept, for this opening. An `unknown` is never copied.
 */
function useHeldAdds(open: boolean, boards: readonly DashboardChoice[] | null) {
  const messages = useViewMessages();
  const { engine, viewId } = useContext(InReachContext);
  const [drawn, setDrawn] = useState(NO_DRAWN);
  const writes = usePendingWrites(engine);
  const [shown, setShown] = useState(open);
  if (shown !== open) {
    setShown(open);
    if (open) setDrawn(NO_DRAWN);
  }
  const reach = engine && viewId !== null ? { engine, viewId } : null;
  const ledger = reach?.engine ?? null;
  const held =
    reach && open && boards !== null ? heldAdds(writes, reach.viewId) : null;
  // Asked only of a definite answer: an `unknown` is drawn by `HeldWrite`.
  const sentenceOf = useCallback(
    (state: WriteState): string =>
      state.kind === 'rejected'
        ? messages.issue(state.issue)
        : messages.label('label.board-pick.conflict'),
    [messages],
  );

  useEffect(() => {
    if (!ledger || !held) return;
    const said: [string, Drawn][] = [];
    for (const [boardId, states] of held)
      for (const state of states) {
        if (blocksNewIntent(state)) continue;
        said.push([
          boardId,
          { requestId: state.requestId, sentence: sentenceOf(state) },
        ]);
        letGo(ledger, state);
      }
    if (said.length === 0) return;
    // The ledger is the system this follows: what it no longer holds, the
    // dialog keeps the sentence of — once, for the rest of this opening.
    // eslint-disable-next-line react-hooks/set-state-in-effect -- see above
    setDrawn(current => {
      const next = new Map(current);
      for (const [boardId, one] of said)
        if (!next.get(boardId)?.some(d => d.requestId === one.requestId))
          next.set(boardId, [...(next.get(boardId) ?? []), one]);
      return next;
    });
  }, [ledger, held, sentenceOf]);

  const rowOf = (boardId: string): HeldRow => {
    const states = held?.get(boardId) ?? [];
    const kept = drawn.get(boardId) ?? [];
    return {
      unknown: states.find(blocksNewIntent),
      said: [
        ...kept,
        ...states
          .filter(state => !blocksNewIntent(state))
          .filter(state => !kept.some(d => d.requestId === state.requestId))
          .map(state => ({
            requestId: state.requestId,
            sentence: sentenceOf(state),
          })),
      ],
    };
  };
  // A new intent on a board: what an earlier add there came to is over.
  const forget = (boardId: string) =>
    setDrawn(current => {
      const next = new Map(current);
      next.delete(boardId);
      return next;
    });
  // Boards the list does not offer — the reader lost them, they were
  // deleted, their list failed or was cut short — whose adds this opening
  // still has to say. Nothing names them: the add's payload carries no
  // title, and the id is no name a reader knows; "not in the list" is true
  // whichever it was.
  const listed = new Set(boards?.map(board => board.id));
  const title = messages.label('label.board-pick.unlisted');
  const unlisted = [...new Set([...(held?.keys() ?? []), ...drawn.keys()])]
    .filter(id => !listed.has(id))
    .map(id => ({ id, title, definitionId: '', definitionTitle: '' }));
  // The header's rule, for the dialog's own failure line (`addAnswered`).
  const answered = (error: Issue | null) =>
    addAnswered(error, engine ? writes : null, viewId);
  return { ledger, rowOf, forget, unlisted, answered };
}

/** One board: its button, and what the ledger holds for it. */
function BoardRow({
  board,
  name,
  row,
  ledger,
  adding,
  onAdd,
  onAnswered,
}: {
  board: DashboardChoice;
  name: string;
  row: HeldRow;
  ledger: ViewEngine | null;
  adding: string | null;
  /** Absent for a board the list no longer offers: nothing more goes on it. */
  onAdd?: () => void;
  onAnswered(answer: HeldAnswer): void;
}) {
  const messages = useViewMessages();
  return (
    <li className="fve:flex fve:flex-col fve:gap-1" data-board={board.id}>
      {onAdd ? (
        <Button
          variant="outline"
          className="fve:w-full fve:justify-start"
          disabled={adding !== null || row.unknown !== undefined}
          onClick={onAdd}
        >
          {adding === board.id && <Spinner />}
          {name}
        </Button>
      ) : (
        <span className="fve:text-sm">{name}</span>
      )}
      {row.said.map(one => (
        <p
          key={one.requestId}
          role="alert"
          className="fve:text-xs fve:text-destructive"
          data-slot="board-pick-answer"
        >
          {one.sentence}
        </p>
      ))}
      {ledger && row.unknown && (
        <HeldWrite
          engine={ledger}
          state={row.unknown}
          confirm={messages.label('label.board-pick.abandon', {
            board: board.title,
          })}
          onAnswered={onAnswered}
        />
      )}
    </li>
  );
}

/**
 * 「放进仪表盘…」: the boards this reader may change, and a press on
 * one puts the open view on it as one more panel (`addToDashboard`) — the
 * board's own save, at the first free place of its first tab. The boards
 * are read as the dialog opens; one that cannot take the view says why in
 * the dialog, which stays open for another pick.
 *
 * What an add left in the engine is drawn on its board's row, read from the
 * write ledger (#8104): an `unknown` with 重试 and 放弃, and only that
 * board's button stopped, as the engine itself refuses; a conflict or a
 * refusal said once and then let go. Closing the dialog therefore loses
 * nothing: the next opening, from any workbench, finds the `unknown` again.
 * A header with no engine in reach draws what it drew before — the failure
 * line — and leaves every outcome to the host's `pendingWrites()`.
 */
export function AddToDashboardDialog({
  open,
  onOpenChange,
  commands,
  title,
  onAdded,
}: {
  open: boolean;
  onOpenChange(open: boolean): void;
  commands: Required<Pick<SaveCommands, 'dashboards' | 'addToDashboard'>> &
    Pick<SaveCommands, 'state'>;
  /** The open view's title, in the heading. */
  title: string;
  /** Told the board it went on, once it landed. */
  onAdded(board: DashboardChoice): void;
}) {
  const messages = useViewMessages();
  const [listing, setListing] = useState<DashboardListing | null>(null);
  const [adding, setAdding] = useState<string | null>(null);
  const [failed, setFailed] = useState<string | null>(null);
  const { dashboards: read } = commands;
  // Each opening starts afresh — set while rendering, the way React has a
  // prop's change adjust state — and reads the boards anew.
  const [shown, setShown] = useState(open);
  // Which opening a callback was made in: one from an opening closed since
  // leaves the dialog now open alone.
  const [opening, setOpening] = useState({});
  if (shown !== open) {
    setShown(open);
    if (open) {
      setListing(null);
      setAdding(null);
      setFailed(null);
      setOpening({});
    }
  }
  const live = useRef(opening);
  useEffect(() => {
    live.current = opening;
  }, [opening]);
  useEffect(() => {
    if (!open) return;
    let active = true;
    const reading = new AbortController();
    void read({ signal: reading.signal }).then(
      found => {
        if (active) setListing(found);
      },
      // Closing the dialog aborts this read on purpose; any other refusal
      // while open surfaces as a list failure (#8732).
      (error: unknown) => {
        if (!active) return;
        setListing({
          items: [],
          failed: [toIssue(error, 'view.list.failed')],
        });
      },
    );
    return () => {
      active = false;
      reading.abort();
    };
  }, [open, read]);
  const boards = listing?.items ?? null;
  const listFailed = listing?.failed ?? [];
  const { ledger, rowOf, forget, unlisted, answered } = useHeldAdds(
    open,
    boards,
  );

  // A direct add is answered in the dialog open now, as on `main`: the header
  // stops its menu while the add is out. An add that lands after the dialog
  // was closed and reopened leaves the new opening open, as `held` does (#9952).
  const add = (board: DashboardChoice) => {
    const started = opening;
    setAdding(board.id);
    setFailed(null);
    forget(board.id);
    void commands.addToDashboard(board.id).then(saved => {
      const here = live.current === started;
      if (here) setAdding(null);
      if (!saved) {
        if (here) setFailed(board.id);
        return;
      }
      if (here) onOpenChange(false);
      onAdded(board);
    });
  };
  // A held add retried or abandoned: the failure line below is over — the
  // row says the rest — and a landing is said and closes the dialog. Only in
  // the opening it was pressed in. The rows, and the header's own line, are
  // drawn from the ledger, which redraws them as it moves.
  const held = (board: DashboardChoice) => (answer: HeldAnswer) => {
    const here = live.current === opening;
    if (answer === 'landed') {
      if (here) onOpenChange(false);
      onAdded(board);
    } else if (here) setFailed(null);
  };
  // A board is named with its definition where there is more than one.
  const several = new Set(boards?.map(board => board.definitionId)).size > 1;
  // The failure line is the command's own refusal: one that left nothing in
  // the ledger (another view's `unknown` on the same board, an unsaved board,
  // a full one). What the ledger holds is said on the row instead, and an
  // add's `unknown` is said no more once the ledger holds no add of the view
  // `unknown`, settled through whichever entrance (`addAnswered`).
  const rowSays = (boardId: string) => {
    const row = rowOf(boardId);
    return row.unknown !== undefined || row.said.length > 0;
  };
  const refusal =
    failed !== null &&
    commands.state.error !== null &&
    !(ledger && rowSays(failed)) &&
    !answered(commands.state.error)
      ? commands.state.error
      : null;

  return (
    <Dialog open={open} onOpenChange={onOpenChange}>
      <DialogContent data-slot="add-to-dashboard">
        <DialogHeader>
          <DialogTitle>
            {messages.label('label.board-pick.heading', { title })}
          </DialogTitle>
          <DialogDescription>
            {messages.label('label.board-pick.description')}
          </DialogDescription>
        </DialogHeader>
        {boards === null ? (
          <p className="fve:flex fve:items-center fve:gap-2 fve:text-sm">
            <Spinner />
            {messages.label('label.board-pick.loading')}
          </p>
        ) : (
          <>
            {listFailed.map((found, index) => (
              <LineAlert
                key={`${found.code}-${index}`}
                tone="warning"
                frame="bare"
                data-slot="board-pick-list-failed"
              >
                <AlertTitle>{messages.issue(found)}</AlertTitle>
              </LineAlert>
            ))}
            {boards.length + unlisted.length === 0 ? (
              listFailed.length === 0 && (
                <p className="fve:text-sm">
                  {messages.label('label.board-pick.none')}
                </p>
              )
            ) : (
              <ul
                className="fve:flex fve:flex-col fve:gap-2"
                data-slot="board-choices"
              >
                {boards.map(board => (
                  <BoardRow
                    key={board.id}
                    board={board}
                    name={
                      several
                        ? messages.label('label.board-pick.of', {
                            board: board.title,
                            definition: messages.say(board.definitionTitle),
                          })
                        : messages.say(board.title)
                    }
                    row={rowOf(board.id)}
                    ledger={ledger}
                    adding={adding}
                    onAdd={() => add(board)}
                    onAnswered={held(board)}
                  />
                ))}
                {unlisted.map(board => (
                  <BoardRow
                    key={board.id}
                    board={board}
                    name={board.title}
                    row={rowOf(board.id)}
                    ledger={ledger}
                    adding={adding}
                    onAnswered={held(board)}
                  />
                ))}
              </ul>
            )}
          </>
        )}
        {refusal && (
          <p role="alert" className="fve:text-sm fve:text-destructive">
            {messages.issue(refusal)}
          </p>
        )}
        <DialogFooter>
          <DialogClose render={<Button variant="outline" />}>
            {messages.label('label.board-pick.cancel')}
          </DialogClose>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
}
