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

import { Fetcher } from "@ahoo-wang/fetcher";
import {
  CommandRejectedError,
  CommandResultStatus,
  WowHeaders,
  WowProblemError,
} from "@ahoo-wang/wow-client";
import { commandResultOf } from "@ahoo-wang/wow-client/testing";
import { afterEach, describe, expect, it, vi } from "vitest";
import { parkedCommands, problemText, refusedInput } from "./parkedCommands.ts";

const ID = "payment-service:Saga.onEvent:eshop-payment.payment:(0):p-1";

interface Sent {
  url: string;
  method: string;
  headers: Headers;
  body: unknown;
}

/** The service as `fetch` answers it, and what was sent to it. */
function service(answer: () => Response): Sent[] {
  const sent: Sent[] = [];
  vi.stubGlobal(
    "fetch",
    vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
      const request = new Request(input, init);
      sent.push({
        url: new URL(request.url).pathname,
        method: request.method,
        headers: request.headers,
        body: await request.json().catch(() => undefined),
      });
      return answer();
    }),
  );
  return sent;
}

const OK = () =>
  new Response(
    JSON.stringify(
      commandResultOf({
        type: { context: "ops", name: "parked" },
        tenantId: "(0)",
        id: ID,
      }),
    ),
    { status: 200, headers: { "Content-Type": "application/json" } },
  );

function commands() {
  return parkedCommands(new Fetcher({ baseURL: "http://ops.test" }));
}

afterEach(() => vi.unstubAllGlobals());

describe("the operator's commands", () => {
  it("retry and skip the entry with a reason, waiting for its snapshot", async () => {
    const sent = service(OK);
    await commands().retry(ID, "  The gateway is back. ");
    await commands().skip(ID, "   ", "1760000000000");
    expect(
      sent.map(({ url, method }) => [method, decodeURIComponent(url)]),
    ).toEqual([
      ["POST", `/ops/parked/${ID}/retry`],
      ["POST", `/ops/parked/${ID}/skip`],
    ]);
    expect(sent[0].body).toEqual({ reason: "The gateway is back." });
    // A skip always names its parking, the long written as a JSON number.
    expect(sent[1].body).toEqual({ failedAt: 1760000000000 });
    expect(sent[0].headers.get(WowHeaders.WAIT)).toContain("snapshot");
  });

  it("name the parking the operator saw", async () => {
    const sent = service(OK);
    await commands().retry(ID, undefined, "1760000000000");
    await commands().skip(ID, "done", "1760000000000");
    // The client writes the long as a JSON number.
    expect(sent[0].body).toEqual({ failedAt: 1760000000000 });
    expect(sent[1].body).toEqual({ reason: "done", failedAt: 1760000000000 });
  });

  it("name the parking a mark and a retry spec act on", async () => {
    const sent = service(OK);
    await commands().markRecoverable(ID, "unrecoverable", "1760000000000");
    await commands().applyRetrySpec(ID, { maxRetries: 5 }, "1760000000000");
    expect(sent[0].body).toEqual({
      recoverable: "unrecoverable",
      failedAt: 1760000000000,
    });
    expect(sent[1].body).toEqual({ maxRetries: 5, failedAt: 1760000000000 });
  });

  it("mark the entry recoverable and apply a retry spec", async () => {
    const sent = service(OK);
    await commands().markRecoverable(ID, "unrecoverable");
    await commands().applyRetrySpec(ID, {
      maxRetries: 5,
      initialBackoff: "1m",
    });
    expect(sent.map(({ url }) => url.split("/").pop())).toEqual([
      "mark-recoverable",
      "apply-retry-spec",
    ]);
    expect(sent[0].body).toEqual({ recoverable: "unrecoverable" });
    expect(sent[1].body).toEqual({ maxRetries: 5, initialBackoff: "1m" });
  });

  it("reject with the service's problem", async () => {
    service(
      () =>
        new Response(
          JSON.stringify({
            type: "urn:wow:error:ops.parked.resolved",
            title: "Conflict",
            status: 409,
            detail: "Saga.onEvent no longer parks p-1.",
            code: "ops.parked.resolved",
          }),
          {
            status: 409,
            headers: { "Content-Type": "application/problem+json" },
          },
        ),
    );
    const error = await commands()
      .skip(ID, undefined, "1760000000000")
      .catch((thrown: unknown) => thrown);
    expect(error).toBeInstanceOf(WowProblemError);
    expect(problemText(error)).toBe(
      "Saga.onEvent no longer parks p-1. (ops.parked.resolved)",
    );
  });
});

describe("a problem's words", () => {
  it("are its detail, its violations and its code", () => {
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

  it("are the title, or the status, without a detail or a code", () => {
    expect(
      problemText(
        new WowProblemError({
          type: "about:blank",
          title: "Bad Gateway",
          status: 502,
        }),
      ),
    ).toBe("Bad Gateway");
  });

  it("are an error's message otherwise", () => {
    expect(problemText(new TypeError("Failed to fetch"))).toBe(
      "Failed to fetch",
    );
    expect(problemText("refused")).toBe("refused");
  });

  it("words a rejection as the problem it came in, else as its result", () => {
    const result = {
      ...commandResultOf(
        { type: { context: "c", name: "a" }, tenantId: "t", id: "1" },
        { status: CommandResultStatus.REJECTED },
      ),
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
});

describe("a refusal of what the form sent", () => {
  /** The service's answer to a retry spec its constraints refuse (UI-13). */
  const invalid = new WowProblemError({
    type: "urn:wow:error:wow.command.invalid",
    title: "Invalid command",
    status: 400,
    code: "wow.command.invalid",
    violations: [
      {
        path: "initialBackoff",
        code: "RetryDuration",
        message: "must be a duration such as PT3M, 3m or 1h 30m, not negative",
      },
      { path: "maxRetries", code: "PositiveOrZero", message: "Not below 0." },
      { path: "maxRetries", code: "Max", message: "Ignored: one per field." },
    ],
  });

  it("is each violation under the member its path names", () => {
    expect(refusedInput(invalid)).toEqual({
      initialBackoff:
        "must be a duration such as PT3M, 3m or 1h 30m, not negative",
      maxRetries: "Not below 0.",
    });
  });

  it("is a body the framework cannot read as the command, naming no field", () => {
    const malformed = new WowProblemError({
      type: "urn:wow:error:wow.command.malformed",
      title: "Malformed command",
      status: 400,
      detail: "The body is not a ops.parked.ApplyRetrySpec.",
      code: "wow.command.malformed",
    });
    expect(refusedInput(malformed)).toEqual({});
  });

  it("reads a rejection as the problem it came in, else as its result", () => {
    const result = {
      ...commandResultOf(
        { type: { context: "ops", name: "parked" }, tenantId: "(platform)", id: ID },
        { status: CommandResultStatus.REJECTED },
      ),
      error: {
        code: "wow.command.invalid",
        message: "Invalid command",
        violations: [
          {
            path: "claimTtl",
            code: "RetryDuration",
            message: "Not a duration.",
          },
        ],
      },
    };
    expect(refusedInput(new CommandRejectedError(result))).toEqual({
      claimTtl: "Not a duration.",
    });
    expect(
      refusedInput(
        new CommandRejectedError(result, {
          problem: invalid.problem,
          cause: invalid,
        }),
      ),
    ).toEqual(refusedInput(invalid));
  });

  it("is nothing else: the entry's refusals and the request's", () => {
    for (const code of [
      "ops.parked.invalid",
      "ops.parked.resolved",
      "ops.parked.stale",
      "wow.auth.forbidden",
      "wow.request.malformed",
    ])
      expect(
        refusedInput(
          new WowProblemError({
            type: `urn:wow:error:${code}`,
            title: "Refused",
            status: 409,
            code,
          }),
        ),
      ).toBeNull();
    expect(refusedInput(new Error("offline"))).toBeNull();
  });
});
