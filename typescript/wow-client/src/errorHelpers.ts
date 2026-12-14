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
  isCommandFailedError,
  isCommandRejectedError,
  isProblem,
  isWowProblemError,
  type Problem,
} from './problem.js';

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
