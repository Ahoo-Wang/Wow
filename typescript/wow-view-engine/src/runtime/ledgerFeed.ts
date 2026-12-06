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

import { listenerSet } from './listeners.js';
import type { WriteState } from './write.js';

/**
 * What the UI follows of one ledger's writes (#8104): who is told they
 * changed, and a snapshot nothing changes. `WriteLedger` keeps one over its
 * own map; the UI reaches it by {@link ledgerOf}, never through the engine.
 */
export class LedgerFeed {
  /**
   * Who is told that `writes` changed; see `subscribe`. A listener that
   * throws is contained (`listenerSet`): it is told inside a write, and its
   * throw let out there would answer for the write — one the store confirmed
   * would be held as one to retry, since a write is settled inside its own
   * `try`, and the caller of one held would get it instead of the
   * `ViewWriteError`, with the open view never told. The throw is the
   * listener's, and is raised again on its own, outside the write. Raised,
   * not reported as `ViewChanges` reports its own: the ledger has no report
   * channel, and its one subscriber is React's (`usePendingWrites`), which
   * throws only on a fault of React's own that should stay loud.
   */
  private readonly listeners = listenerSet(error =>
    queueMicrotask(() => {
      throw error;
    }),
  );
  /** `writes` as of its last change, copied once; see `snapshot`. */
  private copy: ReadonlyMap<string, WriteState> | null = null;

  constructor(private readonly writes: ReadonlyMap<string, WriteState>) {
    LEDGERS.set(writes, this);
  }

  /**
   * Told whenever a write is held or settled, so what draws a held outcome
   * draws it again (#8104). Returns the way to stop listening. Internal:
   * reached by the UI through {@link ledgerOf}, never through the engine.
   */
  subscribe(listener: () => void): () => void {
    return this.listeners.subscribe(listener);
  }

  /**
   * The writes held now, as a map nothing changes: the same map until the
   * ledger next holds or settles a write, and each write the same state
   * from one map to the next until that write itself is answered again —
   * what `useSyncExternalStore` and a memoizing compiler both compare.
   */
  snapshot(): ReadonlyMap<string, WriteState> {
    this.copy ??= new Map(this.writes);
    return this.copy;
  }

  /** `writes` changed: a new snapshot, and everyone listening told. */
  changed(): void {
    this.copy = null;
    this.listeners.emit();
  }
}

/**
 * Each ledger, by the map of writes it holds (`pendingWrites()`, one map for
 * the ledger's life); see `ledgerOf`.
 */
const LEDGERS = new WeakMap<ReadonlyMap<string, WriteState>, LedgerFeed>();

/**
 * The ledger an engine keeps, for the UI to subscribe to what it holds
 * (`usePendingWrites`) without a member on the engine's public face. Found
 * by the map the engine answers `pendingWrites()` with, which is the
 * ledger's own: so an engine a host wraps — a `Proxy`, an object that hands
 * each call on — leads to its ledger as the engine itself does. `undefined`
 * for an engine whose map no ledger here holds, one of another copy of the
 * package.
 */
export function ledgerOf(engine: {
  pendingWrites(): ReadonlyMap<string, WriteState>;
}): LedgerFeed | undefined {
  return LEDGERS.get(engine.pendingWrites());
}
