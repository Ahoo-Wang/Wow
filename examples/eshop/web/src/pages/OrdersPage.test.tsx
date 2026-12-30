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

import { screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { describe, expect, it } from "vitest";
import {
  ALICE,
  type Answer,
  ERIN,
  fakeServices,
  listAnswer,
  holdReads,
  loseAnswers,
  problemAnswer,
  renderShop,
  result,
  snapshot,
  stateView,
} from "@/test/fakeShop";

const ORDER = {
  status: "PAID" as const,
  items: [{ productId: "mug", unitPrice: 8.5, quantity: 2 }],
  confirmedProducts: ["mug"],
  totalAmount: 17,
  paymentId: "SO-261031-1",
  cancelReason: null,
};

function ordering(shipAnswer = (): Answer => ({ json: result() })) {
  return fakeServices([
    [
      "POST",
      /^\/eshop-ordering\/order\/snapshot\/query$/,
      () => ({
        json: { list: [snapshot("SO-261031-1", ORDER, { ownerId: "alice" })], limited: false },
      }),
    ],
    [
      "GET",
      /^\/eshop-ordering\/order\/SO-261031-1\/state$/,
      () => ({ json: stateView("eshop-ordering", "order", "SO-261031-1", ORDER, "alice") }),
    ],
    [
      "GET",
      /^\/eshop-payment\/payment\/SO-261031-1\/state$/,
      () => ({
        json: stateView("eshop-payment", "payment", "SO-261031-1", {
          amount: 17,
          orderId: "SO-261031-1",
          status: "SUCCEEDED",
        }),
      }),
    ],
    ["POST", /ship-order$/, shipAnswer],
    // The catalog's names of the items: none, so each is shown by its id.
    [
      "POST",
      /^\/eshop-catalog\/product\/snapshot\/query$/,
      () => ({ json: { list: [], limited: false } }),
    ],
  ]);
}

describe("the orders", () => {
  it("lists a buyer's orders, newest first, without shipping", async () => {
    const { transport, received } = ordering();
    renderShop("/orders", ALICE, transport);
    const row = await screen.findByTestId("order");
    expect(within(row).getByText("PAID")).toBeInTheDocument();
    expect(within(row).getByText("$17.00")).toBeInTheDocument();
    expect(screen.queryByRole("button", { name: /Ship/ })).toBeNull();
    // The page reads the basket too, at the same time: the order list is
    // found by its route, not by the order the two requests went out in.
    const list = received.find(
      (r) => r.method === "POST" && r.path === "/eshop-ordering/order/snapshot/query",
    );
    expect(list?.body).toMatchObject({
      filter: { op: "match-all" },
      // Newest first, page by page through the service's cursor.
      kind: "cursor",
      sort: [{ field: "firstEventTime", direction: "desc" }],
    });
  });

  it("lets an employee ship a paid order", async () => {
    const { transport, received } = ordering();
    renderShop("/orders", ERIN, transport);
    await userEvent.click(await screen.findByRole("button", { name: "Ship SO-261031-1" }));
    await waitFor(() =>
      expect(received.some((r) => r.path.endsWith("ship-order"))).toBe(true),
    );
    const ship = received.find((r) => r.path.endsWith("ship-order"));
    expect(ship?.path).toBe("/eshop-ordering/order/SO-261031-1/ship-order");
    expect(ship?.headers).toMatchObject({ "wow-user": "erin", "wow-roles": "employee" });
  });

  it("shows an order with its items and its payment", async () => {
    const { transport } = ordering();
    renderShop("/orders/SO-261031-1", ALICE, transport);
    expect(await screen.findByText("Order SO-261031-1")).toBeInTheDocument();
    expect(screen.getByText("Confirmed")).toBeInTheDocument();
    expect(screen.getByTestId("payment")).toHaveTextContent("SUCCEEDED");
    expect(screen.queryByRole("button", { name: "Ship the order" })).toBeNull();
  });

  it("shows why shipping was refused", async () => {
    const { transport } = ordering(() =>
      problemAnswer(409, "Conflict", "eshop-ordering.order.wrong-status"),
    );
    renderShop("/orders/SO-261031-1", ERIN, transport);
    await userEvent.click(await screen.findByRole("button", { name: "Ship the order" }));
    expect(
      await screen.findByText("eshop-ordering.order.wrong-status"),
    ).toBeInTheDocument();
  });

  it("shows an order whose payment service does not answer, its payment unknown (UI-51)", async () => {
    const { transport } = fakeServices([
      [
        "GET",
        /^\/eshop-ordering\/order\/SO-261031-1\/state$/,
        () => ({ json: stateView("eshop-ordering", "order", "SO-261031-1", ORDER, "alice") }),
      ],
      [
        "GET",
        /^\/eshop-payment\/payment\/SO-261031-1\/state$/,
        () => ({ status: 502, json: { title: "Bad Gateway", status: 502 } }),
      ],
      // The catalog's names of the items: none, so each is shown by its id.
      [
        "POST",
        /^\/eshop-catalog\/product\/snapshot\/query$/,
        () => ({ json: { list: [], limited: false } }),
      ],
    ]);
    renderShop("/orders/SO-261031-1", ERIN, transport);
    expect(await screen.findByText("Order SO-261031-1")).toBeInTheDocument();
    expect(await screen.findByTestId("payment")).toHaveTextContent("unavailable (Service unavailable)");
    expect(screen.getByRole("alert")).toHaveTextContent(
      "The payment service did not answer (502 Bad Gateway). Try again in a moment.",
    );
    expect(screen.getByRole("button", { name: "Try again" })).toBeInTheDocument();
    // The order is the ordering service's: an employee still ships it.
    expect(screen.getByRole("button", { name: "Ship the order" })).toBeEnabled();
  });

  it("says a cancelled order had no payment and its stock was released (UI-54)", async () => {
    const cancelled = { ...ORDER, status: "CANCELLED" as const, cancelReason: "Out of stock" };
    const { transport } = fakeServices([
      [
        "GET",
        /^\/eshop-ordering\/order\/SO-261031-1\/state$/,
        () => ({ json: stateView("eshop-ordering", "order", "SO-261031-1", cancelled, "alice") }),
      ],
      [
        "GET",
        /^\/eshop-payment\/payment\/SO-261031-1\/state$/,
        () => problemAnswer(404, "Not Found", "wow.aggregate.not-found"),
      ],
    ]);
    renderShop("/orders/SO-261031-1", ALICE, transport);
    expect(await screen.findByText("Released")).toBeInTheDocument();
    expect(await screen.findByTestId("payment")).toHaveTextContent(
      "none: the order was cancelled before its payment",
    );
    expect(screen.getByRole("link", { name: "Back to orders" })).toHaveAttribute("href", "/orders");
  });

  it("ships an order once, however often Ship is pressed (UI-58)", async () => {
    let answer: (value: Answer) => void = () => {};
    const pending = new Promise<Answer>((resolve) => (answer = resolve));
    const { transport, received } = ordering();
    const slow: typeof fetch = async (input, init) => {
      if (String(input).endsWith("ship-order")) {
        received.push({ method: "POST", path: "/eshop-ordering/order/SO-261031-1/ship-order", headers: {}, body: {} });
        await pending;
        return new Response(JSON.stringify(result()), { headers: { "Content-Type": "application/json" } });
      }
      return transport(input, init);
    };
    renderShop("/orders", ERIN, slow);
    const ship = await screen.findByRole("button", { name: "Ship SO-261031-1" });
    await userEvent.click(ship);
    await userEvent.click(ship);
    expect(ship).toBeDisabled();
    answer({ json: result() });
    await waitFor(() => expect(ship).toBeEnabled());
    expect(received.filter((r) => r.path.endsWith("ship-order"))).toHaveLength(1);
  });

  it("shows another buyer's order as not found", async () => {
    const { transport } = fakeServices([
      [
        "GET",
        /state$/,
        () => problemAnswer(404, "Not Found", "wow.aggregate.not-found"),
      ],
    ]);
    renderShop("/orders/SO-261031-2", ALICE, transport);
    expect(await screen.findByText("wow.aggregate.not-found")).toBeInTheDocument();
  });
});

describe("an order when the catalog's names read does not answer (#9107)", () => {
  it("names the catalog, shows each item by its id meanwhile, and its retry names them", async () => {
    let namesDown = true;
    const { transport } = fakeServices([
      [
        "GET",
        /^\/eshop-ordering\/order\/SO-261031-1\/state$/,
        () => ({ json: stateView("eshop-ordering", "order", "SO-261031-1", ORDER, "alice") }),
      ],
      [
        "GET",
        /^\/eshop-payment\/payment\/SO-261031-1\/state$/,
        () => problemAnswer(404, "Not Found", "wow.aggregate.not-found"),
      ],
      [
        "POST",
        /^\/eshop-catalog\/product\/snapshot\/query$/,
        () =>
          namesDown
            ? { status: 502, json: { title: "Bad Gateway", status: 502 } }
            : { json: { list: [snapshot("mug", { name: "Wow mug" })], limited: false } },
      ],
    ]);
    renderShop("/orders/SO-261031-1", ALICE, transport);
    expect(await screen.findByRole("alert")).toHaveTextContent(
      "The catalog service did not answer (502 Bad Gateway).",
    );
    expect(within(screen.getByRole("table", { name: "Order items" })).getByText("mug")).toBeInTheDocument();
    namesDown = false;
    await userEvent.click(screen.getByRole("button", { name: "Try again" }));
    expect(await screen.findByText("Wow mug")).toBeInTheDocument();
    expect(screen.queryByRole("alert")).toBeNull();
  });
});

/**
 * A paid order whose reads can be held: `order.status` is what the next read
 * answers. Ship stays offered while the order is read again after a ship, so
 * it is held until that read lands (#9108).
 */
function heldOrdering(path: RegExp) {
  const order = { status: "PAID" as "PAID" | "SHIPPED" };
  const state = () => ({ ...ORDER, status: order.status });
  const services = fakeServices([
    [
      "POST",
      /^\/eshop-ordering\/order\/snapshot\/query$/,
      () => ({
        json: { list: [snapshot("SO-261031-1", state(), { ownerId: "alice" })], limited: false },
      }),
    ],
    [
      "GET",
      /^\/eshop-ordering\/order\/SO-261031-1\/state$/,
      () => ({ json: stateView("eshop-ordering", "order", "SO-261031-1", state(), "alice") }),
    ],
    [
      "GET",
      /^\/eshop-payment\/payment\/SO-261031-1\/state$/,
      () => problemAnswer(404, "Not Found", "wow.aggregate.not-found"),
    ],
    ["POST", /ship-order$/, () => ({ json: result() })],
    // The catalog's names of the items: none, so each is shown by its id.
    [
      "POST",
      /^\/eshop-catalog\/product\/snapshot\/query$/,
      () => ({ json: { list: [], limited: false } }),
    ],
  ]);
  const reads = holdReads(services.transport, path.source.includes("query") ? "POST" : "GET", path);
  const ships = () => services.received.filter((r) => r.path.endsWith("ship-order"));
  return { order, reads, ships };
}

describe("Ship while the order is read again after a ship (#9108)", () => {
  it("holds a row's Ship on the orders page until the list shows the order shipped", async () => {
    const { order, reads, ships } = heldOrdering(/^\/eshop-ordering\/order\/snapshot\/query$/);
    renderShop("/orders", ERIN, reads.transport);
    const ship = await screen.findByRole("button", { name: "Ship SO-261031-1" });
    reads.hold();
    await userEvent.click(ship);
    await waitFor(() => expect(reads.held).toBeGreaterThan(0));
    // The ship answered; the row still says PAID while the list is read again.
    expect(screen.getByTestId("order-status")).toHaveTextContent("PAID");
    expect(ship).toHaveAttribute("aria-disabled", "true");
    await userEvent.click(ship);
    expect(ships()).toHaveLength(1);
    order.status = "SHIPPED";
    reads.release();
    await waitFor(() => expect(screen.getByTestId("order-status")).toHaveTextContent("SHIPPED"));
    expect(screen.queryByRole("button", { name: "Ship SO-261031-1" })).toBeNull();
  });

  it("names the ordering when the list's read again fails, and its retry lists the orders", async () => {
    const { order, reads } = heldOrdering(/^\/eshop-ordering\/order\/snapshot\/query$/);
    renderShop("/orders", ERIN, reads.transport);
    const ship = await screen.findByRole("button", { name: "Ship SO-261031-1" });
    reads.hold();
    await userEvent.click(ship);
    await waitFor(() => expect(reads.held).toBeGreaterThan(0));
    order.status = "SHIPPED";
    reads.fail();
    expect(await screen.findByRole("alert")).toHaveTextContent(
      "The ordering service did not answer (502 Bad Gateway).",
    );
    await userEvent.click(screen.getByRole("button", { name: "Try again" }));
    await waitFor(() => expect(screen.getByTestId("order-status")).toHaveTextContent("SHIPPED"));
  });

  it("holds the order page's Ship until the order shows shipped", async () => {
    const { order, reads, ships } = heldOrdering(/^\/eshop-ordering\/order\/SO-261031-1\/state$/);
    renderShop("/orders/SO-261031-1", ERIN, reads.transport);
    const ship = await screen.findByRole("button", { name: "Ship the order" });
    reads.hold();
    await userEvent.click(ship);
    await waitFor(() => expect(reads.held).toBeGreaterThan(0));
    expect(screen.getByTestId("order-status")).toHaveTextContent("PAID");
    expect(ship).toHaveAttribute("aria-disabled", "true");
    await userEvent.click(ship);
    expect(ships()).toHaveLength(1);
    order.status = "SHIPPED";
    reads.release();
    await waitFor(() => expect(screen.getByTestId("order-status")).toHaveTextContent("SHIPPED"));
    expect(screen.queryByRole("button", { name: "Ship the order" })).toBeNull();
  });

  it("names the ordering when the order's read again fails, and its retry shows it", async () => {
    const { order, reads } = heldOrdering(/^\/eshop-ordering\/order\/SO-261031-1\/state$/);
    renderShop("/orders/SO-261031-1", ERIN, reads.transport);
    const ship = await screen.findByRole("button", { name: "Ship the order" });
    reads.hold();
    await userEvent.click(ship);
    await waitFor(() => expect(reads.held).toBeGreaterThan(0));
    order.status = "SHIPPED";
    reads.fail();
    expect(await screen.findByRole("alert")).toHaveTextContent(
      "The ordering service did not answer (502 Bad Gateway).",
    );
    await userEvent.click(screen.getByRole("button", { name: "Try again" }));
    await waitFor(() => expect(screen.getByTestId("order-status")).toHaveTextContent("SHIPPED"));
  });
});

describe("Ship of two orders at once", () => {
  it("keeps each Ship busy until its own ship answers", async () => {
    const answers = new Map<string, () => void>();
    const paid = (id: string) => snapshot(id, ORDER, { ownerId: "alice" });
    const { transport, received } = fakeServices([
      [
        "POST",
        /^\/eshop-ordering\/order\/snapshot\/query$/,
        () => ({ json: { list: [paid("SO-1"), paid("SO-2")], limited: false } }),
      ],
    ]);
    const slow: typeof fetch = async (input, init) => {
      const path = String(input);
      const id = /order\/(SO-\d)\/ship-order$/.exec(path)?.[1];
      if (id) {
        received.push({ method: "POST", path, headers: {}, body: {} });
        await new Promise<void>((resolve) => answers.set(id, resolve));
        return new Response(JSON.stringify(result()), {
          headers: { "Content-Type": "application/json" },
        });
      }
      return transport(input, init);
    };
    renderShop("/orders", ERIN, slow);
    const first = await screen.findByRole("button", { name: "Ship SO-1" });
    const second = screen.getByRole("button", { name: "Ship SO-2" });
    await userEvent.click(first);
    await userEvent.click(second);
    await waitFor(() => expect(answers.size).toBe(2));
    answers.get("SO-1")?.();
    await waitFor(() => expect(first).toBeEnabled());
    // The list read after SO-1's ship has landed: only SO-2's own ship in flight keeps it busy.
    await waitFor(() => expect(first).toHaveAttribute("aria-disabled", "false"));
    expect(second).toBeDisabled();
    await userEvent.click(second);
    expect(received.filter((r) => r.path.endsWith("SO-2/ship-order"))).toHaveLength(1);
    answers.get("SO-2")?.();
    await waitFor(() => expect(second).toBeEnabled());
  });

  it("keeps each order's refusal under its own row without clearing another's (#9165)", async () => {
    const paid = (id: string) => snapshot(id, ORDER, { ownerId: "alice" });
    const { transport } = fakeServices([
      [
        "POST",
        /^\/eshop-ordering\/order\/snapshot\/query$/,
        () => ({ json: { list: [paid("SO-1"), paid("SO-2")], limited: false } }),
      ],
      [
        "POST",
        /\/order\/SO-1\/ship-order$/,
        () =>
          problemAnswer(409, "Conflict", "eshop-ordering.order.wrong-status", {
            detail: "Order SO-1 is already cancelled.",
          }),
      ],
      [
        "POST",
        /\/order\/SO-2\/ship-order$/,
        () =>
          problemAnswer(403, "Forbidden", "wow.auth.forbidden", {
            detail: "Not allowed to ship SO-2.",
          }),
      ],
    ]);
    renderShop("/orders", ERIN, transport);
    await userEvent.click(await screen.findByRole("button", { name: "Ship SO-1" }));
    const firstProblem = await screen.findByTestId("order-problem-SO-1");
    expect(firstProblem).toHaveTextContent(/Order SO-1:.*Conflict \(409\)/);
    expect(firstProblem).toHaveTextContent("Order SO-1 is already cancelled.");

    // Shipping SO-2 does not clear SO-1's refusal, and names SO-2 under its own row.
    await userEvent.click(screen.getByRole("button", { name: "Ship SO-2" }));
    const secondProblem = await screen.findByTestId("order-problem-SO-2");
    expect(secondProblem).toHaveTextContent(/Order SO-2:.*Forbidden \(403\)/);
    expect(secondProblem).toHaveTextContent("Not allowed to ship SO-2.");
    expect(screen.getByTestId("order-problem-SO-1")).toHaveTextContent(
      "Order SO-1 is already cancelled.",
    );
  });
});

describe("the orders past one answer (#9120)", () => {
  /** `count` paid orders, two of them at each time: their ids do not follow their times. */
  function orders(count: number) {
    return Array.from({ length: count }, (_, index) =>
      snapshot(`SO-${String(index).padStart(4, "0")}`, ORDER, {
        ownerId: "alice",
        firstEventTime: 1_000 + Math.floor(((index * 37) % count) / 2),
      }),
    );
  }

  it("lists every order, newest first, page by page through the service's cursor", async () => {
    const all = orders(7);
    const { transport, received } = fakeServices([
      ["POST", /^\/eshop-ordering\/order\/snapshot\/query$/, ({ body }) => listAnswer(all, body, 3)],
    ]);
    renderShop("/orders", ERIN, transport);
    await waitFor(() => expect(screen.getAllByTestId("order")).toHaveLength(7));
    const times = screen
      .getAllByTestId("order")
      .map((row) => all.find((order) => order.aggregateId === within(row).getAllByRole("link")[0].textContent)!.firstEventTime);
    expect(times).toEqual([...times].sort((a, b) => b - a));
    const reads = received.filter((r) => r.path === "/eshop-ordering/order/snapshot/query");
    expect(reads.map((r) => (r.body as { cursor?: string }).cursor)).toEqual([
      undefined,
      "after-3",
      "after-6",
    ]);
    expect(screen.queryByText(/older ones are not/)).toBeNull();
  });

  it("says which orders it lists when the ordering says it has more and answers none", async () => {
    let reads = 0;
    const { transport } = fakeServices([
      [
        "POST",
        /^\/eshop-ordering\/order\/snapshot\/query$/,
        () => ({ json: { list: reads++ === 0 ? orders(2) : [], nextCursor: "more" } }),
      ],
    ]);
    renderShop("/orders", ERIN, transport);
    expect(await screen.findByText("The 2 newest orders are listed: older ones are not.")).toBeInTheDocument();
    expect(screen.getAllByTestId("order")).toHaveLength(2);
  });

  it("says no order is listed, not that there are none, when the ordering says it has some and answers none", async () => {
    const { transport } = fakeServices([
      [
        "POST",
        /^\/eshop-ordering\/order\/snapshot\/query$/,
        () => ({ json: { list: [], nextCursor: "more" } }),
      ],
    ]);
    renderShop("/orders", ERIN, transport);
    expect(
      await screen.findByText("No orders are listed: the ordering service says it has some."),
    ).toBeInTheDocument();
    expect(screen.queryByText("No orders")).toBeNull();
  });
});

describe("Ship after an answer was lost", () => {
  const SHIP = /ship-order$/;
  const UNKNOWN = /trying again sends the same request/i;
  const press = async (name: string) => {
    const button = await screen.findByRole("button", { name });
    await waitFor(() => expect(button).not.toHaveAttribute("aria-disabled", "true"));
    await userEvent.click(button);
  };

  it.each([
    ["the orders page", "/orders", "Ship SO-261031-1"],
    ["the order's page", "/orders/SO-261031-1", "Ship the order"],
  ])("ships from %s as the same request until it is answered", async (_page, path, ship) => {
    const { transport, sent } = loseAnswers(ordering().transport, SHIP, ["gateway", "network"]);
    renderShop(path, ERIN, transport);
    await press(ship);
    expect(await screen.findByRole("alert")).toHaveTextContent(UNKNOWN);
    for (const count of [2, 3, 4]) {
      await press(ship);
      await waitFor(() => expect(sent).toHaveLength(count));
    }
    const ids = sent.map((request) => request.id);
    expect(ids[0]).toBeTruthy();
    expect(new Set(ids.slice(0, 3)).size).toBe(1);
    expect(ids[3]).not.toBe(ids[0]);
  });

  it("is the same request on the order's page as on the orders page", async () => {
    const { transport, sent } = loseAnswers(ordering().transport, SHIP);
    renderShop("/orders", ERIN, transport);
    await press("Ship SO-261031-1");
    await screen.findByRole("alert");
    await userEvent.click(screen.getByRole("link", { name: "SO-261031-1" }));
    await press("Ship the order");
    await waitFor(() => expect(sent).toHaveLength(2));
    expect(sent[1].id).toBe(sent[0].id);
  });

  it("is another request after a refusal", async () => {
    const { transport, sent } = loseAnswers(ordering().transport, SHIP, [
      problemAnswer(409, "Conflict", "eshop-ordering.order.wrong-status"),
    ]);
    renderShop("/orders/SO-261031-1", ERIN, transport);
    await press("Ship the order");
    expect(await screen.findByRole("alert")).not.toHaveTextContent(UNKNOWN);
    await press("Ship the order");
    await waitFor(() => expect(sent).toHaveLength(2));
    expect(sent[1].id).not.toBe(sent[0].id);
  });
});
