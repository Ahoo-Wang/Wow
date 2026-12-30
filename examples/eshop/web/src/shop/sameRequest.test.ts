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
  CommandRejectedError,
  CommandResultStatus,
  Stage,
  WowProblemError,
} from "@ahoo-wang/wow-client";
import { describe, expect, it } from "vitest";
import { result } from "@/test/fakeShop";
import { basketItemSlot, CHECKOUT_SLOT, SameRequests, shipSlot } from "./sameRequest";

const SLOT = basketItemSlot("mug");
const MUG = { productId: "mug", quantity: 1 };

function problemError(status: number, code?: string, extra: object = {}) {
  return new WowProblemError({ type: "about:blank", title: "Refused", status, code, ...extra });
}

function rejected(stage: Stage, code = "eshop-basket.basket.empty") {
  return result({
    status: CommandResultStatus.REJECTED,
    hop: { stage, context: "eshop-basket" },
    error: { code, message: "Refused" },
  });
}

/** Sends `body` at `slot`, failing with each of `failures` in turn and then succeeding: the ids it went out under. */
async function press(requests: SameRequests, failures: readonly unknown[], body: unknown = MUG) {
  const ids: string[] = [];
  for (const failure of [...failures, undefined]) {
    await requests
      .send(SLOT, body, async (requestId) => {
        ids.push(requestId);
        if (failure !== undefined) throw failure;
      })
      .catch((error: unknown) => {
        expect(error).toBe(failure);
      });
  }
  return ids;
}

describe("a request whose outcome is unknown", () => {
  it.each([
    ["a gateway's 502", problemError(502)],
    ["an unknown outcome", problemError(503, "wow.command.unknown")],
    ["a wait that ran out", problemError(504, "wow.wait.timeout")],
    ["a node that closes and asks for the same request", problemError(503, "wow.node.closing")],
    ["the page's own abort", new DOMException("Aborted", "AbortError")],
    [
      "a rejection that asks for the same request",
      new CommandRejectedError(rejected(Stage.ACCEPTED), {
        problem: problemError(409, "eshop-basket.basket.busy", { retry: "same-request" }).problem,
      }),
    ],
  ])("is sent again under its id after %s", async (_what, failure) => {
    const [first, again] = await press(new SameRequests(), [failure]);
    expect(first).toBeTruthy();
    expect(again).toBe(first);
  });

  it("keeps its id while the attempts after it are refused before they are handled", async () => {
    const ids = await press(new SameRequests(), [
      problemError(502),
      problemError(401, "wow.auth.unauthenticated"),
      new CommandRejectedError(rejected(Stage.ACCEPTED, "wow.command.invalid")),
    ]);
    expect(ids).toHaveLength(4);
    expect(new Set(ids).size).toBe(1);
  });

  it("is held from its first sending, before any answer", async () => {
    const requests = new SameRequests();
    const first = requests.begin(SLOT, MUG);
    expect(requests.isOpen(SLOT)).toBe(true);
    expect(requests.begin(SLOT, MUG).requestId).toBe(first.requestId);
  });

  it("keeps its id across overlapping sends when the first settles while the second loses its answer", () => {
    const requests = new SameRequests();
    const first = requests.begin(SLOT, MUG);
    const second = requests.begin(SLOT, MUG);
    expect(second.requestId).toBe(first.requestId);
    first.settle();
    expect(requests.isOpen(SLOT)).toBe(true);
    second.failed(problemError(502));
    expect(requests.isOpen(SLOT)).toBe(true);
    const third = requests.begin(SLOT, MUG);
    expect(third.requestId).toBe(first.requestId);
    third.settle();
    expect(requests.isOpen(SLOT)).toBe(false);
  });

  it("closes the slot as soon as the latest attempt settles, even while an earlier send is still pending", () => {
    const requests = new SameRequests();
    const stalled = requests.begin(SLOT, MUG);
    const retried = requests.begin(SLOT, MUG);
    expect(retried.requestId).toBe(stalled.requestId);

    retried.settle();
    expect(requests.isOpen(SLOT)).toBe(false);

    // A later press with the same body is a new request, not swallowed as a duplicate.
    const next = requests.begin(SLOT, MUG);
    expect(next.requestId).not.toBe(stalled.requestId);
    next.settle();
    expect(requests.isOpen(SLOT)).toBe(false);

    // The earlier stalled send timing out later must not reopen the slot.
    stalled.failed(problemError(502));
    expect(requests.isOpen(SLOT)).toBe(false);
    expect(requests.begin(SLOT, MUG).requestId).not.toBe(stalled.requestId);
  });

  it("does not let an earlier refusal close the slot after a later attempt lost its answer", () => {
    const requests = new SameRequests();
    const first = requests.begin(SLOT, MUG);
    const second = requests.begin(SLOT, MUG);
    second.failed(problemError(502));
    first.failed(problemError(422, "eshop-basket.basket.empty"));
    expect(requests.isOpen(SLOT)).toBe(true);
    const third = requests.begin(SLOT, MUG);
    expect(third.requestId).toBe(first.requestId);
    third.settle();
    expect(requests.isOpen(SLOT)).toBe(false);
  });

  it("is the same request again without a body, whatever it says", () => {
    const requests = new SameRequests();
    const first = requests.begin(CHECKOUT_SLOT, { items: [MUG] });
    expect(requests.begin(CHECKOUT_SLOT).requestId).toBe(first.requestId);
    expect(requests.begin(CHECKOUT_SLOT, { items: [MUG] }).requestId).toBe(first.requestId);
  });

  it("takes the id its first answer names, and keeps its own when that names none", () => {
    const requests = new SameRequests();
    requests.begin(CHECKOUT_SLOT, {}).keep("named");
    const again = requests.begin(CHECKOUT_SLOT, {});
    expect(again.requestId).toBe("named");
    again.keep("another");
    expect(requests.begin(CHECKOUT_SLOT, {}).requestId).toBe("named");

    const own = requests.begin(SLOT, MUG);
    own.keep(undefined);
    expect(requests.begin(SLOT, MUG).requestId).toBe(own.requestId);
  });
});

describe("a request whose outcome is known", () => {
  it.each([
    ["it was refused before it was handled", problemError(422, "eshop-basket.basket.empty")],
    ["its input was invalid", new CommandRejectedError(rejected(Stage.ACCEPTED, "wow.command.invalid"))],
    ["its aggregate rejected it", new CommandRejectedError(rejected(Stage.COMMITTED))],
    ["its request was voided", problemError(409, "wow.command.request-voided")],
  ])("is another request once %s", async (_what, failure) => {
    const [first, again] = await press(new SameRequests(), [failure]);
    expect(again).toBeTruthy();
    expect(again).not.toBe(first);
  });

  it("is another request once it was carried out", async () => {
    const requests = new SameRequests();
    const [first] = await press(requests, []);
    expect(requests.isOpen(SLOT)).toBe(false);
    const [second] = await press(requests, []);
    expect(second).not.toBe(first);
  });

  it("is another request once a retry of it was settled", async () => {
    const [lost, retried, next] = await press(new SameRequests(), [
      problemError(502),
      new CommandRejectedError(rejected(Stage.COMMITTED)),
    ]);
    expect(retried).toBe(lost);
    expect(next).not.toBe(lost);
  });

  it.each([
    ["rejected at admission", rejected(Stage.ACCEPTED, "wow.command.invalid"), false],
    ["asked to come again", rejected(Stage.ACCEPTED, "wow.node.closing"), true],
    ["rejected at its commit", rejected(Stage.COMMITTED), false],
  ])("is told by the result of a stream too: one %s", (_what, answer, open) => {
    const requests = new SameRequests();
    requests.begin(CHECKOUT_SLOT, {}).failed(answer);
    expect(requests.isOpen(CHECKOUT_SLOT)).toBe(open);
  });
});

describe("a slot", () => {
  it("takes another request under a new id, and forgets the one before", async () => {
    const requests = new SameRequests();
    const lost = requests.begin(SLOT, { ...MUG, quantity: 2 });
    lost.failed(problemError(502));
    const other = requests.begin(SLOT, { ...MUG, quantity: 3 });
    expect(other.requestId).not.toBe(lost.requestId);
    other.failed(problemError(502));
    expect(requests.begin(SLOT, { ...MUG, quantity: 2 }).requestId).not.toBe(lost.requestId);
  });

  it("is not touched by a late answer to the request before", () => {
    const requests = new SameRequests();
    const before = requests.begin(SLOT, { ...MUG, quantity: 2 });
    const now = requests.begin(SLOT, { ...MUG, quantity: 3 });
    before.settle();
    before.keep("late");
    expect(requests.begin(SLOT, { ...MUG, quantity: 3 }).requestId).toBe(now.requestId);
  });

  it("is apart from every other", () => {
    const requests = new SameRequests();
    const ship = requests.begin(shipSlot("SO-1"), {});
    expect(requests.begin(shipSlot("SO-2"), {}).requestId).not.toBe(ship.requestId);
    expect(requests.isOpen(shipSlot("SO-1"))).toBe(true);
  });

  it("of a basket's item is free once the basket was checked out; the others are not", () => {
    const requests = new SameRequests();
    requests.begin(SLOT, MUG);
    requests.begin(basketItemSlot("cap"), MUG);
    requests.begin(shipSlot("SO-1"), {});
    requests.basketCheckedOut();
    expect(requests.isOpen(SLOT)).toBe(false);
    expect(requests.isOpen(basketItemSlot("cap"))).toBe(false);
    expect(requests.isOpen(shipSlot("SO-1"))).toBe(true);
  });

  it("keeps item requests opened after a checkout began when that checkout later settles", () => {
    const requests = new SameRequests();
    requests.begin(SLOT, MUG).failed(problemError(502));
    const checkout = requests.begin(CHECKOUT_SLOT, { items: [MUG] });
    checkout.failed(problemError(502));
    const pen = requests.begin(basketItemSlot("pen"), { productId: "pen", quantity: 1 });
    pen.failed(problemError(502));

    const retried = requests.begin(CHECKOUT_SLOT);
    requests.basketCheckedOut(retried.openedAt);
    retried.settle();

    expect(requests.isOpen(SLOT)).toBe(false);
    expect(requests.isOpen(CHECKOUT_SLOT)).toBe(false);
    expect(requests.isOpen(basketItemSlot("pen"))).toBe(true);
    expect(
      requests.begin(basketItemSlot("pen"), { productId: "pen", quantity: 1 }).requestId,
    ).toBe(pen.requestId);
  });
});
