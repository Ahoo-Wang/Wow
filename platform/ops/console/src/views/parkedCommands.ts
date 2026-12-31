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
  requestIdOf,
  settlesCommand,
  type CommandOptions,
  type Violation,
  WaitPlan,
  WowProblemError,
} from "@ahoo-wang/wow-client";
import {
  isUnknownOutcome,
  problemText,
  unknownOutcome,
} from "@ahoo-wang/wow-console-kit";
import { OpsClient, OpsContract, type ApplyRetrySpec } from "@/generated/index.ts";
import type { OpsCaller } from "@/services/caller.ts";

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
 * The press sent a kept request id after an earlier press whose answer was
 * lost, and the service answered `duplicate: true`: that earlier press had
 * already been taken, so this one added nothing (#10658).
 */
export class EarlierPressTakenError extends Error {
  constructor() {
    super("The earlier request had already been taken.");
    this.name = "EarlierPressTakenError";
  }
}

/**
 * What a press ends as whose `answer` says nothing of the attempt before it,
 * which may have been carried out (`settlesCommand`): an unknown outcome
 * still, not a failure, in words that keep the answer's own (#10749).
 */
function stillUnknown(answer: unknown): WowProblemError {
  return unknownOutcome(
    `Whether an earlier attempt was carried out is unknown. This one was answered: ${problemText(answer)}`,
    answer,
  );
}

/**
 * The actions over the ops service's generated client. A command whose
 * outcome is unknown (its answer was lost) keeps its request id: the next
 * press of the same command (the same action, entry and body, the parking
 * among it) sends it again under that id, which the service answers as the
 * first if that one committed (`duplicate: true`, reported as
 * {@link EarlierPressTakenError} rather than as a new request sent), rather
 * than as a second request. The id is let go once an answer settles the
 * command (`settlesCommand`); until then each press after one whose outcome
 * was unknown (`isUnknownOutcome`) ends as unknown, whatever this one was
 * answered. An answer that says that its press carried nothing out, as of a
 * busy or closing node (`retry: 'same-request'`), keeps the id alone. A
 * failure by a framework code of a newer service keeps it too, and is told as
 * it came: the engine, which knows no codes, says that it failed. Another
 * body is another request: the service matches a request id by command type,
 * not by body, so it would be answered as the first's duplicate.
 *
 * With a `caller` to ask, each keeps request ids of their own (by tenant and
 * user, so a role change keeps them): another's press of the same command is
 * another request. An id is the caller's who pressed, whoever is in force
 * when the answer comes; while nobody is signed in, none is read or kept.
 */
export function parkedCommands(
  fetcher: Fetcher,
  caller?: () => OpsCaller | null,
): ParkedCommands {
  const client = new OpsClient({ fetcher }).parked.commands;
  /** `open`: a press under the id may have been carried out. */
  const kept = new Map<string, { requestId: string; open: boolean }>();
  /** What a press is kept under, or `null` for one of nobody's. */
  const pressOf = (key: readonly unknown[]): string | null => {
    if (!caller) return JSON.stringify(key);
    const current = caller();
    return current && JSON.stringify([current.tenant, current.user, key]);
  };
  const send = async <T>(
    key: readonly [action: string, id: string, body: unknown],
    command: (options: CommandOptions) => Promise<T>,
  ): Promise<T> => {
    const sameAs = pressOf(key);
    if (sameAs === null) return command(OPTIONS);
    const before = kept.get(sameAs);
    let result: T;
    try {
      result = await command(
        before === undefined
          ? OPTIONS
          : { ...OPTIONS, requestId: before.requestId },
      );
    } catch (error) {
      const requestId = requestIdOf(error);
      if (settlesCommand(error)) {
        kept.delete(sameAs);
        throw error;
      }
      const unknown = isUnknownOutcome(error);
      const keepId =
        unknown ||
        (error instanceof WowProblemError && error.retry === "same-request");
      const open = before?.open === true || unknown;
      if (keepId && requestId !== undefined)
        kept.set(sameAs, { requestId, open });
      throw open && !unknown ? stillUnknown(error) : error;
    }
    kept.delete(sameAs);
    if (
      before?.open &&
      typeof result === "object" &&
      result !== null &&
      (result as { duplicate?: unknown }).duplicate === true
    ) {
      throw new EarlierPressTakenError();
    }
    return result;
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
 * field — in the words `why` gives a violation, the service's own unless it
 * is given; `null` for any other failure, which is the entry's or the
 * request's.
 */
export function refusedInput(
  error: unknown,
  why: (violation: Violation) => string = ({ message }) => message,
): Record<string, string> | null {
  const refusal = refusalOf(error);
  if (!refusal?.code || !INPUT_REFUSALS.has(refusal.code)) return null;
  const fields: Record<string, string> = {};
  for (const violation of refusal.violations) {
    const { path } = violation;
    if (path && !(path in fields)) fields[path] = why(violation);
  }
  return fields;
}
