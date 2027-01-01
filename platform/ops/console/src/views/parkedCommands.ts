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
  CoSecHeaders,
  isTokenExpired,
  parseJwtPayload,
  type CoSecJwtPayload,
} from "@ahoo-wang/cosec-fetcher";
import {
  FETCH_INTERCEPTOR_ORDER,
  getHeader,
  type FetchExchange,
  type Fetcher,
  type RequestInterceptor,
} from "@ahoo-wang/fetcher";
import {
  CommandRejectedError,
  DevelopmentCallerHeaders,
  isWowRequestError,
  requestIdOf,
  settlesCommand,
  type CommandOptions,
  type Violation,
  WaitPlan,
  WowProblemError,
  type WowRequestError,
} from "@ahoo-wang/wow-client";
import {
  COSEC_DEFAULT_TENANT,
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
  retry(id: string, reason?: string, parkingId?: string): Promise<unknown>;
  /** A skip discards what was parked: it names the parking the operator saw, the row's `parkingId`. */
  skip(
    id: string,
    reason: string | undefined,
    parkingId: string,
  ): Promise<unknown>;
  markRecoverable(
    id: string,
    recoverable: string,
    parkingId?: string,
  ): Promise<unknown>;
  applyRetrySpec(
    id: string,
    spec: ApplyRetrySpec,
    parkingId?: string,
  ): Promise<unknown>;
}

/** The generated client of the entries' commands. */
type Client = OpsClient["parked"]["commands"];

/** Each command waits for the snapshot of the entry (`Wow-Wait`). */
const OPTIONS: CommandOptions = { wait: WaitPlan.of(OpsContract.Wait.snapshot()) };

/** A blank reason is no reason. */
function reasonOf(reason: string | undefined): { reason?: string } {
  const trimmed = reason?.trim();
  return trimmed ? { reason: trimmed } : {};
}

/**
 * The parking the operator saw (`parkingId`), which every action names: one
 * parked again since refuses it as stale (`ops.parked.stale`,
 * `wow.ledger.stale`).
 */
function parkingOf(parkingId: string | undefined): { parkingId?: string } {
  return parkingId === undefined ? {} : { parkingId };
}

/** The retry of the parking the operator saw, or of the one the entry holds. */
function actionOf(
  reason: string | undefined,
  parkingId: string | undefined,
): { reason?: string; parkingId?: string } {
  return { ...reasonOf(reason), ...parkingOf(parkingId) };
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
 * Another caller was in force, or none, by the time the press would have been
 * sent: nothing was sent, as it would have gone under credentials that are
 * not the presser's.
 */
export class CallerChangedError extends Error {
  constructor() {
    super("The caller changed before the command was sent: nothing was sent.");
    this.name = "CallerChangedError";
  }
}

/**
 * What `error`, as the client words it, came from when the press was never
 * sent: its caller changed, or the request was refused before it left, as one
 * whose token has expired is.
 */
function unsentIn(
  error: unknown,
): CallerChangedError | WowRequestError | undefined {
  let at = error;
  while (at instanceof Error) {
    if (at instanceof CallerChangedError || isWowRequestError(at)) return at;
    at = at.cause;
  }
  return undefined;
}

/** Who pressed, `null` for nobody, and whom to ask who is in force. */
interface Press {
  readonly by: OpsCaller | null;
  readonly caller: () => OpsCaller | null;
}

const PRESS_ATTRIBUTE = "Wow-Ops-Press";
const BEARER_PREFIX = "Bearer ";

/** Whether the credentials put on `exchange` are `by`'s, or name nobody. */
function carriesOnly(exchange: FetchExchange, by: OpsCaller | null): boolean {
  const { headers } = exchange.request;
  const user = getHeader(headers, DevelopmentCallerHeaders.USER);
  if (user !== undefined && user !== by?.user) return false;
  const tenant = getHeader(headers, DevelopmentCallerHeaders.TENANT);
  if (tenant !== undefined && tenant !== by?.tenant) return false;
  const authorization = getHeader(headers, CoSecHeaders.AUTHORIZATION);
  if (!authorization?.startsWith(BEARER_PREFIX)) return true;
  const payload = parseJwtPayload<CoSecJwtPayload>(
    authorization.slice(BEARER_PREFIX.length),
  );
  if (!payload?.sub) return true;
  // A token pasted here that has expired goes along with a caller of headers
  // until the service refuses it, and is nobody's credentials any more.
  if (by?.via !== "cosec" && isTokenExpired(payload)) return true;
  return (
    payload.sub === by?.user &&
    (payload.tenantId || COSEC_DEFAULT_TENANT) === by.tenant
  );
}

/**
 * Stops a press right before it is sent, once every credential is on it, when
 * the presser is no longer in force or a credential on it is another's: the
 * interceptors before this one yield, and the caller may change, and change
 * back, in between. It holds nothing of its own, so one serves every
 * {@link parkedCommands} of a fetcher.
 */
const PRESS_GUARD: RequestInterceptor = {
  name: "OpsPressGuard",
  order: FETCH_INTERCEPTOR_ORDER - 1,
  intercept(exchange) {
    const press = exchange.attributes?.get(PRESS_ATTRIBUTE) as
      | Press
      | undefined;
    if (!press) return;
    const { by } = press;
    const now = press.caller();
    if (
      now?.tenant !== by?.tenant ||
      now?.user !== by?.user ||
      !carriesOnly(exchange, by)
    )
      throw new CallerChangedError();
  },
};

/** {@link OPTIONS} of a command stamped as of `press` for {@link PRESS_GUARD}. */
function optionsOf(press: Press): CommandOptions {
  return { ...OPTIONS, attributes: { [PRESS_ATTRIBUTE]: press } };
}

/**
 * The request id of a command that is not settled, one object for every press
 * sent under it: what one of them is answered, the others still on their way
 * see too.
 */
interface KeptId {
  readonly requestId: string;
  /** A press under it may have been carried out. */
  open: boolean;
  /** An answer settled the command: the id is never kept again. */
  settled: boolean;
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
 * when the answer comes; while nobody is signed in, none is read or kept. A
 * press never goes out under another's credentials: it is stopped instead
 * ({@link CallerChangedError}). One that was never sent, for this or because
 * its token has expired, is a failure, and leaves the kept id as it is.
 *
 * Presses of the same command may overlap. Each settles the id it was sent
 * with, never one that another press has kept since, and an id once settled
 * is not kept again, whatever a press still on its way under it is answered.
 * Of two ids, the one kept is that of a press that may have been carried out.
 */
export function parkedCommands(
  fetcher: Fetcher,
  caller?: () => OpsCaller | null,
): ParkedCommands {
  const client: Client = new OpsClient({ fetcher }).parked.commands;
  if (caller) fetcher.interceptors.request.use(PRESS_GUARD);
  const kept = new Map<string, KeptId>();
  const send = async <T>(
    key: readonly [action: string, id: string, body: unknown],
    command: (client: Client, options: CommandOptions) => Promise<T>,
  ): Promise<T> => {
    const by = caller?.() ?? null;
    const options = caller ? optionsOf({ by, caller }) : OPTIONS;
    const run = async (requestId?: string): Promise<T> => {
      try {
        return await command(
          client,
          requestId === undefined ? options : { ...options, requestId },
        );
      } catch (error) {
        // The client says that the outcome of an unanswered command is
        // unknown; that of one never sent is not.
        throw unsentIn(error) ?? error;
      }
    };
    if (caller && !by) return run();
    /** What the press is kept under: with a `caller` to ask, whose it is too. */
    const sameAs = JSON.stringify(by ? [by.tenant, by.user, key] : key);
    const before = kept.get(sameAs);
    /** Settles the id this press was sent with, and lets go of it if it is the one kept. */
    const settle = () => {
      if (!before) return;
      before.settled = true;
      if (kept.get(sameAs) === before) kept.delete(sameAs);
    };
    let result: T;
    try {
      result = await run(before?.requestId);
    } catch (error) {
      if (unsentIn(error)) throw error;
      if (settlesCommand(error)) {
        settle();
        throw error;
      }
      // Another press under this id has been told what came of the command.
      if (before?.settled) throw error;
      const unknown = isUnknownOutcome(error);
      if (before && unknown) before.open = true;
      const open = before?.open ?? unknown;
      const keepId =
        unknown ||
        (error instanceof WowProblemError && error.retry === "same-request");
      const requestId = requestIdOf(error);
      if (keepId && requestId !== undefined) {
        const now = kept.get(sameAs);
        if (!now || (open && !now.open))
          kept.set(sameAs, before ?? { requestId, open, settled: false });
      }
      throw open && !unknown ? stillUnknown(error) : error;
    }
    settle();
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
    retry: (id, reason, parkingId) => {
      const body = actionOf(reason, parkingId);
      return send(["retry", id, body], (client, options) =>
        client.retry(id, body, options),
      );
    },
    skip: (id, reason, parkingId) => {
      const body = { ...reasonOf(reason), parkingId };
      return send(["skip", id, body], (client, options) =>
        client.skip(id, body, options),
      );
    },
    markRecoverable: (id, recoverable, parkingId) => {
      const body = { recoverable, ...parkingOf(parkingId) };
      return send(["markRecoverable", id, body], (client, options) =>
        client.markRecoverable(id, body, options),
      );
    },
    applyRetrySpec: (id, spec, parkingId) => {
      const body = { ...spec, ...parkingOf(parkingId) };
      return send(["applyRetrySpec", id, body], (client, options) =>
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
