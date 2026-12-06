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
import type {
  AnyViewRuntime,
  ViewEngine,
  WriteState,
} from '../../runtime/index.js';
import type { SaveCommands } from '../useSaveCommands.js';
import { blocksNewIntent } from '../writes.js';

/** What `useLettingGo` reads: the guard's own `request`, and the view's. */
export interface LettingGoOptions {
  /** The leave guard's `request`, which lets nothing go. */
  requestOff: (next: () => void) => void;
  engine: ViewEngine;
  /** The open view's state, whose band shows its outcome. */
  state: { write: WriteState | null } | null;
  commands: Pick<SaveCommands, 'abandon'>;
  /** The request ids of the writes the workbench's own commands left. */
  sent: ReadonlySet<string>;
}

/**
 * The workbench's `request`: the leave guard's, letting go of an outcome
 * the view's own commands left as it switches away (#8104).
 */
export function useLettingGo({
  requestOff,
  engine,
  state,
  commands,
  sent,
}: LettingGoOptions): (next: () => void) => void {
  // A `conflict` or a `rejected` the view's own commands left (`sent`) is
  // let go of in the engine, without asking, as the workbench itself
  // switches away and nothing else asks: leaving is the answer to those, and
  // they would be held for nothing (#8104). One the manager sent through the
  // view stays the manager row's to answer. An `unknown` is never let go of
  // that way: the guard asks, and settles it only on confirm. Not on the way
  // to a board either: the host's route may decline it, and the view stays
  // open with its outcome (`requestOff`).
  const answered =
    state?.write && !blocksNewIntent(state.write)
      ? state.write.requestId
      : null;
  const { abandon } = commands;
  const request = useCallback(
    (next: () => void) =>
      requestOff(() => {
        const write =
          answered === null ? undefined : engine.pendingWrites().get(answered);
        if (write && !blocksNewIntent(write) && sent.has(write.requestId))
          abandon(write);
        next();
      }),
    [requestOff, answered, engine, abandon, sent],
  );
  return request;
}

/**
 * What leaving lets go of: the band's outcome, when the view's own commands
 * left it (`sent`).
 */
export function abandonOwn(
  runtime: AnyViewRuntime | null,
  sent: ReadonlySet<string>,
  commands: Pick<SaveCommands, 'abandon'>,
): void {
  const write = runtime?.getSnapshot().write;
  if (write && sent.has(write.requestId)) commands.abandon(write);
}
