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
  FrameworkErrorCodes,
  httpStatusOf,
  isCommandFailedError,
  isCommandRejectedError,
  isWowProblemError,
  newRequestId,
} from '@ahoo-wang/wow-client';
import { toToolJsonValue } from '../core/budget.js';
import type { ToolJsonObject } from '../core/contract.js';
import { stableFingerprint } from '../core/snapshots.js';
import { enrichClientError } from './errorHints.js';
import { formatClientError, toolError } from './registryErrors.js';
import type { WowToolErrorOutput } from './types.js';

/** The codes of an answer that leaves open whether the command was applied. */
const OPEN_CODES: ReadonlySet<string> = new Set([
  FrameworkErrorCodes.COMMAND_UNKNOWN,
  FrameworkErrorCodes.WAIT_TIMEOUT,
]);

/** Whether `error` is an answer that says what came of the write. */
function decides(error: unknown): boolean {
  if (!isWowProblemError(error))
    return isCommandRejectedError(error) || isCommandFailedError(error);
  if (error.code !== undefined) return !OPEN_CODES.has(error.code);
  // An error of a gateway in the service's place: the client says which.
  return error.status < 500 || error.retry !== 'same-request';
}

/**
 * Whether `error` closes a request id that an earlier attempt left open: the
 * service decided the request. One it turned away at the door, for its
 * caller or for being too many, says nothing of the attempt before.
 */
function closes(error: unknown, retry: string | undefined): boolean {
  const status = httpStatusOf(error);
  return (
    decides(error) &&
    (retry ?? 'none') === 'none' &&
    status !== 401 &&
    status !== 403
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
    answered && error.code !== undefined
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

/**
 * Sends the writes of one tool. A write whose outcome is unknown, or that
 * the service asks for again as the same request, keeps its request id: the
 * same write asked for again in the same conversation goes out under it, so
 * the service answers a command it did apply as the duplicate it is. Its
 * identity is the whole input, as a service tells a request sent again by
 * its id and does not compare the body.
 */
export class SentWrites {
  private readonly open: {
    readonly identity: string;
    readonly requestId: string;
  }[] = [];

  async send(write: SentWrite): Promise<ToolJsonObject> {
    const { signal } = write;
    const answer = (error: WowToolErrorOutput) =>
      toToolJsonValue(
        enrichClientError(error, { command: write.command }),
      ) as ToolJsonObject;
    // Not sent yet: this one alone is cancelled.
    if (signal.aborted) return answer(formatClientError(undefined, signal));
    const identity = stableFingerprint(write.identity);
    const at = this.open.findIndex(sent => sent.identity === identity);
    const requestId =
      at < 0 ? newRequestId() : this.open.splice(at, 1)[0].requestId;
    try {
      return await write.call(requestId);
    } catch (error) {
      const failed =
        !decides(error) &&
        (isWowProblemError(error) || signal.aborted || write.lostWithoutAnswer)
          ? unknownOutcome(error, requestId, signal)
          : formatClientError(error);
      if (
        failed.retry === 'same-request' ||
        (at >= 0 && !closes(error, failed.retry))
      )
        this.open.push({ identity, requestId });
      return answer(failed);
    }
  }
}
