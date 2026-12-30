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
import { problemText } from "@ahoo-wang/wow-console-kit";
import { afterEach, describe, expect, it, vi } from "vitest";
import { catalogCommands } from "./catalogCommands.ts";

interface Sent {
  url: string;
  method: string;
  headers: Headers;
  body: unknown;
}

/** The catalog as `fetch` answers it, and what was sent to it. */
function service(answer: () => Response): Sent[] {
  const sent: Sent[] = [];
  vi.stubGlobal(
    "fetch",
    vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
      const request = new Request(input, init);
      sent.push({
        url: decodeURIComponent(new URL(request.url).pathname),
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
        type: { context: "analytics-catalog", name: "source" },
        tenantId: "(platform)",
        id: "x",
      }),
    ),
    { status: 200, headers: { "Content-Type": "application/json" } },
  );

function commands() {
  return catalogCommands(new Fetcher({ baseURL: "http://catalog.test" }));
}

afterEach(() => vi.unstubAllGlobals());

describe("the data owner's commands", () => {
  it("send each command of a source to its route, waiting for its snapshot", async () => {
    const sent = service(OK);
    const id = "default:shop:orders";
    await commands().draftSource("shop", "orders", id);
    await commands().reviseSource(id, {
      tenantColumn: "tenant_id",
      tenantless: false,
    });
    await commands().reviewSensitivity(id, [
      { path: "buyer", level: "display" },
    ]);
    await commands().markReviewed(id, 1);
    await commands().approveSource(id, 2);
    await commands().approveSensitivityChange(id, ["phone"], 3);
    expect(
      sent.map(({ method, url }) => [method, url.split("/").pop()]),
    ).toEqual([
      ["POST", "draft-source"],
      ["POST", "revise-source"],
      ["POST", "review-source-sensitivity"],
      ["POST", "mark-source-reviewed"],
      ["POST", "approve-source"],
      ["POST", "approve-sensitivity-change"],
    ]);
    expect(sent[0].url).toContain(id);
    expect(sent[0].body).toEqual({ database: "shop", table: "orders" });
    expect(sent[2].body).toEqual({
      fields: [{ path: "buyer", level: "display" }],
    });
    // Only the values named, never every one pending when it lands.
    expect(sent[5].body).toEqual({ keys: ["phone"] });
    expect(sent[0].headers.get(WowHeaders.WAIT)).toContain("snapshot");
  });

  it("send each command of a dataset to its route, a blank title left out", async () => {
    const sent = service(OK);
    const definition = { subject: "o", sources: [], columns: [] };
    await commands().draftDataset("shop", "order_wide", definition, "  ");
    await commands().reviseDataset("shop.order_wide", definition, " Orders ");
    await commands().publish("shop.order_wide", 1);
    await commands().approvePublication("shop.order_wide", 2);
    await commands().refusePublication("shop.order_wide", "Not yet.", 3);
    await commands().rollback("shop.order_wide", 1, 4);
    await commands().retire("shop.order_wide", 5);
    expect(sent.map(({ url }) => url.split("/").pop())).toEqual([
      "draft-dataset",
      "revise-dataset",
      "publish-dataset",
      "approve-dataset-publication",
      "refuse-dataset-publication",
      "rollback-dataset",
      "retire-dataset",
    ]);
    expect(sent[0].url).toContain("shop.order_wide");
    expect(sent[0].body).toEqual({
      context: "shop",
      name: "order_wide",
      definition,
    });
    expect(sent[1].body).toEqual({ definition, title: "Orders" });
    expect(sent[4].body).toEqual({ reason: "Not yet." });
    expect(sent[5].body).toEqual({ version: 1 });
  });

  it("send an edit with the version its form was opened from, as If-Match (#9971)", async () => {
    const sent = service(OK);
    await commands().reviseSource("s-1", { tenantless: true }, 3);
    await commands().reviewSensitivity("s-1", [], 4);
    await commands().reviseDataset("shop.wide", { subject: "o" } as never, undefined, 5);
    await commands().reviseSource("s-1", { tenantless: true });
    // An entity tag: the version quoted.
    expect(sent.map(({ headers }) => headers.get("If-Match"))).toEqual([
      '"3"',
      '"4"',
      '"5"',
      null,
    ]);
  });

  it("send a decision with the version it was made over, as If-Match", async () => {
    const sent = service(OK);
    const send = commands();
    await send.markReviewed("s-1", 1);
    await send.approveSource("s-1", 2);
    await send.approveSensitivityChange("s-1", ["phone"], 3);
    await send.publish("shop.wide", 4);
    await send.approvePublication("shop.wide", 5);
    await send.refusePublication("shop.wide", "Not yet.", 6);
    await send.rollback("shop.wide", 1, 7);
    await send.retire("shop.wide", 8);
    expect(sent.map(({ headers }) => headers.get("If-Match"))).toEqual(
      [1, 2, 3, 4, 5, 6, 7, 8].map((version) => `"${version}"`),
    );
  });

  it("approve no lower protection without naming it", async () => {
    const sent = service(OK);
    await expect(
      commands().approveSensitivityChange("s-1", [], 3),
    ).rejects.toThrow("Nothing pending was named.");
    expect(sent).toEqual([]);
  });

  it("say the catalog's refusal in its words and its code", async () => {
    service(
      () =>
        new Response(
          JSON.stringify({
            type: "about:blank",
            title: "Bad Request",
            status: 400,
            detail: "nothing is not a column.",
            code: "analytics.catalog.definition-invalid",
          }),
          {
            status: 400,
            headers: { "Content-Type": "application/problem+json" },
          },
        ),
    );
    const error = await commands()
      .publish("shop.order_wide", 1)
      .catch((cause: unknown) => cause);
    expect(error).toBeInstanceOf(WowProblemError);
    expect(problemText(error)).toBe(
      "nothing is not a column. (analytics.catalog.definition-invalid)",
    );
    expect(problemText(new Error("offline"))).toBe("offline");
    expect(problemText("odd")).toBe("odd");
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

  it("wires explicit requestId as Wow-Request-Id across all 13 command wrappers", async () => {
    const sent = service(OK);
    const send = commands();
    const definition = { subject: "o", sources: [], columns: [] };
    await send.draftSource("shop", "orders", "default:shop:orders", "req-01");
    await send.reviseSource("s-1", { tenantless: true }, 1, "req-02");
    await send.reviewSensitivity("s-1", [], 2, "req-03");
    await send.markReviewed("s-1", 3, "req-04");
    await send.approveSource("s-1", 4, "req-05");
    await send.approveSensitivityChange("s-1", ["phone"], 5, "req-06");
    await send.draftDataset("shop", "wide", definition, "Wide", "req-07");
    await send.reviseDataset("shop.wide", definition, "Wide", 6, "req-08");
    await send.publish("shop.wide", 7, "req-09");
    await send.approvePublication("shop.wide", 8, "req-10");
    await send.refusePublication("shop.wide", "Not yet.", 9, "req-11");
    await send.rollback("shop.wide", 1, 10, "req-12");
    await send.retire("shop.wide", 11, "req-13");

    expect(sent).toHaveLength(13);
    expect(
      sent.map(({ headers }) => headers.get(WowHeaders.REQUEST_ID)),
    ).toEqual([
      "req-01",
      "req-02",
      "req-03",
      "req-04",
      "req-05",
      "req-06",
      "req-07",
      "req-08",
      "req-09",
      "req-10",
      "req-11",
      "req-12",
      "req-13",
    ]);
  });
});
