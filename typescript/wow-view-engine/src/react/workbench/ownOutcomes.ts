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
import type { AnyViewRuntime, ViewEngine } from '../../runtime/index.js';
import type { SaveCommands } from '../useSaveCommands.js';
import { blocksNewIntent } from '../writes.js';

/** What `useLettingGo` reads: the guard's own `request`, and the runtimes left. */
export interface LettingGoOptions {
  /** The leave guard's `request`, which lets nothing go. */
  requestOff: (next: () => void) => void;
  engine: ViewEngine;
  /** The runtimes being left whose answered own writes should be let go. */
  runtimes: readonly (AnyViewRuntime | null)[];
  commands: Pick<SaveCommands, 'abandon'>;
  /** The request ids of the writes the workbench's own commands left. */
  sent: ReadonlySet<string>;
}

/**
 * Lets go of any answered (`conflict` or `rejected`) outcome the view's own
 * commands left (`sent`), never an `unknown`.
 */
export function abandonAnsweredOwn(
  engine: ViewEngine,
  runtimes: readonly (AnyViewRuntime | null)[],
  sent: ReadonlySet<string>,
  commands: Pick<SaveCommands, 'abandon'>,
): void {
  const pending = engine.pendingWrites();
  for (const runtime of runtimes) {
    const reported = runtime?.getSnapshot().write;
    if (!reported || blocksNewIntent(reported)) continue;
    const write = pending.get(reported.requestId);
    if (write && !blocksNewIntent(write) && sent.has(write.requestId))
      commands.abandon(write);
  }
}

/**
 * The workbench's `request`: the leave guard's, letting go of any answered
 * (`conflict` or `rejected`) outcome the view's own commands left as it
 * switches away (#8104).
 */
export function useLettingGo({
  requestOff,
  engine,
  runtimes,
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
  const { abandon } = commands;
  const request = useCallback(
    (next: () => void) =>
      requestOff(() => {
        abandonAnsweredOwn(engine, runtimes, sent, { abandon });
        next();
      }),
    [requestOff, runtimes, engine, abandon, sent],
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

/** Settles own writes across every runtime in a chain being left. */
export function abandonOwnAll(
  runtimes: readonly (AnyViewRuntime | null)[],
  sent: ReadonlySet<string>,
  commands: Pick<SaveCommands, 'abandon'>,
): void {
  for (const runtime of runtimes) abandonOwn(runtime, sent, commands);
}
