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
const MAX_CAUSE_DEPTH = 16;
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

const UNKNOWN_RESULT: FailedSubmitResult = {
  ok: false,
  code: 'outcome_unknown',
  message: GENERIC_UNKNOWN_MESSAGE,
};

const UNSENT_RESULT: FailedSubmitResult = {
  ok: false,
  code: 'failed',
  message: GENERIC_UNSENT_MESSAGE,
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

function hasProblemMember(raw: Record<string, unknown>): boolean {
  return (
    raw.code !== undefined ||
    raw.result !== undefined ||
    raw.resultUnreadable === true ||
    typeof raw.type === 'string' ||
    typeof raw.title === 'string' ||
    typeof raw.detail === 'string' ||
    Array.isArray(raw.violations) ||
    typeof raw.retry === 'string' ||
    isHttpErrorStatus(raw.status)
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
 * Validates any carried `result` through canonical `readProblem` before
 * classifying constructed Wow error instances, so host-constructed errors with
 * unreadable or unsupported result formats never bypass `resultUnreadable`.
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
    if (normalized === 'unreadable' || normalized === undefined) {
      return UNKNOWN_RESULT;
    }
    if (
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

async function classifyExchangeError(
  exchange: Record<string, unknown>,
): Promise<FailedSubmitResult | undefined> {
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
    if (isWowError(body)) return classifyWowErrorValidated(body);
    if (isResponseLike(body)) {
      const normalized = await normalizeResponse(body);
      return normalized === 'unreadable'
        ? UNKNOWN_RESULT
        : classifyWowError(normalized);
    }
    if (isObjectLike(body)) {
      if (!hasProblemMember(body)) return UNKNOWN_RESULT;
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
  if (response == null || isResponseLike(response)) return UNKNOWN_RESULT;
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

function collectErrorChain(root: unknown): {
  readonly nodes: readonly unknown[];
  readonly truncated: boolean;
} {
  const nodes: unknown[] = [];
  const seen = new Set<object>();
  const queue: unknown[] = [root];
  while (queue.length > 0) {
    const current = queue.shift();
    if (current === undefined || current === null) continue;
    if (typeof current === 'object') {
      if (seen.has(current)) continue;
      if (nodes.length >= MAX_CAUSE_DEPTH) {
        return { nodes, truncated: true };
      }
      seen.add(current);
    }
    nodes.push(current);
    if (!isObjectLike(current)) continue;
    if (current.cause !== undefined) queue.push(current.cause);
    if (
      isObjectLike(current.exchange) &&
      current.exchange.error !== undefined
    ) {
      queue.push(current.exchange.error);
    }
  }
  return { nodes, truncated: false };
}

async function classifyAuthoritativeNode(
  node: unknown,
  isRoot: boolean,
  signal: AbortSignal,
): Promise<readonly FailedSubmitResult[]> {
  const verdicts: FailedSubmitResult[] = [];
  if (isResponseLike(node)) {
    const normalized = await normalizeResponse(node);
    verdicts.push(
      normalized === 'unreadable'
        ? UNKNOWN_RESULT
        : classifyWowError(normalized),
    );
    return verdicts;
  }
  if (isWowError(node)) {
    verdicts.push(await classifyWowErrorValidated(node));
  }
  if (!isObjectLike(node)) return verdicts;
  if (isObjectLike(node.exchange)) {
    if (isWrappedUnsentExchange(node, signal)) {
      verdicts.push(UNSENT_RESULT);
    } else {
      const fromExchange = await classifyExchangeError(node.exchange);
      if (fromExchange !== undefined) verdicts.push(fromExchange);
    }
  }
  if (isObjectLike(node.problem)) {
    if (isWowError(node.problem)) {
      verdicts.push(await classifyWowErrorValidated(node.problem));
    } else {
      const normalized = await normalizeProblemObject(node.problem);
      verdicts.push(
        normalized === undefined || normalized === 'unreadable'
          ? UNKNOWN_RESULT
          : classifyWowError(normalized),
      );
    }
  }
  if (!isWowError(node)) {
    if (node.resultUnreadable === true) {
      verdicts.push(UNKNOWN_RESULT);
    } else if (
      typeof node.name === 'string' &&
      WOW_ERROR_NAMES.has(node.name)
    ) {
      const fallbackStatus =
        node.name === 'CommandFailedError'
          ? 500
          : node.name === 'CommandRejectedError'
            ? 409
            : undefined;
      const normalized = await normalizeProblemObject(node, fallbackStatus);
      verdicts.push(
        normalized === undefined || normalized === 'unreadable'
          ? UNKNOWN_RESULT
          : classifyWowError(normalized),
      );
    } else if (
      !isRoot &&
      isHttpErrorStatus(node.status) &&
      (node.code !== undefined || node.result !== undefined)
    ) {
      const normalized = await normalizeProblemObject(node);
      verdicts.push(
        normalized === undefined || normalized === 'unreadable'
          ? UNKNOWN_RESULT
          : classifyWowError(normalized),
      );
    }
  }
  return verdicts;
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

/**
 * Classifies an error thrown or rejected by a custom `FormToolHandle.submit`:
 * walks the cause chain first so authoritative exchange responses, nested
 * problems, and constructed Wow errors always take precedence over outer
 * status shortcuts, never discloses raw or sensitive error messages, and maps
 * uncertain, unreadable, or post-commit failures to `outcome_unknown`.
 */
export async function classifyThrownSubmit(
  error: unknown,
  signal: AbortSignal,
): Promise<FailedSubmitResult> {
  try {
    if (signal.aborted && error === signal.reason) return UNKNOWN_RESULT;
    const { nodes, truncated } = collectErrorChain(error);
    const authoritative: FailedSubmitResult[] = [];
    for (let i = 0; i < nodes.length; i += 1) {
      const found = await classifyAuthoritativeNode(nodes[i], i === 0, signal);
      for (const verdict of found) {
        if (verdict.code === 'outcome_unknown') return UNKNOWN_RESULT;
        authoritative.push(verdict);
      }
    }
    if (truncated) return UNKNOWN_RESULT;
    if (authoritative.length > 0) {
      return authoritative[authoritative.length - 1]!;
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
      isUnsentRequestError(error, signal) ||
      (isObjectLike(error) &&
        name === 'ViewStoreError' &&
        error.storage === true)
    ) {
      return UNSENT_RESULT;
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
