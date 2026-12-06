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
import { ledgerOf } from '../runtime/writeLedger.js';

const NOTHING_HELD: ReadonlyMap<string, WriteState> = new Map();
const NO_OP = () => {};

/**
 * The writes `engine` holds, as a render draws them (#8104): subscribed to
 * the ledger, so a write held or settled through any entrance draws again,
 * and a map nothing changes, so what a render derives from it — memoized by
 * hand or by the React Compiler — is derived again exactly when the ledger
 * moved. Every render that draws a held outcome reads it here; an event
 * handler, which runs after the render it was drawn in, asks
 * `engine.pendingWrites()` as it is then. No engine holds nothing.
 */
export function usePendingWrites(
  engine: ViewEngine | null | undefined,
): ReadonlyMap<string, WriteState> {
  const ledger = engine ? ledgerOf(engine) : undefined;
  const subscribe = useCallback(
    (listener: () => void) => ledger?.subscribe(listener) ?? NO_OP,
    [ledger],
  );
  const snapshot = useCallback(
    () => ledger?.snapshot() ?? NOTHING_HELD,
    [ledger],
  );
  // The server reads the same: a ledger is plain data wherever it is read.
  return useSyncExternalStore(subscribe, snapshot, snapshot);
}
