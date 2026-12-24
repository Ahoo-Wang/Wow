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

import type { Fetcher } from "@ahoo-wang/fetcher";
import {
  CommandRejectedError,
  failedAfterCommand,
  FrameworkErrorCodes,
  httpStatusOf,
  requestIdOf,
  settlesCommand,
  type CommandOptions,
  type Violation,
  WaitPlan,
  WowProblemError,
} from "@ahoo-wang/wow-client";
import { OpsClient, OpsContract, type ApplyRetrySpec } from "@/generated/index.ts";

/**
 * An operator's actions on a parked entry (D141): each is recorded on the
 * entry and sent by the ops saga to the owning service, which runs it; what
 * came of it arrives as the service's next record. Each resolves once the
 * entry's snapshot holds the request, so the view read right after shows
 * it (`state.requested`).
 */
export interface ParkedCommands {
  retry(id: string, reason?: string, failedAt?: string): Promise<unknown>;
  /** A skip discards what was parked: it names the parking the operator saw, the row's `failedAt`. */
  skip(id: string, reason: string | undefined, failedAt: string): Promise<unknown>;
  markRecoverable(
    id: string,
    recoverable: string,
    failedAt?: string,
  ): Promise<unknown>;
  applyRetrySpec(
    id: string,
    spec: ApplyRetrySpec,
    failedAt?: string,
  ): Promise<unknown>;
}

/** Each command waits for the snapshot of the entry (`Wow-Wait`). */
const OPTIONS: CommandOptions = { wait: WaitPlan.of(OpsContract.Wait.snapshot()) };

/** A blank reason is no reason. */
function reasonOf(reason: string | undefined): { reason?: string } {
  const trimmed = reason?.trim();
  return trimmed ? { reason: trimmed } : {};
}

/**
 * The parking the operator saw (`failedAt`), which every action names: one
 * parked again since refuses it as stale (`ops.parked.stale`,
 * `wow.ledger.stale`).
 */
function parkingOf(failedAt: string | undefined): { failedAt?: string } {
  return failedAt === undefined ? {} : { failedAt };
}

/** The retry of the parking the operator saw, or of the one the entry holds. */
function actionOf(
  reason: string | undefined,
  failedAt: string | undefined,
): { reason?: string; failedAt?: string } {
  return { ...reasonOf(reason), ...parkingOf(failedAt) };
}

/**
 * Whether `error` may be retried only as the same request: its outcome is
 * unknown (`wow.command.unknown`, a wait that timed out, a contended
 * commit), as the client's advice (`retry: 'same-request'`) says, or what
 * failed came after the command or held it back (`wow.subscription.parked`).
 * The command may have committed, or still will, and a new request id could
 * commit it twice.
 */
export function isUnknownOutcome(error: unknown): boolean {
  return (
    failedAfterCommand(error) ||
    (error instanceof WowProblemError && error.retry === "same-request")
  );
}

/** Whether `error` says itself that the command may have been carried out, or was. */
function mayHaveBeenDone(error: unknown): boolean {
  const { code } = error as { code?: unknown };
  return (
    failedAfterCommand(error) ||
    code === FrameworkErrorCodes.COMMAND_UNKNOWN ||
    code === FrameworkErrorCodes.WAIT_TIMEOUT
  );
}

/**
 * What a press ends as whose `answer` says nothing of the attempt before it,
 * which may have been carried out (`settlesCommand`): an unknown outcome
 * still, not a failure, in words that keep the answer's own (#10749).
 */
function stillUnknown(answer: unknown): WowProblemError {
  const code = FrameworkErrorCodes.COMMAND_UNKNOWN;
  return new WowProblemError(
    {
      type: `urn:wow:error:${code}`,
      title: "Command outcome unknown",
      status: 503,
      code,
      detail: `Whether an earlier attempt was carried out is unknown. This one was answered: ${problemText(answer)}`,
    },
    { cause: answer },
  );
}

/**
 * The actions over the ops service's generated client. A command whose
 * outcome is unknown (its answer was lost) keeps its request id: the next
 * press of the same command (the same action, entry and body, the parking
 * among it) sends it again under that id, which the service answers as the
 * first if that one committed, rather than as a second request. The id is
 * let go once an answer settles the command (`settlesCommand`); until then
 * each press after one that may have been carried out ends as unknown,
 * whatever this one was answered. A 429 keeps the id alone: nothing took
 * that press. Another body is another
 * request: the service matches a request id by command type, not by body, so
 * it would be answered as the first's duplicate.
 */
export function parkedCommands(fetcher: Fetcher): ParkedCommands {
  const client = new OpsClient({ fetcher }).parked.commands;
  /** `open`: a press under the id may have been carried out. */
  const kept = new Map<string, { requestId: string; open: boolean }>();
  const send = async <T>(
    key: readonly [action: string, id: string, body: unknown],
    command: (options: CommandOptions) => Promise<T>,
  ): Promise<T> => {
    const sameAs = JSON.stringify(key);
    const before = kept.get(sameAs);
    try {
      const result = await command(
        before === undefined
          ? OPTIONS
          : { ...OPTIONS, requestId: before.requestId },
      );
      kept.delete(sameAs);
      return result;
    } catch (error) {
      const requestId = requestIdOf(error);
      const open = before?.open === true;
      if (settlesCommand(error)) {
        kept.delete(sameAs);
        throw error;
      }
      if (isUnknownOutcome(error) && requestId !== undefined)
        kept.set(sameAs, {
          requestId,
          open: open || httpStatusOf(error) !== 429,
        });
      throw open && !mayHaveBeenDone(error) ? stillUnknown(error) : error;
    }
  };
  return {
    retry: (id, reason, failedAt) => {
      const body = actionOf(reason, failedAt);
      return send(["retry", id, body], (options) =>
        client.retry(id, body, options),
      );
    },
    skip: (id, reason, failedAt) => {
      const body = { ...reasonOf(reason), failedAt };
      return send(["skip", id, body], (options) =>
        client.skip(id, body, options),
      );
    },
    markRecoverable: (id, recoverable, failedAt) => {
      const body = { recoverable, ...parkingOf(failedAt) };
      return send(["markRecoverable", id, body], (options) =>
        client.markRecoverable(id, body, options),
      );
    },
    applyRetrySpec: (id, spec, failedAt) => {
      const body = { ...spec, ...parkingOf(failedAt) };
      return send(["applyRetrySpec", id, body], (options) =>
        client.applyRetrySpec(id, body, options),
      );
    },
  };
}

/**
 * What an operator reads of a failure: the problem's own words and its
 * code (RFC 9457, `application/problem+json`) — `[ops.parked.resolved]
 * … no longer parks …`, `[wow.auth.forbidden] … needs ops.operator.` —
 * else the error's message.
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

/**
 * The refusals of what was sent rather than of the entry: the framework's
 * of a body it cannot read as the command (`wow.command.malformed`) or that
 * breaks one of its constraints (`wow.command.invalid`, each under its
 * member's path) — a retry spec's count and durations among them
 * (`ApplyRetrySpec`'s constraints).
 */
const INPUT_REFUSALS: ReadonlySet<string> = new Set([
  "wow.command.invalid",
  "wow.command.malformed",
]);

/** What a refusal came with: its code and its violations. */
function refusalOf(
  error: unknown,
): { code?: string; violations: readonly Violation[] } | undefined {
  if (error instanceof CommandRejectedError) {
    if (error.cause instanceof WowProblemError) return refusalOf(error.cause);
    const info = error.result.error;
    return {
      ...(info?.code ? { code: info.code } : {}),
      violations: info?.violations ?? [],
    };
  }
  if (error instanceof WowProblemError)
    return {
      ...(error.code ? { code: error.code } : {}),
      violations: error.violations,
    };
  return undefined;
}

/**
 * Whether the service refused what the form sent, and why of each member a
 * violation names by its path — the command's member, which is the form's
 * field; `null` for any other failure, which is the entry's or the
 * request's.
 */
export function refusedInput(error: unknown): Record<string, string> | null {
  const refusal = refusalOf(error);
  if (!refusal?.code || !INPUT_REFUSALS.has(refusal.code)) return null;
  const fields: Record<string, string> = {};
  for (const { path, message } of refusal.violations)
    if (path && !(path in fields)) fields[path] = message;
  return fields;
}
