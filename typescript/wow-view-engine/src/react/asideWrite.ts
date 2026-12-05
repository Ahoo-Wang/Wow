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
import { useCallback, useEffect, useState } from 'react';
import { issue } from '../filter/index.js';
import type { Issue } from '../model/index.js';
import {
  isViewWriteError,
  type ViewEngine,
  type ViewRuntime,
  type WriteState,
} from '../runtime/index.js';
import { recovered, UNRECOVERED, type RecoveredWrite } from './writes.js';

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
   * when the command may go.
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
  /** Takes the save commands' `error` down with the line it is said by. */
  forget: () => void,
): AsideWrites {
  const [held, setHeld] = useState<ReadonlyMap<string, WriteState>>(NONE);
  const state = instanceId ? (held.get(instanceId) ?? null) : null;

  const put = useCallback((id: string, next: WriteState | null) => {
    setHeld(current => {
      if ((current.get(id) ?? null) === next) return current;
      const copy = new Map(current);
      if (next) copy.set(id, next);
      else copy.delete(id);
      return copy;
    });
  }, []);

  // A definite answer is settled once it has been said: this effect runs
  // after the commit that rendered it. It asks the engine whether that very
  // outcome is still held, so running twice (Strict Mode, a remount) settles
  // it once, and the sentence stays in this hook's state either way.
  useEffect(() => {
    for (const write of held.values()) {
      if (write.kind === 'unknown') continue;
      if (engine.pendingWrites().get(write.requestId) === write)
        engine.abandonWrite({ id: write.requestId });
    }
  }, [engine, held]);

  const keepAside = useCallback(
    <T>(command: () => Promise<T>, retrying?: string) =>
      async (): Promise<T> => {
        const from = instanceId;
        if (from)
          setHeld(current => {
            const write = current.get(from);
            return write && write.kind !== 'unknown'
              ? without(current, from)
              : current;
          });
        try {
          const result = await command();
          if (from && retrying)
            setHeld(current =>
              current.get(from)?.requestId === retrying
                ? without(current, from)
                : current,
            );
          return result;
        } catch (caught) {
          // Shown on the view: the band answers for it.
          if (
            from &&
            isViewWriteError(caught) &&
            runtime?.getSnapshot().write?.requestId !== caught.state.requestId
          )
            put(from, caught.state);
          throw caught;
        }
      },
    [instanceId, put, runtime],
  );

  const waits = useCallback(
    (needsSlot: boolean): Issue | null =>
      needsSlot && state?.kind === 'unknown'
        ? issue('view.write.unknown-pending', [], {
            action: state.payload.action,
          })
        : null,
    [state],
  );

  const retry = useCallback((): Promise<RecoveredWrite> => {
    if (!instanceId || state?.kind !== 'unknown')
      return Promise.resolve(UNRECOVERED);
    const handle = { id: state.requestId };
    return run(
      'view.retry.failed',
      keepAside(
        () =>
          engine.retryWrite(handle).then(result => recovered(result, false)),
        state.requestId,
      ),
      UNRECOVERED,
      undefined,
      true,
    );
  }, [engine, instanceId, keepAside, run, state]);

  const abandon = useCallback(() => {
    if (!instanceId || !state) return;
    if (state.kind === 'unknown')
      try {
        engine.abandonWrite({ id: state.requestId });
      } catch {
        // Already settled, which is what this wanted.
      }
    put(instanceId, null);
    forget();
  }, [engine, forget, instanceId, put, state]);

  return {
    aside: state ? { state, retry, abandon } : null,
    keepAside,
    waits,
  };
}

const NONE: ReadonlyMap<string, WriteState> = new Map();

function without(
  held: ReadonlyMap<string, WriteState>,
  id: string,
): ReadonlyMap<string, WriteState> {
  const copy = new Map(held);
  copy.delete(id);
  return copy;
}
