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
  FrameworkErrorCodes,
  httpStatusOf,
  isCommandFailedError,
  isCommandRejectedError,
  isWowProblemError,
  newRequestId,
  type WowProblemError,
} from '@ahoo-wang/wow-client';
import { toToolJsonValue } from '../core/budget.js';
import type { ToolJsonObject } from '../core/contract.js';
import { stableFingerprint } from '../core/snapshots.js';
import { enrichClientError } from './errorHints.js';
import { formatClientError, toolError } from './registryErrors.js';
import type { WowToolErrorOutput } from './types.js';

/** Whether `code` is a peer's answer, relayed with its status alone: no verdict of the service's. */
function isRelayed(code: string): boolean {
  return /^http\.\d{3}$/.test(code);
}

/**
 * Whether `error` is an answer that leaves open what came of the write: the
 * command's own unknown outcome, a wait that ran out, or a 5xx without a
 * code, a gateway's in the service's place or that of a route whose handler
 * threw, perhaps after it had sent something. Its `retry` does not matter:
 * a service writes `none` beside such a route's.
 */
function leavesOpen(error: unknown): boolean {
  if (!isWowProblemError(error)) return false;
  const { code, status } = error;
  return code === undefined || isRelayed(code)
    ? status >= 500
    : code === FrameworkErrorCodes.COMMAND_UNKNOWN ||
        code === FrameworkErrorCodes.WAIT_TIMEOUT;
}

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

/**
 * Whether the write may have been carried out for all `error` says: a
 * command whose subscription parked committed, or is held and runs later.
 */
function isParked(error: unknown): boolean {
  return (
    isAnswer(error) && error.code === FrameworkErrorCodes.SUBSCRIPTION_PARKED
  );
}

/** The codes that say of the request id itself that it is done with. */
const SPENT_CODES: ReadonlySet<string | undefined> = new Set([
  FrameworkErrorCodes.COMMAND_REQUEST_VOIDED,
  FrameworkErrorCodes.COMMAND_REQUEST_ID_REUSED,
]);

/**
 * Whether `error` closes a request id an earlier attempt left open. What
 * says that the id is spent does, for a route as well, whose commands get
 * their ids from its own and would meet it each time. Else a route's handler
 * runs again for the second attempt, and what it meets says nothing of the
 * first. For a command the service looks for the id before it decides, so
 * its own word closes it, a command's result or a code. A page of a proxy
 * says nothing of the attempt before, and neither does an answer at the
 * door, to the caller (401, 403) or to one too many (any `retry`). A proxy's
 * own code has no dot, as `BAD_REQUEST`; an id left open for want of one
 * costs nothing.
 */
function closes(error: unknown, kind: SentWrite['kind']): boolean {
  if (isAnswer(error) && SPENT_CODES.has(error.code)) return true;
  if (kind === 'route') return false;
  const status = httpStatusOf(error);
  if (status === 401 || status === 403 || isParked(error)) return false;
  if (!isWowProblemError(error)) return isAnswer(error);
  const { code, retry } = error;
  return (
    retry === 'none' &&
    code !== undefined &&
    code.includes('.') &&
    !isRelayed(code)
  );
}

/** What a write that left, and whose `error` decides nothing, tells the caller. */
function unknownOutcome(
  error: unknown,
  requestId: string,
  signal: AbortSignal,
): WowToolErrorOutput {
  const read = formatClientError(error);
  const answered = isWowProblemError(error);
  const why = answered
    ? `The call was answered "${read.message}", which does not say what came of it`
    : signal.aborted
      ? 'The call was stopped after it was sent and before it was answered'
      : `The call was sent and no answer to it could be read (${read.message})`;
  return toolError(
    'outcome_unknown',
    answered && error.code !== undefined && !isRelayed(error.code)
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
   * refused the call before it left, and the service looks for a command's
   * request id before it decides. A route's client passes on what cut the
   * call, and its handler runs again whatever the id ({@link closes}).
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
}

/**
 * Sends the writes of one tool. A write that may have been applied without
 * an answer saying so, or that the service asks for again as the same
 * request, keeps its request id: the same write asked for again in the same
 * conversation goes out under it, so the service answers a command it did
 * apply as the duplicate it is. Its identity is the whole input, as a
 * service tells a request sent again by its id and does not compare the
 * body.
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

  async send(write: SentWrite): Promise<ToolJsonObject> {
    const { signal, kind } = write;
    const identity = stableFingerprint(write.identity);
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
    };
    const { requestId } = sent;
    sent.sending = true;
    try {
      const { output, decided } = await write.call(requestId);
      const kept = maybeApplied && !decided;
      this.settle(sent, kept);
      if (!maybeApplied) return output;
      const like = this.open.filter(each => each.identity === identity).length;
      return sentAgain(output, requestId, decided ? like : undefined);
    } catch (error) {
      const unknown = isAnswer(error)
        ? leavesOpen(error)
        : signal.aborted || kind === 'route';
      const failed = unknown
        ? unknownOutcome(error, requestId, signal)
        : formatClientError(error);
      const kept = earlier !== undefined && !closes(error, kind);
      sent.maybeApplied ||= unknown || isParked(error);
      this.settle(
        sent,
        kept || isParked(error) || failed.retry === 'same-request',
      );
      return answer(failed, kept && maybeApplied);
    }
  }

  /** Leaves `sent` open for the next call like it, in its place, or closes it. */
  private settle(sent: OpenWrite, open: boolean): void {
    sent.sending = false;
    if (!open) this.open = this.open.filter(each => each !== sent);
    else if (!this.open.includes(sent)) this.open.push(sent);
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
