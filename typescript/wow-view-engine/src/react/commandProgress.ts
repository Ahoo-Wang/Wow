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

import { issue } from '../filter/index.js';
import type { Issue } from '../model/index.js';
import {
  isViewWriteError,
  type ViewEngine,
  type ViewRuntime,
  type WriteState,
} from '../runtime/index.js';
import { toIssue } from '../runtime/failure/issues.js';
import { blocksNewIntent } from './writes.js';

interface CommandProgress {
  runtime: ViewRuntime | null;
  pending: boolean;
  error: Issue | null;
  savedAt: number | null;
  /**
   * The request id of the band's outcome a command was refused over
   * ({@link shownFirst}): an id, never the state, which the ledger holds.
   * The refusal itself is read from the band ({@link errorOf}).
   */
  waits?: string;
  /**
   * The request id of the write the last failure left in the ledger: a
   * conflict or a refusal, or an `unknown` the band shows. Its sentence
   * (`error`) is said only while the ledger holds it as that kind of answer:
   * one let go through another entrance — the add dialog draws an add's on
   * its board's row and lets it go, a host settles the band's — is over here
   * too ({@link errorOf}).
   */
  left?: string;
  /** Whether the write under `left` was left `unknown`. */
  unanswered?: boolean;
}

/**
 * What a command threw, as the Issue it shows; the request id of a write it
 * left in the ledger goes into `sent` (ids only, never the state).
 */
function failureOf(caught: unknown, code: string, sent?: Set<string>): Issue {
  if (isViewWriteError(caught)) sent?.add(caught.state.requestId);
  return toIssue(caught, code);
}

/**
 * The progress a command's failure leaves on the runtime it ran on, with the
 * request id of a conflict or a refusal it left in the ledger, or of an
 * `unknown` the band shows; a slot another view's command has taken since is
 * left alone. An add's `unknown` is not the band's: the header says it while
 * any add of the view is `unknown` (`addAnswered`).
 */
function failedOn(runtime: ViewRuntime | null, caught: unknown, error: Issue) {
  const state = isViewWriteError(caught) ? caught.state : null;
  const unanswered = blocksNewIntent(state);
  const left =
    state && (!unanswered || runtime?.getSnapshot().write === state)
      ? { left: state.requestId, unanswered }
      : {};
  return (current: CommandProgress): CommandProgress =>
    current.runtime === runtime
      ? { runtime, pending: false, error, savedAt: null, ...left }
      : current;
}

/**
 * The outcome a rename, an audience change or a delete sent through the open
 * view waits for, while the band shows one the engine still holds (#8104).
 *
 * The ledger shows one outcome per view: a write sent over one already shown
 * would be recorded on nothing (`mayShow`), and an `unknown` there refuses the
 * band's own overwrite, retry and save under the view's key. So the one on
 * screen is settled first, and the refusal names it. An `unknown` was
 * stopped already ({@link guarded}), with nothing said.
 */
function shownFirst(
  engine: ViewEngine,
  runtime: ViewRuntime | null,
): WriteState | null {
  if (runtime === null || runtime.disposed) return null;
  return shownIn(engine.pendingWrites(), runtime.getSnapshot().write);
}

/**
 * {@link shownFirst} over `writes`, the ledger's, and `write`, the band's:
 * read as a command runs, or as a render draws them (`usePendingWrites`,
 * `useViewRuntime`), so a memoizing compiler sees both as what it depends on.
 */
function shownIn(
  writes: ReadonlyMap<string, WriteState>,
  write: WriteState | null,
): WriteState | null {
  return write && writes.get(write.requestId) === write ? write : null;
}

/** The refusal that names the band's outcome, as it is now. */
function refusalOver(write: WriteState): Issue {
  const params = { action: write.payload.action };
  switch (write.kind) {
    case 'unknown':
      return issue('view.write.unknown-pending', [], params);
    case 'conflict':
      return issue('view.write.conflict-pending', [], params);
    case 'rejected':
      return issue('view.write.rejected-pending', [], params);
  }
}

/**
 * The command error as it is read: a refusal that waited for the band's
 * outcome is said only while the band still shows the write it was refused
 * over, in the words of what the band shows now — a retry from the manager's
 * row may have turned that `unknown` into a conflict — and goes once any
 * entrance settles it: the view manager settles through the engine, not
 * these commands (#8104). A conflict or a refusal a command left is said
 * only while the ledger still holds it as one, and an `unknown` on the band
 * only while the ledger still holds it `unknown`.
 */
function errorOf(
  writes: ReadonlyMap<string, WriteState>,
  runtime: ViewRuntime | null,
  write: WriteState | null,
  own: CommandProgress,
): Issue | null {
  if (own.left !== undefined) {
    const now = writes.get(own.left);
    return now && blocksNewIntent(now) === own.unanswered ? own.error : null;
  }
  if (own.waits === undefined) return own.error;
  const shown =
    runtime === null || runtime.disposed ? null : shownIn(writes, write);
  return shown?.requestId === own.waits ? refusalOver(shown) : null;
}

export { errorOf, failedOn, failureOf, shownFirst, type CommandProgress };
