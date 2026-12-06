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
 * said it, or as it is taken down if that comes first. `useAsideWrite`
 * keys it by saved view, `usePanelSaves` by panel.
 *
 * Not `useCommandRunner`: that holds the rows of one definition's list,
 * each with reload, overwrite and resubmit. These are a view's entrances,
 * with retry and abandon only.
 */
import { useCallback, useEffect, useRef, useState } from 'react';
import type { ViewEngine, WriteState } from '../runtime/index.js';
import { blocksNewIntent } from './writes.js';

/** What an entrance holds before its first outcome. */
const NONE: ReadonlyMap<string, never> = new Map<string, never>();

/** One held outcome, with what the entrance keeps beside it. */
export interface Held {
  readonly state: WriteState;
}

/** What `useHeldWrites` gives an entrance. */
export interface HeldWrites<E extends Held> {
  /** Every held outcome, by key, as of this render. */
  readonly held: ReadonlyMap<string, E>;
  /**
   * The key's entry as it is now, `put` and `takeDown` included before the
   * render they cause: a command queued behind another reads it here.
   */
  get(key: string): E | undefined;
  /** Holds `entry` under `key`, or takes the key's down with `null`. */
  put(key: string, entry: E | null): void;
  /**
   * Takes the key's entry down if it is there and `when` holds for it. A
   * definite answer taken down is let go of in the engine too, if the
   * engine still holds it: it may never have been drawn, and nothing else
   * could reach it then.
   */
  takeDown(key: string, when: (entry: E) => boolean): void;
  /** Replays the write behind `entry` under its own request id. */
  replay(entry: E): ReturnType<ViewEngine['retryWrite']>;
  /** Gives an `unknown` up in the engine, and takes the key's entry down. */
  abandon(key: string): void;
}

export function useHeldWrites<E extends Held>(
  engine: ViewEngine,
): HeldWrites<E> {
  // The live map, which `put` and `takeDown` change at once; the state is
  // its copy as of the render, which is what the screen is drawn from.
  const live = useRef<ReadonlyMap<string, E>>(NONE);
  const [held, setHeld] = useState<ReadonlyMap<string, E>>(NONE);
  const change = useCallback((next: ReadonlyMap<string, E>) => {
    live.current = next;
    setHeld(next);
  }, []);

  // A definite answer is settled once it has been said: this effect runs
  // after the commit that rendered it. It asks the engine whether that very
  // outcome is still held, so running twice (Strict Mode, a remount) settles
  // it once, and the sentence stays with the entrance either way.
  useEffect(() => {
    for (const { state } of held.values()) letGo(engine, state);
  }, [engine, held]);

  const put = useCallback(
    (key: string, entry: E | null) => {
      const current = live.current;
      if ((current.get(key) ?? null) === entry) return;
      const copy = new Map(current);
      if (entry) copy.set(key, entry);
      else copy.delete(key);
      change(copy);
    },
    [change],
  );

  const takeDown = useCallback(
    (key: string, when: (entry: E) => boolean) => {
      const entry = live.current.get(key);
      if (!entry || !when(entry)) return;
      const copy = new Map(live.current);
      copy.delete(key);
      change(copy);
      letGo(engine, entry.state);
    },
    [change, engine],
  );

  const get = useCallback((key: string) => live.current.get(key), []);

  const replay = useCallback(
    (entry: E) => engine.retryWrite({ id: entry.state.requestId }),
    [engine],
  );

  const abandon = useCallback(
    (key: string) => {
      const entry = live.current.get(key);
      if (entry && blocksNewIntent(entry.state))
        try {
          engine.abandonWrite({ id: entry.state.requestId });
        } catch {
          // Already settled, which is what this wanted.
        }
      put(key, null);
    },
    [engine, put],
  );

  return { held, get, put, takeDown, replay, abandon };
}

/**
 * Lets a definite answer go in the engine, if the engine still holds that
 * very outcome; an `unknown` is the user's to settle, and is left alone.
 */
function letGo(engine: ViewEngine, state: WriteState): void {
  if (blocksNewIntent(state)) return;
  if (engine.pendingWrites().get(state.requestId) === state)
    engine.abandonWrite({ id: state.requestId });
}
