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
  return code.startsWith('http.');
}

/**
 * Whether `error` is an answer that leaves open what came of the write: the
 * command's own unknown outcome, a wait that ran out, or a gateway's error
 * in the service's place, which the client tells by its `retry`.
 */
function leavesOpen(error: unknown): boolean {
  if (!isWowProblemError(error)) return false;
  const { code, status, retry } = error;
  return code === undefined || isRelayed(code)
    ? status >= 500 && retry === 'same-request'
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

/**
 * Whether `error` closes a request id an earlier attempt left open: the
 * service decided the request. Only its own word does, a command's result or
 * a code. A page of a proxy says nothing of the attempt before, and neither
 * does an answer at the door, to the caller (401, 403) or to one too many
 * (any `retry`). A proxy's own code has no dot, as `BAD_REQUEST`; an id left
 * open for want of one costs nothing.
 */
function closes(error: unknown): boolean {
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
  const why =
    signal.aborted && !answered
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

/** How one write is sent. */
interface SentWrite {
  /** What tells it from another: its target, its input, its conversation. */
  readonly identity: unknown;
  readonly signal: AbortSignal;
  /**
   * Whether an error that is no answer, with the call not stopped, means the
   * answer was lost; else the client refused the call before it left.
   */
  readonly lostWithoutAnswer: boolean;
  /** The command, where it is one: what a hint names. */
  readonly command?: string;
  call(requestId: string): Promise<ToolJsonObject>;
}

/** A write whose request id is kept for when it is asked for again. */
interface OpenWrite {
  readonly identity: string;
  readonly requestId: string;
  /** Whether an attempt under this id may have been applied. */
  readonly maybeApplied: boolean;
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
 * alone. Two conversations may then meet on one id: the later is told that
 * nothing further was applied ({@link sentAgain}) and may ask again, where
 * forgetting the id would apply a lost write twice without a word.
 */
export class SentWrites {
  private readonly open: OpenWrite[] = [];

  async send(write: SentWrite): Promise<ToolJsonObject> {
    const { signal } = write;
    const identity = stableFingerprint(write.identity);
    const earlier = this.open.find(sent => sent.identity === identity);
    const answer = (error: WowToolErrorOutput, stillOpen: boolean) => {
      const told = enrichClientError(error, { command: write.command });
      return toToolJsonValue(
        stillOpen && told.code !== 'outcome_unknown'
          ? withEarlier(told, earlier!.requestId)
          : told,
      ) as ToolJsonObject;
    };
    const maybeApplied = earlier?.maybeApplied === true;
    // Not sent yet: this one alone is cancelled.
    if (signal.aborted)
      return answer(formatClientError(undefined, signal), maybeApplied);
    if (earlier) this.open.splice(this.open.indexOf(earlier), 1);
    const requestId = earlier?.requestId ?? newRequestId();
    try {
      const done = await write.call(requestId);
      return maybeApplied
        ? sentAgain(
            done,
            requestId,
            this.open.filter(sent => sent.identity === identity).length,
          )
        : done;
    } catch (error) {
      const unknown = isAnswer(error)
        ? leavesOpen(error)
        : signal.aborted || write.lostWithoutAnswer;
      const failed = unknown
        ? unknownOutcome(error, requestId, signal)
        : formatClientError(error);
      const kept = earlier !== undefined && !closes(error);
      if (kept || isParked(error) || failed.retry === 'same-request')
        this.open.push({
          identity,
          requestId,
          maybeApplied: maybeApplied || unknown || isParked(error),
        });
      return answer(failed, kept && maybeApplied);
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
 * @param like - How many like it are still open, which the same call sends first
 */
function sentAgain(
  done: ToolJsonObject,
  requestId: string,
  like: number,
): ToolJsonObject {
  const became =
    done.duplicate === true
      ? 'had been applied already, and this call applied nothing further'
      : done.duplicate === false
        ? 'had not been applied, and this call applied it, once'
        : 'may have done its work already: what a route does with a request id it has seen is up to the route';
  const next =
    like === 0
      ? 'It is settled: the same call from now on is a new write.'
      : `${like} more like it got no answer: the same call sends the next of them again before it is a new write.`;
  return {
    ...done,
    warnings: [
      `This was the earlier write under the request id ${requestId}, sent again. It ${became}. ${next}`,
      ...(Array.isArray(done.warnings) ? done.warnings : []),
    ],
  };
}
