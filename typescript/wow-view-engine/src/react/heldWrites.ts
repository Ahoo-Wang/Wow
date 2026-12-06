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
 * The outcomes an entrance holds for writes that went out through no
 * runtime showing them, by a key of the entrance's own (#8104).
 *
 * The error a command rejected with is then the only address its outcome
 * has, so the entrance keeps it here: an `unknown` until the user retries
 * or abandons it, a definite answer (a `rejected`, a `conflict`) until it
 * has been said, and it is let go of in the engine after the commit that
 * said it. `useAsideWrite` keys it by saved view, `usePanelSaves` by panel.
 *
 * Not `useCommandRunner`: that holds the rows of one definition's list,
 * each with reload, overwrite and resubmit. These are a view's entrances,
 * with retry and abandon only.
 */
import { useCallback, useEffect, useState } from 'react';
import type { ViewEngine, WriteState } from '../runtime/index.js';

/** One held outcome, with what the entrance keeps beside it. */
export interface Held {
  readonly state: WriteState;
}

/** What `useHeldWrites` gives an entrance. */
export interface HeldWrites<E extends Held> {
  /** Every held outcome, by key. */
  readonly held: ReadonlyMap<string, E>;
  /** Holds `entry` under `key`, or takes the key's down with `null`. */
  put(key: string, entry: E | null): void;
  /** Takes the key's entry down if it is there and `when` holds for it. */
  takeDown(key: string, when: (entry: E) => boolean): void;
  /** Replays the write behind `entry` under its own request id. */
  replay(entry: E): ReturnType<ViewEngine['retryWrite']>;
  /** Gives an `unknown` up in the engine, and takes the key's entry down. */
  abandon(key: string): void;
}

export function useHeldWrites<E extends Held>(
  engine: ViewEngine,
): HeldWrites<E> {
  const [held, setHeld] = useState<ReadonlyMap<string, E>>(() => new Map());

  // A definite answer is settled once it has been said: this effect runs
  // after the commit that rendered it. It asks the engine whether that very
  // outcome is still held, so running twice (Strict Mode, a remount) settles
  // it once, and the sentence stays with the entrance either way.
  useEffect(() => {
    for (const { state } of held.values()) {
      if (state.kind === 'unknown') continue;
      if (engine.pendingWrites().get(state.requestId) === state)
        engine.abandonWrite({ id: state.requestId });
    }
  }, [engine, held]);

  const put = useCallback((key: string, entry: E | null) => {
    setHeld(current => {
      if ((current.get(key) ?? null) === entry) return current;
      const copy = new Map(current);
      if (entry) copy.set(key, entry);
      else copy.delete(key);
      return copy;
    });
  }, []);

  const takeDown = useCallback((key: string, when: (entry: E) => boolean) => {
    setHeld(current => {
      const entry = current.get(key);
      if (!entry || !when(entry)) return current;
      const copy = new Map(current);
      copy.delete(key);
      return copy;
    });
  }, []);

  const replay = useCallback(
    (entry: E) => engine.retryWrite({ id: entry.state.requestId }),
    [engine],
  );

  const abandon = useCallback(
    (key: string) => {
      const entry = held.get(key);
      if (entry?.state.kind === 'unknown')
        try {
          engine.abandonWrite({ id: entry.state.requestId });
        } catch {
          // Already settled, which is what this wanted.
        }
      put(key, null);
    },
    [engine, held, put],
  );

  return { held, put, takeDown, replay, abandon };
}
