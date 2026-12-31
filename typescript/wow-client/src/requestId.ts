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

import { isUnsent, markUnsent } from './commandOutcome.js';
import {
  CommandFailedError,
  CommandRejectedError,
  rememberRequestId,
  WowProblemError,
} from './problem.js';
import { WowRequestError } from './requestError.js';
import { sanitizeCause } from './sanitizeError.js';

/**
 * Refuses a `Wow-Request-Id` that HTTP cannot carry unchanged (#11154, matching
 * Kotlin's `RequestIds` in #11023): empty, holding any character outside
 * printable ASCII (`0x20..0x7E`, including `\t`, control characters, and
 * non-ASCII text), or beginning or ending with a space (which `fetch` trims on
 * the wire per RFC 9110 §5.5).
 */
export function checkRequestId(id: string): void {
  const at = id.search(/[^\x20-\x7e]/u);
  let why: string;
  if (id === '') {
    why = 'is empty';
  } else if (at >= 0) {
    why = `holds U+${id.codePointAt(at)!.toString(16).toUpperCase().padStart(4, '0')}`;
  } else if (id.startsWith(' ') || id.endsWith(' ')) {
    why = 'begins or ends with a space';
  } else {
    return;
  }
  // Quote the id only when it cannot break or garble a log line.
  const named =
    id === '' || /[\p{Cc}\p{Cs}\u2028\u2029]/u.test(id)
      ? 'The request id'
      : `The request id '${id}'`;
  throw new WowRequestError(
    `${named} ${why}, which the Wow-Request-Id header does not carry: over HTTP a request id is printable ASCII with no space at either end; nothing was sent.`,
  );
}

/**
 * An abort as one call's own error (internal): an `AbortError`, `reason` its
 * cause. Calls that share an `AbortSignal` share its reason, which may be no
 * object or another call's error, so the reason itself cannot carry the
 * request id of each.
 */
function ownAbort(reason: unknown): Error {
  const told = reason instanceof Error ? reason.message : reason;
  return Object.assign(
    new Error(
      typeof told === 'string' && told !== ''
        ? told
        : 'The operation was aborted.',
    ),
    { name: 'AbortError', cause: sanitizeCause(reason) },
  );
}

/**
 * What a call failed with, and cannot carry its request id, as an error of the
 * call's own (internal), `cause` its cause: a primitive, or an error another
 * call failed with too, such as a token refresh both waited for, whose class,
 * name and message it keeps.
 */
function ownCopy(cause: unknown): Error {
  if (cause instanceof WowProblemError) {
    const { problem, retryAfterMs } = cause;
    const copy = new WowProblemError(problem, { cause, retryAfterMs });
    if (isUnsent(cause)) markUnsent(copy);
    return copy;
  }
  if (cause instanceof CommandRejectedError)
    return new CommandRejectedError(cause.result, {
      problem: cause.problem,
      cause,
    });
  if (cause instanceof CommandFailedError)
    return new CommandFailedError(cause.result, {
      problem: cause.problem,
      cause,
    });
  const told = typeof cause === 'string' && cause !== '' ? cause : undefined;
  const { name, message } =
    cause instanceof Error ? cause : new Error(told ?? 'Request failed.');
  const copy =
    cause instanceof WowRequestError
      ? new WowRequestError(message)
      : new Error(message);
  return Object.assign(copy, { name, cause });
}

/** Whether `error` says itself what came of the request: an answer to it, or a refusal to send it. */
function isTold(error: unknown): boolean {
  return (
    error instanceof WowProblemError ||
    error instanceof CommandRejectedError ||
    error instanceof CommandFailedError ||
    error instanceof WowRequestError
  );
}

/**
 * Sends with the request id `requestId`, which a failure carries (internal).
 * What fails for the caller's own abort rejects with an abort of this call's
 * own ({@link ownAbort}), and what cannot carry its id with a copy of this
 * call's own ({@link ownCopy}). An answer or a refusal that came before the
 * abort is told as it is.
 *
 * @param requestId - The `Wow-Request-Id` to send with
 * @param signal - The caller's own signal, when it gave one
 * @param sending - Sends the request and reads its answer
 */
export async function withRequestId<T>(
  requestId: string,
  signal: AbortSignal | undefined,
  sending: () => Promise<T>,
): Promise<T> {
  try {
    checkRequestId(requestId);
    return await sending();
  } catch (error) {
    let own = error;
    if (signal?.aborted && (error === signal.reason || !isTold(error))) {
      own = ownAbort(signal.reason);
    }
    if (!rememberRequestId(own, requestId)) {
      own = ownCopy(own);
      rememberRequestId(own, requestId);
    }
    throw own;
  }
}
