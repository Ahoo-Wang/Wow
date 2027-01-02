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
  isCommandFailedError,
  isCommandRejectedError,
  isWowProblemError,
  isWowRequestError,
  mayHaveCommitted,
  type Problem,
  readProblem,
  type RefusedResult,
  WowProblemError,
} from '@ahoo-wang/wow-client/errors';
import { isActionInputError } from '@ahoo-wang/wow-view-engine';
import { CHECK_UNKNOWN_HINT, isRecordObject } from './text.js';
import type { FormSubmitResult } from './types.js';

type FailedSubmitResult = Extract<FormSubmitResult, { readonly ok: false }>;
type WowError = WowProblemError | CommandRejectedError | CommandFailedError;

/** What to do next, by the code a submission was refused with. */
const SUBMIT_RESULT_HINTS: Readonly<Record<string, string>> = {
  validation_failed:
    'Fix invalid/missing fields with form_prefill (inspect schema via form_inspect), then retry form_submit.',
  conflict:
    'A version or state conflict occurred; refresh the underlying record/form via form_inspect before retrying.',
  forbidden:
    'Submission was forbidden; do not retry the same call and inform the user.',
  not_found:
    'Target resource or form no longer exists; re-inspect active surfaces/forms first.',
  rejected:
    'Domain command was rejected; review the error message and adjust fields via form_prefill or inform the user.',
  aborted: 'Submission was cancelled; only retry if the user asks again.',
  outcome_unknown: CHECK_UNKNOWN_HINT,
  failed:
    'Submission failed; review the error message and form state via form_inspect before retrying.',
};

/** For a run that was stopped with some of its records done. */
const STOPPED_PART_WAY_HINT =
  'The run was stopped part way: "data" lists the records it was done for (doneKeys), the ones that failed, and the ones it was not started for (notStarted). Tell the user which; submit again only for the last, and only if the user asks.';

/** For a run whose form came back for only some of its records. */
const RETURNED_IN_PART_HINT =
  'The form came back for the records in data.returnedKeys alone, and is open again only for them: fix its fields with form_prefill before submitting it again. The records in data.doneKeys are done; never send them again. Tell the user what became of each record "data" lists.';

const NOT_STARTED_HINT =
  'The records in data.notStarted were not started, and the open form does not cover them: run the action again for them only if the user asks.';

const ABORT_SETTLE_GRACE_MS = 50;
const MAX_CAUSE_DEPTH = 8;
const ACTION_INPUT_KEYS = ['name', 'message', 'stack', 'reason', 'fields'];
const ACTION_REFUSED_KEYS = ['name', 'message', 'stack', 'reason'];
const REQUEST_ERROR_KEYS = [
  'name',
  'message',
  'stack',
  'cause',
  'exchange',
  'response',
];
const WOW_PROBLEM_KEYS = [
  'name',
  'message',
  'stack',
  'problem',
  'status',
  'code',
  'violations',
  'result',
  'retry',
  'retryAfterMs',
  'cause',
];
const COMMAND_ERROR_KEYS = [
  'name',
  'message',
  'stack',
  'result',
  'error',
  'violations',
  'problem',
  'cause',
];
const TRANSPORT_CAUSE_KEYS = [
  'name',
  'message',
  'stack',
  'status',
  'code',
  'cause',
];
const UNANSWERED_NAMES = new Set([
  'AbortError',
  'TimeoutError',
  'FetchTimeoutError',
  'TypeError',
]);
const REFUSAL_CODES: Readonly<Record<number, FailedSubmitResult['code']>> = {
  400: 'validation_failed',
  401: 'forbidden',
  403: 'forbidden',
  404: 'not_found',
  409: 'conflict',
  412: 'conflict',
};
const GENERIC_REFUSED_MESSAGES: Readonly<Record<string, string>> = {
  validation_failed: 'The form submission was rejected due to invalid input.',
  forbidden: 'The form submission was forbidden.',
  not_found: 'The target resource for this form submission was not found.',
  conflict: 'The form submission conflicted with the current state.',
  rejected: 'The form submission was rejected.',
  failed: 'The form submission failed.',
};
const UNKNOWN_RESULT: FailedSubmitResult = {
  ok: false,
  code: 'outcome_unknown',
  message:
    'The form submission did not receive a definitive answer: whether it was applied is unknown.',
};
const UNSENT_RESULT: FailedSubmitResult = {
  ok: false,
  code: 'failed',
  message: 'The form submission failed before it was sent.',
};

/** What to do next after a submission that did not go through whole. */
export function submitHintOf(result: FailedSubmitResult): string {
  const data = isRecordObject(result.data) ? result.data : undefined;
  if (data?.returnedKeys !== undefined) {
    return [
      RETURNED_IN_PART_HINT,
      ...(data.unknown !== undefined
        ? [`First check the records in data.unknown. ${CHECK_UNKNOWN_HINT}`]
        : []),
      ...(data.notStarted !== undefined ? [NOT_STARTED_HINT] : []),
    ].join(' ');
  }
  if (result.code === 'aborted' && result.data !== undefined) {
    return STOPPED_PART_WAY_HINT;
  }
  return SUBMIT_RESULT_HINTS[result.code] ?? SUBMIT_RESULT_HINTS.failed;
}

function isObjectLike(value: unknown): value is Record<string, unknown> {
  return typeof value === 'object' && value !== null;
}

function isHttpErrorStatus(status: unknown): status is number {
  return (
    typeof status === 'number' &&
    Number.isInteger(status) &&
    status >= 400 &&
    status <= 599
  );
}

// Engines add their own non-enumerable keys (`line`, `fileName`);
// `cause` and `errors` are the two the language itself hides.
function holdsOnly(error: object, members: readonly string[]): boolean {
  const held = error as Record<string, unknown>;
  return [...Object.keys(held), 'cause', 'errors'].every(
    key => held[key] === undefined || members.includes(key),
  );
}

function isWowError(value: unknown): value is WowError {
  return (
    isWowProblemError(value) ||
    isCommandRejectedError(value) ||
    isCommandFailedError(value)
  );
}

function wowKeysOf(error: WowError): readonly string[] {
  return isWowProblemError(error) ? WOW_PROBLEM_KEYS : COMMAND_ERROR_KEYS;
}

function statusOf(error: WowError): number | undefined {
  return isWowProblemError(error) ? error.status : error.problem?.status;
}

function refusedResult(code: FailedSubmitResult['code']): FailedSubmitResult {
  return {
    ok: false,
    code,
    message: GENERIC_REFUSED_MESSAGES[code] ?? GENERIC_REFUSED_MESSAGES.failed,
  };
}

function isUnsentRequestError(value: unknown, signal: AbortSignal): boolean {
  if (
    value === signal.reason ||
    !isWowRequestError(value) ||
    !holdsOnly(value, REQUEST_ERROR_KEYS)
  ) {
    return false;
  }
  const held = value as unknown as Record<string, unknown>;
  return (
    held.response == null &&
    (!isObjectLike(held.exchange) || held.exchange.response == null)
  );
}

function nestsObject(problem: Problem): boolean {
  const { extensions } = problem;
  return (
    Object.entries(problem).some(
      ([key, value]) =>
        key !== 'violations' &&
        key !== 'result' &&
        key !== 'extensions' &&
        isObjectLike(value),
    ) ||
    (isObjectLike(extensions) && Object.values(extensions).some(isObjectLike))
  );
}

async function readResult(error: WowError): Promise<RefusedResult | undefined> {
  if (error.result === undefined) return undefined;
  const status = isHttpErrorStatus(statusOf(error))
    ? statusOf(error)!
    : isCommandFailedError(error)
      ? 500
      : 409;
  let json: string;
  try {
    json = JSON.stringify({
      status,
      ...(error.code === undefined ? {} : { code: error.code }),
      result: error.result,
    });
  } catch {
    return undefined;
  }
  const problem = await readProblem(
    new Response(json, { status }) as unknown as Parameters<
      typeof readProblem
    >[0],
  );
  return problem.resultUnreadable === true ? undefined : problem.result;
}

async function isOpenAnswer(error: WowError): Promise<boolean> {
  if (
    mayHaveCommitted(error) ||
    error.code === FrameworkErrorCodes.STORAGE_UNAVAILABLE
  ) {
    return true;
  }
  const { result, problem } = error;
  if (result != null) {
    const read = await readResult(error);
    if (
      read === undefined ||
      mayHaveCommitted(read) ||
      read.error?.code === FrameworkErrorCodes.STORAGE_UNAVAILABLE
    ) {
      return true;
    }
  }
  if (!isWowProblemError(error)) {
    return problem !== undefined && isOpenAnswer(new WowProblemError(problem));
  }
  if (!isHttpErrorStatus(error.status)) return true;
  return (
    result == null &&
    (error.status === 408 ||
      (error.serviceCode === undefined && nestsObject(error.problem)))
  );
}

async function causesAgree(
  error: WowError,
  signal: AbortSignal,
): Promise<boolean> {
  let status = statusOf(error);
  let next: unknown = error.cause;
  for (let depth = 0; next !== undefined; depth += 1) {
    const cause = next;
    if (
      depth === MAX_CAUSE_DEPTH ||
      !(cause instanceof Error) ||
      (signal.aborted && cause === signal.reason)
    ) {
      return false;
    }
    if (isWowError(cause)) {
      if (!holdsOnly(cause, wowKeysOf(cause)) || (await isOpenAnswer(cause))) {
        return false;
      }
      const causeStatus = statusOf(cause);
      if (
        status !== undefined &&
        causeStatus !== undefined &&
        causeStatus !== status
      ) {
        return false;
      }
      if (causeStatus !== undefined) status = causeStatus;
    } else {
      const own = (cause as { status?: unknown }).status;
      if (
        !holdsOnly(cause, TRANSPORT_CAUSE_KEYS) ||
        UNANSWERED_NAMES.has(cause.name) ||
        !isHttpErrorStatus(own) ||
        status === undefined ||
        own !== status
      ) {
        return false;
      }
      const causeCode = (cause as { code?: unknown }).code;
      if (
        typeof causeCode === 'string' &&
        (await isOpenAnswer(
          new WowProblemError({
            type: 'about:blank',
            title: '',
            status: own,
            code: causeCode,
          }),
        ))
      ) {
        return false;
      }
    }
    next = (cause as { cause?: unknown }).cause;
  }
  return true;
}

function classifyDefinitiveWowError(error: WowError): FailedSubmitResult {
  if (isCommandRejectedError(error)) return refusedResult('rejected');
  if (isCommandFailedError(error)) return refusedResult('failed');
  if (!isHttpErrorStatus(error.status)) return UNKNOWN_RESULT;
  return error.status < 500
    ? refusedResult(REFUSAL_CODES[error.status] ?? 'rejected')
    : refusedResult('failed');
}

/**
 * Classifies a custom `FormToolHandle.submit` throw using a closed allowlist of
 * canonical Wow/view-engine error shapes. Intentionally stricter than
 * `settleAction`: custom handles may invoke arbitrary `ServiceRoutes` or
 * `CommandClient` calls, so `wow.storage.unavailable` and any non-canonical
 * wrapper fail closed to `outcome_unknown`.
 */
async function classifyThrownSubmit(
  error: unknown,
  signal: AbortSignal,
): Promise<FailedSubmitResult> {
  try {
    if (
      (signal.aborted && error === signal.reason) ||
      (isObjectLike(error) && error.name === 'AbortError')
    ) {
      return UNKNOWN_RESULT;
    }
    if (isUnsentRequestError(error, signal)) return UNSENT_RESULT;
    if (
      isObjectLike(error) &&
      holdsOnly(error, REQUEST_ERROR_KEYS) &&
      isObjectLike(error.exchange) &&
      error.exchange.response == null &&
      error.response == null &&
      isUnsentRequestError(error.cause, signal)
    ) {
      return UNSENT_RESULT;
    }
    if (
      isActionInputError(error) &&
      holdsOnly(error as object, ACTION_INPUT_KEYS)
    ) {
      return refusedResult('validation_failed');
    }
    if (
      error instanceof Error &&
      error.name === 'ActionRefusedError' &&
      typeof (error as { reason?: unknown }).reason === 'string' &&
      holdsOnly(error, ACTION_REFUSED_KEYS)
    ) {
      return refusedResult('rejected');
    }
    if (isWowError(error) && holdsOnly(error, wowKeysOf(error))) {
      // Preserve client-marked unsent problems (e.g. Manifest 503) before cause checks.
      if (
        isWowProblemError(error) &&
        !mayHaveCommitted(error) &&
        mayHaveCommitted(new WowProblemError(error.problem))
      ) {
        return classifyDefinitiveWowError(error);
      }
      if (!(await isOpenAnswer(error)) && (await causesAgree(error, signal))) {
        return classifyDefinitiveWowError(error);
      }
    }
    return UNKNOWN_RESULT;
  } catch {
    return UNKNOWN_RESULT;
  }
}

/**
 * Invokes `FormToolHandle.submit` inside `form_submit`'s protected boundary:
 * refuses pre-dispatch aborts, bounds submission and synchronous throws under
 * the abort grace window, classifies only canonical Wow/view-engine refusal and
 * pre-dispatch errors, never discloses raw or sensitive error text, and fails
 * closed to `outcome_unknown` for all other errors.
 */
export async function runSubmitSafely(
  invoke: (options: { signal: AbortSignal }) => Promise<FormSubmitResult>,
  signal: AbortSignal,
): Promise<FormSubmitResult> {
  if (signal.aborted) {
    return {
      ok: false,
      code: 'aborted',
      message: 'Form submission was aborted.',
    };
  }
  let expired = false;
  let attempt: Promise<FormSubmitResult>;
  try {
    attempt = Promise.resolve(invoke({ signal }));
  } catch (syncError) {
    attempt = Promise.reject(syncError);
  }
  const settledAttempt = attempt.catch(error =>
    expired ? UNKNOWN_RESULT : classifyThrownSubmit(error, signal),
  );
  let timer: ReturnType<typeof setTimeout> | null = null;
  let onAbort = () => {};
  const aborted = new Promise<FormSubmitResult>(resolve => {
    const startGrace = () => {
      if (timer !== null) return;
      timer = setTimeout(() => {
        expired = true;
        resolve({
          ok: false,
          code: 'outcome_unknown',
          message:
            'The submission was stopped after it was sent: whether it took is unknown.',
        });
      }, ABORT_SETTLE_GRACE_MS);
    };
    onAbort = startGrace;
    if (signal.aborted) startGrace();
    else signal.addEventListener('abort', onAbort, { once: true });
  });
  try {
    return await Promise.race([settledAttempt, aborted]);
  } finally {
    signal.removeEventListener('abort', onAbort);
    if (timer !== null) clearTimeout(timer);
    void settledAttempt.catch(() => {});
  }
}
