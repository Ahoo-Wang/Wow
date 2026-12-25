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

import { Fetcher, FetchTimeoutError } from "@ahoo-wang/fetcher";
import {
  CommandFailedError,
  CommandRejectedError,
  CommandResultStatus,
  FrameworkErrorCodes,
  Stage,
  WowProblemError,
  WowRequestError,
} from "@ahoo-wang/wow-client";
import { commandResultOf } from "@ahoo-wang/wow-client/testing";
import {
  isUnknownOutcome,
  problemText,
  unknownOutcome,
} from "@ahoo-wang/wow-console-kit";
import { afterEach, describe, expect, it, vi } from "vitest";
import { OpsClient } from "@/generated/index.ts";

const TARGET = {
  type: { context: "ops", name: "parked" },
  tenantId: "(platform)",
  id: "p-1",
};

describe("isUnknownOutcome", () => {
  it("is true for answers that may have committed", () => {
    expect(
      isUnknownOutcome(
        new WowProblemError({
          type: "urn:wow:error:wow.command.unknown",
          title: "Command outcome unknown",
          status: 503,
          code: FrameworkErrorCodes.COMMAND_UNKNOWN,
        }),
      ),
    ).toBe(true);
    expect(
      isUnknownOutcome(
        new WowProblemError({
          type: "urn:wow:error:wow.wait.timeout",
          title: "Gateway Timeout",
          status: 504,
          code: FrameworkErrorCodes.WAIT_TIMEOUT,
        }),
      ),
    ).toBe(true);
    expect(
      isUnknownOutcome(
        new WowProblemError({
          type: "about:blank",
          title: "Bad Gateway",
          status: 502,
        }),
      ),
    ).toBe(true);
    expect(
      isUnknownOutcome(
        new CommandFailedError(
          commandResultOf(TARGET, {
            status: CommandResultStatus.FAILED,
            hop: { stage: Stage.HANDLED, context: "ops" },
            error: { code: "ops.later", message: "Handler failed." },
          }),
        ),
      ),
    ).toBe(true);
  });

  it("is false for answers that carried nothing out, including busy 429 and closing 503", () => {
    for (const problem of [
      {
        type: "urn:wow:error:wow.command.busy",
        title: "Too Many Requests",
        status: 429,
        code: "wow.command.busy",
        retry: "same-request" as const,
      },
      {
        type: "urn:wow:error:wow.node.closing",
        title: "Service Unavailable",
        status: 503,
        code: "wow.node.closing",
        retry: "same-request" as const,
      },
      {
        type: "urn:wow:error:wow.storage.unavailable",
        title: "Service Unavailable",
        status: 503,
        code: "wow.storage.unavailable",
        retry: "same-request" as const,
      },
      {
        type: "urn:wow:error:wow.command.contended",
        title: "Conflict",
        status: 409,
        code: "wow.command.contended",
        retry: "same-request" as const,
      },
      {
        type: "about:blank",
        title: "Too Many Requests",
        status: 429,
      },
      {
        type: "urn:wow:error:wow.auth.forbidden",
        title: "Forbidden",
        status: 403,
        code: "wow.auth.forbidden",
      },
    ]) {
      expect(isUnknownOutcome(new WowProblemError(problem))).toBe(false);
    }

    expect(
      isUnknownOutcome(
        new CommandRejectedError(
          commandResultOf(TARGET, {
            status: CommandResultStatus.REJECTED,
            hop: { stage: Stage.COMMITTED, context: "ops" },
            error: { code: "ops.parked.resolved", message: "Resolved." },
          }),
        ),
      ),
    ).toBe(false);
  });

  describe("sent non-answer errors carrying a request id", () => {
    afterEach(() => vi.unstubAllGlobals());

    async function sendFailure(
      respond: (input: RequestInfo | URL, init?: RequestInit) => Promise<Response>,
    ): Promise<unknown> {
      vi.stubGlobal("fetch", vi.fn(respond));
      const client = new OpsClient({
        fetcher: new Fetcher({ baseURL: "http://ops.test" }),
      });
      return client.parked.commands
        .retry("p-1", {})
        .catch((error: unknown) => error);
    }

    it("is true for dropped connection, timeout, and abort, and false before send", async () => {
      const dropped = await sendFailure(async () => {
        throw new TypeError("Failed to fetch");
      });
      expect(isUnknownOutcome(dropped)).toBe(true);

      const timedOut = await sendFailure(async (input, init) => {
        const request = new Request(input, init);
        throw new FetchTimeoutError({ url: request.url, timeout: 30_000 });
      });
      expect(isUnknownOutcome(timedOut)).toBe(true);

      const aborted = await sendFailure(async () => {
        throw new DOMException("Aborted", "AbortError");
      });
      expect(isUnknownOutcome(aborted)).toBe(true);

      const client = new OpsClient({
        fetcher: new Fetcher({ baseURL: "http://ops.test" }),
      });
      const preSend = await client.parked.commands
        .retry("p-1", {}, { requestId: "bad\nid" })
        .catch((error: unknown) => error);
      expect(preSend).toBeInstanceOf(WowRequestError);
      expect(isUnknownOutcome(preSend)).toBe(false);

      expect(isUnknownOutcome(new Error("local bug"))).toBe(false);
      expect(isUnknownOutcome("plain string")).toBe(false);
    });
  });
});

describe("unknownOutcome", () => {
  it("wraps cause in a wow.command.unknown problem with the given detail", () => {
    const cause = new SyntaxError("Unexpected token <");
    const wrapped = unknownOutcome("Unreadable answer.", cause);
    expect(wrapped).toBeInstanceOf(WowProblemError);
    expect(wrapped.code).toBe(FrameworkErrorCodes.COMMAND_UNKNOWN);
    expect(wrapped.status).toBe(503);
    expect(wrapped.problem.detail).toBe("Unreadable answer.");
    expect(wrapped.cause).toBe(cause);
    expect(isUnknownOutcome(wrapped)).toBe(true);
  });
});

describe("problemText", () => {
  it("formats detail, violations, and code", () => {
    const error = new WowProblemError({
      type: "urn:wow:error:ops.parked.invalid",
      title: "Unprocessable",
      status: 422,
      detail: "Not a duration.",
      code: "ops.parked.invalid",
      violations: [
        { path: "initialBackoff", code: "INVALID", message: "PT3M or 3m." },
      ],
    });
    expect(problemText(error)).toBe(
      "Not a duration. PT3M or 3m. (ops.parked.invalid)",
    );
  });

  it("falls back to title or HTTP status when title is empty (HTTP/2 gateway)", () => {
    expect(
      problemText(
        new WowProblemError({
          type: "about:blank",
          title: "Bad Gateway",
          status: 502,
        }),
      ),
    ).toBe("Bad Gateway");
    expect(
      problemText(
        new WowProblemError({
          type: "about:blank",
          title: "",
          status: 502,
        }),
      ),
    ).toBe("HTTP 502");
    expect(
      problemText(
        new WowProblemError({
          type: "about:blank",
          title: "",
          status: 404,
        }),
      ),
    ).toBe("HTTP 404");
  });

  it("reads CommandRejectedError as its underlying problem or result error", () => {
    const result = {
      ...commandResultOf(TARGET, { status: CommandResultStatus.REJECTED }),
      error: { code: "c.a.refused", message: "Refused." },
    };
    const problem = new WowProblemError({
      type: "urn:wow:error:c.a.refused",
      title: "Refused",
      status: 409,
      detail: "Not now.",
      code: "c.a.refused",
    });
    expect(
      problemText(
        new CommandRejectedError(result, {
          problem: problem.problem,
          cause: problem,
        }),
      ),
    ).toBe("Not now. (c.a.refused)");
    expect(problemText(new CommandRejectedError(result))).toBe(
      "Refused. (c.a.refused)",
    );
  });

  it("falls back to Error.message or String(error)", () => {
    expect(problemText(new TypeError("Failed to fetch"))).toBe(
      "Failed to fetch",
    );
    expect(problemText("refused")).toBe("refused");
  });
});
