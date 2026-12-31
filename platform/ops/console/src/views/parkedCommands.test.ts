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
  WowRequestError,
} from "@ahoo-wang/wow-client";
import { commandResultOf } from "@ahoo-wang/wow-client/testing";
import { isUnknownOutcome, problemText } from "@ahoo-wang/wow-console-kit";
import { accessToken } from "@ahoo-wang/wow-console-kit/testing";
import { afterEach, describe, expect, it, vi } from "vitest";
import type { OpsCaller } from "@/services/caller.ts";
import {
  CallerChangedError,
  EarlierPressTakenError,
  parkedCommands,
  refusedInput,
} from "./parkedCommands.ts";
import { parkedActions } from "./parkedActions.ts";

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

function commands(caller?: () => OpsCaller | null) {
  return parkedCommands(new Fetcher({ baseURL: "http://ops.test" }), caller);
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

describe("a command whose outcome is unknown (#9964)", () => {
  /** An answer whose body is lost after its head: the outcome is unknown. */
  const LOST = () =>
    new Response("{", {
      status: 200,
      headers: { "Content-Type": "application/json" },
    });

  it("is sent again under its request id by the next press on the same parking", async () => {
    const answers = [LOST, OK, OK];
    const sent = service(() => answers.shift()!());
    const parked = commands();
    const error = await parked
      .retry(ID, undefined, "1760000000000")
      .catch((thrown: unknown) => thrown);
    expect(isUnknownOutcome(error)).toBe(true);
    await parked.retry(ID, undefined, "1760000000000");
    // Answered: the next retry is another request.
    await parked.retry(ID, undefined, "1760000000000");
    const ids = sent.map(({ headers }) => headers.get(WowHeaders.REQUEST_ID));
    expect(ids[1]).toBe(ids[0]);
    expect(ids[2]).not.toBe(ids[0]);
  });

  it("is not the request of another action, entry or parking", async () => {
    const answers = [LOST, OK, OK, OK];
    const sent = service(() => answers.shift()!());
    const parked = commands();
    await parked.skip(ID, undefined, "1760000000000").catch(() => {});
    await parked.retry(ID, undefined, "1760000000000");
    await parked.skip(ID, undefined, "1760000000001");
    await parked.skip(`${ID}-2`, undefined, "1760000000000");
    const ids = sent.map(({ headers }) => headers.get(WowHeaders.REQUEST_ID));
    expect(new Set(ids).size).toBe(4);
  });

  it("is a wait that timed out too: the command may have committed", async () => {
    const TIMED_OUT = () =>
      new Response(
        JSON.stringify({
          type: "urn:wow:error:wow.wait.timeout",
          title: "Wait timed out",
          status: 504,
          code: "wow.wait.timeout",
        }),
        {
          status: 504,
          headers: { "Content-Type": "application/problem+json" },
        },
      );
    const answers = [TIMED_OUT, OK];
    const sent = service(() => answers.shift()!());
    const parked = commands();
    const error = await parked
      .skip(ID, undefined, "1760000000000")
      .catch((thrown: unknown) => thrown);
    expect(isUnknownOutcome(error)).toBe(true);
    await parked.skip(ID, undefined, "1760000000000");
    const ids = sent.map(({ headers }) => headers.get(WowHeaders.REQUEST_ID));
    expect(ids[1]).toBe(ids[0]);
  });

  it("is not the request of another choice: the service matches an id by command, not body", async () => {
    const answers = [LOST, OK];
    const sent = service(() => answers.shift()!());
    const parked = commands();
    await parked
      .markRecoverable(ID, "unrecoverable", "1760000000000")
      .catch(() => {});
    await parked.markRecoverable(ID, "recoverable", "1760000000000");
    const ids = sent.map(({ headers }) => headers.get(WowHeaders.REQUEST_ID));
    expect(ids[1]).not.toBe(ids[0]);
  });

  /** What answers in the service's place, or before it decides: `status` with `members`. */
  const ANSWERED = (status: number, members: object) => () =>
    new Response(JSON.stringify(members), {
      status,
      headers: { "Content-Type": "application/json" },
    });

  /** The service's refusal of the command, answered `status` with `code`, at `stage`. */
  const REFUSED = (status: number, code: string, stage: "accepted" | "committed") =>
    ANSWERED(status, {
      type: `urn:wow:error:${code}`,
      title: "Refused",
      status,
      detail: "No.",
      code,
      retry: "none",
      result: commandResultOf(
        { type: { context: "ops", name: "parked" }, tenantId: "(0)", id: ID },
        {
          status: CommandResultStatus.REJECTED,
          hop: { stage, context: "ops" },
          error: { code, message: "No." },
        },
      ),
    });

  it("is let go once the entry answers, a refusal included", async () => {
    const answers = [LOST, REFUSED(409, "ops.parked.resolved", "committed"), OK];
    const sent = service(() => answers.shift()!());
    const parked = commands();
    await parked.retry(ID, undefined, "1").catch(() => {});
    const refused = await parked
      .retry(ID, undefined, "1")
      .catch((thrown: unknown) => thrown);
    expect(problemText(refused)).toBe("No. (ops.parked.resolved)");
    await parked.retry(ID, undefined, "1");
    const ids = sent.map(({ headers }) => headers.get(WowHeaders.REQUEST_ID));
    expect(ids[1]).toBe(ids[0]);
    expect(ids[2]).not.toBe(ids[0]);
  });

  it.each([
    ["a gateway's 400", ANSWERED(400, { code: "Request.Invalid" })],
    ["a gateway's 404 with a status", ANSWERED(404, { status: 404, code: "NOT_FOUND" })],
    ["a sign-in that ran out", ANSWERED(401, { code: "wow.auth.unauthenticated" })],
    ["a rate limit", ANSWERED(429, { code: "wow.request.rate-limited" })],
    ["a 403 at admission", REFUSED(403, "wow.auth.forbidden", "accepted")],
    ["a refusal at admission", REFUSED(400, "wow.command.invalid", "accepted")],
  ])("keeps its request id over %s (#10541, #10749)", async (_what, answer) => {
    const answers = [LOST, answer, OK, OK];
    const sent = service(() => answers.shift()!());
    const parked = commands();
    await parked.skip(ID, undefined, "1").catch(() => {});
    await parked.skip(ID, undefined, "1").catch(() => {});
    await parked.skip(ID, undefined, "1");
    await parked.skip(ID, undefined, "1");
    const ids = sent.map(({ headers }) => headers.get(WowHeaders.REQUEST_ID));
    expect(new Set(ids.slice(0, 3)).size).toBe(1);
    expect(ids[3]).not.toBe(ids[0]);
  });

  /** The entry's snapshot subscription is parked: the command is held back (`committed`), or done (`handled`). */
  const PARKED = (stage: "committed" | "handled") =>
    ANSWERED(500, {
      type: "urn:wow:error:wow.subscription.parked",
      status: 500,
      code: "wow.subscription.parked",
      retry: "none",
      result: commandResultOf(
        { type: { context: "ops", name: "parked" }, tenantId: "(0)", id: ID },
        {
          status: CommandResultStatus.FAILED,
          hop: { stage, context: "ops" },
          error: { code: "wow.subscription.parked", message: "Parked." },
        },
      ),
    });

  it.each([
    ["a lost one", [LOST, PARKED("committed")]],
    ["a lost one", [LOST, PARKED("handled")]],
    ["none", [PARKED("committed"), PARKED("handled")]],
  ])(
    "keeps its request id where a parked subscription holds the command back or follows it, after %s",
    async (_before, before) => {
      const answers = [...before, OK, OK];
      const sent = service(() => answers.shift()!());
      const parked = commands();
      await parked.retry(ID, undefined, "1").catch(() => {});
      await parked.retry(ID, undefined, "1").catch(() => {});
      await parked.retry(ID, undefined, "1");
      await parked.retry(ID, undefined, "1");
      const ids = sent.map(({ headers }) => headers.get(WowHeaders.REQUEST_ID));
      expect(new Set(ids.slice(0, 3)).size).toBe(1);
      expect(ids[3]).not.toBe(ids[0]);
    },
  );

  it("is none where no earlier answer was lost: a refusal opens no id", async () => {
    const answers = [ANSWERED(400, { code: "Request.Invalid" }), OK];
    const sent = service(() => answers.shift()!());
    const parked = commands();
    await parked.skip(ID, undefined, "1").catch(() => {});
    await parked.skip(ID, undefined, "1");
    const ids = sent.map(({ headers }) => headers.get(WowHeaders.REQUEST_ID));
    expect(ids[1]).not.toBe(ids[0]);
  });

  /** The error the entry's Retry ends with. */
  const pressed = (parked = commands()) => {
    const retry = parkedActions(parked, () => true).find(({ id }) => id === "retry")!;
    return Promise.resolve(
      retry.run(
        { key: ID, data: { state: { status: "exhausted", failedAt: "1" } } },
        {},
        { signal: new AbortController().signal },
      ),
    ).catch((thrown: unknown) => thrown);
  };

  it("is said as unknown, not as a failure of the action", async () => {
    service(LOST);
    const error = await pressed();
    expect(error).toBeInstanceOf(WowProblemError);
    expect((error as WowProblemError).code).toBe("wow.command.unknown");
  });

  it.each([
    ["a gateway", ANSWERED(400, { code: "Request.Invalid" }), "HTTP 400 (Request.Invalid)"],
    ["the door", ANSWERED(401, { code: "wow.auth.unauthenticated" }), "wow.auth.unauthenticated"],
    ["admission", REFUSED(400, "wow.command.invalid", "accepted"), "No. (wow.command.invalid)"],
  ])("is still said as unknown when %s answers the next press (#10749)", async (_who, answer, words) => {
    const answers = [LOST, answer, answer];
    service(() => answers.shift()!());
    const parked = commands();
    await pressed(parked);
    for (const error of [await pressed(parked), await pressed(parked)]) {
      expect((error as WowProblemError).code).toBe("wow.command.unknown");
      expect(problemText(error)).toContain(words);
    }
  });

  it.each([
    ["a busy node", { code: "wow.command.busy", retry: "same-request" }],
    ["a gateway's rate limit", { code: "RATE_LIMITED" }],
  ])("is a failure after a press that %s did not take, which keeps its request id", async (_what, busy) => {
    const answers = [ANSWERED(429, busy), REFUSED(400, "wow.command.invalid", "accepted"), LOST, OK];
    const sent = service(() => answers.shift()!());
    const parked = commands();
    await pressed(parked);
    const refused = await pressed(parked);
    // Nothing took the first press, so nothing is unknown: the refusal is told as it is.
    expect(refused).not.toBeInstanceOf(WowProblemError);
    expect((refused as Error).message).toBe("No. (wow.command.invalid)");
    expect((await pressed(parked)) as WowProblemError).toMatchObject({ code: "wow.command.unknown" });
    await pressed(parked);
    expect(new Set(sent.map(({ headers }) => headers.get(WowHeaders.REQUEST_ID))).size).toBe(1);
  });

  it.each([
    ["that nothing took", ANSWERED(429, {})],
    [
      "that lost to other writers",
      ANSWERED(409, { code: "wow.command.contended", retry: "same-request" }),
    ],
    [
      "that met no store",
      ANSWERED(503, { code: "wow.storage.unavailable", retry: "same-request" }),
    ],
  ])("is still said as unknown by a press %s, and by the next", async (_what, answer) => {
    const answers = [LOST, answer, REFUSED(400, "wow.command.invalid", "accepted")];
    const sent = service(() => answers.shift()!());
    const parked = commands();
    await pressed(parked);
    for (const error of [await pressed(parked), await pressed(parked)])
      expect((error as WowProblemError).code).toBe("wow.command.unknown");
    expect(new Set(sent.map(({ headers }) => headers.get(WowHeaders.REQUEST_ID))).size).toBe(1);
  });

  it.each([
    ["a closing node", ANSWERED(503, { code: "wow.node.closing", retry: "same-request" })],
    ["a store out of reach", ANSWERED(503, { code: "wow.storage.unavailable", retry: "same-request" })],
    ["a busy node", ANSWERED(429, { code: "wow.command.busy", retry: "same-request" })],
  ])("is not opened by %s, which carried nothing out: the next refusal is one", async (_what, answer) => {
    const answers = [answer, REFUSED(403, "wow.auth.forbidden", "accepted")];
    const sent = service(() => answers.shift()!());
    const parked = commands();
    await pressed(parked);
    expect(((await pressed(parked)) as Error).message).toBe("No. (wow.auth.forbidden)");
    expect(new Set(sent.map(({ headers }) => headers.get(WowHeaders.REQUEST_ID))).size).toBe(1);
  });

  it("is said in the words of a press that may have been carried out itself", async () => {
    const answers = [LOST, ANSWERED(504, { code: "wow.wait.timeout", retry: "same-request" })];
    service(() => answers.shift()!());
    const parked = commands();
    await pressed(parked);
    expect(((await pressed(parked)) as WowProblemError).code).toBe("wow.wait.timeout");
  });

  it("is that of a route that threw, whatever its retry says", async () => {
    const answers = [ANSWERED(500, { type: "about:blank", retry: "none" }), OK];
    const sent = service(() => answers.shift()!());
    const parked = commands();
    expect(isUnknownOutcome(await pressed(parked))).toBe(true);
    await pressed(parked);
    expect(new Set(sent.map(({ headers }) => headers.get(WowHeaders.REQUEST_ID))).size).toBe(1);
  });

  it("is a failure where no earlier press was left open", async () => {
    service(REFUSED(403, "wow.auth.forbidden", "accepted"));
    const error = await pressed();
    expect(error).not.toBeInstanceOf(WowProblemError);
    expect((error as Error).message).toBe("No. (wow.auth.forbidden)");
  });

  it("keeps its request id and stays unknown after a dropped connection (#10658)", async () => {
    const sentIds: (string | null)[] = [];
    let attempt = 0;
    vi.stubGlobal(
      "fetch",
      vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
        const request = new Request(input, init);
        sentIds.push(request.headers.get(WowHeaders.REQUEST_ID));
        attempt += 1;
        if (attempt === 1) throw new TypeError("Failed to fetch");
        if (attempt === 2) return REFUSED(403, "wow.auth.forbidden", "accepted")();
        return OK();
      }),
    );
    const parked = commands();
    const first = await pressed(parked);
    expect(isUnknownOutcome(first)).toBe(true);
    const second = await pressed(parked);
    expect((second as WowProblemError).code).toBe("wow.command.unknown");
    await parked.retry(ID, undefined, "1");
    expect(new Set(sentIds).size).toBe(1);
  });

  it("keeps request ids per caller across user and tenant changes, while the same caller reuses its id", async () => {
    const answers = [LOST, OK, OK, OK];
    const sent = service(() => answers.shift()!());
    let current: OpsCaller | null = {
      tenant: "t1",
      user: "alice",
      roles: ["ops.operator"],
    };
    const parked = commands(() => current);

    // Alice's press loses its answer and keeps its request id.
    await parked.retry(ID, undefined, "1").catch(() => {});

    // Different user in the same tenant gets a fresh request id.
    current = { tenant: "t1", user: "bob", roles: ["ops.operator"] };
    await parked.retry(ID, undefined, "1");

    // Same user in a different tenant gets a fresh request id.
    current = { tenant: "t2", user: "alice", roles: ["ops.operator"] };
    await parked.retry(ID, undefined, "1");

    // Original caller returns (even with updated roles) and reuses its kept id.
    current = { tenant: "t1", user: "alice", roles: ["ops.operator", "viewer"] };
    await parked.retry(ID, undefined, "1");

    const ids = sent.map(({ headers }) => headers.get(WowHeaders.REQUEST_ID));
    expect(ids[1]).not.toBe(ids[0]);
    expect(ids[2]).not.toBe(ids[0]);
    expect(ids[2]).not.toBe(ids[1]);
    expect(ids[3]).toBe(ids[0]);
  });

  it("keeps the id of an answer lost after its caller signed out under that caller alone", async () => {
    let current: OpsCaller | null = {
      tenant: "a/b",
      user: "c",
      roles: ["ops.operator"],
    };
    const sentIds: (string | null)[] = [];
    let attempt = 0;
    vi.stubGlobal(
      "fetch",
      vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
        const request = new Request(input, init);
        sentIds.push(request.headers.get(WowHeaders.REQUEST_ID));
        attempt += 1;
        if (attempt === 1) {
          // Caller signs out while request is in flight before answer is lost.
          current = null;
          return LOST();
        }
        return OK();
      }),
    );

    const parked = commands(() => current);

    await parked.skip(ID, undefined, "1").catch(() => {});

    // Caller with slash-shifted tenant/user must not collide.
    current = { tenant: "a", user: "b/c", roles: ["ops.operator"] };
    await parked.skip(ID, undefined, "1");

    // Signed-out press must not reuse any caller's kept id.
    current = null;
    await parked.skip(ID, undefined, "1");

    // Original caller signs back in and still reuses the id kept from the in-flight loss.
    current = { tenant: "a/b", user: "c", roles: ["ops.operator"] };
    await parked.skip(ID, undefined, "1");

    expect(sentIds[1]).not.toBe(sentIds[0]);
    expect(sentIds[2]).not.toBe(sentIds[0]);
    expect(sentIds[3]).toBe(sentIds[0]);
  });

  it("tells the earlier press was taken to the caller who pressed it, and to nobody else", async () => {
    const DUPLICATE = async () =>
      new Response(
        JSON.stringify({ ...(await OK().json()), duplicate: true }),
        { status: 200, headers: { "Content-Type": "application/json" } },
      );
    const answers = [LOST, DUPLICATE, DUPLICATE];
    vi.stubGlobal("fetch", vi.fn(async () => answers.shift()!()));
    let current: OpsCaller = { tenant: "t1", user: "alice", roles: [] };
    const parked = commands(() => current);
    await parked.retry(ID, undefined, "1").catch(() => {});
    current = { tenant: "t1", user: "bob", roles: [] };
    await expect(parked.retry(ID, undefined, "1")).resolves.toMatchObject({
      duplicate: true,
    });
    current = { tenant: "t1", user: "alice", roles: [] };
    await expect(parked.retry(ID, undefined, "1")).rejects.toBeInstanceOf(
      EarlierPressTakenError,
    );
  });

  it("lets go of the id of the caller who pressed, not of who is in force when the answer comes", async () => {
    const alice: OpsCaller = { tenant: "t1", user: "alice", roles: [] };
    const bob: OpsCaller = { tenant: "t1", user: "bob", roles: [] };
    let current: OpsCaller = alice;
    const sentIds: (string | null)[] = [];
    vi.stubGlobal(
      "fetch",
      vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
        sentIds.push(
          new Request(input, init).headers.get(WowHeaders.REQUEST_ID),
        );
        if (sentIds.length <= 2) return LOST();
        // Bob signs in while Alice's second press is on its way.
        if (sentIds.length === 3) current = bob;
        return OK();
      }),
    );
    const parked = commands(() => current);
    await parked.retry(ID, undefined, "1").catch(() => {});
    current = bob;
    await parked.retry(ID, undefined, "1").catch(() => {});
    current = alice;
    await parked.retry(ID, undefined, "1");
    // Bob's own lost press still has its id; Alice's was settled.
    await parked.retry(ID, undefined, "1");
    current = alice;
    await parked.retry(ID, undefined, "1");
    expect(sentIds[2]).toBe(sentIds[0]);
    expect(sentIds[3]).toBe(sentIds[1]);
    expect(sentIds[4]).not.toBe(sentIds[0]);
    expect(sentIds[4]).not.toBe(sentIds[1]);
  });

  it("keeps no id of a press made while nobody is signed in", async () => {
    const answers = [LOST, OK, OK];
    const sent = service(() => answers.shift()!());
    let current: OpsCaller | null = null;
    const parked = commands(() => current);
    await parked.retry(ID, undefined, "1").catch(() => {});
    await parked.retry(ID, undefined, "1");
    current = { tenant: "t1", user: "alice", roles: [] };
    await parked.retry(ID, undefined, "1");
    const ids = sent.map(({ headers }) => headers.get(WowHeaders.REQUEST_ID));
    expect(new Set(ids).size).toBe(3);
  });

  /** The service, each of whose answers the test gives when it likes, by the order of the presses. */
  function heldService() {
    const answers: ((response: Response) => void)[] = [];
    const ids: (string | null)[] = [];
    vi.stubGlobal(
      "fetch",
      vi.fn((input: RequestInfo | URL, init?: RequestInit) => {
        ids.push(new Request(input, init).headers.get(WowHeaders.REQUEST_ID));
        return new Promise<Response>((resolve) => answers.push(resolve));
      }),
    );
    const sentAre = (count: number) =>
      vi.waitFor(() => expect(ids).toHaveLength(count));
    return { answers, ids, sentAre };
  }

  const settled = (press: Promise<unknown>) =>
    press.catch((thrown: unknown) => thrown);

  it.each([
    ["succeeds", OK],
    ["is refused by the entry", REFUSED(409, "ops.parked.resolved", "committed")],
    ["loses its answer too", LOST],
    ["meets a busy node", ANSWERED(429, { code: "wow.command.busy", retry: "same-request" })],
  ])(
    "keeps its request id when a press before it, still on its way, %s",
    async (_what, answer) => {
      const { answers, ids, sentAre } = heldService();
      const parked = commands();
      const earlier = settled(parked.retry(ID, undefined, "1"));
      await sentAre(1);
      const later = settled(parked.retry(ID, undefined, "1"));
      await sentAre(2);
      answers[1](LOST());
      expect(isUnknownOutcome(await later)).toBe(true);
      answers[0](answer());
      await earlier;

      const next = settled(parked.retry(ID, undefined, "1"));
      await sentAre(3);
      answers[2](OK());
      await next;
      expect(ids[1]).not.toBe(ids[0]);
      expect(ids[2]).toBe(ids[1]);
    },
  );

  it("keeps a later press's request id when an earlier one, sent under the id before it, is answered", async () => {
    const { answers, ids, sentAre } = heldService();
    const parked = commands();
    const press = async (count: number) => {
      const pressed = settled(parked.retry(ID, undefined, "1"));
      await sentAre(count);
      return pressed;
    };
    const first = press(1);
    await sentAre(1);
    answers[0](LOST());
    await first;
    // Two presses under the id that the lost one left; the second settles it.
    const slow = press(2);
    await sentAre(2);
    const quick = press(3);
    await sentAre(3);
    answers[2](OK());
    await quick;
    // Another request, whose answer is lost as well.
    const another = press(4);
    await sentAre(4);
    answers[3](LOST());
    await another;
    answers[1](OK());
    await slow;
    const next = press(5);
    await sentAre(5);
    answers[4](OK());
    await next;
    expect(new Set(ids.slice(0, 3)).size).toBe(1);
    expect(ids[3]).not.toBe(ids[0]);
    expect(ids[4]).toBe(ids[3]);
  });

  it("is still unknown after a press under its request id that a busy node did not take", async () => {
    const { answers, ids, sentAre } = heldService();
    const parked = commands();
    const first = settled(parked.retry(ID, undefined, "1"));
    await sentAre(1);
    // Nothing took it, and its id is kept.
    answers[0](BUSY());
    await first;
    const lost = settled(parked.retry(ID, undefined, "1"));
    await sentAre(2);
    const busy = settled(parked.retry(ID, undefined, "1"));
    await sentAre(3);
    answers[1](LOST());
    await lost;
    answers[2](BUSY());
    expect(await busy).toMatchObject({ code: "wow.command.unknown" });
    const refused = settled(parked.retry(ID, undefined, "1"));
    await sentAre(4);
    answers[3](REFUSED(400, "wow.command.invalid", "accepted")());
    expect(await refused).toMatchObject({ code: "wow.command.unknown" });
    expect(new Set(ids).size).toBe(1);
  });

  const BUSY = ANSWERED(429, { code: "wow.command.busy", retry: "same-request" });

  /** Presses Retry on the parking, and waits until `held` has it as its `count`th. */
  async function pressedAs(
    count: number,
    parked: ReturnType<typeof commands>,
    held: ReturnType<typeof heldService>,
  ) {
    const outcome = settled(parked.retry(ID, undefined, "1"));
    await held.sentAre(count);
    // In a tuple, or the caller would wait for the outcome itself.
    return [outcome] as const;
  }

  it("keeps the id of the press that may have been carried out, not of one that a busy node did not take", async () => {
    const held = heldService();
    const { answers, ids } = held;
    const parked = commands();
    const [busy] = await pressedAs(1, parked, held);
    const [lost] = await pressedAs(2, parked, held);
    answers[0](BUSY());
    expect(await busy).toMatchObject({ code: "wow.command.busy" });
    answers[1](LOST());
    expect(isUnknownOutcome(await lost)).toBe(true);

    const [third] = await pressedAs(3, parked, held);
    expect(ids[1]).not.toBe(ids[0]);
    expect(ids[2]).toBe(ids[1]);
    // It says nothing of the lost press.
    answers[2](REFUSED(403, "wow.auth.forbidden", "accepted")());
    expect(await third).toMatchObject({ code: "wow.command.unknown" });
  });

  it.each([
    ["loses its answer", LOST, { code: "wow.command.unknown" }],
    ["meets a busy node", BUSY, { code: "wow.command.busy" }],
    [
      "is refused before it is taken",
      REFUSED(403, "wow.auth.forbidden", "accepted"),
      { code: "wow.auth.forbidden" },
    ],
  ])(
    "does not keep again an id that one press settled when another under it %s",
    async (_what, answer, told) => {
      const held = heldService();
      const { answers, ids } = held;
      const parked = commands();
      const [first] = await pressedAs(1, parked, held);
      answers[0](LOST());
      await first;
      const [quick] = await pressedAs(2, parked, held);
      const [slow] = await pressedAs(3, parked, held);
      answers[1](OK());
      await quick;
      answers[2](answer());
      // Told as it came: what became of the command is known.
      expect(await slow).toMatchObject(told);

      const [next] = await pressedAs(4, parked, held);
      expect(new Set(ids.slice(0, 3)).size).toBe(1);
      expect(ids[3]).not.toBe(ids[0]);
      answers[3](REFUSED(403, "wow.auth.forbidden", "accepted")());
      expect(await next).toMatchObject({ code: "wow.auth.forbidden" });
    },
  );

  it("does not keep again an id settled after another press's took its place", async () => {
    const held = heldService();
    const { answers, ids } = held;
    const parked = commands();
    const [busy] = await pressedAs(1, parked, held);
    const [lost] = await pressedAs(2, parked, held);
    answers[0](BUSY());
    await busy;
    // Two presses under the busy one's id, before the lost one's replaces it.
    const [quick] = await pressedAs(3, parked, held);
    const [slow] = await pressedAs(4, parked, held);
    answers[1](LOST());
    await lost;
    answers[2](OK());
    await quick;
    const [fifth] = await pressedAs(5, parked, held);
    answers[4](OK());
    await fifth;
    answers[3](LOST());
    await slow;

    const [next] = await pressedAs(6, parked, held);
    answers[5](OK());
    await next;
    expect(ids.slice(2, 5)).toEqual([ids[0], ids[0], ids[1]]);
    expect([ids[0], ids[1]]).not.toContain(ids[5]);
  });

  it.each([
    ["no press before it", []],
    ["a press whose answer was lost", [LOST]],
  ])("is not opened by a request the client refused to send, after %s", async (_what, before) => {
    const answers = [...before, REFUSED(403, "wow.auth.forbidden", "accepted")];
    const sent = service(() => answers.shift()!());
    const fetcher = new Fetcher({ baseURL: "http://ops.test" });
    const parked = parkedCommands(fetcher);
    for (let made = 0; made < before.length; made += 1) await pressed(parked);
    fetcher.interceptors.request.use({
      name: "refuses",
      order: 0,
      intercept: () => {
        throw new WowRequestError("Nothing was sent.");
      },
    });
    const refused = await settled(parked.retry(ID, undefined, "1"));
    expect(refused).toBeInstanceOf(WowRequestError);
    expect(isUnknownOutcome(refused)).toBe(false);
    expect(sent).toHaveLength(before.length);
    fetcher.interceptors.request.eject("refuses");

    // As unknown as it was before.
    const next = await settled(parked.retry(ID, undefined, "1"));
    expect(next).toMatchObject({
      code: before.length === 0 ? "wow.auth.forbidden" : "wow.command.unknown",
    });
    const ids = sent.map(({ headers }) => headers.get(WowHeaders.REQUEST_ID));
    expect(new Set(ids).size).toBe(1);
  });

  describe("pressed by a caller who is not in force when it would be sent", () => {
    const alice: OpsCaller = { tenant: "t1", user: "alice", roles: [] };
    const bob: OpsCaller = { tenant: "t1", user: "bob", roles: [] };

    it.each([
      ["another user", bob],
      ["the same user of another tenant", { ...alice, tenant: "t2" }],
      ["nobody", null],
    ])(
      "is not sent once %s is, and leaves the id open for its caller",
      async (_who, next) => {
        const answers = [LOST, REFUSED(403, "wow.auth.forbidden", "accepted")];
        const sent = service(() => answers.shift()!());
        let current: OpsCaller | null = alice;
        const parked = commands(() => current);
        await pressed(parked);
        const pending = settled(parked.retry(ID, undefined, "1"));
        current = next;
        expect(await pending).toBeInstanceOf(CallerChangedError);
        expect(sent).toHaveLength(1);
        // Not sent, so the earlier press is as unknown as it was.
        current = alice;
        expect(await pressed(parked)).toMatchObject({
          code: "wow.command.unknown",
        });
        const ids = sent.map(({ headers }) => headers.get(WowHeaders.REQUEST_ID));
        expect(ids).toHaveLength(2);
        expect(ids[1]).toBe(ids[0]);
      },
    );

    it("is not sent for whoever signs in after nobody pressed", async () => {
      const sent = service(OK);
      let current: OpsCaller | null = null;
      const parked = commands(() => current);
      const pending = settled(parked.retry(ID, undefined, "1"));
      current = bob;
      expect(await pending).toBeInstanceOf(CallerChangedError);
      expect(sent).toHaveLength(0);
    });

    it("is said to have failed, not as unknown", async () => {
      service(OK);
      let current: OpsCaller | null = alice;
      const pending = pressed(commands(() => current));
      current = bob;
      const error = await pending;
      expect(isUnknownOutcome(error)).toBe(false);
      expect((error as Error).message).toContain("nothing was sent");
    });

    it("is judged by the caller of its own commands where several share a fetcher", async () => {
      const sent = service(OK);
      const fetcher = new Fetcher({ baseURL: "http://ops.test" });
      let first: OpsCaller | null = alice;
      const firsts = parkedCommands(fetcher, () => first);
      const seconds = parkedCommands(fetcher, () => bob);
      const anyones = parkedCommands(fetcher);
      const pending = settled(firsts.retry(ID, undefined, "1"));
      first = null;
      expect(await pending).toBeInstanceOf(CallerChangedError);
      await seconds.retry(ID, undefined, "1");
      await anyones.retry(ID, undefined, "1");
      expect(sent).toHaveLength(2);
    });

    /** Alice's press, by headers or a token, where an interceptor put `headers` on it. */
    const carrying = async (
      headers: Record<string, string>,
      by: OpsCaller = alice,
    ) => {
      const sent = service(OK);
      const fetcher = new Fetcher({ baseURL: "http://ops.test" });
      fetcher.interceptors.request.use({
        name: "credentials",
        order: 0,
        intercept: (exchange) =>
          void Object.assign(exchange.ensureRequestHeaders(), headers),
      });
      const outcome = await settled(
        parkedCommands(fetcher, () => by).retry(ID, undefined, "1"),
      );
      expect(outcome instanceof CallerChangedError).toBe(sent.length === 0);
      return sent.length === 1;
    };
    const bearer = (claims: Record<string, unknown>, exp?: number) => ({
      Authorization: `Bearer ${accessToken(claims, exp)}`,
    });
    const viaCosec: OpsCaller = { ...alice, via: "cosec" };
    const past = Math.floor(Date.now() / 1000) - 60;

    it("is not sent with a credential that is another's", async () => {
      for (const headers of [
        { "Wow-User": "bob", "Wow-Tenant": "t1" },
        { "Wow-User": "alice", "Wow-Tenant": "t2" },
        bearer({ sub: "bob", tenantId: "t1" }),
        bearer({ sub: "alice", tenantId: "t2" }),
        // Of CoSec's default tenant.
        bearer({ sub: "alice" }),
      ])
        expect(await carrying(headers)).toBe(false);
      // Where a token is the caller's credential, an expired one is no less another's.
      const expired = bearer({ sub: "bob", tenantId: "t1" }, past);
      expect(await carrying(expired, viaCosec)).toBe(false);
    });

    it("is sent with its caller's credentials, or with what names nobody", async () => {
      const own: Record<string, string>[] = [
        {},
        { "Wow-User": "alice", "Wow-Tenant": "t1" },
        bearer({ sub: "alice", tenantId: "t1" }),
        bearer({}),
        { Authorization: "Bearer opaque" },
        { Authorization: "Basic Ym9i" },
        { "Wow-User": "alice", ...bearer({ sub: "bob" }, past) },
      ];
      for (const headers of own) expect(await carrying(headers)).toBe(true);
      expect(
        await carrying(bearer({ sub: "alice" }), { ...viaCosec, tenant: "(0)" }),
      ).toBe(true);
    });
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
      "ops.parked.skip-only",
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
