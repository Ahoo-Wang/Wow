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

import { createContext, useContext } from 'react';
import { EngineContext } from '../../react/engineContext.js';
import type { ViewEngine } from '../../runtime/index.js';

/**
 * What the dialogs that read their own outcomes from the engine's write
 * ledger (#8104) find above them. Private to `/ui`, and one context nested
 * twice: a workbench provides the engine it draws, with no view; a
 * `ViewHeader` provides it again with the saved view it stands for. A
 * workbench given an `engine` prop leaves `EngineContext` — what `useEngine()`
 * answers a host's own component with — as it was.
 */
export interface InReach {
  engine: ViewEngine | undefined;
  viewId: string | null;
  /**
   * Called by a dialog once it retried or abandoned a held write, so the
   * header reads the ledger again: nothing subscribes to it, and what the
   * header says of an add is read from it. It carries nothing.
   */
  reread(): void;
}

/** No header to read the ledger again: a workbench's own, and outside every header. */
const NO_HEADER = () => {};

/** What a workbench provides: its engine, with no view. */
export function workbenchReach(engine: ViewEngine): InReach {
  return { engine, viewId: null, reread: NO_HEADER };
}

export const InReachContext = createContext<InReach>({
  engine: undefined,
  viewId: null,
  reread: NO_HEADER,
});

/**
 * The engine a header's dialogs may read held writes from: the workbench's,
 * else a `ViewHost`'s, else none — a hand-built header outside both, whose
 * dialog then draws what `main` drew and leaves the host its
 * `pendingWrites()`, `retryWrite` and `abandonWrite`. Never throws, unlike
 * `useEngine()`.
 */
export function useEngineInReach(): ViewEngine | undefined {
  const own = useContext(InReachContext).engine;
  const host = useContext(EngineContext);
  return own ?? host;
}
