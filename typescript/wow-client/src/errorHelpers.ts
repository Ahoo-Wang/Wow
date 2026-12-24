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

import { FrameworkErrorCodes } from './frameworkErrors.js';
import {
  type CommandFailedError,
  type CommandRejectedError,
  isCommandFailedError,
  isCommandRejectedError,
  isProblem,
  isWowProblemError,
  type Problem,
  retryOf,
  type WowProblemError,
} from './problem.js';
import {
  CommandResultStatus,
  type RefusedResult,
  Stage,
  type Violation,
} from './wire.js';

/** Framework error codes that explicitly represent a missing record or aggregate. */
const NOT_FOUND_CODES: ReadonlySet<string> = new Set([
  FrameworkErrorCodes.QUERY_NOT_FOUND,
  FrameworkErrorCodes.AGGREGATE_NOT_FOUND,
]);

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === 'object' && value !== null;
}

function finiteNumber(value: unknown): number | undefined {
  return typeof value === 'number' && Number.isFinite(value)
    ? value
    : undefined;
}

function nonBlankString(value: unknown): string | undefined {
  if (typeof value !== 'string') return undefined;
  const trimmed = value.trim();
  return trimmed ? trimmed : undefined;
}

function violationsFromArray(list: unknown): readonly Violation[] | undefined {
  if (!Array.isArray(list) || list.length === 0) return undefined;
  const parsed: Violation[] = [];
  for (const item of list) {
    if (!isRecord(item)) continue;
    const message = nonBlankString(item.message);
    if (message === undefined) continue;
    parsed.push({
      path: typeof item.path === 'string' ? item.path : '',
      code: typeof item.code === 'string' ? item.code : '',
      message,
    });
  }
  return parsed.length > 0 ? parsed : undefined;
}

function violationsAt(
  current: Record<string, unknown>,
): readonly Violation[] | undefined {
  if (isWowProblemError(current)) {
    return violationsFromArray(current.violations);
  }
  if (isCommandRejectedError(current)) {
    return (
      violationsFromArray(current.problem?.violations) ??
      violationsFromArray(current.violations)
    );
  }
  if (isCommandFailedError(current)) {
    return violationsFromArray(current.violations);
  }
  return (
    violationsFromArray(current.violations) ??
    (isRecord(current.problem)
      ? violationsFromArray(current.problem.violations)
      : undefined) ??
    (isRecord(current.error)
      ? violationsFromArray(current.error.violations)
      : undefined)
  );
}

function structuredMessageAt(
  current: Record<string, unknown>,
): string | undefined {
  if (isCommandRejectedError(current)) {
    return (
      nonBlankString(current.problem?.detail) ??
      nonBlankString(current.error.message) ??
      nonBlankString(current.problem?.title) ??
      nonBlankString(current.message)
    );
  }
  if (isCommandFailedError(current)) {
    return (
      nonBlankString(current.error?.message) ?? nonBlankString(current.message)
    );
  }
  if (isWowProblemError(current)) {
    return (
      nonBlankString(current.problem.detail) ??
      nonBlankString(current.problem.title) ??
      nonBlankString(current.message)
    );
  }
  const problem = problemAt(current);
  if (problem !== undefined) {
    return nonBlankString(problem.detail) ?? nonBlankString(problem.title);
  }
  if (isRecord(current.error)) {
    return nonBlankString(current.error.message);
  }
  return undefined;
}

function detailAt(current: Record<string, unknown>): string | undefined {
  if (isWowProblemError(current)) {
    return nonBlankString(current.problem.detail);
  }
  if (isCommandRejectedError(current)) {
    return nonBlankString(current.problem?.detail);
  }
  if (isRecord(current.problem)) {
    const nested = nonBlankString(current.problem.detail);
    if (nested !== undefined) return nested;
  }
  return nonBlankString(current.detail);
}

const BRACKET_INDEX_PATH = /^([^[\]]+?)\[(\d+)\](?:\.(.+))?$/;
const DOT_INDEX_PATH = /^(.+?)\.(\d+)(?:\.(.+))?$/;

function parseIndexedPath(
  path: string,
): { field: string; index: number; subPath: string } | undefined {
  const match = BRACKET_INDEX_PATH.exec(path) ?? DOT_INDEX_PATH.exec(path);
  if (!match) return undefined;
  const field = match[1]!;
  const index = Number(match[2]!);
  const subPath = match[3] ?? '';
  return { field, index, subPath };
}

/**
 * Walks an error and its nested `cause` (and Fetcher `exchange.error`) chain
 * breadth-first with cycle protection, returning the first non-undefined
 * result produced by `visit`.
 */
function alongCauses<T>(
  error: unknown,
  visit: (current: Record<string, unknown>) => T | undefined,
): T | undefined {
  const seen = new Set<unknown>();
  const pending: unknown[] = [error];
  while (pending.length > 0) {
    const current = pending.shift();
    if (!isRecord(current) || seen.has(current)) continue;
    seen.add(current);
    const found = visit(current);
    if (found !== undefined) return found;
    if (current.cause !== undefined) pending.push(current.cause);
    const exchange = current.exchange;
    if (isRecord(exchange) && exchange.error !== undefined) {
      pending.push(exchange.error);
    }
  }
  return undefined;
}

/** Extracts an RFC 9457 problem carried directly by or embedded on `current`. */
function problemAt(current: Record<string, unknown>): Problem | undefined {
  if (isWowProblemError(current)) return current.problem;
  if (isCommandRejectedError(current)) return current.problem;
  if (isProblem(current.problem) && !(current.problem instanceof Error)) {
    return current.problem;
  }
  if (!(current instanceof Error) && isProblem(current)) {
    return current;
  }
  return undefined;
}

/** Extracts a finite HTTP status carried on `current` (directly, via problem, or via response). */
function statusAt(current: Record<string, unknown>): number | undefined {
  if (isWowProblemError(current)) return finiteNumber(current.status);
  if (isCommandRejectedError(current)) {
    return finiteNumber(current.problem?.status);
  }
  const direct = finiteNumber(current.status);
  if (direct !== undefined) return direct;
  if (isRecord(current.problem)) {
    const problemStatus = finiteNumber(current.problem.status);
    if (problemStatus !== undefined) return problemStatus;
  }
  if (isRecord(current.exchange) && isRecord(current.exchange.response)) {
    const exchangeStatus = finiteNumber(current.exchange.response.status);
    if (exchangeStatus !== undefined) return exchangeStatus;
  }
  if (isRecord(current.response)) {
    return finiteNumber(current.response.status);
  }
  return undefined;
}

/** Extracts a Wow error code carried on `current` (directly or on its embedded problem/error). */
function codeAt(current: Record<string, unknown>): string | undefined {
  if (
    isWowProblemError(current) ||
    isCommandRejectedError(current) ||
    isCommandFailedError(current)
  ) {
    return current.code;
  }
  if (typeof current.code === 'string' && current.code) return current.code;
  if (isRecord(current.problem) && typeof current.problem.code === 'string') {
    return current.problem.code || undefined;
  }
  if (isRecord(current.error) && typeof current.error.code === 'string') {
    return current.error.code || undefined;
  }
  return undefined;
}

/** Formats a candidate array of violations into a deduplicated message string, or undefined when empty. */
function formatViolations(
  list: unknown,
  separator: string,
): string | undefined {
  if (!Array.isArray(list) || list.length === 0) return undefined;
  const messages = new Set<string>();
  for (const item of list) {
    if (!isRecord(item) || typeof item.message !== 'string') continue;
    const trimmed = item.message.trim();
    if (trimmed) messages.add(trimmed);
  }
  return messages.size > 0 ? [...messages].join(separator) : undefined;
}

/**
 * Finds the HTTP status code associated with `error` by walking its `cause`
 * (and Fetcher `exchange.error`) chain with cycle protection. Reads
 * {@link WowProblemError.status}, {@link CommandRejectedError.problem},
 * numeric `.status`, `.problem.status`, `.exchange.response.status`, and
 * `.response.status`.
 *
 * Returns `undefined` when no layer in the chain carries a finite HTTP status.
 *
 * @param error - What a request or command failed with
 */
export function httpStatusOf(error: unknown): number | undefined {
  return alongCauses(error, statusAt);
}

/**
 * Finds the RFC 9457 {@link Problem} associated with `error` by walking its
 * `cause` (and Fetcher `exchange.error`) chain with cycle protection. Reads
 * {@link WowProblemError.problem}, {@link CommandRejectedError.problem},
 * embedded `.problem` payloads (such as Fetcher's `HttpStatusValidationError`),
 * or a plain {@link Problem} object itself.
 *
 * Returns `undefined` when no layer in the chain carries a problem.
 *
 * @param error - What a request or command failed with
 */
export function problemOf(error: unknown): Problem | undefined {
  return alongCauses(error, problemAt);
}

/**
 * Extracts and joins deduplicated, trimmed field-violation messages from
 * `source`, preserving first-seen order. Accepts either a `Violation[]` array
 * directly or an error/problem whose own properties or cycle-safe `cause`
 * chain carry `violations` ({@link WowProblemError},
 * {@link CommandRejectedError}, {@link CommandFailedError}, {@link Problem},
 * or a wrapper carrying `.violations`, `.problem.violations`, or
 * `.error.violations`).
 *
 * Returns `undefined` when no non-blank violation message is found.
 *
 * @param source - An error, problem, or violation array
 * @param separator - Join separator between distinct messages (defaults to `'; '`)
 */
export function violationsMessage(
  source: unknown,
  separator = '; ',
): string | undefined {
  if (Array.isArray(source)) {
    return formatViolations(source, separator);
  }
  return alongCauses(source, current => {
    if (isWowProblemError(current)) {
      return formatViolations(current.violations, separator);
    }
    if (isCommandRejectedError(current)) {
      return (
        formatViolations(current.problem?.violations, separator) ??
        formatViolations(current.violations, separator)
      );
    }
    if (isCommandFailedError(current)) {
      return formatViolations(current.violations, separator);
    }
    return (
      formatViolations(current.violations, separator) ??
      (isRecord(current.problem)
        ? formatViolations(current.problem.violations, separator)
        : undefined) ??
      (isRecord(current.error)
        ? formatViolations(current.error.violations, separator)
        : undefined)
    );
  });
}

/**
 * Whether `error` (or any entry in its cycle-safe `cause` chain) represents a
 * not-found failure: HTTP `404`, {@link FrameworkErrorCodes.QUERY_NOT_FOUND},
 * or {@link FrameworkErrorCodes.AGGREGATE_NOT_FOUND}.
 *
 * @param error - What a request or command failed with
 */
export function isNotFoundProblem(error: unknown): boolean {
  if (httpStatusOf(error) === 404) return true;
  return (
    alongCauses(error, current => {
      const code = codeAt(current);
      return code !== undefined && NOT_FOUND_CODES.has(code) ? true : undefined;
    }) === true
  );
}

/** Whether `error` is an answer to a command, one of the three it rejects with. */
function isAnswer(
  error: unknown,
): error is WowProblemError | CommandRejectedError | CommandFailedError {
  return (
    isWowProblemError(error) ||
    isCommandRejectedError(error) ||
    isCommandFailedError(error)
  );
}

/** `result` when it says that something failed or was rejected: a status of a newer service's says neither. */
function failedOf(
  result: RefusedResult | undefined,
): RefusedResult | undefined {
  return result?.status === CommandResultStatus.FAILED ||
    result?.status === CommandResultStatus.REJECTED
    ? result
    : undefined;
}

/**
 * Whether what `error` says was rejected or failed is not the command itself,
 * but came after it or held it back. It is a handler of its commit (the
 * result's hop is `handled`), a command a saga derived from it (the
 * `commandId` is not the `correlationId`), or a parked subscription
 * (`wow.subscription.parked`), which failed after the commit or holds the
 * command until it is released. The command was carried out, or still may be:
 * sent again under a new request id, it is carried out twice; under its own,
 * that is safe.
 *
 * `false` for an outcome that is unknown (`wow.command.unknown`, a wait that
 * ran out), which {@link WowProblemError.retry} tells: nothing failed there.
 *
 * @param error - What the command rejected with
 */
export function failedAfterCommand(error: unknown): boolean {
  if (!isAnswer(error)) return false;
  const { code } = error;
  if (
    code === FrameworkErrorCodes.WAIT_TIMEOUT ||
    code === FrameworkErrorCodes.COMMAND_UNKNOWN
  )
    return false;
  const failed = failedOf(error.result);
  return (
    code === FrameworkErrorCodes.SUBSCRIPTION_PARKED ||
    failed?.hop?.stage === Stage.HANDLED ||
    // One of no correlation id says nothing of a saga.
    (failed?.correlationId ?? failed?.commandId) !== failed?.commandId
  );
}

/**
 * Whether `error`, what a command sent again under its request id failed
 * with, tells what came of an earlier attempt under that id: the id is then
 * done with, and the same command sent on purpose takes a new one. Only an
 * answer from where the command was handled does, as the id is looked up
 * there: one with a result at `committed`, whatever its status, a 403 too.
 * One of these may hide a commit: under an access policy,
 * `wow.aggregate.not-found` to a caller whose claims have changed since.
 *
 * Admission refuses a command before that: a result at `accepted` speaks of
 * this attempt alone, whatever its status and code, but for
 * `wow.command.request-voided`, which says that no attempt ever commits. So
 * does an answer without a result, as of a sign-in that ran out, a body that
 * does not parse, a route that threw, a gateway or a peer. Nor does one that
 * asks for the same request id ({@link WowProblemError.retry}), nor what
 * failed after the command, or held it back ({@link failedAfterCommand}).
 *
 * Keep the id of a command whose outcome was unknown until this is `true`,
 * and say that the outcome is unknown until then: sent under a new id, a
 * command that did commit is carried out twice.
 *
 * @param error - What the command rejected with
 */
export function settlesCommand(error: unknown): boolean {
  if (!isAnswer(error) || failedAfterCommand(error)) return false;
  const { code, problem = { type: '', title: '', status: 0, code } } = error;
  return (
    code === FrameworkErrorCodes.COMMAND_REQUEST_VOIDED ||
    (failedOf(error.result)?.hop?.stage === Stage.COMMITTED &&
      retryOf(problem) !== 'same-request')
  );
}

/**
 * Normalized error fields extracted from a Wow error, RFC 9457 problem, or
 * nested `cause` / `exchange.error` chain.
 */
export interface ExtractedWowError {
  /** The Wow error code (`wow.*` or domain code), when present. */
  readonly code?: string;
  /** RFC 9457 `detail` message, when present. */
  readonly detail?: string;
  /** Primary human-readable error message. */
  readonly message: string;
  /** Finite HTTP status code, when present. */
  readonly status?: number;
  /** Field violations carried by the error or problem (empty when none). */
  readonly violations: readonly Violation[];
}

/**
 * Extracts a normalized {@link ExtractedWowError} uniformly across
 * {@link CommandRejectedError}, {@link CommandFailedError},
 * {@link WowProblemError}, plain {@link Problem} payloads, standard `Error`
 * instances, and nested `cause` / Fetcher `exchange.error` chains.
 *
 * @param error - What a request or command failed with
 * @param fallbackMessage - Message used when no non-blank text is found (defaults to `'Request failed'`)
 */
export function extractWowError(
  error: unknown,
  fallbackMessage = 'Request failed',
): ExtractedWowError {
  const code = alongCauses(error, codeAt);
  const status = httpStatusOf(error);
  const detail = alongCauses(error, detailAt);
  const violations = alongCauses(error, violationsAt) ?? [];
  const message =
    alongCauses(error, structuredMessageAt) ??
    violationsMessage(violations) ??
    alongCauses(error, current => nonBlankString(current.message)) ??
    nonBlankString(error) ??
    fallbackMessage;
  return {
    ...(code === undefined ? {} : { code }),
    ...(detail === undefined ? {} : { detail }),
    message,
    ...(status === undefined ? {} : { status }),
    violations,
  };
}

/**
 * A field violation targeting an indexed element inside an array field (such
 * as `items[0].quantity` or `items.0.quantity`).
 */
export interface IndexedViolation {
  /** The array field path preceding the element index. */
  readonly field: string;
  /** Zero-based element index parsed from the violation path. */
  readonly index: number;
  /** Nested property path inside the element, or `''` for the element itself. */
  readonly subPath: string;
  /** The underlying RFC 9457 violation. */
  readonly violation: Violation;
}

/**
 * RFC 9457 field violations partitioned against a form's known field paths into
 * direct field errors, indexed array-item errors, and unmatched form-level
 * errors.
 */
export interface PartitionedViolations {
  /** Deduplicated violation messages in first-seen order, keyed by matched field path. */
  readonly fieldErrors: Readonly<Record<string, readonly string[]>>;
  /** Violations whose path is blank or unmatched against `knownFields`. */
  readonly formErrors: readonly Violation[];
  /** Violations targeting indexed array elements. */
  readonly indexedErrors: readonly IndexedViolation[];
}

/**
 * Partitions RFC 9457 {@link Violation} entries (including indexed array paths
 * such as `items[0].quantity` or `items.0.quantity`) into direct field errors,
 * indexed array-item errors, and unmatched form-level errors.
 *
 * When `knownFields` is omitted, every non-blank path is treated as known.
 *
 * @param violations - Violations returned by a rejected command or problem
 * @param knownFields - Optional set or array of field paths rendered by the form
 */
export function partitionViolations(
  violations: readonly Violation[] | undefined,
  knownFields?: ReadonlySet<string> | readonly string[],
): PartitionedViolations {
  if (!violations || violations.length === 0) {
    return { fieldErrors: {}, indexedErrors: [], formErrors: [] };
  }
  const known =
    knownFields === undefined
      ? undefined
      : knownFields instanceof Set
        ? knownFields
        : new Set(knownFields);
  const fieldErrors: Record<string, string[]> = {};
  const indexedErrors: IndexedViolation[] = [];
  const formErrors: Violation[] = [];

  for (const violation of violations) {
    const path = violation.path.trim();
    if (!path) {
      formErrors.push(violation);
      continue;
    }
    if (known?.has(path)) {
      appendFieldError(fieldErrors, path, violation.message);
      continue;
    }
    const indexed = parseIndexedPath(path);
    if (indexed !== undefined) {
      const knownIndexed =
        known === undefined ||
        known.has(indexed.field) ||
        (indexed.subPath !== '' &&
          known.has(`${indexed.field}.${indexed.subPath}`));
      if (knownIndexed) {
        indexedErrors.push({ ...indexed, violation });
      } else {
        formErrors.push(violation);
      }
      continue;
    }
    if (known === undefined) {
      appendFieldError(fieldErrors, path, violation.message);
    } else {
      formErrors.push(violation);
    }
  }

  return { fieldErrors, indexedErrors, formErrors };
}

function appendFieldError(
  fieldErrors: Record<string, string[]>,
  path: string,
  rawMessage: string,
): void {
  const message = rawMessage.trim();
  if (!message) return;
  const list = Object.prototype.hasOwnProperty.call(fieldErrors, path)
    ? fieldErrors[path]
    : undefined;
  if (list === undefined) {
    Object.defineProperty(fieldErrors, path, {
      value: [message],
      enumerable: true,
      configurable: true,
      writable: true,
    });
  } else if (!list.includes(message)) {
    list.push(message);
  }
}
