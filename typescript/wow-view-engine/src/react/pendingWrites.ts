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

import { useCallback, useSyncExternalStore } from 'react';
import type { ViewEngine, WriteState } from '../runtime/index.js';
import { ledgerOf } from '../runtime/ledgerFeed.js';

const NOTHING_HELD: ReadonlyMap<string, WriteState> = new Map();
const NO_OP = () => {};

/**
 * The writes `engine` holds, as a render draws them (#8104): subscribed to
 * the ledger, so a write held or settled through any entrance draws again,
 * and a map nothing changes, so what a render derives from it — memoized by
 * hand or by the React Compiler — is derived again exactly when the ledger
 * moved. Every render that draws a held outcome from the ledger reads it
 * here (the band draws the runtime's report, `useViewRuntime`); an event
 * handler, which runs after the render it was drawn in, asks
 * `engine.pendingWrites()` as it is then. An engine whose ledger is out of
 * reach is read as each render asks, unsubscribed (`unreached`). No engine
 * holds nothing.
 */
export function usePendingWrites(
  engine: ViewEngine | null | undefined,
): ReadonlyMap<string, WriteState> {
  const ledger = engine ? ledgerOf(engine) : undefined;
  const subscribe = useCallback(
    (listener: () => void) => ledger?.subscribe(listener) ?? NO_OP,
    [ledger],
  );
  const snapshot = useCallback(() => {
    if (ledger) return ledger.snapshot();
    return engine ? unreached(engine) : NOTHING_HELD;
  }, [ledger, engine]);
  // The server reads the same: a ledger is plain data wherever it is read.
  return useSyncExternalStore(subscribe, snapshot, snapshot);
}

/** What the last render drew of each engine whose ledger is out of reach. */
const UNREACHED = new WeakMap<object, ReadonlyMap<string, WriteState>>();

/**
 * The writes of an engine whose ledger `ledgerOf` cannot find (one of
 * another copy of the package): read from the engine as each render asks,
 * as its handlers read them, so a render never draws less than they act on —
 * and the same map while it holds the same states, which is what a memo
 * compares. Nothing tells such a render that the ledger moved: it draws the
 * move at the next render this component makes (`main`'s bundle cached the
 * read and never did).
 */
function unreached(engine: ViewEngine): ReadonlyMap<string, WriteState> {
  const writes = engine.pendingWrites();
  const last = UNREACHED.get(engine);
  if (
    last?.size === writes.size &&
    [...writes].every(([id, state]) => last.get(id) === state)
  )
    return last;
  const drawn = new Map(writes);
  UNREACHED.set(engine, drawn);
  return drawn;
}
