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

import { useCallback } from 'react';
import type { SavedViewTarget } from '../../runtime/index.js';
import type { LeaveBlockReason } from './chainLeave.js';
import { hasIdOrigin, type HeldView } from './heldView.js';

/** What the workbench holds about which view is open, and the guard it asks. */
export interface SwitchingOptions {
  /** The pin: the view opened by id, `null` for the effective default. */
  chosen: string | null;
  /** What is open now: the explicit choice, or the effective default. */
  openId: string | null;
  setChosen(id: string | null): void;
  /** A view held here, made from nothing or drilled. */
  held: HeldView | null;
  /** Live ref to the held chain, updated synchronously by `hold(...)`. */
  heldRef: { readonly current: HeldView | null };
  hold(view: HeldView | null): void;
  /** A saved view a board handed over (D26 Q30). */
  handed: SavedViewTarget | null;
  setHanded(target: SavedViewTarget | null): void;
  /** The leave guard's `request`: runs the switch now, or once it is answered. */
  request(next: () => void): void;
  /** The leave guard's `cancel`: takes its question away. */
  withdraw(): void;
  /** Applies the leave guard's whole rule to the live state. */
  leaveReason(): LeaveBlockReason;
  /** Lets go of answered own writes across the live chain before a direct switch. */
  letGoAnswered(includeOrigin?: boolean): void;
}

/**
 * The ways the workbench changes which view is open: `choose`, a switch to a
 * view by id asked about through the leave guard; `tryChoose`, a programmatic
 * switch judged against the live leave guard without raising a dialog; and
 * `openHanded`, a saved view a board handed over, which the hand-over has
 * already asked about. All let go of a held view and of a hand-over the
 * switch replaces.
 */
export function useSwitching({
  chosen,
  openId,
  setChosen,
  held,
  heldRef,
  hold,
  handed,
  setHanded,
  request,
  withdraw,
  leaveReason,
  letGoAnswered,
}: SwitchingOptions): {
  choose(id: string | null): void;
  tryChoose(id: string | null): LeaveBlockReason;
  openHanded(target: SavedViewTarget): void;
} {
  const choose = useCallback(
    // Opening another view releases this one's runtime and the draft goes
    // with it, so the switch is asked about before it happens. The saved
    // view already open as it is — nothing held over it — is no switch: a
    // question still up about leaving it, a route that went elsewhere and
    // came back, is taken away (#5490). Returning to the already-open by-id
    // view (including from a drilled chain rooted at it) keeps its hand-over
    // intact rather than dropping scopeFilter without reopening the runtime.
    (id: string | null) => {
      if (id === chosen && held === null) {
        withdraw();
        return;
      }
      const keepsById = id === openId && (held === null || hasIdOrigin(held));
      request(() => {
        hold(null);
        if (!keepsById) setHanded(null);
        setChosen(id);
      });
    },
    [chosen, openId, held, request, withdraw, hold, setHanded, setChosen],
  );
  const tryChoose = useCallback(
    (id: string | null): LeaveBlockReason => {
      const reason = leaveReason();
      if (reason !== null) return reason;
      const currentHeld = heldRef.current;
      if (id === openId && (currentHeld === null || hasIdOrigin(currentHeld))) {
        if (currentHeld !== null) letGoAnswered(false);
        withdraw();
        hold(null);
        setHanded(handed);
        setChosen(id);
        return null;
      }
      letGoAnswered(true);
      withdraw();
      hold(null);
      setHanded(null);
      setChosen(id);
      return null;
    },
    [
      leaveReason,
      openId,
      heldRef,
      handed,
      letGoAnswered,
      withdraw,
      hold,
      setHanded,
      setChosen,
    ],
  );
  const openHanded = useCallback(
    (target: SavedViewTarget) => {
      hold(null);
      setHanded(target);
      setChosen(target.instanceId);
    },
    [hold, setHanded, setChosen],
  );
  return { choose, tryChoose, openHanded };
}
