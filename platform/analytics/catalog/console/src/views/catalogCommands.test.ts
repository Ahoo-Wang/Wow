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
import { catalogCommands, problemText } from "./catalogCommands.ts";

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
    await commands().markReviewed(id);
    await commands().approveSource(id);
    await commands().approveSensitivityChange(id);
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
    expect(sent[0].headers.get(WowHeaders.WAIT)).toContain("snapshot");
  });

  it("send each command of a dataset to its route, a blank title left out", async () => {
    const sent = service(OK);
    const definition = { subject: "o", sources: [], columns: [] };
    await commands().draftDataset("shop", "order_wide", definition, "  ");
    await commands().reviseDataset("shop.order_wide", definition, " Orders ");
    await commands().publish("shop.order_wide");
    await commands().approvePublication("shop.order_wide");
    await commands().refusePublication("shop.order_wide", "Not yet.");
    await commands().rollback("shop.order_wide", 1);
    await commands().retire("shop.order_wide");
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
      .publish("shop.order_wide")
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
});
