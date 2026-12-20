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
 * The protocol every view-manager command runs under: one outcome per key,
 * one write in flight, and both tagged with the inputs they answer for.
 *
 * It is the React half of the split — `queue.ts` serializes, `react/writes.ts`
 * decides what a slot accepts and `outcomes.ts` is the map of slots; this
 * holds the state those rules are asked about and turns a command into an
 * outcome the row can render.
 */

import { useCallback, useReducer, useRef, useState } from 'react';
import {
  isViewCommandError,
  type ViewEngine,
  type WritePayload,
  type WriteState,
} from '../../runtime/index.js';
import { blockingCreateOf, sameCaller } from '../../runtime/ledgerFeed.js';
import { usePendingWrites } from '../pendingWrites.js';
import type { ViewListState } from '../useViewList.js';
import { holdsHandle, mayReplace, settle, strandedHandle } from '../writes.js';
import { NO_OUTCOMES, withOutcome, type Outcome } from './outcomes.js';
import { createCommandQueue, enqueue, type CommandQueue } from './queue.js';

/**
 * The inputs a command, an outcome and a queued order all answer for.
 *
 * The tag is the derivation `useViewList` makes — "which request does this
 * answer belong to", asked of a command rather than of a load. A workbench
 * swaps `definitionId` or `engine` while a write is in flight, and without
 * the tag the rows of the definition just left keep their outcomes and their
 * progress against a list that no longer holds them, and a completion from
 * the old inputs repopulates the new one.
 */
export interface ManagerTag {
  /** Null only before the first command; nothing is tagged with it. */
  engine: ViewEngine | null;
  definitionId: string;
}

function sameTag(one: ManagerTag, other: ManagerTag): boolean {
  return one.engine === other.engine && one.definitionId === other.definitionId;
}

/** What the commands have produced, tagged with the inputs they were raised under. */
interface RunnerState extends ManagerTag {
  outcomes: ReadonlyMap<string, Outcome>;
  /** The key of the one write in flight; see `CommandRunner.pending`. */
  pending: string | null;
  /**
   * The outcomes raised under the same engine's other definitions, by
   * definition id. A command under another definition leaves them held
   * rather than dropping them: their handles stay in the engine, and an
   * `unknown` among them refuses the next write to its view (#8104).
   */
  kept: ReadonlyMap<string, ReadonlyMap<string, Outcome>>;
}

/** State belonging to no inputs, which is also how other inputs' state reads. */
const NOTHING_RUN: RunnerState = {
  engine: null,
  definitionId: '',
  outcomes: NO_OUTCOMES,
  pending: null,
  kept: new Map(),
};

/** What {@link asHeldNow} last drew from a recorded map, and with which key out. */
interface Drawing {
  inFlight: string | null;
  drawn: ReadonlyMap<string, Outcome>;
}

/**
 * The last drawing of each recorded map. Recorded maps are never changed in
 * place — a record makes a new one — and each belongs to one engine (another
 * engine starts the runner from nothing), so a map drawn again while the
 * ledger answers the same gives back the same drawing, and the outcomes keep
 * their identity from one render to the next.
 */
const DRAWINGS = new WeakMap<ReadonlyMap<string, Outcome>, Drawing>();

/**
 * Outcomes with a handle as the ledger holds them now: one whose write the
 * engine no longer holds was settled through another entrance, and goes; one
 * whose request another entrance retried meanwhile takes the state the ledger
 * holds for it — a fresh `unknown` keeps its 重试 and 放弃 on the row that
 * sent it, a refusal is said as one rather than offered again. An outcome
 * with no handle (a refusal that never left, a reloaded preference conflict)
 * is never in the ledger, and is drawn as recorded; so is `inFlight`'s.
 * `writes` is the ledger's: as a render draws them (`usePendingWrites`),
 * or as a command asks between renders.
 */
function asHeldNow(
  writes: ReadonlyMap<string, WriteState>,
  outcomes: ReadonlyMap<string, Outcome>,
  inFlight: string | null,
): ReadonlyMap<string, Outcome> {
  if (outcomes.size === 0) return outcomes;
  const moved = [...outcomes].filter(
    ([key, { handle, state }]) =>
      key !== inFlight && handle && writes.get(state.requestId) !== state,
  );
  if (moved.length === 0) return outcomes;
  const last = DRAWINGS.get(outcomes);
  if (
    last?.inFlight === inFlight &&
    moved.every(
      ([key, { state }]) =>
        last.drawn.get(key)?.state === writes.get(state.requestId),
    )
  )
    return last.drawn;
  const held = new Map(outcomes);
  for (const [key, outcome] of moved) {
    const now = writes.get(outcome.state.requestId);
    if (now) held.set(key, { ...outcome, state: now });
    else held.delete(key);
  }
  DRAWINGS.set(outcomes, { inFlight, drawn: held });
  return held;
}

/** The outcomes `state` recorded for the inputs `tag`, wherever it keeps them. */
function recordedFor(
  state: RunnerState,
  tag: ManagerTag,
): ReadonlyMap<string, Outcome> {
  if (sameTag(state, tag)) return state.outcomes;
  return state.engine === tag.engine
    ? (state.kept.get(tag.definitionId) ?? NO_OUTCOMES)
    : NO_OUTCOMES;
}

/**
 * {@link recordedFor} as it is read — rendered, or asked between renders —
 * as the ledger holds it now, the current definition's outcomes and the kept
 * ones alike. Only read: what the runner commits stays what its own commands
 * recorded, so nothing of the ledger is copied into its state.
 *
 * `inFlight` is only ever the key a render draws while its command is out:
 * that row says what it said when pressed until the answer is recorded. A
 * conflict choice is settled in the engine before the overwrite or the
 * reload is sent, and the row would otherwise lose its line, and the pressed
 * button its focus, while the store answers. What a command decides is
 * asked with none, against the ledger as it is.
 */
function outcomesFor(
  state: RunnerState,
  tag: ManagerTag,
  writes: ReadonlyMap<string, WriteState>,
  inFlight: string | null = null,
): ReadonlyMap<string, Outcome> {
  return asHeldNow(writes, recordedFor(state, tag), inFlight);
}

/**
 * `state` with the outcomes of `tag` replaced by `outcomes`, wherever it
 * keeps them; `null` when they belong to an engine it no longer serves.
 */
function withOutcomesFor(
  state: RunnerState,
  tag: ManagerTag,
  outcomes: ReadonlyMap<string, Outcome>,
): RunnerState | null {
  if (sameTag(state, tag)) return { ...state, outcomes };
  if (state.engine !== tag.engine) return null;
  const kept = new Map(state.kept);
  if (outcomes.size > 0) kept.set(tag.definitionId, outcomes);
  else kept.delete(tag.definitionId);
  return { ...state, kept };
}

/**
 * `state` tagged with `tag`: the outcomes it held go to `kept`, and those
 * kept for `tag` come back. A new engine starts from nothing.
 */
function retagged(state: RunnerState, tag: ManagerTag): RunnerState {
  if (sameTag(state, tag)) return state;
  if (state.engine !== tag.engine)
    return { ...NOTHING_RUN, ...tag, kept: new Map() };
  const kept = new Map(state.kept);
  if (state.outcomes.size > 0) kept.set(state.definitionId, state.outcomes);
  else kept.delete(state.definitionId);
  // As recorded: they are read as the ledger holds them (`outcomesFor`).
  const outcomes = kept.get(tag.definitionId) ?? NO_OUTCOMES;
  kept.delete(tag.definitionId);
  return { ...tag, outcomes, pending: null, kept };
}

/**
 * What a command tells the runner about itself, beyond what it writes.
 *
 * Both halves arrived with a different question — one keeps an intent alive
 * across a reload, the other decides whether an unsettled key accepts this
 * command at all — and they are independent: `resubmit` carries an intent and
 * is still an ordinary write, so the `unknown` guard applies to it.
 */
interface RunOptions {
  /**
   * Kept with the outcome so the same intent can be put again later. Only
   * the preference commands pass one: everything else recovers through its
   * handle, which addresses the write the store already has.
   */
  again?: () => Promise<unknown>;
  /** A replay or a conflict choice, which is the one thing an unsettled outcome accepts. */
  recovery?: boolean;
  /**
   * Asked once more at the front of the queue, for a command that addresses
   * a handle it read when it was queued. The command ahead may have settled
   * that outcome — retried it, abandoned it, answered its conflict — and the
   * engine would refuse the second address with an error the row would show
   * as a failure of the click the user just made. False means "nothing to do
   * any more": the command is skipped and resolves `false`.
   */
  guard?: () => boolean;
}

interface CommandRunner {
  /**
   * Runs one command, resolving whether it landed rather than rejecting: what
   * happened is recorded under `key`, so a click handler needs no try/catch.
   */
  run(
    key: string,
    intent: WritePayload,
    code: string,
    command: () => Promise<unknown>,
    options?: RunOptions,
  ): Promise<boolean>;
  /** Unresolved outcomes raised under these inputs, by key. */
  outcomes: ReadonlyMap<string, Outcome>;
  /** The key of the write in flight, or null. */
  pending: string | null;
  /**
   * Whether the outcome under `key` is still `state` as the ledger holds it
   * now, for a press that acts on what a row drew; on any other it draws the
   * row again. A handler's check, run after the render: a render calls it
   * never, and draws `outcomes` instead (#8104).
   */
  drawnIsHeld(key: string, state: WriteState): boolean;
  /** Records an outcome under a key, or drops the one it holds. */
  record(key: string, outcome: Outcome | null): void;
  /** Whether something raised elsewhere was raised under these same inputs. */
  owns(tagged: ManagerTag): boolean;
}

/**
 * One write at a time against one engine and definition, with what each
 * command produced kept under the key of the row that raised it.
 */
export function useCommandRunner(
  engine: ViewEngine,
  definitionId: string,
  refresh: ViewListState['refresh'],
): CommandRunner {
  // Kept here rather than read back from `engine.pendingWrites()`: that map is
  // keyed by request id and says nothing about which row raised a write, and
  // the error each command rejects with already carries both halves.
  const [state, setState] = useState<RunnerState>(NOTHING_RUN);
  // The same state, readable between renders. A queued command decides
  // whether it may run at all from what the command before it recorded, and
  // no render has necessarily happened in between.
  const live = useRef<RunnerState>(NOTHING_RUN);
  // The write in flight, so the next one waits for it rather than racing it.
  const queue = useRef<CommandQueue<ManagerTag> | null>(null);

  const owns = useCallback(
    (tagged: ManagerTag): boolean => sameTag(tagged, { engine, definitionId }),
    [definitionId, engine],
  );

  // State raised under other inputs is about rows this render does not
  // list; what it kept for these inputs is shown, with nothing in flight.
  // Either way the outcomes are drawn as the ledger holds them now.
  const pending = owns(state) ? state.pending : null;
  const writes = usePendingWrites(engine);
  const own = {
    outcomes: outcomesFor(state, { engine, definitionId }, writes, pending),
    pending,
  };

  const commit = useCallback((next: RunnerState): void => {
    live.current = next;
    setState(next);
  }, []);

  const record = useCallback(
    (key: string, outcome: Outcome | null): void => {
      const current = live.current;
      // A completion from inputs the hook has moved on from answers for a
      // row the list no longer holds: it lands with those inputs' outcomes,
      // never on the new rows.
      const tag = { engine, definitionId };
      const next = withOutcome(recordedFor(current, tag), key, outcome);
      if (next === null) return;
      const updated = withOutcomesFor(current, tag, next);
      if (updated) commit(updated);
    },
    [commit, definitionId, engine],
  );

  const held = useCallback(
    (key: string): Outcome | null => {
      const current = live.current;
      return (
        outcomesFor(
          current,
          { engine, definitionId },
          engine.pendingWrites(),
        ).get(key) ?? null
      );
    },
    [definitionId, engine],
  );

  // A row is drawn from the ledger's snapshot (`usePendingWrites`), but a
  // press may come between a move and its redraw: another entrance may have
  // settled its write, or retried it into another answer, since (#8104). A
  // recovery acts only on the very state the ledger holds for the key now;
  // on any other it draws the row again.
  const [, redraw] = useReducer((n: number) => n + 1, 0);
  const drawnIsHeld = useCallback(
    (key: string, state: WriteState): boolean => {
      if (held(key)?.state === state) return true;
      redraw();
      return false;
    },
    [held],
  );

  const execute = useCallback(
    async (
      key: string,
      intent: WritePayload,
      code: string,
      command: () => Promise<unknown>,
      again?: () => Promise<unknown>,
      /** True for a replay or a conflict choice; see `RunOptions.recovery`. */
      recovery = false,
    ): Promise<boolean> => {
      // This command is about to take the slot of whatever the key holds, so
      // a write that would be left unreachable by that is settled first; see
      // `strandedHandle`. A recovery is not a new intent — it is that very
      // handle being used.
      const stranded = recovery ? null : strandedHandle(held(key));
      if (stranded) {
        try {
          engine.abandonWrite(stranded);
        } catch {
          // Already settled, which is the state this wanted it in.
        }
      }
      // What the key recorded for a write the ledger no longer holds goes
      // before the key is drawn as recorded while this command is out.
      const gone = recordedFor(live.current, { engine, definitionId }).get(key);
      if (gone?.handle && !engine.pendingWrites().has(gone.state.requestId))
        record(key, null);
      // Claiming the slot also tags it: a command under new inputs keeps
      // the old ones' outcomes aside and takes up its own (`retagged`).
      commit({
        ...retagged(live.current, { engine, definitionId }),
        pending: key,
      });
      try {
        await command();
        // It landed: nothing is left to recover, and the list it changed —
        // the titles, the order, the default — is now a revision behind.
        //
        // A delete is not reloaded from here. The engine has already told the
        // list, carrying the id that went (D15), and a second plain reload
        // would take that id back out of the request — leaving the row
        // listed, and named as the default, until the store answers.
        record(key, null);
        if (intent.action !== 'delete') refresh();
        return true;
      } catch (caught) {
        // When `publishAsSystem` hits an earlier unowned `unknown` create
        // under the same `(definitionId, title)`, adopt its ledger handle on
        // this row so Retry / Abandon are exposed in place instead of leaving
        // the user stuck on `view.write.unknown-pending` (#8179).
        const blocking =
          isViewCommandError(caught) &&
          caught.issue.code === 'view.write.unknown-pending' &&
          intent.action === 'create'
            ? blockingCreateOf(
                engine.pendingWrites(),
                intent.input.definitionId,
                intent.input.title,
              )
            : undefined;
        // A refusal never left, and it may not displace a handle; see
        // `mayReplace`. The intent still rides along either way: a refusal is
        // the user's command all the same, and `resubmit` is how a preference
        // write is put again.
        const outcome = blocking
          ? { state: blocking, handle: { id: blocking.requestId } }
          : settle(caught, code, intent);
        if (mayReplace(held(key), outcome)) record(key, { ...outcome, again });
        return false;
      } finally {
        const settled = live.current;
        if (owns(settled) && settled.pending === key)
          commit({ ...settled, pending: null });
      }
    },
    [commit, definitionId, engine, held, owns, record, refresh],
  );

  const run = useCallback(
    (
      key: string,
      intent: WritePayload,
      code: string,
      command: () => Promise<unknown>,
      { again, recovery = false, guard }: RunOptions = {},
    ): Promise<boolean> => {
      // A recovery addresses the outcome that is in the way; every other
      // command waits for it to be settled, as `holdsHandle` explains.
      const blocked = () => !recovery && holdsHandle(held(key));
      const stillAsked = sameCaller(engine);
      const asked = async () => {
        stillAsked();
        return command();
      };
      if (blocked()) return Promise.resolve(false);
      // Asked again at the front of the queue: the command ahead may be the
      // one that turns this key `unknown`, or that settles the very handle a
      // recovery was queued to address.
      const start = () =>
        blocked() || (guard !== undefined && !guard())
          ? Promise.resolve(false)
          : execute(key, intent, code, asked, again, recovery);
      // Created on the first command rather than per render, and never read
      // during one: it is a mutable holder, not state anything renders from.
      const commands = (queue.current ??= createCommandQueue(sameTag));
      return enqueue(commands, { engine, definitionId }, start);
    },
    [definitionId, engine, execute, held],
  );

  return {
    run,
    outcomes: own.outcomes,
    pending: own.pending,
    drawnIsHeld,
    record,
    owns,
  };
}
