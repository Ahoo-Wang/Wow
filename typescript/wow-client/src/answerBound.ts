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

/**
 * The bound over a command's whole answer, and the error of a command whose
 * outcome is unknown (internal): the command client's and its stream
 * reader's alone, so no other entry, the service routes', carries them.
 *
 * @packageDocumentation
 */

import { FrameworkErrorCodes, RAISED_PROBLEMS } from './frameworkErrors.js';
import {
  PROBLEM_TYPE_PREFIX,
  rememberRequestId,
  WowProblemError,
} from './problem.js';
import { sanitizeCause } from './sanitizeError.js';
import type { RefusedResult } from './wire.js';

/**
 * The grace past a command's wait before its answer is given up on, as the
 * Kotlin client's `RESPONSE_GRACE`: the service answers `wow.wait.timeout` at
 * the wait's end, so a node that has not answered by then never will.
 */
export const ANSWER_GRACE_MS = 5_000;

/**
 * The longest a service waits by default, the default `wow.wait.max-timeout`:
 * the wait that bounds a command stating none, whose wait is the service's
 * default, unless the client's `defaultWaitMs` says otherwise.
 */
export const LONGEST_WAIT_MS = 60_000;

/**
 * A bound over a command's whole answer (internal): its head, its body and,
 * for a stream, every line, from when it is sent until `ms` later. Its
 * `signal` aborts once the bound passes or the caller's own signal aborts,
 * which ends the request and closes its connection.
 */
export class AnswerBound {
  private readonly passing = new AbortController();
  private readonly timer: ReturnType<typeof setTimeout>;
  private expired = false;
  /**
   * Aborts once the bound passes or the caller's own signal aborts: used to
   * bound pre-send work such as reading the service's Manifest.
   */
  readonly signal: AbortSignal;
  /**
   * What the request is sent with. Without a signal of the caller's, the
   * bound's own `abortController`: fetcher 5 applies its `timeout` only to a
   * request that carries no `signal` (and aborts that controller on timeout),
   * while fetcher 8 combines its own timeout signal without mutating it. With
   * a caller signal, a combined signal that aborts with either the caller or
   * the bound.
   */
  readonly sending:
    | { readonly abortController: AbortController }
    | { readonly signal: AbortSignal };

  /**
   * @param ms - How long the whole answer may take
   * @param caller - The caller's own signal, when it gave one
   */
  constructor(
    readonly ms: number,
    private readonly caller?: AbortSignal,
  ) {
    this.signal =
      caller === undefined
        ? this.passing.signal
        : AbortSignal.any([caller, this.passing.signal]);
    this.sending =
      caller === undefined
        ? { abortController: this.passing }
        : { signal: this.signal };
    this.timer = setTimeout(() => {
      this.expired = true;
      this.passing.abort(
        new Error(`The command was not answered within ${ms} ms.`),
      );
    }, ms);
    // A process that only waits for this bound need not stay up for it.
    (this.timer as { unref?: () => void }).unref?.();
  }

  /**
   * Whether this bound's own timer expired before the caller gave up (as
   * distinct from a shorter fetcher timeout or transport failure).
   */
  get passed(): boolean {
    return this.expired && !this.abandoned;
  }

  /** Whether the caller aborted its request itself. */
  get abandoned(): boolean {
    return this.caller?.aborted === true;
  }

  /** What the caller aborted its request with; `undefined` while it has not. */
  get reason(): unknown {
    return this.caller?.reason;
  }

  /** Ends the bound: the answer is whole, or the request has failed. */
  clear(): void {
    clearTimeout(this.timer);
  }
}

/**
 * The error of a command whose bound of `ms` passed while the service's
 * Manifest was read (internal): it was not sent.
 */
export function manifestBoundError(ms: number, cause: unknown): Error {
  return Object.assign(
    new Error(
      `The service's Manifest (GET /wow/manifest) could not be read within ${ms} ms.`,
    ),
    { cause: sanitizeCause(cause) },
  );
}

/**
 * The error of a command whose outcome is unknown (internal): a
 * `wow.command.unknown` problem, `retry` `same-request`, carrying the request
 * id the command was sent with, so a retry with it is answered as the
 * duplicate of a commit that did happen.
 *
 * @param detail - Why the outcome is unknown
 * @param requestId - The `Wow-Request-Id` the command was sent with
 * @param cause - What the answer failed with, when it failed
 * @param result - The answered result, when there is one
 */
export function unknownOutcome(
  detail: string,
  requestId: string,
  cause?: unknown,
  result?: RefusedResult,
): WowProblemError {
  const code = FrameworkErrorCodes.COMMAND_UNKNOWN;
  const error = new WowProblemError(
    {
      type: `${PROBLEM_TYPE_PREFIX}${code}`,
      ...RAISED_PROBLEMS[code],
      code,
      detail,
      ...(result === undefined ? {} : { result }),
    },
    cause === undefined ? {} : { cause },
  );
  rememberRequestId(error, requestId);
  return error;
}

/**
 * The error of a command that was sent and whose answer failed with `error`
 * (internal): its outcome is unknown ({@link unknownOutcome}), whether the
 * caller aborted it, the abort's reason then its cause, its bound passed or
 * the answer was lost.
 *
 * @param bound - The bound the command's answer is held to
 * @param requestId - The `Wow-Request-Id` the command was sent with
 * @param error - What sending it, or reading its answer, failed with
 * @param late - The detail when the bound passed
 * @param lost - The detail when the answer was lost
 */
export function unanswered(
  bound: AnswerBound,
  requestId: string,
  error: unknown,
  late: string,
  lost: string,
): WowProblemError {
  if (bound.abandoned) {
    return unknownOutcome(
      'The command was aborted by its caller after it was sent and before its whole answer was read: whether it committed is unknown.',
      requestId,
      bound.reason === undefined ? error : bound.reason,
    );
  }
  return unknownOutcome(bound.passed ? late : lost, requestId, error);
}
