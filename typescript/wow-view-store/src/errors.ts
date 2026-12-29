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
  FrameworkErrorCodes,
  CommandRejectedError,
  isWowRequestError,
  mayHaveCommitted,
  settlesCommand,
  toWowProblemError,
  WowProblemError,
} from '@ahoo-wang/wow-client';
import {
  isViewStoreError,
  ViewStoreError,
  type ViewStoreErrorCode,
} from '@ahoo-wang/wow-view-engine';
import { ViewStoreContract } from './generated/view-store/contract.js';

/**
 * The V10 view store's own problem codes (`ViewStoreRejections` of
 * `platform/view-store`), beside the framework's (`FrameworkErrorCodes` of
 * `@ahoo-wang/wow-client`): generated from the service's Manifest.
 *
 * Named apart from the engine's `ViewStoreErrorCode` (the port's codes):
 * these are the `code` of the server's problems, which a `ViewStoreError`
 * carries as `detail.code`.
 */
export const WowViewStoreErrorCodes = ViewStoreContract.Errors;

/** One of {@link WowViewStoreErrorCodes}: a problem code the server answers. */
export type WowViewStoreErrorCode =
  (typeof WowViewStoreErrorCodes)[keyof typeof WowViewStoreErrorCodes];

/** The port's code of each problem code the server answers with. */
const CODES: Readonly<Record<string, ViewStoreErrorCode>> = {
  [FrameworkErrorCodes.AGGREGATE_VERSION_MISMATCH]: 'CONFLICT',
  // A request id another command already used: the write cannot be told
  // from that one, so it is refused as the stale write it most likely is.
  [FrameworkErrorCodes.COMMAND_REQUEST_ID_REUSED]: 'CONFLICT',
  [FrameworkErrorCodes.AGGREGATE_NOT_FOUND]: 'NOT_FOUND',
  [FrameworkErrorCodes.QUERY_NOT_FOUND]: 'NOT_FOUND',
  [FrameworkErrorCodes.AGGREGATE_DELETED]: 'NOT_FOUND',
  [ViewStoreContract.Errors.NOT_FOUND]: 'NOT_FOUND',
  [FrameworkErrorCodes.AUTH_UNAUTHENTICATED]: 'FORBIDDEN',
  [FrameworkErrorCodes.AUTH_FORBIDDEN]: 'FORBIDDEN',
  [FrameworkErrorCodes.AGGREGATE_FORBIDDEN]: 'FORBIDDEN',
  [ViewStoreContract.Errors.SYSTEM_VIEW_READ_ONLY]: 'FORBIDDEN',
  [ViewStoreContract.Errors.INVALID]: 'INVALID',
  [ViewStoreContract.Errors.APP_REQUIRED]: 'INVALID',
  [ViewStoreContract.Errors.OWNER_REQUIRED]: 'INVALID',
  [ViewStoreContract.Errors.REFERENCED_BY_SHARED_DASHBOARD]: 'INVALID',
  [FrameworkErrorCodes.AGGREGATE_EXISTS]: 'INVALID',
  [FrameworkErrorCodes.COMMAND_MALFORMED]: 'INVALID',
  [FrameworkErrorCodes.COMMAND_INVALID]: 'INVALID',
  [FrameworkErrorCodes.COMMAND_UNHANDLED]: 'INVALID',
  [FrameworkErrorCodes.WAIT_INVALID]: 'INVALID',
  [FrameworkErrorCodes.QUERY_MALFORMED]: 'INVALID',
  [FrameworkErrorCodes.QUERY_INVALID]: 'INVALID',
};

/**
 * A request that did not succeed, as the store reads it: the server's
 * problem when it answered with one, else what the request threw.
 */
export class Failure {
  constructor(
    /** What the request threw. */
    readonly cause: unknown,
    /** The server's problem, when a response came back. */
    readonly problem?: WowProblemError,
    /** The command's rejection, when its result came back rejected without a problem. */
    readonly rejection?: CommandRejectedError,
    /** Whether an answer before it, to the same attempt of a write, settled the write. */
    private readonly settled = false,
  ) {}

  /**
   * This failure of a write that one attempt sent once more, after `before`:
   * what had settled the write there holds, unless this answer says the new
   * send may have committed (#10749, #10972). A pre-send `WowRequestError`
   * sent nothing either, so a prior settled refusal still holds (#11178).
   */
  after(before: Failure | undefined): Failure {
    const answer = this.rejection ?? this.problem;
    if (
      !isWowRequestError(this.cause) &&
      (answer === undefined || mayHaveCommitted(answer))
    )
      return this;
    const settled =
      before !== undefined &&
      (before.settled || settlesCommand(before.rejection ?? before.problem));
    return new Failure(this.cause, this.problem, this.rejection, settled);
  }

  /** The problem's code, or the rejection's: a framework code (`wow.*`) or the view store's. */
  get problemCode(): string | undefined {
    return this.problem?.code ?? this.rejection?.code;
  }

  /**
   * The port's code, **by the problem's code first**: one HTTP status
   * carries several decisions (a `400` is a bad title and a missing
   * application alike). Only an answer without a code the store knows — a
   * gateway's own page, a proxy, a code a later server adds — falls back to
   * the status; a problem the service says a retry may get past is
   * `UNAVAILABLE` whatever its status, unless it settles the command. A
   * `404` without a code of the service's is a route the server does not
   * serve, whatever code a gateway gives it: no view store there (or, on the
   * memory backend, no snapshot query), so `UNSUPPORTED`. A request
   * `wow-client` refused before sending (`WowRequestError`) is `INVALID`:
   * nothing went out (#11178). Any other failure without an answer is
   * `UNAVAILABLE`: the outcome is unknown, and a retry under the same request
   * id is safe, since the server deduplicates it.
   */
  get code(): ViewStoreErrorCode {
    if (mayHaveCommitted(this.rejection ?? this.problem)) return 'UNAVAILABLE';
    if (isWowRequestError(this.cause)) return 'INVALID';
    const code = this.problemCode;
    const known =
      code !== undefined && Object.prototype.hasOwnProperty.call(CODES, code)
        ? CODES[code]
        : undefined;
    if (known) return known;
    // What a retry may get past (a busy or closing node, a store out of
    // reach, contended writers, a wait that ran out): the outcome is unknown.
    if (
      this.problem !== undefined &&
      this.problem.retry !== 'none' &&
      !settlesCommand(this.problem)
    ) {
      return 'UNAVAILABLE';
    }
    // The aggregate refused the command in the state it is in.
    if (this.problem === undefined && this.rejection) return 'CONFLICT';
    switch (this.problem?.status) {
      case 400:
      case 413:
      case 422:
        // A 413 is a body larger than the server's codecs take, refused at the
        // door: the same body is refused again, so no retry gets past it.
        return 'INVALID';
      case 401:
      case 403:
        return 'FORBIDDEN';
      case 404:
        return this.problem.serviceCode === undefined
          ? 'UNSUPPORTED'
          : 'NOT_FOUND';
      case 410:
        return 'NOT_FOUND';
      case 409:
      case 412:
        return 'CONFLICT';
      default:
        // A decision that threw, a 500, settles the write too: refused.
        return settlesCommand(this.problem) ? 'INVALID' : 'UNAVAILABLE';
    }
  }

  /**
   * Whether the server (or something in front of it) answered at all:
   * `wow.command.unknown` is also raised by `wow-client` when no response
   * came, so it is not counted as reached (#10691).
   */
  get reached(): boolean {
    if (this.problemCode === FrameworkErrorCodes.COMMAND_UNKNOWN) return false;
    return this.problem !== undefined || this.rejection !== undefined;
  }

  get message(): string {
    if (this.problem) return this.problem.message;
    if (this.rejection) return this.rejection.message;
    if (isWowRequestError(this.cause)) return this.cause.message;
    return `The view store could not be reached: ${reasonOf(this.cause)}`;
  }

  /** The port's error, holding what it was read from. */
  toStoreError(): ViewStoreError {
    return new ViewStoreError(this.code, this.message, this.held());
  }

  /**
   * What {@link toStoreError} holds, for an error of another code: the
   * request's own failure as `cause`, the problem's code as `detail` (a
   * host tells `view-store.app-required` from `view-store.invalid` by it),
   * for `UNAVAILABLE` whether the server answered (`reachable`), and whether
   * it says nothing of an earlier attempt of the write (`undecided`): for a
   * refusal as wow-client's `settlesCommand` tells, a gateway's, the door's,
   * one at admission, or a pre-send `WowRequestError` (nothing went out); for
   * `UNAVAILABLE` an answer that committed nothing itself (`mayHaveCommitted`),
   * a busy or closing node's, a store's out of reach. Where an answer before
   * it, to the same attempt, had settled the write, a refusal says nothing
   * more of it, and an `UNAVAILABLE` that committed nothing says so with
   * `false`.
   */
  held(): {
    cause: unknown;
    detail?: { code: string };
    reachable?: true;
    undecided?: boolean;
  } {
    const code = this.problemCode;
    const held = {
      cause: this.cause,
      ...(code === undefined ? {} : { detail: { code } }),
    };
    const unavailable = this.code === 'UNAVAILABLE';
    const answer = this.rejection ?? this.problem;
    const undecided = unavailable
      ? answer !== undefined && !mayHaveCommitted(answer)
      : !settlesCommand(answer);
    return {
      ...held,
      ...(unavailable && this.reached ? { reachable: true } : {}),
      ...(undecided && (unavailable || !this.settled)
        ? { undecided: !this.settled }
        : {}),
    };
  }
}

/** What a failed request threw, read as a {@link Failure}. */
export async function failureOf(error: unknown): Promise<Failure> {
  if (error instanceof Failure) return error;
  // A rejection the service answered with a problem reads as that problem.
  if (error instanceof CommandRejectedError) {
    return error.cause instanceof WowProblemError
      ? new Failure(error, error.cause)
      : new Failure(error, undefined, error);
  }
  return new Failure(error, await toWowProblemError(error));
}

/**
 * The titles of the dashboards a claim refusal names, shared or stored
 * system ones: the problem's
 * `boards` extension member, a list of `{ id, title }`. A
 * board without a title is named by its id; anything else is skipped.
 */
export function boardTitles(
  extensions: Readonly<Record<string, unknown>> | undefined,
): string[] {
  const boards = extensions?.boards;
  if (!Array.isArray(boards)) return [];
  return boards.flatMap((board: unknown) => {
    if (typeof board !== 'object' || board === null) return [];
    const { id, title } = board as { id?: unknown; title?: unknown };
    if (typeof title === 'string' && title.trim() !== '') return [title];
    return typeof id === 'string' ? [id] : [];
  });
}

/**
 * Runs one of the port's methods, so that everything it rejects with is a
 * `ViewStoreError`: a failed request as its code says, a pre-send
 * `WowRequestError` as `INVALID`, anything else — a body that did not parse —
 * as `UNAVAILABLE`, the outcome unknown.
 */
export async function guard<T>(run: () => Promise<T>): Promise<T> {
  try {
    return await run();
  } catch (thrown) {
    throw storeErrorOf(thrown);
  }
}

/** What a request threw, as the port's error. */
function storeErrorOf(thrown: unknown): ViewStoreError {
  if (thrown instanceof Failure) return thrown.toStoreError();
  if (isViewStoreError(thrown)) return thrown;
  if (isWowRequestError(thrown)) return new Failure(thrown).toStoreError();
  // A body that did not parse came back from something — a login wall's
  // page, a proxy's: answered, so not "could not be reached".
  return new ViewStoreError(
    'UNAVAILABLE',
    thrown instanceof Error ? thrown.message : String(thrown),
    {
      cause: thrown,
      ...(thrown instanceof SyntaxError ? { reachable: true as const } : {}),
    },
  );
}

/** Runs one request, so that what it throws is a {@link Failure}. */
export async function request<T>(run: () => Promise<T>): Promise<T> {
  try {
    return await run();
  } catch (error) {
    // A body that did not parse is no failed request: `guard` reads it.
    if (error instanceof SyntaxError) throw error;
    throw await failureOf(error);
  }
}

/**
 * A read beside a write, before it is sent or once it was `refused`. One that
 * fails, a page in its place too, says nothing of the write itself: this
 * attempt committed nothing, so it leaves no write open (`undecided`), and
 * where the refusal had settled the write, it closes an earlier one (#10749).
 */
export async function beside<T>(
  read: Promise<T>,
  refused?: Failure,
): Promise<T> {
  try {
    return await read;
  } catch (thrown) {
    const failed = storeErrorOf(thrown);
    throw new ViewStoreError(failed.code, failed.message, {
      ...failed,
      undecided: refused === undefined || refused.held().undecided === true,
    });
  }
}

/** What a refusal said; a `DOMException` is an `Error` only in some realms. */
function reasonOf(error: unknown): string {
  if (typeof error === 'object' && error !== null) {
    const { name, message } = error as { name?: unknown; message?: unknown };
    if (typeof message === 'string')
      return typeof name === 'string' ? `${name}: ${message}` : message;
  }
  return String(error);
}
