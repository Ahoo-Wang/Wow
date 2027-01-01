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
  readProblem,
  WowProblemError,
} from '@ahoo-wang/wow-client/errors';
import { isActionInputError } from '@ahoo-wang/wow-view-engine';
import { settleAction } from '@ahoo-wang/wow-view-engine/spi';
import { CHECK_UNKNOWN_HINT, isRecordObject } from './text.js';
import type { FormSubmitResult } from './types.js';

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

/** What to do next after a submission that did not go through whole. */
export function submitHintOf(
  result: Extract<FormSubmitResult, { readonly ok: false }>,
): string {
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

const UNSENT_ERROR_NAMES = new Set(['WowRequestError']);
const DEFINITIVE_COMMAND_FAILURE_CODES = new Set([
  'wow.command.failed',
  'wow.command.decide-timeout',
  'wow.command.request-voided',
]);
const PROBLEM_KEYS = [
  'type',
  'title',
  'status',
  'detail',
  'code',
  'retry',
  'result',
  'violations',
  'version',
] as const;
const ABORT_SETTLE_GRACE_MS = 50;
const GENERIC_UNSENT_MESSAGE = 'The form submission failed before it was sent.';
const GENERIC_UNKNOWN_MESSAGE =
  'The form submission did not receive a definitive answer: whether it was applied is unknown.';

const GENERIC_REFUSED_MESSAGES: Readonly<Record<string, string>> = {
  validation_failed: 'The form submission was rejected due to invalid input.',
  forbidden: 'The form submission was forbidden.',
  not_found: 'The target resource for this form submission was not found.',
  conflict: 'The form submission conflicted with the current state.',
  rejected: 'The form submission was rejected.',
  failed: 'The form submission failed.',
};

const UNKNOWN_RESULT: FormSubmitResult = {
  ok: false,
  code: 'outcome_unknown',
  message: GENERIC_UNKNOWN_MESSAGE,
};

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

interface ResponseLike {
  readonly status: number;
  readonly statusText?: unknown;
  readonly headers?: unknown;
  readonly bodyUsed?: unknown;
  readonly clone?: unknown;
  text(): Promise<string>;
}

function isResponseLike(value: unknown): value is ResponseLike {
  return (
    isObjectLike(value) &&
    typeof value.status === 'number' &&
    typeof value.text === 'function'
  );
}

function refusalCodeForStatus(
  status: number,
): Extract<FormSubmitResult, { readonly ok: false }>['code'] {
  if (status === 400) return 'validation_failed';
  if (status === 401 || status === 403) return 'forbidden';
  if (status === 404) return 'not_found';
  if (status === 409 || status === 412) return 'conflict';
  return 'rejected';
}

function refusedResult(
  code: Extract<FormSubmitResult, { readonly ok: false }>['code'],
): FormSubmitResult {
  return {
    ok: false,
    code,
    message: GENERIC_REFUSED_MESSAGES[code] ?? GENERIC_REFUSED_MESSAGES.failed,
  };
}

function classifyWowError(
  error: WowProblemError | CommandRejectedError | CommandFailedError,
): FormSubmitResult {
  if (
    mayHaveCommitted(error) ||
    failedAfterCommand(error) ||
    error.code === FrameworkErrorCodes.STORAGE_UNAVAILABLE
  ) {
    return UNKNOWN_RESULT;
  }
  if (isCommandRejectedError(error)) return refusedResult('rejected');
  if (isCommandFailedError(error)) return refusedResult('failed');
  if (!isHttpErrorStatus(error.status)) return UNKNOWN_RESULT;
  if (error.status === 408 && error.result === undefined) {
    return UNKNOWN_RESULT;
  }
  return error.status < 500
    ? refusedResult(refusalCodeForStatus(error.status))
    : refusedResult('failed');
}

function isWowError(
  value: unknown,
): value is WowProblemError | CommandRejectedError | CommandFailedError {
  return (
    isWowProblemError(value) ||
    isCommandRejectedError(value) ||
    isCommandFailedError(value)
  );
}

function contentTypeLooksJson(headers: unknown): boolean {
  if (!(headers instanceof Headers)) return false;
  const contentType = headers.get('content-type');
  return contentType !== null && /json/i.test(contentType);
}

async function normalizeResponse(
  response: ResponseLike,
): Promise<WowProblemError | 'unreadable'> {
  if (!isHttpErrorStatus(response.status) || response.bodyUsed === true) {
    return 'unreadable';
  }
  let text: string;
  try {
    const readable =
      typeof response.clone === 'function'
        ? (response.clone as () => ResponseLike)()
        : response;
    text = await readable.text();
  } catch {
    return 'unreadable';
  }
  const trimmed = text.trim();
  if (
    trimmed !== '' &&
    (trimmed.startsWith('{') || contentTypeLooksJson(response.headers))
  ) {
    try {
      JSON.parse(trimmed);
    } catch {
      return 'unreadable';
    }
  }
  const headers =
    response.headers instanceof Headers ? response.headers : undefined;
  const problem = await readProblem(
    new Response(text, {
      status: response.status,
      statusText:
        typeof response.statusText === 'string' ? response.statusText : '',
      ...(headers ? { headers } : {}),
    }) as unknown as Parameters<typeof readProblem>[0],
  );
  return new WowProblemError(problem);
}

async function normalizeProblemObject(
  raw: Record<string, unknown>,
  httpStatus?: number,
): Promise<WowProblemError | 'unreadable' | undefined> {
  if (raw.resultUnreadable === true) return 'unreadable';
  const status = isHttpErrorStatus(httpStatus)
    ? httpStatus
    : isHttpErrorStatus(raw.status)
      ? raw.status
      : undefined;
  if (status === undefined) return undefined;
  const picked: Record<string, unknown> = { status };
  for (const key of PROBLEM_KEYS) {
    if (key !== 'status' && raw[key] !== undefined) {
      picked[key] = raw[key];
    }
  }
  let json: string;
  try {
    json = JSON.stringify(picked);
  } catch {
    return 'unreadable';
  }
  return new WowProblemError(
    await readProblem(
      new Response(json, { status }) as unknown as Parameters<
        typeof readProblem
      >[0],
    ),
  );
}

async function classifyExchangeError(
  exchange: Record<string, unknown>,
): Promise<FormSubmitResult | undefined> {
  const response = exchange.response;
  if (isResponseLike(response) && response.bodyUsed !== true) {
    const normalized = await normalizeResponse(response);
    return normalized === 'unreadable'
      ? UNKNOWN_RESULT
      : classifyWowError(normalized);
  }
  if (typeof exchange.extractResult === 'function') {
    let body: unknown;
    try {
      body = await (exchange.extractResult as () => unknown)();
    } catch {
      return UNKNOWN_RESULT;
    }
    if (isWowError(body)) return classifyWowError(body);
    if (isResponseLike(body)) {
      const normalized = await normalizeResponse(body);
      return normalized === 'unreadable'
        ? UNKNOWN_RESULT
        : classifyWowError(normalized);
    }
    if (isObjectLike(body)) {
      const httpStatus =
        isObjectLike(response) && typeof response.status === 'number'
          ? response.status
          : undefined;
      const normalized = await normalizeProblemObject(body, httpStatus);
      return normalized === undefined || normalized === 'unreadable'
        ? UNKNOWN_RESULT
        : classifyWowError(normalized);
    }
    return UNKNOWN_RESULT;
  }
  if (isResponseLike(response)) {
    // Response body was already consumed and no extractResult fallback exists.
    return UNKNOWN_RESULT;
  }
  if (isObjectLike(response) && typeof response.status === 'number') {
    if (
      !isHttpErrorStatus(response.status) ||
      response.status >= 500 ||
      response.status === 408
    ) {
      return UNKNOWN_RESULT;
    }
  }
  return undefined;
}

function isWrappedUnsentExchange(error: unknown): boolean {
  if (!isObjectLike(error) || !isObjectLike(error.exchange)) return false;
  if (error.exchange.response != null) return false;
  const cause = error.cause;
  return (
    isObjectLike(cause) &&
    typeof cause.name === 'string' &&
    UNSENT_ERROR_NAMES.has(cause.name)
  );
}

function readHttpStatus(error: unknown): number | undefined {
  if (!isObjectLike(error)) return undefined;
  if (typeof error.status === 'number' && Number.isFinite(error.status)) {
    return error.status;
  }
  if (isObjectLike(error.exchange) && isObjectLike(error.exchange.response)) {
    const rStatus = error.exchange.response.status;
    if (typeof rStatus === 'number' && Number.isFinite(rStatus)) return rStatus;
  }
  return undefined;
}

function readErrorCode(error: unknown): string | undefined {
  if (!isObjectLike(error)) return undefined;
  if (typeof error.code === 'string' && error.code.trim() !== '') {
    return error.code.trim();
  }
  return undefined;
}

async function classifyThrownSubmit(
  error: unknown,
  signal: AbortSignal,
): Promise<FormSubmitResult> {
  try {
    if (signal.aborted && error === signal.reason) return UNKNOWN_RESULT;
    if (isWowError(error)) return classifyWowError(error);
    if (isObjectLike(error) && isWowError(error.cause)) {
      return classifyWowError(error.cause);
    }
    // Check authoritative exchange and nested problem payloads before outer status shortcuts.
    if (isObjectLike(error) && isObjectLike(error.exchange)) {
      const fromExchange = await classifyExchangeError(error.exchange);
      if (fromExchange !== undefined) return fromExchange;
    }
    if (isObjectLike(error) && isObjectLike(error.problem)) {
      if (isWowError(error.problem)) return classifyWowError(error.problem);
      const normalized = await normalizeProblemObject(error.problem);
      return normalized === undefined || normalized === 'unreadable'
        ? UNKNOWN_RESULT
        : classifyWowError(normalized);
    }
    if (isObjectLike(error) && error.resultUnreadable === true) {
      return UNKNOWN_RESULT;
    }
    if (
      isObjectLike(error) &&
      isHttpErrorStatus(error.status) &&
      (error.code !== undefined || error.result !== undefined)
    ) {
      const normalized = await normalizeProblemObject(error);
      return normalized === undefined || normalized === 'unreadable'
        ? UNKNOWN_RESULT
        : classifyWowError(normalized);
    }
    const name = isObjectLike(error) ? error.name : undefined;
    if (
      (typeof name === 'string' && UNSENT_ERROR_NAMES.has(name)) ||
      (isObjectLike(error) &&
        name === 'ViewStoreError' &&
        error.storage === true) ||
      isWrappedUnsentExchange(error)
    ) {
      return { ok: false, code: 'failed', message: GENERIC_UNSENT_MESSAGE };
    }
    if (isActionInputError(error)) return refusedResult('validation_failed');
    if (isObjectLike(error) && error.name === 'ActionRefusedError') {
      return refusedResult('rejected');
    }
    const settled = await settleAction(() => Promise.reject(error as Error), {
      signal,
    });
    if (settled.kind === 'done' || settled.kind === 'unknown') {
      return UNKNOWN_RESULT;
    }
    if (settled.kind === 'refused') return refusedResult('rejected');
    const status = readHttpStatus(error);
    if (isHttpErrorStatus(status) && status < 500 && status !== 408) {
      return refusedResult(refusalCodeForStatus(status));
    }
    const code = readErrorCode(error);
    if (
      code !== undefined &&
      DEFINITIVE_COMMAND_FAILURE_CODES.has(code) &&
      (status === undefined || isHttpErrorStatus(status))
    ) {
      return refusedResult('failed');
    }
    return UNKNOWN_RESULT;
  } catch {
    return UNKNOWN_RESULT;
  }
}

/**
 * Invokes `FormToolHandle.submit` inside `form_submit`'s protected boundary:
 * refuses pre-dispatch aborts, bounds submission, synchronous throws, and
 * asynchronous rejection classification under the abort grace window, enforces
 * canonical Wow outcome checks before refusal shortcuts, never discloses raw
 * or nested sensitive values, and maps uncertain outcomes to `outcome_unknown`.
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
  let attempt: Promise<FormSubmitResult>;
  try {
    attempt = Promise.resolve(invoke({ signal }));
  } catch (syncError) {
    attempt = Promise.reject(syncError);
  }
  const settledAttempt = attempt.catch(error =>
    classifyThrownSubmit(error, signal),
  );
  let timer: ReturnType<typeof setTimeout> | null = null;
  let onAbort = () => {};
  const aborted = new Promise<FormSubmitResult>(resolve => {
    const startGrace = () => {
      if (timer !== null) return;
      timer = setTimeout(() => {
        resolve({
          ok: false,
          code: 'outcome_unknown',
          message:
            'The submission was stopped after it was sent: whether it took is unknown.',
        });
      }, ABORT_SETTLE_GRACE_MS);
      (timer as { unref?: () => void }).unref?.();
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
