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
import type { FormSubmitResult } from './types.js';

export type FailedSubmitResult = Extract<
  FormSubmitResult,
  { readonly ok: false }
>;

const UNSENT_ERROR_NAMES = new Set(['WowRequestError']);
const WOW_ERROR_NAMES = new Set([
  'WowProblemError',
  'CommandRejectedError',
  'CommandFailedError',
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
const MAX_CAUSE_DEPTH = 16;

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

interface ResponseLike {
  readonly status: number;
  readonly statusText?: unknown;
  readonly headers?: unknown;
  readonly bodyUsed?: unknown;
  readonly clone?: unknown;
  text(): Promise<string>;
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

function isResponseLike(value: unknown): value is ResponseLike {
  return (
    isObjectLike(value) &&
    typeof value.status === 'number' &&
    typeof value.text === 'function'
  );
}

function isCanonicalProblemObject(raw: Record<string, unknown>): boolean {
  return (
    raw.resultUnreadable === true ||
    raw.result !== undefined ||
    (typeof raw.type === 'string' && typeof raw.title === 'string')
  );
}

function refusalCodeForStatus(status: number): FailedSubmitResult['code'] {
  if (status === 400) return 'validation_failed';
  if (status === 401 || status === 403) return 'forbidden';
  if (status === 404) return 'not_found';
  if (status === 409 || status === 412) return 'conflict';
  return 'rejected';
}

function refusedResult(code: FailedSubmitResult['code']): FailedSubmitResult {
  return {
    ok: false,
    code,
    message: GENERIC_REFUSED_MESSAGES[code] ?? GENERIC_REFUSED_MESSAGES.failed,
  };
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

function isCancellation(node: unknown, signal: AbortSignal): boolean {
  if (signal.aborted && node === signal.reason) return true;
  return isObjectLike(node) && node.name === 'AbortError';
}

function isUnsentRequestError(value: unknown, signal: AbortSignal): boolean {
  if (value === signal.reason || !isObjectLike(value)) return false;
  if (typeof value.name !== 'string' || !UNSENT_ERROR_NAMES.has(value.name)) {
    return false;
  }
  if (value.response != null) return false;
  return !isObjectLike(value.exchange) || value.exchange.response == null;
}

function isWrappedUnsentExchange(
  node: Record<string, unknown>,
  signal: AbortSignal,
): boolean {
  if (!isObjectLike(node.exchange) || node.exchange.response != null) {
    return false;
  }
  if (node.response != null) return false;
  return (
    isUnsentRequestError(node.cause, signal) ||
    isUnsentRequestError(node.exchange.error, signal)
  );
}

function classifyWowError(
  error: WowProblemError | CommandRejectedError | CommandFailedError,
): FailedSubmitResult {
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

/**
 * Validates any carried `result` via canonical `readProblem` before deciding
 * a Wow client error instance, without re-judging its `problem` or `cause`
 * (preserving client `markUnsent` marks and rejection codes).
 */
async function classifyWowErrorValidated(
  error: WowProblemError | CommandRejectedError | CommandFailedError,
): Promise<FailedSubmitResult> {
  if (error.result !== undefined) {
    const fallbackStatus = isWowProblemError(error)
      ? error.status
      : isCommandFailedError(error)
        ? 500
        : 409;
    const raw: Record<string, unknown> =
      error.problem !== undefined
        ? {
            ...(error.problem as unknown as Record<string, unknown>),
            result: error.result,
          }
        : { status: fallbackStatus, code: error.code, result: error.result };
    const normalized = await normalizeProblemObject(raw, fallbackStatus);
    if (
      normalized === undefined ||
      normalized === 'unreadable' ||
      normalized.problem.resultUnreadable === true ||
      mayHaveCommitted(normalized) ||
      failedAfterCommand(normalized)
    ) {
      return UNKNOWN_RESULT;
    }
  }
  return classifyWowError(error);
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

async function classifyResponse(
  response: ResponseLike,
): Promise<FailedSubmitResult> {
  const normalized = await normalizeResponse(response);
  return normalized === 'unreadable'
    ? UNKNOWN_RESULT
    : classifyWowError(normalized);
}

async function classifyExchange(
  exchange: Record<string, unknown>,
  signal: AbortSignal,
  seen: Set<object>,
  depth: number,
): Promise<FailedSubmitResult> {
  const response = exchange.response;
  if (isResponseLike(response) && response.bodyUsed !== true) {
    return classifyResponse(response);
  }
  if (typeof exchange.extractResult === 'function') {
    let body: unknown;
    try {
      body = await (exchange.extractResult as () => unknown)();
    } catch {
      return UNKNOWN_RESULT;
    }
    const httpStatus =
      isObjectLike(response) && isHttpErrorStatus(response.status)
        ? response.status
        : undefined;
    return (
      (await classifyNode(body, signal, seen, depth + 1, httpStatus)) ??
      UNKNOWN_RESULT
    );
  }
  return UNKNOWN_RESULT;
}

/**
 * Single recursive canonical evidence evaluator. Returns a definitive verdict
 * only from canonical Wow errors, proven pre-dispatch failures, engine refusal
 * errors, or normalized HTTP Response / RFC 9457 Problem payloads; returns
 * `undefined` when a node carries no canonical evidence (so the top-level
 * classifier fails closed to `outcome_unknown`). Any `outcome_unknown` evidence
 * anywhere in the chain immediately wins.
 */
async function classifyNode(
  node: unknown,
  signal: AbortSignal,
  seen: Set<object>,
  depth: number,
  httpStatus?: number,
): Promise<FailedSubmitResult | undefined> {
  if (node === undefined || node === null) return undefined;
  if (depth > MAX_CAUSE_DEPTH) return UNKNOWN_RESULT;
  if (isCancellation(node, signal)) return UNKNOWN_RESULT;
  if (!isObjectLike(node)) return undefined;
  if (seen.has(node)) return undefined;
  seen.add(node);

  // Proven pre-dispatch failures win before touching exchange extractors.
  if (
    isUnsentRequestError(node, signal) ||
    (node.name === 'ViewStoreError' && node.storage === true) ||
    isWrappedUnsentExchange(node, signal)
  ) {
    return UNSENT_RESULT;
  }

  // Canonical Wow client error instances are judged once without re-reading
  // their `.problem` or `.cause` (preserving `markUnsent` and rejection codes).
  if (isWowError(node)) return classifyWowErrorValidated(node);
  if (isActionInputError(node)) return refusedResult('validation_failed');
  if (node.name === 'ActionRefusedError') return refusedResult('rejected');
  if (isResponseLike(node)) return classifyResponse(node);

  const verdicts: FailedSubmitResult[] = [];
  const push = (verdict: FailedSubmitResult | undefined): boolean => {
    if (verdict === undefined) return false;
    verdicts.push(verdict);
    return verdict.code === 'outcome_unknown';
  };

  if (isObjectLike(node.exchange)) {
    if (push(await classifyExchange(node.exchange, signal, seen, depth))) {
      return UNKNOWN_RESULT;
    }
  }
  if (node.response !== undefined) {
    const fromResponse = isResponseLike(node.response)
      ? await classifyResponse(node.response)
      : UNKNOWN_RESULT;
    if (push(fromResponse)) return UNKNOWN_RESULT;
  }
  if (isObjectLike(node.problem)) {
    const fromProblem = isWowError(node.problem)
      ? await classifyWowErrorValidated(node.problem)
      : await (async () => {
          const normalized = await normalizeProblemObject(
            node.problem as Record<string, unknown>,
          );
          return normalized === undefined || normalized === 'unreadable'
            ? UNKNOWN_RESULT
            : classifyWowError(normalized);
        })();
    if (push(fromProblem)) return UNKNOWN_RESULT;
  }
  if (node.resultUnreadable === true) return UNKNOWN_RESULT;
  if (typeof node.name === 'string' && WOW_ERROR_NAMES.has(node.name)) {
    const fallbackStatus =
      node.name === 'CommandFailedError'
        ? 500
        : node.name === 'CommandRejectedError'
          ? 409
          : httpStatus;
    const normalized = await normalizeProblemObject(node, fallbackStatus);
    if (
      push(
        normalized === undefined || normalized === 'unreadable'
          ? UNKNOWN_RESULT
          : classifyWowError(normalized),
      )
    ) {
      return UNKNOWN_RESULT;
    }
  } else if (
    (isHttpErrorStatus(node.status) || isHttpErrorStatus(httpStatus)) &&
    isCanonicalProblemObject(node)
  ) {
    const normalized = await normalizeProblemObject(node, httpStatus);
    if (
      push(
        normalized === undefined || normalized === 'unreadable'
          ? UNKNOWN_RESULT
          : classifyWowError(normalized),
      )
    ) {
      return UNKNOWN_RESULT;
    }
  }

  // Recurse into wrapped cause / exchange.error so deeper post-commit or
  // gateway failures always override outer metadata.
  if (node.cause !== undefined) {
    if (push(await classifyNode(node.cause, signal, seen, depth + 1))) {
      return UNKNOWN_RESULT;
    }
  }
  if (isObjectLike(node.exchange) && node.exchange.error !== undefined) {
    if (
      push(await classifyNode(node.exchange.error, signal, seen, depth + 1))
    ) {
      return UNKNOWN_RESULT;
    }
  }

  return verdicts.length > 0 ? verdicts[verdicts.length - 1] : undefined;
}

/**
 * Classifies an error thrown or rejected by a custom `FormToolHandle.submit`:
 * fails closed to `outcome_unknown` by default unless canonical evidence proves
 * a pre-dispatch failure or a known refusal, never discloses raw or sensitive
 * error messages, and lets any uncertain, unreadable, or post-commit evidence
 * anywhere in the error chain win.
 */
export async function classifyThrownSubmit(
  error: unknown,
  signal: AbortSignal,
): Promise<FailedSubmitResult> {
  try {
    return (
      (await classifyNode(error, signal, new Set<object>(), 0)) ??
      UNKNOWN_RESULT
    );
  } catch {
    return UNKNOWN_RESULT;
  }
}
