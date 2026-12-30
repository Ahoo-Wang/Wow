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

import { useEffect, useRef } from "react";
import { CircleAlertIcon, RefreshCwIcon } from "lucide-react";
import {
  CommandRejectedError,
  CommandResultStatus,
  FrameworkErrorCodes,
  mayHaveCommitted,
  requestIdOf,
  WowProblemError,
  type CommandResult,
  type Violation,
} from "@ahoo-wang/wow-client";
import { Alert, AlertDescription, AlertTitle } from "@/components/ui/alert";
import { Button } from "@/components/ui/button";
import { Spinner } from "@/components/ui/spinner";

/** What went wrong, as the UI shows it. */
export interface ShownProblem {
  readonly title: string;
  readonly status?: number;
  readonly code?: string;
  readonly detail?: string;
  readonly violations: readonly Violation[];
}

/** The statuses of a service that did not answer, through the dev server's proxy or a gateway. */
const UNAVAILABLE = [502, 503, 504];

/**
 * What a command says that may have been carried out. One whose body is fixed
 * is sent again as the same request (`SameRequests`), whatever became of it.
 */
const OUTCOME_UNKNOWN =
  "Whether it was carried out is unknown. There is no need to check before sending it again: " +
  "trying again sends the same request, which is never carried out twice.";

/**
 * The same for a control that computes its body from the state read again (one
 * more, one less): once the lost command shows in that state, the same press
 * says something else and is another request, so the user checks first.
 */
const OUTCOME_UNKNOWN_CHECK_FIRST =
  "Whether it was carried out is unknown. Check the current state before pressing again: " +
  "if it did not change, pressing again sends the same request.";

/** The codes of an unknown outcome, which only a command is answered with. */
const UNKNOWN_CODES: readonly (string | undefined)[] = [
  FrameworkErrorCodes.COMMAND_UNKNOWN,
  FrameworkErrorCodes.WAIT_TIMEOUT,
];

/** Whether `error` is a command's, not a read's, and the command may have been carried out. */
function leavesOutcomeUnknown(error: unknown): boolean {
  const ofCommand =
    error instanceof CommandRejectedError ||
    (error instanceof WowProblemError &&
      (requestIdOf(error) !== undefined || UNKNOWN_CODES.includes(error.code)));
  return ofCommand && mayHaveCommitted(error);
}

/**
 * Reads an error as the problem it carries: an RFC 9457 problem
 * (`WowProblemError`, with its `code` and violations), a command's result
 * that was rejected after admission, or anything else. A gateway's answer for
 * a service that did not answer (502, 503 or 504 without a Wow code) says so,
 * naming `service` when the caller knows which one it asked. The error of a
 * command that may have been carried out says so too, whatever answered it;
 * with `checkFirst`, for a control that computes its command from the state
 * read again, it asks to check that state before pressing again.
 */
export function problemOf(
  error: unknown,
  service?: string,
  options?: { checkFirst?: boolean },
): ShownProblem {
  const problem = problemIn(error, service);
  if (!leavesOutcomeUnknown(error)) return problem;
  const unknown = options?.checkFirst ? OUTCOME_UNKNOWN_CHECK_FIRST : OUTCOME_UNKNOWN;
  return { ...problem, detail: [problem.detail, unknown].filter(Boolean).join(" ") };
}

/** The problem `error` carries. */
function problemIn(error: unknown, service?: string): ShownProblem {
  // A rejection shows as the problem it came in, else as its result.
  if (error instanceof CommandRejectedError) {
    return error.cause instanceof WowProblemError
      ? problemIn(error.cause)
      : problemOfResult(error.result as CommandResult);
  }
  if (
    error instanceof WowProblemError &&
    !error.code &&
    UNAVAILABLE.includes(error.status)
  ) {
    const target = service ?? "shop's";
    return {
      title: "Service unavailable",
      status: error.status,
      detail:
        `The ${target} service did not answer (${error.status} ${error.problem.title}).` +
        (leavesOutcomeUnknown(error) ? "" : " Try again in a moment."),
      violations: [],
    };
  }
  if (error instanceof WowProblemError) {
    return {
      title: error.problem.title,
      status: error.status,
      code: error.code,
      detail: error.problem.detail ?? error.result?.error?.message,
      violations: error.violations,
    };
  }
  if (isRejectedResult(error)) return problemOfResult(error);
  return {
    title: "Request failed",
    detail: error instanceof Error ? error.message : String(error),
    violations: [],
  };
}

/** A command result that did not succeed, as a problem. */
export function problemOfResult(result: CommandResult): ShownProblem {
  return {
    title: titleOf(result.status),
    code: result.error?.code,
    detail: result.error?.message,
    violations: result.error?.violations ?? [],
  };
}

/**
 * A result's status as a title. A status this client does not know (a server
 * that spells it otherwise, or a newer one) is shown as itself: the client
 * cannot read it as success, but nor does it know the command failed.
 */
function titleOf(status: CommandResult["status"]): string {
  switch (status) {
    case CommandResultStatus.SUCCEEDED:
      return "Succeeded";
    case CommandResultStatus.REJECTED:
      return "Rejected";
    case CommandResultStatus.FAILED:
      return "Failed";
    default:
      return `Unknown status "${status}"`;
  }
}

function isRejectedResult(value: unknown): value is CommandResult {
  return (
    typeof value === "object" &&
    value !== null &&
    "status" in value &&
    "ref" in value &&
    (value as CommandResult).status !== CommandResultStatus.SUCCEEDED
  );
}

/**
 * Shows an error: the service or read that failed, its title and status, its
 * code, its detail and each violation, and a button that tries again when
 * there is `onRetry`. While `retrying` is true, the alert and its button stay
 * mounted and marked `aria-disabled` so keyboard focus remains in place. It
 * scrolls itself into view when it appears, so an error answered to a control
 * far down the page is seen where it is shown.
 */
export function ProblemAlert({
  error,
  service,
  subject,
  checkFirst,
  retrying,
  onRetry,
}: {
  error: unknown;
  /** The service that was asked; named on every failure so distinct reads stay distinguishable. */
  service?: string;
  /** What was being read or acted on when narrower than `service` (for example, an order id or a read name). */
  subject?: string;
  /** True when the control that failed computes its command from the state read again (`problemOf`). */
  checkFirst?: boolean;
  /** True while a retry of this failure is in flight: keeps focus on Try again. */
  retrying?: boolean;
  onRetry?: () => void;
}) {
  const problem = problemOf(error, service, { checkFirst });
  const context =
    subject ??
    (service ? `${service[0].toUpperCase()}${service.slice(1)} service` : undefined);
  const shown = useRef<HTMLDivElement>(null);
  useEffect(() => {
    shown.current?.scrollIntoView?.({ block: "nearest" });
  }, [error]);
  return (
    <Alert variant="destructive" role="alert" ref={shown}>
      <CircleAlertIcon />
      <AlertTitle className="flex flex-wrap items-baseline gap-x-1.5">
        {context && (
          <>
            <span className="text-xs font-semibold uppercase tracking-wide">
              {context}:
            </span>{" "}
          </>
        )}
        <span>
          {problem.title}
          {problem.status ? ` (${problem.status})` : ""}
        </span>
      </AlertTitle>
      <AlertDescription>
        {problem.code && (
          <code data-testid="problem-code">{problem.code}</code>
        )}
        {problem.detail && <p>{problem.detail}</p>}
        {problem.violations.length > 0 && (
          <ul>
            {problem.violations.map((violation) => (
              <li key={`${violation.path}:${violation.code}`}>
                <code>{violation.path}</code>: {violation.message}
              </li>
            ))}
          </ul>
        )}
        {onRetry && (
          <Button
            variant="outline"
            size="sm"
            className="mt-2"
            aria-disabled={retrying === true}
            onClick={() => {
              if (!retrying) onRetry();
            }}
          >
            {retrying ? (
              <Spinner data-icon="inline-start" />
            ) : (
              <RefreshCwIcon data-icon="inline-start" />
            )}
            Try again
          </Button>
        )}
      </AlertDescription>
    </Alert>
  );
}
