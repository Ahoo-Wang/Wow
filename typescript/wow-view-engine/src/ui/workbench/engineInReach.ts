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
 * The engine a workbench draws, for the dialogs under it that read their own
 * outcomes from its write ledger (#8104). Private to `/ui`: `EngineContext`
 * is what `useEngine()` answers a host's own component with, and a workbench
 * given an `engine` prop does not change that answer.
 */
export const WorkbenchEngineContext = createContext<ViewEngine | undefined>(
  undefined,
);

/** The saved view a header stands for, for the same dialogs. */
export const HeaderViewContext = createContext<string | null>(null);

/**
 * The engine a dialog may read its held writes from: the workbench's, else a
 * `ViewHost`'s, else none — a hand-built header outside both, which then draws
 * what `main` drew and leaves the host its `pendingWrites()`, `retryWrite` and
 * `abandonWrite`. Never throws, unlike `useEngine()`.
 */
export function useEngineInReach(): ViewEngine | undefined {
  const own = useContext(WorkbenchEngineContext);
  const host = useContext(EngineContext);
  return own ?? host;
}
