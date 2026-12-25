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
  CommandFailedError,
  CommandRejectedError,
  FrameworkErrorCodes,
  isWowRequestError,
  mayHaveCommitted,
  requestIdOf,
  WowProblemError,
} from "@ahoo-wang/wow-client";

/** Whether `error` is an answer from the service or a gateway rather than a dropped or unreadable call. */
function isAnswer(error: unknown): boolean {
  return (
    error instanceof WowProblemError ||
    error instanceof CommandRejectedError ||
    error instanceof CommandFailedError
  );
}

/**
 * Whether `error` leaves a command's outcome unknown: an answer that says the
 * command may have been carried out ({@link mayHaveCommitted} — lost body,
 * wait timeout, plain gateway 5xx, parked subscription, later-handler failure),
 * or a sent call that never got a readable answer (dropped connection,
 * timeout, abort, unreadable 2xx body: carries a {@link requestIdOf} and was
 * not refused before sending as a {@link isWowRequestError}).
 *
 * `false` for answers that carried nothing out — refusals, busy (429) and
 * closing (503) nodes, contended writers — and for errors thrown before send.
 */
export function isUnknownOutcome(error: unknown): boolean {
  return isAnswer(error)
    ? mayHaveCommitted(error)
    : requestIdOf(error) !== undefined && !isWowRequestError(error);
}

/**
 * A `wow.command.unknown` problem wrapping `cause`, so the view engine
 * classifies an unreadable or unanswered outcome as unknown with `detail`
 * rather than leaking transport details or calling a cut 2xx a failure.
 */
export function unknownOutcome(detail: string, cause: unknown): WowProblemError {
  const code = FrameworkErrorCodes.COMMAND_UNKNOWN;
  return new WowProblemError(
    {
      type: `urn:wow:error:${code}`,
      title: "Command outcome unknown",
      status: 503,
      code,
      detail,
    },
    { cause },
  );
}

/**
 * What a caller reads of a failure: the problem's own words, its violations
 * and its code (RFC 9457, `application/problem+json`), falling back to the
 * title or HTTP status when a gateway over HTTP/2 sends an empty title; else
 * the error's message.
 */
export function problemText(error: unknown): string {
  // A rejection reads as the problem it came in, else as its result's error.
  if (error instanceof CommandRejectedError) {
    if (error.cause instanceof WowProblemError) return problemText(error.cause);
    const words = error.result.error?.message ?? error.message;
    return error.code ? `${words} (${error.code})` : words;
  }
  if (error instanceof WowProblemError) {
    const { problem } = error;
    // A gateway's over HTTP/2 has no reason phrase, and so an empty title.
    const words = problem.detail || problem.title || `HTTP ${problem.status}`;
    const violations = error.violations
      .map((violation) => violation.message)
      .filter(Boolean);
    const said = [words, ...violations].join(" ");
    return error.code ? `${said} (${error.code})` : said;
  }
  return error instanceof Error ? error.message : String(error);
}
