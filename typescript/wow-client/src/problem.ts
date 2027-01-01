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
  FRAMEWORK_RETRIES,
  FrameworkErrorCodes,
  type RetryAdvice,
} from './frameworkErrors.js';
import {
  codeOf,
  FRAMEWORK_ERROR_PREFIX,
  serviceCodeOf,
} from './problemCode.js';
import { parseProblem, PROBLEM_MEMBERS } from './recordNumbers.js';
import { readResponseText } from './responseText.js';
import { isReadableResult } from './resultShape.js';
import { sanitizeCause, sentFailure } from './sanitizeError.js';
import {
  CommandResultStatus,
  type ErrorInfo,
  type RefusedResult,
  type Violation,
} from './wire.js';

export { COMMAND_RESULT_FORMAT, isReadableResult } from './resultShape.js';

export {
  FRAMEWORK_RETRIES,
  type FrameworkRetry,
  type FrameworkErrorCode,
  FrameworkErrorCodes,
  type RetryAdvice,
} from './frameworkErrors.js';
export { PROBLEM_TYPE_PREFIX } from './problemCode.js';

/**
 * An RFC 9457 problem as a Wow service writes it:
 * `type` is `urn:wow:error:<code>`, or `about:blank` for an error that is
 * only HTTP's (a missing route, 406, 415).
 */
export interface Problem {
  readonly type: string;
  readonly title: string;
  readonly status: number;
  readonly detail?: string;
  /**
   * The Wow code; absent for an error that is only HTTP's, and on a 5xx or a
   * 429 for a gateway's own, which is then the `detail` of a body without one.
   */
  readonly code?: string;
  /**
   * What a retry may do, as the error catalog declares it for the code: every
   * problem a Wow service writes carries it. Open because a newer service may
   * write a value this client does not know, which {@link retryOf} reads as
   * absent; {@link WowProblemError.retry} holds the normalised value.
   */
  readonly retry?: RetryAdvice | (string & {});
  readonly violations?: readonly Violation[];
  /**
   * The whole result of a command that has a ref; its id is null when
   * admission refused a creation before choosing one.
   */
  readonly result?: RefusedResult;
  /**
   * Set by {@link readProblem} when the response carried an unreadable JSON
   * object `result`: {@link mayHaveCommitted} treats the outcome as open
   * unless `wow.command.request-voided` settles it. Never read from the wire.
   */
  readonly resultUnreadable?: true;
  /**
   * The aggregate's version the problem answered: a rejection's (the version
   * its events reached, else the one the decision saw, which the next
   * `If-Match` names; none for a creation's), or the current version a state
   * read below its `minVersion` was answered with
   * (`wow.query.min-version-not-reached`). Absent on any other problem.
   */
  readonly version?: number;
  /**
   * The problem's extension members (RFC 9457): every member the server
   * wrote besides the ones above and `instance`, such as a rejection's
   * structured data (decision D211). Absent when it wrote none.
   */
  readonly extensions?: Readonly<Record<string, unknown>>;
}

/**
 * `problem` with its extension members gathered as `extensions` (internal):
 * a problem read from the wire carries them as top-level members.
 */
function withExtensions(problem: Problem): Problem {
  if (problem.extensions !== undefined) return problem;
  const extensions = Object.fromEntries(
    Object.entries(problem).filter(([name]) => !PROBLEM_MEMBERS.has(name)),
  );
  return Object.keys(extensions).length === 0
    ? problem
    : { ...problem, extensions };
}

/** The `retry` values this client knows; a newer service may write another. */
const KNOWN_RETRIES: ReadonlySet<string> = new Set<RetryAdvice>([
  'none',
  'same-request',
  'new-request',
]);

function stringOf(value: unknown): string | undefined {
  return typeof value === 'string' ? value : undefined;
}

function isRetryAdvice(value: unknown): value is RetryAdvice {
  return typeof value === 'string' && KNOWN_RETRIES.has(value);
}

/**
 * What a retry of `problem` may do: its `retry` member, which every problem a
 * Wow service writes carries, when it is one this client knows (a value a
 * newer service added is read as absent, as the Kotlin client reads it);
 * else the error catalog's for its code; else, for
 * a body that is no Wow problem, `same-request` when it is a proxy's 503 or
 * 429, which nothing behind it handled, or any other 5xx: the gateway does not
 * say whether the node behind it took the command and committed it, and the
 * same request id is safe either way, a command that did commit answered as
 * the duplicate it is. Any other status of such a body is `none`.
 *
 * @param problem - The problem a request was answered with
 */
export function retryOf(problem: Problem): RetryAdvice {
  if (isRetryAdvice(problem.retry)) {
    return problem.retry;
  }
  const code = codeOf(problem, problem.status);
  const known = code === undefined ? undefined : FRAMEWORK_RETRIES.get(code);
  if (known) return known.retry;
  return code === undefined && (problem.status >= 500 || problem.status === 429)
    ? 'same-request'
    : 'none';
}

/**
 * Whether `problem` is a 5xx other than 503 with a body that is no Wow
 * problem, a gateway's own (internal): the caller's to send again, never this
 * package's, as a query that outran the gateway would run as long again.
 */
export function fromGateway(problem: Problem): boolean {
  return (
    codeOf(problem, problem.status) === undefined &&
    problem.status >= 500 &&
    problem.status !== 503
  );
}

/**
 * A request a Wow service answered with a problem: a non-2xx response, a
 * command result that did not succeed, or the `error` event that ends a
 * streamed query.
 */
export class WowProblemError extends Error {
  override readonly name = 'WowProblemError';
  /** The problem as the server wrote it. */
  readonly problem: Problem;
  /** The HTTP status. */
  readonly status: number;
  /** The Wow code; absent where {@link Problem.code} is. */
  readonly code?: string;
  readonly violations: readonly Violation[];
  /** The command's result, when the command had a ref ({@link RefusedResult}). */
  readonly result?: RefusedResult;
  /** What a retry may do ({@link retryOf}). */
  readonly retry: RetryAdvice;
  /**
   * How long to wait before a retry, in milliseconds: the response's
   * `Retry-After`, else the error catalog's for its code; none when no retry
   * may get past it.
   */
  readonly retryAfterMs?: number;
  /** The error this one explains: the fetcher's, or the stream's. */
  readonly cause?: unknown;

  /**
   * The request id (`Wow-Request-Id`) to retry with when
   * {@link WowProblemError.retry} is `same-request`: the one the client sent,
   * else, for a problem read by hand, its result's ({@link requestIdOf}).
   */
  get requestId(): string | undefined {
    return SENT_REQUEST_IDS.get(this) ?? this.result?.requestId;
  }

  /**
   * @param problem - The problem the server answered with
   * @param options - The response's `Retry-After` in milliseconds, and the
   * error this one explains
   */
  constructor(
    problem: Problem,
    options: { retryAfterMs?: number; cause?: unknown } = {},
  ) {
    const code = codeOf(problem, problem.status);
    const detail = stringOf(problem.detail);
    const title = stringOf(problem.title);
    super(
      code
        ? `[${code}] ${detail ?? title ?? ''}`
        : `${problem.status} ${detail ?? title ?? ''}`,
    );
    this.problem = withExtensions(problem);
    this.status = problem.status;
    if (code !== undefined) this.code = code;
    this.violations = Array.isArray(problem.violations)
      ? problem.violations
      : [];
    if (problem.result !== undefined) this.result = problem.result;
    this.retry = retryOf(problem);
    const retryAfterMs =
      options.retryAfterMs ??
      (code === undefined
        ? undefined
        : FRAMEWORK_RETRIES.get(code)?.retryAfterMs);
    if (this.retry !== 'none' && retryAfterMs !== undefined) {
      this.retryAfterMs = retryAfterMs;
    }
    if (options.cause !== undefined) this.cause = sanitizeCause(options.cause);
  }

  /**
   * The {@link WowProblemError.code} where the problem shows that a Wow
   * service wrote it: below 500 `code` may be a gateway's own, as on a 404
   * `NOT_FOUND` for a route it does not pass on, and this is absent then. So
   * it is where the service passed on a peer's status alone (`http.404`).
   */
  get serviceCode(): string | undefined {
    return serviceCodeOf(this.problem);
  }

  /** Whether the code is a framework one (`wow.*`) rather than the domain's. */
  get isFramework(): boolean {
    return (
      typeof this.code === 'string' &&
      this.code.startsWith(FRAMEWORK_ERROR_PREFIX)
    );
  }
}

/**
 * The command was rejected: its result's status is `rejected`, decided by
 * its aggregate (a business outcome with the domain's code) or at admission
 * (an unknown command, an invalid one, a caller the authorizer forbids).
 * Sending it again with the same request id is rejected again. Or a handler
 * past its commit was rejected (the result's hop is `handled`), or a command
 * a saga derived (its `commandId` is not its `correlationId`): the command
 * itself has then committed, and sent again as a new request it is carried
 * out twice. As Kotlin's `CommandRejectedException`. `send` and `wait` map
 * what a command is answered by the result's status:
 *
 * - a result that succeeded: resolved;
 * - a rejected result: a {@link CommandRejectedError}, its `problem` set
 *   where the service answered one, as for a refusal at admission;
 * - a result of a status this client does not know, a newer service's: a
 *   {@link WowProblemError} `wow.command.unknown`, its outcome not known;
 * - any other problem, refused before admission (a body that does not
 *   parse), a technical failure (a busy or closing node, a store or a broker
 *   that is down, a wait that timed out) or a failed result: a
 *   {@link WowProblemError}, with its result when the service sent one, and
 *   what a retry may do ({@link WowProblemError.retry}); save that, with
 *   {@link CommandRequest.throwOnFailed}, a failed result no retry can help
 *   (`retry: 'none'`) is a {@link CommandFailedError}.
 *
 * `stream` emits every result, whatever its status.
 */
export class CommandRejectedError extends Error {
  override readonly name = 'CommandRejectedError';
  /** The rejected result; its ref names no aggregate id when none was decided. */
  readonly result: RefusedResult;
  /** Why the command was rejected: the result's error, which a rejected result always has. */
  readonly error: ErrorInfo;
  /** The fields the command broke, each with its path, code and message: its error's, none when it names none. */
  readonly violations: readonly Violation[];
  /** The problem the service answered with, when it answered one. */
  readonly problem?: Problem;
  /** The error this one explains. */
  readonly cause?: unknown;

  /**
   * @param result - The rejected result (must have status `rejected` and a non-null `error`)
   * @param options - The problem it came in, and the error this one explains
   */
  constructor(
    result: RefusedResult,
    options: { problem?: Problem; cause?: unknown } = {},
  ) {
    if (result.status !== CommandResultStatus.REJECTED) {
      throw new TypeError(
        `A rejection has a rejected result, not ${result.status}.`,
      );
    }
    if (result.error == null) {
      throw new TypeError('A rejected result has an error.');
    }
    const said = [result.error.code, result.error.message]
      .filter(Boolean)
      .join(' ');
    super(
      `${result.ref.type.context}.${result.ref.type.name}/${result.ref.id ?? '(no id)'} rejected the command` +
        (said ? `: ${said}` : '.'),
    );
    this.result = result;
    this.error = result.error;
    this.violations = result.error.violations ?? [];
    if (options.problem !== undefined) this.problem = options.problem;
    if (options.cause !== undefined) this.cause = sanitizeCause(options.cause);
  }

  /** The rejection's error code. */
  get code(): string {
    return this.error.code;
  }

  /** The request id (`Wow-Request-Id`) it was sent with ({@link requestIdOf}). */
  get requestId(): string {
    return SENT_REQUEST_IDS.get(this) ?? this.result.requestId;
  }
}

/**
 * The command failed technically (`CommandResultStatus.FAILED`), thrown when
 * {@link CommandRequest.throwOnFailed} is `true`. Carries the failed result,
 * its error info (when present), its field violations, and the request id.
 */
export class CommandFailedError extends Error {
  override readonly name = 'CommandFailedError';
  /** The failed command result. */
  readonly result: RefusedResult;
  /** Why the command failed, when the server included an error object. */
  readonly error?: ErrorInfo;
  /** The fields the command broke, when present on the result's error. */
  readonly violations: readonly Violation[];
  /** The problem the failed result came in, when the service sent one. */
  readonly problem?: Problem;
  /** The error this one explains. */
  readonly cause?: unknown;

  /**
   * @param result - The failed result (must have status `failed`)
   * @param options - The problem it came in, and the error this one explains
   */
  constructor(
    result: RefusedResult,
    options: { problem?: Problem; cause?: unknown } = {},
  ) {
    if (result.status !== CommandResultStatus.FAILED) {
      throw new TypeError(
        `A command failure has a failed result, not ${result.status}.`,
      );
    }
    const said = [result.error?.code, result.error?.message]
      .filter(Boolean)
      .join(' ');
    super(
      `${result.ref.type.context}.${result.ref.type.name}/${result.ref.id ?? '(no id)'} failed the command` +
        (said ? `: ${said}` : '.'),
    );
    this.result = result;
    if (result.error != null) this.error = result.error;
    this.violations = result.error?.violations ?? [];
    if (options.problem !== undefined) this.problem = options.problem;
    if (options.cause !== undefined) this.cause = sanitizeCause(options.cause);
  }

  /** The failure's error code, or `wow.command.failed` when the result carried none. */
  get code(): string {
    return this.error?.code ?? FrameworkErrorCodes.COMMAND_FAILED;
  }

  /** The request id (`Wow-Request-Id`) it was sent with ({@link requestIdOf}). */
  get requestId(): string {
    return SENT_REQUEST_IDS.get(this) ?? this.result.requestId;
  }
}

/**
 * Whether `error` is a {@link WowProblemError}.
 *
 * @param error - What a request or handler failed with
 */
export function isWowProblemError(error: unknown): error is WowProblemError {
  return error instanceof WowProblemError;
}

/**
 * Whether `error` is a {@link CommandRejectedError}.
 *
 * @param error - What a command or handler failed with
 */
export function isCommandRejectedError(
  error: unknown,
): error is CommandRejectedError {
  return error instanceof CommandRejectedError;
}

/**
 * Whether `error` is a {@link CommandFailedError}.
 *
 * @param error - What a command or handler failed with
 */
export function isCommandFailedError(
  error: unknown,
): error is CommandFailedError {
  return error instanceof CommandFailedError;
}

/** The request ids the client sent, by the errors the requests failed with. */
const SENT_REQUEST_IDS = new WeakMap<object, string>();

/**
 * Remembers that the request that failed with `error` was sent with
 * `requestId` (internal): {@link requestIdOf} answers it. `false` when it
 * cannot: `error` carries another request's id already, or is no object.
 *
 * @param error - What the request failed with
 * @param requestId - The `Wow-Request-Id` it was sent with
 */
export function rememberRequestId(error: unknown, requestId: string): boolean {
  if (Object(error) !== error) return false;
  const failed = error as object;
  if (!SENT_REQUEST_IDS.has(failed)) SENT_REQUEST_IDS.set(failed, requestId);
  return SENT_REQUEST_IDS.get(failed) === requestId;
}

/**
 * The request id (`Wow-Request-Id`) a command or service route call that
 * failed with `error` was sent with: also after a failure no server answered
 * (the network, a proxy, an abort), so the request can be retried with the
 * same id. A result may name another, a saga's for the command it derived:
 * the request is a new one under that. Undefined for an error of neither.
 *
 * @param error - What a command or service route call rejected with
 */
export function requestIdOf(error: unknown): string | undefined {
  if (error instanceof WowProblemError) return error.requestId;
  return (typeof error === 'object' && error !== null) ||
    typeof error === 'function'
    ? SENT_REQUEST_IDS.get(error)
    : undefined;
}

/** Whether `value` reads as a problem: an object with a numeric `status`. */
export function isProblem(value: unknown): value is Problem {
  if (!isObjectRecord(value)) return false;
  // Reject non-finite statuses and non-string type/code from foreign proxy bodies (#8438).
  return (
    typeof value.status === 'number' &&
    Number.isFinite(value.status) &&
    (value.type === undefined || typeof value.type === 'string') &&
    (value.code === undefined || typeof value.code === 'string')
  );
}

/**
 * An HTTP date as `Retry-After` carries it (RFC 9110 §5.6.7, RFC 1123): an
 * optional day name, the day, the month's name, the four-digit year, the
 * two-digit time with or without seconds, and `GMT` or a four-digit numeric
 * offset (`±HHMM`, within `±18:00`, no seconds), case-insensitively as the
 * Kotlin client reads it (`Problems.retryAfterOf`, #9349, #9398).
 */
const HTTP_DATE =
  /^(?:(Mon|Tue|Wed|Thu|Fri|Sat|Sun), )?(\d{1,2}) (Jan|Feb|Mar|Apr|May|Jun|Jul|Aug|Sep|Oct|Nov|Dec) (\d{4}) (\d{2}):(\d{2})(?::(\d{2}))? (GMT|([+-])(\d{2})(\d{2}))$/i;

const WEEKDAYS: readonly string[] = [
  'sun',
  'mon',
  'tue',
  'wed',
  'thu',
  'fri',
  'sat',
];

const MONTHS: readonly string[] = [
  'jan',
  'feb',
  'mar',
  'apr',
  'may',
  'jun',
  'jul',
  'aug',
  'sep',
  'oct',
  'nov',
  'dec',
];

const MAX_OFFSET_MINUTES = 18 * 60;

/**
 * Parses a strict RFC 1123 HTTP date into epoch milliseconds, rejecting
 * impossible calendar days (`31 Apr`, `29 Feb` in non-leap years), out-of-range
 * times (`24:00:00`, second `60`), out-of-range or non-four-digit offsets
 * (beyond `±18:00`, minutes > 59, `+01`, or `+010001` with seconds), and
 * mismatched weekdays, matching Kotlin `Problems.retryAfterOf` (#9349, #9398).
 */
function parseHttpDate(value: string): number | undefined {
  const match = HTTP_DATE.exec(value);
  if (!match) return undefined;
  const weekday = match[1];
  const day = Number(match[2]);
  const month = MONTHS.indexOf(match[3]!.toLowerCase());
  const year = Number(match[4]);
  const hour = Number(match[5]);
  const minute = Number(match[6]);
  const second = match[7] === undefined ? 0 : Number(match[7]);
  if (hour > 23 || minute > 59 || second > 59) return undefined;
  let offsetMinutes = 0;
  const sign = match[9];
  if (sign !== undefined) {
    const offsetHour = Number(match[10]);
    const offsetMinute = Number(match[11]);
    const total = offsetHour * 60 + offsetMinute;
    if (offsetMinute > 59 || total > MAX_OFFSET_MINUTES) return undefined;
    offsetMinutes = sign === '+' ? total : -total;
  }
  const local = new Date(0);
  local.setUTCFullYear(year, month, day);
  local.setUTCHours(hour, minute, second, 0);
  if (
    local.getUTCFullYear() !== year ||
    local.getUTCMonth() !== month ||
    local.getUTCDate() !== day
  ) {
    return undefined;
  }
  if (
    weekday !== undefined &&
    local.getUTCDay() !== WEEKDAYS.indexOf(weekday.toLowerCase())
  ) {
    return undefined;
  }
  return local.getTime() - offsetMinutes * 60_000;
}

/**
 * The milliseconds of a `Retry-After` header: delay seconds (`1*DIGIT`, within
 * safe millisecond range) or an HTTP date (RFC 9110 §10.2.3); undefined for
 * anything else, a fraction, a sign or an overflowing number among them, as
 * the Kotlin client reads it, so the error catalog's wait applies rather than
 * none.
 *
 * @param value - The header's value
 * @param now - The current time, in epoch milliseconds
 */
export function parseRetryAfter(
  value: string | null | undefined,
  now: number = Date.now(),
): number | undefined {
  if (!value) return undefined;
  const trimmed = value.trim();
  if (/^\d+$/.test(trimmed)) {
    const ms = Number(trimmed) * 1000;
    return Number.isSafeInteger(ms) ? ms : undefined;
  }
  const date = parseHttpDate(trimmed);
  return date === undefined ? undefined : Math.max(0, date - now);
}

function isObjectRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === 'object' && value !== null && !Array.isArray(value);
}

/** Normalises a wire JSON object into a {@link Problem} (internal). */
export function problemFromRecord(
  record: Record<string, unknown>,
  fallbackTitle: string,
  status?: number,
  fallbackStatus = 500,
): Problem {
  const httpStatus =
    status ??
    (typeof record.status === 'number' && Number.isInteger(record.status)
      ? record.status
      : fallbackStatus);
  const code = codeOf(record, httpStatus);
  const { code: word, detail, retry, result, ...members } = record;
  delete members.resultUnreadable;
  const told =
    stringOf(detail) ?? (code === undefined ? stringOf(word) : undefined);
  const hasObjectResult = isObjectRecord(result);
  return withExtensions({
    ...members,
    type: stringOf(members.type) ?? 'about:blank',
    title: stringOf(members.title) ?? fallbackTitle,
    status: httpStatus,
    ...(told === undefined ? {} : { detail: told }),
    ...(typeof retry === 'string' ? { retry } : {}),
    ...(hasObjectResult
      ? isReadableResult(result)
        ? { result }
        : { resultUnreadable: true as const }
      : {}),
    ...(code === undefined ? {} : { code }),
  });
}

/**
 * The problem a response that did not succeed carries: its body when it is
 * a JSON object, whatever members it has, else one made of its status. The status
 * is the response's: a gateway's body may hold one of its own. A gateway's own
 * `code` on a 5xx or a 429 is the `detail` of a body without one. A nested
 * `result` that is not shaped like a readable command result, or is of a
 * format this client does not read, is dropped, matching the Kotlin client.
 *
 * @param response - A response that is not 2xx
 */
export async function readProblem(response: Response): Promise<Problem> {
  return (await responseToWowProblemError(response)).problem;
}

/**
 * The {@link WowProblemError} of a non-2xx `response`, its body and `Retry-After`
 * read (internal); rejects with the reason of `signal` when its abort cut the body
 * off and, with `requireBody`, with any other loss of it: it may have told a commit.
 */
export async function responseToWowProblemError(
  response: Response,
  cause?: unknown,
  signal?: AbortSignal,
  requireBody?: boolean,
): Promise<WowProblemError> {
  const { status, statusText: title, bodyUsed: consumed } = response;
  let text: string | undefined;
  let body: unknown;
  try {
    text = await readResponseText(response, signal);
    body = parseProblem(text);
  } catch (error) {
    // Not JSON, or already read: the status is all there is.
    if (text === undefined && signal?.aborted) throw signal.reason;
    if (text === undefined && requireBody && !consumed)
      throw sentFailure(error);
  }
  const problem = isObjectRecord(body)
    ? problemFromRecord(body, title, status)
    : { type: 'about:blank', title, status };
  const retryAfterMs = parseRetryAfter(response.headers.get('Retry-After'));
  return new WowProblemError(problem, { cause, retryAfterMs });
}

/**
 * The {@link WowProblemError} of an error a request rejected with: the
 * fetcher's `ExchangeError` of a response that is not 2xx, read as a problem.
 * Undefined for a failure no server answered (a network error, an abort).
 *
 * @param error - What the request rejected with
 */
export async function toWowProblemError(
  error: unknown,
): Promise<WowProblemError | undefined> {
  if (error instanceof WowProblemError) return error;
  if (typeof error !== 'object' || error === null) return undefined;
  const { exchange, cause } = error as {
    exchange?: { response?: Response };
    cause?: unknown;
  };
  if (cause instanceof WowProblemError) return cause;
  const response = exchange?.response;
  if (!response || response.ok) return undefined;
  return responseToWowProblemError(response, error);
}
