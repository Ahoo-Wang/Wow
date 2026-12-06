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
 * The outcome of a write the open view sent that its own band does not show
 * (#8104).
 *
 * 放进仪表盘 is written as the board's save, and goes out through no
 * runtime, so the ledger sets its outcome on none. A rename, a change of
 * audience or a delete goes out through the view, but the ledger shows it
 * there only where the view holds no unsettled outcome of its own
 * (`WriteLedger.mayShow`). Either way, the error the command rejected with
 * is the only address the outcome has. This module keeps it, by the saved
 * view it was sent from, so that the band and the dialog that sent it can
 * offer retry and abandon. An `unknown` is held until the user settles it.
 * A definite answer (a `rejected`, a `conflict`) has nothing left to replay
 * honestly, so it is settled as soon as it has been said.
 */
import { useCallback } from 'react';
import { issue } from '../filter/index.js';
import type { Issue } from '../model/index.js';
import {
  isViewWriteError,
  type ViewEngine,
  type ViewRuntime,
  type WriteState,
} from '../runtime/index.js';
import { useHeldWrites, type Held } from './heldWrites.js';
import {
  blocksNewIntent,
  recovered,
  UNRECOVERED,
  type RecoveredWrite,
} from './writes.js';

/**
 * A write of this entrance whose outcome the view's own band does not show.
 *
 * An `unknown` stays until `retry` lands it or `abandon` lets it go. A
 * `rejected` or a `conflict` has already been let go of in the engine by
 * the time it is here, and `abandon` only takes its sentence down.
 */
export interface AsideWrite {
  /** What the write came to; its payload says what it was. */
  readonly state: WriteState;
  /** Replays an `unknown` under its own request id; a settled one answers not landed. */
  retry(): Promise<RecoveredWrite>;
  /** Gives the `unknown` up, or takes a settled outcome's sentence down. */
  abandon(): void;
}

/** The run the save commands go through, in the shape this module calls it. */
type Run = <T>(
  code: string,
  command: () => Promise<T>,
  fallback: T,
  landed?: (outcome: T) => boolean,
  recovery?: boolean,
) => Promise<T>;

/** What `useAsideWrite` gives the save commands. */
export interface AsideWrites {
  /** The open view's aside outcome, if it has one. */
  aside: AsideWrite | null;
  /**
   * `command`, with an outcome the band does not show kept aside. A settled
   * outcome held for this view is taken down as it starts; an `unknown` is
   * taken down only when the replay of that very write (`retrying`) lands.
   */
  keepAside<T>(command: () => Promise<T>, retrying?: string): () => Promise<T>;
  /**
   * The refusal for a new command whose outcome would need the slot while
   * it holds an `unknown`: it would push that one off the screen. `null`
   * when the command may go, and when the engine no longer holds that
   * `unknown` (settled through it by the host), whose entry is then taken
   * down.
   */
  waits(needsSlot: boolean): Issue | null;
}

/**
 * Keeps the aside outcomes of the views a save-commands hook serves, keyed
 * by saved view, so a workbench that moves to another view and back finds
 * the one it left.
 */
export function useAsideWrite(
  engine: ViewEngine,
  runtime: ViewRuntime | null,
  instanceId: string | null,
  run: Run,
  /**
   * Takes the save commands' `error` down with the line it is said by:
   * only where it is the failure of write `requestId` (`asideOf`).
   */
  forget: (requestId: string) => void,
): AsideWrites {
  const {
    held,
    get,
    put,
    takeDown,
    replay,
    abandon: giveUp,
  } = useHeldWrites<Held>(engine);
  const state = instanceId ? (held.get(instanceId)?.state ?? null) : null;

  const keepAside = useCallback(
    <T>(command: () => Promise<T>, retrying?: string) =>
      async (): Promise<T> => {
        const from = instanceId;
        if (from) takeDown(from, write => !blocksNewIntent(write.state));
        try {
          const result = await command();
          if (from && retrying)
            takeDown(from, write => write.state.requestId === retrying);
          return result;
        } catch (caught) {
          if (from && isViewWriteError(caught)) {
            const id = caught.state.requestId;
            // Shown on an open view — this one, or a board open elsewhere —
            // its band answers for it, and an entry this slot still holds
            // under the same request id is the outcome it has replaced.
            if (shownOnAView(engine, runtime, id))
              takeDown(from, write => write.state.requestId === id);
            else {
              marks.set(caught, id);
              put(from, { state: caught.state });
            }
          }
          throw caught;
        }
      },
    [engine, instanceId, put, runtime, takeDown],
  );

  // Read live when it is asked, at the front of the queue: the command
  // ahead may have put an `unknown` here since this render.
  const waits = useCallback(
    (needsSlot: boolean): Issue | null => {
      const slot = instanceId ? get(instanceId)?.state : undefined;
      if (!instanceId || !needsSlot || !slot || !blocksNewIntent(slot))
        return null;
      // A host may settle it through the engine (`pendingWrites()` and
      // `abandonWrite`) without ever reading `aside`: there is nothing left
      // to wait for then, and the entry would refuse every later command.
      if (!blocksNewIntent(engine.pendingWrites().get(slot.requestId))) {
        takeDown(instanceId, write => write.state.requestId === slot.requestId);
        return null;
      }
      return issue('view.write.unknown-pending', [], {
        action: slot.payload.action,
      });
    },
    [engine, get, instanceId, takeDown],
  );

  const retry = useCallback((): Promise<RecoveredWrite> => {
    if (!instanceId || !state || !blocksNewIntent(state))
      return Promise.resolve(UNRECOVERED);
    return run(
      'view.retry.failed',
      keepAside(
        () => replay({ state }).then(result => recovered(result, false)),
        state.requestId,
      ),
      UNRECOVERED,
      undefined,
      true,
    );
  }, [instanceId, keepAside, replay, run, state]);

  const abandon = useCallback(() => {
    if (!instanceId || !state) return;
    giveUp(instanceId);
    forget(state.requestId);
  }, [forget, giveUp, instanceId, state]);

  return {
    aside: state ? { state, retry, abandon } : null,
    keepAside,
    waits,
  };
}

/**
 * The request id of the write each error kept aside failed, and of the
 * issue the save commands made from it: the band hides only that one, as
 * the aside line says it, and says every other failure itself.
 */
const marks = new WeakMap<object, string>();

/** Marks `failure`, made from `caught`, with the aside write `caught` was. */
export function markAside(caught: unknown, failure: Issue): void {
  const id =
    typeof caught === 'object' && caught !== null
      ? marks.get(caught)
      : undefined;
  if (id !== undefined) marks.set(failure, id);
}

/** The request id of the aside write `failure` is the failure of, if any. */
export function asideOf(failure: Issue): string | undefined {
  return marks.get(failure);
}

/** Whether the outcome of write `id` is on the band of an open view. */
function shownOnAView(
  engine: ViewEngine,
  runtime: ViewRuntime | null,
  id: string,
): boolean {
  return [runtime, ...engine.openRuntimes()].some(
    open => open?.getSnapshot().write?.requestId === id,
  );
}
