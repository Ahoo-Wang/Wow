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

/**
 * What an answer to a command says of the command, for whoever holds its
 * request id: whether it may have been carried out, whether the id is done
 * with, and whether what failed came after it. The Kotlin client's
 * `PeerProblem` judges alike; `settled-commands.json` holds both.
 */
import { FrameworkErrorCodes } from './frameworkErrors.js';
import {
  isCommandFailedError,
  isCommandRejectedError,
  isReadableResult,
  isWowProblemError,
  type Problem,
  retryOf,
} from './problem.js';
import { FRAMEWORK_ERROR_PREFIX, serviceCodeOf } from './problemCode.js';
import { CommandResultStatus, type RefusedResult, Stage } from './wire.js';

const FRAMEWORK_CODES: ReadonlySet<string> = new Set(
  Object.values(FrameworkErrorCodes),
);

/** The problems a Manifest read was answered with, for which a command was never sent. */
const UNSENT_PROBLEMS = new WeakSet<object>();

/** Marks `error` as what kept a command from being sent (internal), so no answer to it. */
export function markUnsent(error: unknown): void {
  if (typeof error === 'object' && error !== null) UNSENT_PROBLEMS.add(error);
}

/** Whether `error` is one {@link markUnsent} marked (internal). */
export function isUnsent(error: unknown): boolean {
  return UNSENT_PROBLEMS.has(error as object);
}

/** Whether `code` is a framework one this client does not know: a newer service's. */
function isLater(code: string | undefined): boolean {
  return (
    code?.startsWith(FRAMEWORK_ERROR_PREFIX) === true &&
    !FRAMEWORK_CODES.has(code)
  );
}

/** What a command was answered: its code, its result, and the problem both came in, or would have. */
interface CommandAnswer {
  readonly code?: string;
  readonly result?: RefusedResult;
  readonly problem: Problem;
}

/** `value` as an answer to a command: one of the three errors it rejects with, or a result its stream emitted; none when it kept the command from being sent. */
function answerOf(value: unknown): CommandAnswer | undefined {
  if (isUnsent(value)) return undefined;
  const told =
    isWowProblemError(value) ||
    isCommandRejectedError(value) ||
    isCommandFailedError(value)
      ? value
      : isReadableResult(value) && value.hop
        ? { result: value, code: value.error?.code, problem: undefined }
        : undefined;
  if (told === undefined) return undefined;
  const { code, result, problem } = told;
  return {
    code,
    result,
    problem: problem ?? { type: '', title: '', status: 0, code },
  };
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
 * ran out), which {@link mayHaveCommitted} tells: nothing failed there.
 *
 * @param error - What the command rejected with, or a result its stream emitted
 */
export function failedAfterCommand(error: unknown): boolean {
  const answer = answerOf(error);
  if (answer === undefined) return false;
  const { code } = answer;
  if (
    code === FrameworkErrorCodes.WAIT_TIMEOUT ||
    code === FrameworkErrorCodes.COMMAND_UNKNOWN
  )
    return false;
  const failed = failedOf(answer.result);
  return (
    code === FrameworkErrorCodes.SUBSCRIPTION_PARKED ||
    failed?.hop?.stage === Stage.HANDLED ||
    // One of no correlation id says nothing of a saga.
    (failed?.correlationId ?? failed?.commandId) !== failed?.commandId
  );
}

/**
 * Whether the attempt of a command that `error` answers may have been carried
 * out: its outcome is unknown (`wow.command.unknown`, a wait that ran out, a
 * 5xx without a code of the service's, such as a gateway's 502, or a failure
 * by a code, a status or a stage of a newer service's), or something after
 * the command failed or holds it back ({@link failedAfterCommand}). Keep its
 * request id then, and say that the outcome is unknown, until an answer to
 * the same request settles it ({@link settlesCommand}).
 *
 * `false` for an answer that says that this attempt committed nothing: a
 * refusal, a busy or closing node, a store out of reach, contended writers.
 * It says nothing of an attempt before it. `false` too for an error that is no
 * answer: one thrown before the command was sent, your own abort by then and
 * what the read of the Manifest was answered among them. A command you abort once it was sent rejects with
 * `wow.command.unknown`; the `AbortError` of a service route you abort is no
 * answer either, though the route may have run.
 *
 * @param error - What the command rejected with, or a result its stream emitted
 */
export function mayHaveCommitted(error: unknown): boolean {
  const answer = answerOf(error);
  if (answer === undefined) return false;
  const { code, result, problem } = answer;
  if (result) {
    if (
      code === FrameworkErrorCodes.COMMAND_UNKNOWN ||
      code === FrameworkErrorCodes.WAIT_TIMEOUT ||
      failedAfterCommand(error)
    )
      return true;
    return (
      failedOf(result) === undefined ||
      (result.hop?.stage !== Stage.ACCEPTED &&
        result.hop?.stage !== Stage.COMMITTED) ||
      (result.status === CommandResultStatus.FAILED && isLater(code))
    );
  }
  if (code === FrameworkErrorCodes.COMMAND_REQUEST_VOIDED) return false;
  if (problem.resultUnreadable === true) return true;
  if (
    code === FrameworkErrorCodes.COMMAND_UNKNOWN ||
    code === FrameworkErrorCodes.WAIT_TIMEOUT ||
    failedAfterCommand(error)
  )
    return true;
  return (
    problem.status >= 500 &&
    (serviceCodeOf(problem) === undefined || isLater(code))
  );
}

/**
 * Whether `error`, what a command sent again under its request id failed
 * with, tells what came of an earlier attempt under that id: the id is then
 * done with, and the same command sent on purpose takes a new one. Only an
 * answer from where the command was handled does, as the id is looked up
 * there: one with a result at `committed`, whatever its HTTP status, a 403
 * too, or a result that succeeded past `accepted`. One of these may hide a
 * commit: under an access policy, `wow.aggregate.not-found` to a caller whose
 * claims have changed since.
 *
 * Admission refuses a command before that: a result at `accepted` speaks of
 * this attempt alone, whatever its status and code, but for
 * `wow.command.request-voided`, which says that no attempt ever commits. So
 * does an answer without a result, as of a sign-in that ran out, a body that
 * does not parse, a route that threw, a gateway or a peer. Nor does one that
 * asks for the same request id ({@link WowProblemError.retry}), nor what
 * failed after the command, or held it back ({@link failedAfterCommand}), nor
 * a failure by a code, a status or a stage of a newer service's.
 *
 * Keep the id of a command whose outcome was unknown until this is `true`,
 * and say that the outcome is unknown until then: sent under a new id, a
 * command that did commit is carried out twice. Its counterpart
 * {@link mayHaveCommitted} says when an outcome is unknown.
 *
 * @param error - What the command rejected with, or a result its stream emitted
 */
export function settlesCommand(error: unknown): boolean {
  const answer = answerOf(error);
  if (answer === undefined) return false;
  const { code, result, problem } = answer;
  if (result?.status === CommandResultStatus.SUCCEEDED)
    return (
      result.hop?.stage !== undefined && result.hop.stage !== Stage.ACCEPTED
    );
  if (mayHaveCommitted(error)) return false;
  return (
    code === FrameworkErrorCodes.COMMAND_REQUEST_VOIDED ||
    (result?.hop?.stage === Stage.COMMITTED &&
      retryOf(problem) !== 'same-request')
  );
}
