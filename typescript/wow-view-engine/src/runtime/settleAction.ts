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

import { mayHaveCommitted } from '@ahoo-wang/wow-client/errors';
import { isNamedError, text } from '../model/index.js';
import { ABANDONED, FAILED, TIMED_OUT, UNAVAILABLE } from './actions.js';
import { isCalledOff } from './failure/failures.js';
import { sourceFailure, type SourceFailure } from './failure/sourceReason.js';

/**
 * How one record's command came out, and why where it was not done.
 * @experimental
 */
export type SettledAction =
  { kind: 'done' } | { kind: 'failed' | 'refused' | 'unknown'; reason: string };

/** The names a timeout or a cancelled request is thrown under. */
const UNANSWERED = new Set(['AbortError', 'TimeoutError', 'FetchTimeoutError']);

const OPEN_OUTCOME_CODES = new Set([
  'wow.command.unknown',
  'wow.wait.timeout',
  'wow.subscription.parked',
]);

function stringOf(value: unknown): string | undefined {
  return typeof value === 'string' ? value : undefined;
}

/**
 * Structural fallback for errors that look like a command problem or result
 * (dual package installs or host-copied errors that fail `instanceof` inside
 * `mayHaveCommitted`): enforces four-step outcome safety for wrapped/dual-install
 * parked, unknown, and timeout codes, later-handler or derived-command results,
 * and unreadable `problem.result` objects, while leaving unrelated host `result`
 * properties untouched. Same-copy client errors (including unknown `wow.*`
 * codes from newer services) are already decided by `mayHaveCommitted(cause)`.
 */
function structuralMayHaveCommitted(cause: object): boolean {
  const {
    code: ownCode,
    result: ownResult,
    problem,
  } = cause as {
    code?: unknown;
    result?: unknown;
    problem?: unknown;
  };
  const p =
    typeof problem === 'object' && problem !== null
      ? (problem as {
          code?: unknown;
          result?: unknown;
          resultUnreadable?: unknown;
        })
      : undefined;
  const result = ownResult ?? p?.result;
  const resultRecord =
    typeof result === 'object' && result !== null && !Array.isArray(result)
      ? (result as {
          status?: unknown;
          hop?: { stage?: unknown };
          commandId?: unknown;
          correlationId?: unknown;
          error?: { code?: unknown };
        })
      : undefined;
  const code =
    stringOf(ownCode) ??
    stringOf(p?.code) ??
    (typeof resultRecord?.error === 'object' && resultRecord.error !== null
      ? stringOf(resultRecord.error.code)
      : undefined);
  if (resultRecord !== undefined) {
    const { status, hop, commandId, correlationId } = resultRecord;
    const stage =
      typeof hop === 'object' && hop !== null ? hop.stage : undefined;
    if (typeof status === 'string' && typeof stage === 'string') {
      if (code !== undefined && OPEN_OUTCOME_CODES.has(code)) return true;
      if (status !== 'failed' && status !== 'rejected') return true;
      if (stage !== 'accepted' && stage !== 'committed') return true;
      if (
        typeof commandId === 'string' &&
        typeof correlationId === 'string' &&
        correlationId !== commandId
      )
        return true;
      return false;
    }
  }
  if (code === 'wow.command.request-voided') return false;
  if (
    p?.resultUnreadable === true ||
    (typeof p?.result === 'object' &&
      p.result !== null &&
      !Array.isArray(p.result))
  )
    return true;
  return code !== undefined && OPEN_OUTCOME_CODES.has(code);
}

/**
 * Whether a failure leaves the outcome unknown: the request may have
 * reached the service, and no answer came back — a timeout or an abort (by
 * name, on the error or what caused it), a request the network dropped
 * (fetch's `TypeError`), a wait or a gateway that gave up (504), a Wow
 * client's `wow.command.unknown` (an answer lost after the head) — or the
 * answer says nothing of it: a 5xx without a Wow code, a gateway's own, or
 * `http.<status>`, a peer's that the service passed on (#10539) — or
 * `@ahoo-wang/wow-client/errors`'s `mayHaveCommitted` (or the structural
 * fallback for dual-install / shape-only errors) says it may have been
 * carried out along the cause chain.
 */
function unanswered(error: unknown, failure: SourceFailure): boolean {
  const { code, status = 0 } = failure;
  if (failure.unreachable === true || status === 504) return true;
  if (
    code === 'wow.command.unknown' ||
    code === 'wow.wait.timeout' ||
    code === 'wow.subscription.parked'
  )
    return true;
  if ((code === undefined || /^http\.\d{3}$/.test(code)) && status >= 500)
    return true;
  let cause: unknown = error;
  for (let depth = 0; depth < 4 && typeof cause === 'object'; depth += 1) {
    if (cause === null) return false;
    const { name } = cause as { name?: unknown };
    if (typeof name === 'string' && UNANSWERED.has(name)) return true;
    if (mayHaveCommitted(cause) || structuralMayHaveCommitted(cause))
      return true;
    cause = (cause as { cause?: unknown }).cause;
  }
  return false;
}

/** What the source said, never rejecting: a failure read badly says nothing. */
async function readSafely(error: unknown): Promise<SourceFailure> {
  try {
    return await sourceFailure(error);
  } catch {
    return { reason: '' };
  }
}

/**
 * What a record's command threw, as an outcome. Once `signal` aborts, the
 * command was called off, and nobody is told of what it throws then, whatever
 * its name: a Wow client's is `wow.command.unknown`, the abort its cause.
 */
async function judged(
  error: unknown,
  onError: ((error: unknown) => void) | undefined,
  signal: AbortSignal,
): Promise<SettledAction> {
  if (isNamedError(error, 'ActionRefusedError')) {
    const { reason } = error as { reason?: unknown };
    return {
      kind: 'refused',
      reason: typeof reason === 'string' && reason ? reason : UNAVAILABLE,
    };
  }
  const failure = await readSafely(error);
  if (!isCalledOff(error, signal))
    try {
      onError?.(error);
    } catch {
      // The host's handler is the host's: the run carries on.
    }
  return {
    kind: unanswered(error, failure) ? 'unknown' : 'failed',
    reason:
      failure.unreachable === true
        ? text('view.write.unavailable')
        : failure.reason.trim() === ''
          ? FAILED
          : failure.reason,
  };
}

/**
 * Sends one record's command and says how it came out: the one judgement of
 * every caller that runs an action, the surface's runner and an assistant's
 * tools alike. It is unknown when the command was sent and no answer says
 * what came of it (`unanswered`), when `timeout` passes first, and when
 * `signal` aborts, the caller no longer waiting; `send`'s own signal aborts
 * with either. `signal` is not aborted yet when this is called: nothing is
 * sent for a caller that has already gone.
 * @experimental
 */
export async function settleAction(
  send: (options: { signal: AbortSignal }) => Promise<unknown>,
  options: {
    timeout?: number;
    signal: AbortSignal;
    /** Told what the command threw, but a refusal and an abort. */
    onError?: (error: unknown) => void;
  },
): Promise<SettledAction> {
  const { timeout, signal, onError } = options;
  const controller = new AbortController();
  let answered = false;
  const sent = (async (): Promise<SettledAction> => {
    try {
      await send({ signal: controller.signal });
      return { kind: 'done' };
    } catch (error) {
      return judged(error, onError, controller.signal);
    } finally {
      answered = true;
    }
  })();
  let timer: ReturnType<typeof setTimeout> | undefined;
  let abandon = () => {};
  const unwaited = new Promise<SettledAction>(resolve => {
    abandon = () => resolve({ kind: 'unknown', reason: ABANDONED });
    signal.addEventListener('abort', abandon, { once: true });
    if (timeout !== undefined && Number.isFinite(timeout) && timeout > 0)
      timer = setTimeout(
        () => resolve({ kind: 'unknown', reason: TIMED_OUT }),
        timeout,
      );
  });
  try {
    return await Promise.race([sent, unwaited]);
  } finally {
    clearTimeout(timer);
    signal.removeEventListener('abort', abandon);
    // No longer waited for: the host may still cancel what it sends.
    if (!answered) controller.abort();
  }
}
