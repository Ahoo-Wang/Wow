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

import {
  type CommandFailedError,
  type CommandRejectedError,
  failedAfterCommand,
  FrameworkErrorCodes,
  isCommandFailedError,
  isCommandRejectedError,
  isWowProblemError,
  mayHaveCommitted,
  newRequestId,
  settlesCommand,
  type WowProblemError,
} from '@ahoo-wang/wow-client';
import { toToolJsonValue } from '../core/budget.js';
import type { ToolJsonObject } from '../core/contract.js';
import {
  DEFAULT_MAX_SNAPSHOTS,
  DEFAULT_SNAPSHOT_TTL_MS,
  stableFingerprint,
} from '../core/snapshots.js';
import { enrichClientError } from './errorHints.js';
import { formatClientError, toolError } from './registryErrors.js';
import type { WowToolErrorOutput } from './types.js';

/** Whether `error` is an answer to the write, whatever it says of it. */
function isAnswer(
  error: unknown,
): error is WowProblemError | CommandRejectedError | CommandFailedError {
  return (
    isWowProblemError(error) ||
    isCommandRejectedError(error) ||
    isCommandFailedError(error)
  );
}

/** The codes that say of the request id itself that it is done with. */
const SPENT_CODES: ReadonlySet<string | undefined> = new Set([
  FrameworkErrorCodes.COMMAND_REQUEST_VOIDED,
  FrameworkErrorCodes.COMMAND_REQUEST_ID_REUSED,
]);

/**
 * Whether `error` closes a request id an earlier attempt left open: a
 * command's where {@link settlesCommand} says so. A route's handler runs again
 * for the second attempt, and what it meets says nothing of the first; but its
 * commands get their ids from its own, so what says that the id is spent
 * closes it: each attempt would meet it. An id left open costs nothing.
 */
function closes(error: unknown, kind: SentWrite['kind']): boolean {
  return kind === 'command'
    ? settlesCommand(error)
    : isAnswer(error) && SPENT_CODES.has(error.code);
}

const CLIENT_ABORTED_DETAIL =
  'The command was aborted by its caller after it was sent and before its whole answer was read: whether it committed is unknown.';

function isAbortCause(cause: unknown, signal: AbortSignal): boolean {
  if (cause === undefined) return false;
  if (cause === signal.reason) return true;
  return (
    typeof cause === 'object' &&
    cause !== null &&
    (cause as { readonly name?: unknown }).name === 'AbortError' &&
    typeof (cause as { readonly status?: unknown }).status !== 'number'
  );
}

/** Whether `error` is a local cancellation rather than an answer from the service. */
function isLocalAbort(error: unknown, signal: AbortSignal): boolean {
  if (!signal.aborted) return false;
  if (error === signal.reason || !isAnswer(error)) return true;
  return (
    isWowProblemError(error) &&
    error.code === FrameworkErrorCodes.COMMAND_UNKNOWN &&
    error.result === undefined &&
    (error.problem.detail === CLIENT_ABORTED_DETAIL ||
      isAbortCause(error.cause, signal))
  );
}

/** What a write that left, and whose `error` decides nothing, tells the caller. */
function unknownOutcome(
  error: unknown,
  requestId: string,
  signal: AbortSignal,
): WowToolErrorOutput {
  if (isLocalAbort(error, signal)) {
    return toolError(
      'outcome_unknown',
      'The call was stopped after it was sent and before it was answered: whether it was applied is unknown.',
      { requestId, retry: 'same-request' },
    );
  }
  const read = formatClientError(error);
  const answered = isAnswer(error);
  const why = answered
    ? `The call was answered "${read.message}", which does not say what came of it`
    : `The call was sent and no answer to it could be read (${read.message})`;
  return toolError(
    'outcome_unknown',
    isWowProblemError(error) && error.serviceCode !== undefined
      ? read.message
      : `${why}: whether it was applied is unknown.`,
    {
      requestId,
      retry: 'same-request',
      retryAfterMs: read.retryAfterMs,
      ...(answered ? { details: read.details } : {}),
    },
  );
}

/** What the service answered a write with. */
export interface Answered {
  readonly output: ToolJsonObject;
  /**
   * Whether it had decided the write by then: a command that waits for its
   * acceptance alone is answered before.
   */
  readonly decided: boolean;
}

/** How one write is sent. */
interface SentWrite {
  /**
   * A command's client names each lost answer, so any other error but a stop
   * refused the call before it left, and the service tells a command it had
   * taken by its request id. A route's client passes on what cut the call, and
   * its handler runs again whatever the id ({@link closes}).
   */
  readonly kind: 'command' | 'route';
  /** What tells it from another: its target, its input, its conversation. */
  readonly identity: unknown;
  readonly signal: AbortSignal;
  /** The command, where it is one: what a hint names. */
  readonly command?: string;
  call(requestId: string): Promise<Answered>;
}

/** A write whose request id is kept for when it is asked for again. */
interface OpenWrite {
  readonly identity: string;
  readonly requestId: string;
  /** Whether an attempt under this id may have been applied. */
  maybeApplied: boolean;
  /** Whether an attempt under this id is on its way: a like call takes the next. */
  sending: boolean;
  /** Epoch ms at which this remembered id expires. */
  expiresAt: number;
}

/** Bounds configuring {@link SentWrites}, matching {@link ConfirmationSnapshotStore}. */
export interface SentWritesOptions {
  readonly maxEntries?: number;
  readonly ttlMs?: number;
  readonly now?: () => number;
}

/**
 * Compact 64-bit digest (plus canonical length) of `value`, so open entries
 * hold a fixed-size key rather than the full canonical JSON body (#10723).
 */
function digestOf(value: unknown): string {
  const text = stableFingerprint(value) ?? '';
  let h1 = 0x811c9dc5;
  let h2 = 0x050c5d1f;
  for (let i = 0; i < text.length; i += 1) {
    const code = text.charCodeAt(i);
    h1 = Math.imul(h1 ^ code, 0x01000193);
    h2 = Math.imul(h2 ^ code, 0x5bd1e995);
  }
  return `${text.length.toString(16)}:${(h1 >>> 0).toString(16).padStart(8, '0')}${(h2 >>> 0).toString(16).padStart(8, '0')}`;
}

/**
 * Sends the writes of one tool. A write that may have been applied without
 * an answer saying so, or that the service asks for again as the same
 * request, keeps its request id: the same write asked for again in the same
 * conversation goes out under it, so the service answers a command it did
 * apply as the duplicate it is. Its identity is a compact digest of the whole
 * input, bounded in count (`16`) and lifetime (`10 minutes`) like confirmation
 * snapshots (#10723): once evicted or expired, a like call takes a new id.
 *
 * A host that names no conversation has its writes told apart by their input
 * alone, and two conversations may meet on one id. The later is told so
 * ({@link sentAgain}) and closes it, so the earlier, asking again, sends a
 * new write: one too many, as every repeat of a lost write was if the id
 * were forgotten.
 */
export class SentWrites {
  /** In the order they were left open, which is the order they are sent again in. */
  private open: OpenWrite[] = [];
  private readonly maxEntries: number;
  private readonly ttlMs: number;
  private readonly now: () => number;

  constructor(options?: SentWritesOptions) {
    this.maxEntries = Math.max(0, options?.maxEntries ?? DEFAULT_MAX_SNAPSHOTS);
    this.ttlMs = Math.max(1, options?.ttlMs ?? DEFAULT_SNAPSHOT_TTL_MS);
    this.now = options?.now ?? Date.now;
  }

  /** Number of currently retained non-expired open writes. */
  get size(): number {
    this.prune();
    return this.open.length;
  }

  async send(write: SentWrite): Promise<ToolJsonObject> {
    this.prune();
    const { signal, kind } = write;
    const identity = digestOf(write.identity);
    const earlier = this.open.find(
      sent => sent.identity === identity && !sent.sending,
    );
    const maybeApplied = earlier?.maybeApplied === true;
    const answer = (error: WowToolErrorOutput, stillOpen: boolean) => {
      const told = enrichClientError(error, { command: write.command });
      return toToolJsonValue(
        stillOpen && told.code !== 'outcome_unknown'
          ? withEarlier(told, earlier!.requestId)
          : told,
      ) as ToolJsonObject;
    };
    // Not sent yet: this one alone is cancelled.
    if (signal.aborted)
      return answer(formatClientError(undefined, signal), maybeApplied);
    const sent = earlier ?? {
      identity,
      requestId: newRequestId(),
      maybeApplied: false,
      sending: false,
      expiresAt: 0,
    };
    const { requestId } = sent;
    sent.sending = true;
    try {
      const { output, decided } = await write.call(requestId);
      if (!decided) sent.maybeApplied = true;
      this.settle(sent, !decided);
      if (!maybeApplied) return output;
      const like = this.open.filter(each => each.identity === identity).length;
      return sentAgain(output, requestId, decided ? like : undefined);
    } catch (error) {
      const past = failedAfterCommand(error);
      // A service route handler may have sent a command before hitting an
      // unavailable store, so 503 wow.storage.unavailable on a route is unknown (#10973).
      const unknown =
        !past &&
        (isAnswer(error)
          ? mayHaveCommitted(error) ||
            (kind === 'route' &&
              error.code === FrameworkErrorCodes.STORAGE_UNAVAILABLE)
          : signal.aborted || kind === 'route');
      const failed = unknown
        ? unknownOutcome(error, requestId, signal)
        : past
          ? { ...formatClientError(error), requestId }
          : formatClientError(error);
      // What failed past the command's commit keeps the id, and says itself
      // that the command may stand, whichever attempt it was.
      const kept = earlier !== undefined && !past && !closes(error, kind);
      sent.maybeApplied ||= unknown || past;
      this.settle(sent, kept || past || failed.retry === 'same-request');
      return answer(failed, kept && maybeApplied);
    }
  }

  /** Drops idle entries whose lifetime has elapsed. */
  private prune(): void {
    const current = this.now();
    this.open = this.open.filter(
      each => each.sending || each.expiresAt > current,
    );
  }

  /** Leaves `sent` open for the next call like it, in its place, or closes it. */
  private settle(sent: OpenWrite, open: boolean): void {
    sent.sending = false;
    this.prune();
    if (!open || this.maxEntries <= 0) {
      this.open = this.open.filter(each => each !== sent);
      return;
    }
    sent.expiresAt = this.now() + this.ttlMs;
    if (!this.open.includes(sent)) this.open.push(sent);
    while (this.open.length > this.maxEntries) {
      const victim = this.open.findIndex(each => !each.sending);
      if (victim < 0) break;
      this.open.splice(victim, 1);
    }
  }
}

/** `error`, of an attempt that says nothing of the one before it, with what holds of that one. */
function withEarlier(
  error: WowToolErrorOutput,
  requestId: string,
): WowToolErrorOutput {
  return {
    ...error,
    requestId,
    hints: [
      `An earlier attempt of this same write, under the request id ${requestId}, may have been applied; this answer says nothing of it. Look at the state before you say that nothing happened.`,
      ...(error.hints ?? []),
    ],
  };
}

/**
 * What a write sent again answers, with what became of the earlier attempt:
 * an `ok: true` of a duplicate applied nothing, which somebody who asked for
 * the same once more on purpose has to be told.
 *
 * @param like - How many like it are still open, which the same call sends
 * first; `undefined` when the service had only taken this one when it answered
 */
function sentAgain(
  output: ToolJsonObject,
  requestId: string,
  like: number | undefined,
): ToolJsonObject {
  const became =
    like === undefined
      ? 'was taken and not decided yet, so whether the earlier attempt had been applied is not known'
      : output.duplicate === true
        ? 'had been applied already, and this call applied nothing further'
        : output.duplicate === false
          ? 'had not been applied, and this call applied it, once'
          : 'may have done its work already: what a route does with a request id it has seen is up to the route';
  const next =
    like === undefined
      ? 'The same call goes out under this id again; with wait: "committed" it says which, and settles it.'
      : like === 0
        ? 'It is settled: the same call from now on is a new write.'
        : `${like} more like it got no answer: the same call sends the next of them again before it is a new write.`;
  return {
    ...output,
    warnings: [
      `This was the earlier write under the request id ${requestId}, sent again. It ${became}. ${next}`,
      ...(Array.isArray(output.warnings) ? output.warnings : []),
    ],
  };
}
