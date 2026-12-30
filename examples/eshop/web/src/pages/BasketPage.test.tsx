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
import { CommandResultStatus, FunctionKind, Stage } from "@ahoo-wang/wow-client";
import { describe, expect, it } from "vitest";
import { CHECKOUT_TO_PAID } from "@/shop/checkout";
import checkoutToPaid from "@/test/checkout-to-paid.sse?raw";
import checkoutTwoProducts from "@/test/checkout-two-products.sse?raw";
import {
  ALICE,
  ERIN,
  fakeServices,
  holdReads,
  loseAnswers,
  problemAnswer,
  renderShop,
  result,
  snapshot,
  stateView,
} from "@/test/fakeShop";

const ITEMS = [
  { productId: "mug", unitPrice: 8.5, quantity: 2 },
  { productId: "cap", unitPrice: 12, quantity: 1 },
];

function basket(
  checkoutAnswer: Parameters<typeof fakeServices>[0][number][2],
  items = ITEMS,
  order?: { status: string; cancelReason?: string },
) {
  return fakeServices([
    // The order's state, read once a checkout's stream is over short of the paid order.
    ...(order
      ? [
          [
            "GET",
            /^\/eshop-ordering\/order\/[^/]+\/state$/,
            () => ({ json: stateView("eshop-ordering", "order", ORDER, order, "alice") }),
          ] as Parameters<typeof fakeServices>[0][number],
        ]
      : []),
    [
      "GET",
      /^\/eshop-basket\/basket\/state$/,
      () => ({
        json: stateView("eshop-basket", "basket", "alice", { checkouts: 0, items }, "alice"),
      }),
    ],
    ["POST", /checkout-basket$/, checkoutAnswer],
    // The catalog's names of the items: none, so each is shown by its id.
    [
      "POST",
      /^\/eshop-catalog\/product\/snapshot\/query$/,
      () => ({ json: { list: [], limited: false } }),
    ],
    ["POST", /(change-basket-item-quantity|remove-basket-item)$/, () => ({ json: result() })],
  ]);
}

/** The number the ordering gives the order. */
const ORDER = "SO-261031-1";

/** The results of the first `count` hops of the chain: the ordering's act on the order, numbered [ORDER]. */
function hops(count: number) {
  return CHECKOUT_TO_PAID.slice(0, count).map((step, index) =>
    result({
      context: step.hop.context ?? "eshop-basket",
      ...(step.hop.context === "eshop-ordering" ? { aggregate: "order", id: ORDER } : {}),
      hop: step.hop,
      function: {
        kind: FunctionKind.SAGA,
        context: step.hop.context ?? "eshop-basket",
        processor: "saga",
        name: `Step${index}`,
      },
    }),
  );
}

describe("the basket", () => {
  it("shows the buyer's items and their total", async () => {
    const { transport } = basket(() => ({ events: [] }));
    renderShop("/basket", ALICE, transport);
    const rows = await screen.findAllByTestId("basket-item");
    expect(rows).toHaveLength(2);
    expect(within(rows[0]).getByText("$17.00")).toBeInTheDocument();
    expect(screen.getByTestId("total")).toHaveTextContent("$29.00");
  });

  it("adds amounts on their decimal text, never in doubles (#9975)", async () => {
    const { transport } = basket(() => ({ events: [] }), [
      { productId: "pen", unitPrice: "1.115", quantity: 3 },
      { productId: "clip", unitPrice: "0.145", quantity: 3 },
    ] as unknown as typeof ITEMS);
    renderShop("/basket", ALICE, transport);
    const rows = await screen.findAllByTestId("basket-item");
    // 1.115 × 3 is 3.345; in doubles 3.3449999999999998, shown $3.34.
    expect(within(rows[0]).getByText("$3.35")).toBeInTheDocument();
    // 0.145 × 3 is 0.435; in doubles 0.43499999999999994, shown $0.43.
    expect(within(rows[1]).getByText("$0.44")).toBeInTheDocument();
    // 3.345 + 0.435 is 3.78 exactly.
    expect(screen.getByTestId("total")).toHaveTextContent("$3.78");
  });

  it("changes a quantity, and removes an item at zero", async () => {
    const { transport, received } = basket(() => ({ events: [] }));
    renderShop("/basket", ALICE, transport);
    await userEvent.click(await screen.findByRole("button", { name: "One mug more" }));
    await userEvent.click(screen.getByRole("button", { name: "One cap less" }));
    const commands = () =>
      received.filter((r) => r.method === "POST" && !r.path.endsWith("/query"));
    await waitFor(() => expect(commands()).toHaveLength(2));
    const [change, remove] = commands();
    expect(change.path).toBe("/eshop-basket/basket/change-basket-item-quantity");
    expect(change.body).toEqual({ productId: "mug", quantity: 3 });
    expect(remove.path).toBe("/eshop-basket/basket/remove-basket-item");
    expect(remove.body).toEqual({ productId: "cap" });
  });

  it("reads a basket that does not exist yet as empty", async () => {
    const { transport } = fakeServices([
      [
        "GET",
        /^\/eshop-basket\/basket\/state$/,
        () => problemAnswer(404, "Not Found", "wow.aggregate.not-found"),
      ],
    ]);
    renderShop("/basket", ALICE, transport);
    expect(await screen.findByText(/Your basket is empty/)).toBeInTheDocument();
  });

  it("does not read a missing route as an empty basket", async () => {
    // Only an aggregate that does not exist reads as absent: a route the service lacks is a problem.
    renderShop("/basket", ALICE, fakeServices([]).transport);
    expect(await screen.findByText("wow.route.not-found")).toBeInTheDocument();
  });

  it("checks out, showing each hop of the chain to the paid order", async () => {
    const { transport } = basket(() => ({ events: hops(15) }));
    renderShop("/basket", ALICE, transport);
    await userEvent.click(await screen.findByRole("button", { name: "Check out" }));
    const status = await screen.findByText(/Paid:/);
    expect(within(status).getByRole("link", { name: ORDER })).toHaveAttribute(
      "href",
      `/orders/${ORDER}`,
    );
    const steps = screen.getAllByTestId("checkout-hop");
    expect(steps).toHaveLength(15);
    expect(steps.every((step) => step.dataset.state === "reached")).toBe(true);
    expect(within(steps[14]).getByText("Step14")).toBeInTheDocument();
    expect(screen.getByText(/15 of 15 hops/)).toBeInTheDocument();
  });

  it("names the products as the catalog does, and keeps the keyboard's place (UI-55, UI-59)", async () => {
    const { transport } = fakeServices([
      [
        "GET",
        /^\/eshop-basket\/basket\/state$/,
        () => ({
          json: stateView("eshop-basket", "basket", "alice", { checkouts: 0, items: ITEMS }, "alice"),
        }),
      ],
      [
        "POST",
        /^\/eshop-catalog\/product\/snapshot\/query$/,
        () => ({
          json: {
            list: [snapshot("mug", { name: "Wow mug", price: 8.5, status: "PUBLISHED" })],
            limited: false,
          },
        }),
      ],
      ["POST", /change-basket-item-quantity$/, () => ({ json: result() })],
    ]);
    renderShop("/basket", ALICE, transport);
    const more = await screen.findByRole("button", { name: "One Wow mug more" });
    // A product the catalog does not name is shown by its id.
    expect(screen.getByRole("button", { name: "One cap more" })).toBeInTheDocument();
    more.focus();
    await userEvent.keyboard("{Enter}");
    expect(more).toHaveFocus();
  });

  it("offers no checkout of an empty basket (UI-53)", async () => {
    const { transport } = basket(() => ({ events: [] }), []);
    renderShop("/basket", ALICE, transport);
    expect(await screen.findByText(/Your basket is empty/)).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Check out" })).toBeDisabled();
  });

  it("groups a basket of two products' results by hop and function, not by their place in the stream (UI-45)", async () => {
    // What the services streamed for alice's order of a mug and a cap in a
    // local run (EshopLocal): 19 results for 15 hops, since the order
    // reserves, and confirms, each of its two products.
    const { transport } = basket(() => ({ stream: checkoutTwoProducts }));
    renderShop("/basket", ALICE, transport);
    await userEvent.click(await screen.findByRole("button", { name: "Check out" }));
    expect(await screen.findByText(/Paid:/)).toBeInTheDocument();
    expect(screen.getByText(/15 of 15 hops/)).toBeInTheDocument();
    const steps = screen.getAllByTestId("checkout-hop");
    expect(steps.map((step) => step.dataset.state)).toEqual(Array(15).fill("reached"));
    const badges = (index: number) =>
      within(steps[index]).queryAllByText(/./, { selector: "[data-slot=badge]" }).map((b) => b.textContent);
    expect(badges(6)).toEqual(["ReserveStock ×2"]);
    expect(badges(7)).toEqual(["onReserveCommitted ×2"]);
    expect(badges(8)).toEqual(["ConfirmOrderStock ×2"]);
    expect(badges(9)).toEqual(["onOrderStockConfirmed ×2"]);
    expect(badges(10)).toEqual(["RequestPayment"]);
    expect(badges(12)).toEqual(["ConfirmPayment"]);
    expect(badges(14)).toEqual(["PayOrder"]);
  });

  it("starts afresh for another user: nothing of the last one's checkout shows (UI-46)", async () => {
    const { transport } = basket(() => ({ stream: checkoutToPaid }));
    renderShop("/basket", ALICE, transport);
    await userEvent.click(await screen.findByRole("button", { name: "Check out" }));
    expect(await screen.findByText(/Paid:/)).toBeInTheDocument();
    await userEvent.selectOptions(screen.getByRole("combobox", { name: "User" }), "bob");
    await screen.findByText("The basket of bob, from the basket service.");
    expect(screen.queryByText(/Paid:/)).not.toBeInTheDocument();
    expect(screen.queryAllByTestId("checkout-hop")).toHaveLength(0);
  });

  it("checks out on the stream as the services wrote it, every hop reached", async () => {
    // The 15 results the services streamed for alice's checkout in an
    // end-to-end run, byte for byte, each `succeeded` as Wow spells it on the
    // wire. The results of `hops` come from the client's own constants, so they
    // cannot tell when the page and the server spell a status apart.
    const { transport } = basket(() => ({ stream: checkoutToPaid }));
    renderShop("/basket", ALICE, transport);
    await userEvent.click(await screen.findByRole("button", { name: "Check out" }));
    expect(await screen.findByText(/Paid:/)).toBeInTheDocument();
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
    // The order by the number the ordering gave it, which the order's hops name.
    expect(screen.getByRole("link", { name: ORDER })).toHaveAttribute("href", `/orders/${ORDER}`);
    const steps = screen.getAllByTestId("checkout-hop");
    expect(steps.map((step) => step.dataset.state)).toEqual(Array(15).fill("reached"));
    expect(within(steps[14]).getByText("PayOrder")).toBeInTheDocument();
    expect(screen.getByText(/15 of 15 hops/)).toBeInTheDocument();
  });

  it("shows a status the client does not know as itself, never as a failure", async () => {
    // The same stream from a server that spells its statuses otherwise: the
    // page stops at the first hop, which it cannot read as success, and says
    // what the server sent.
    const stream = checkoutToPaid.replaceAll('"status":"succeeded"', '"status":"SUCCEEDED"');
    const { transport } = basket(() => ({ stream }));
    renderShop("/basket", ALICE, transport);
    await userEvent.click(await screen.findByRole("button", { name: "Check out" }));
    expect(await screen.findByRole("alert")).toHaveTextContent('Unknown status "SUCCEEDED"');
    expect(screen.queryByText("Failed")).not.toBeInTheDocument();
    expect(screen.queryByText(/Paid:/)).not.toBeInTheDocument();
    const steps = screen.getAllByTestId("checkout-hop");
    expect(steps[0].dataset.state).toBe("unknown");
    expect(steps[1].dataset.state).toBe("not-reached");
    expect(screen.getByText(/1 of 15 hops/)).toBeInTheDocument();
  });

  it("says when the chain ends short of the paid order, as the server says", async () => {
    // A declined payment: OrderPaymentSaga.onPaymentSucceeded sends nothing, and the chain ends there (D212).
    const events = hops(14);
    events[13] = {
      ...events[13],
      chainEnded: true,
      pending: [CHECKOUT_TO_PAID[14].hop],
    };
    const { transport } = basket(() => ({ events }), ITEMS, { status: "CANCELLED" });
    renderShop("/basket", ALICE, transport);
    await userEvent.click(await screen.findByRole("button", { name: "Check out" }));
    expect(
      await screen.findByText("The payment was declined, and order", { exact: false }),
    ).toHaveTextContent(`The payment was declined, and order ${ORDER} was cancelled.`);
    expect(
      screen.getByText(
        /The chain ended at handled\(eshop-payment\/OrderPaymentSaga\.onPaymentSucceeded\) without paying the order: Step13 sent no further command/,
      ),
    ).toBeInTheDocument();
    expect(screen.getByText(/committed\(eshop-ordering\) will not come/)).toBeInTheDocument();
    expect(screen.queryByText(/Paid:/)).not.toBeInTheDocument();
    expect(screen.getByRole("link", { name: ORDER })).toBeInTheDocument();
    const steps = screen.getAllByTestId("checkout-hop");
    expect(steps[13].dataset.state).toBe("reached");
    expect(steps[14].dataset.state).toBe("not-reached");
  });

  it("shows the ended chain and polls until a declined order settles to cancelled (#10965)", async () => {
    const events = hops(14);
    events[13] = {
      ...events[13],
      chainEnded: true,
      pending: [CHECKOUT_TO_PAID[14].hop],
    };
    let reads = 0;
    let releaseCancelled!: () => void;
    const cancelledReady = new Promise<void>((resolve) => {
      releaseCancelled = resolve;
    });
    const base = basket(() => ({ events }));
    const transport: typeof fetch = async (input, init = {}) => {
      const url = new URL(
        String(input instanceof Request ? input.url : input),
        "http://shop",
      );
      if (init.method === "GET" && /^\/eshop-ordering\/order\/[^/]+\/state$/.test(url.pathname)) {
        reads += 1;
        if (reads === 1) {
          return new Response(
            JSON.stringify(
              stateView("eshop-ordering", "order", ORDER, { status: "STOCK_CONFIRMED" }, "alice"),
            ),
            { status: 200, headers: { "content-type": "application/json" } },
          );
        }
        await cancelledReady;
        return new Response(
          JSON.stringify(
            stateView(
              "eshop-ordering",
              "order",
              ORDER,
              { status: "CANCELLED", cancelReason: "Payment declined" },
              "alice",
            ),
          ),
          { status: 200, headers: { "content-type": "application/json" } },
        );
      }
      return base.transport(input, init);
    };
    renderShop("/basket", ALICE, transport);
    await userEvent.click(await screen.findByRole("button", { name: "Check out" }));
    // Immediately after the stream ends (before async CancelOrder commits), the UI shows
    // the factual chain-ended explanation and current order status, without claiming cancelled/declined yet.
    expect(
      await screen.findByText(
        /The chain ended at handled\(eshop-payment\/OrderPaymentSaga\.onPaymentSucceeded\) without paying the order: Step13 sent no further command/,
      ),
    ).toBeInTheDocument();
    expect(screen.getByText(/committed\(eshop-ordering\) will not come/)).toBeInTheDocument();
    expect(screen.getByRole("status")).toHaveTextContent(
      `Order ${ORDER} is awaiting its payment.`,
    );
    expect(screen.queryByText(/declined|cancelled/i)).not.toBeInTheDocument();

    // Once CancelOrder commits, the poll refreshes the order state to CANCELLED and stops.
    await waitFor(() => expect(reads).toBe(2));
    releaseCancelled();
    expect(
      await screen.findByText("The payment was declined, and order", { exact: false }),
    ).toHaveTextContent(
      `The payment was declined, and order ${ORDER} was cancelled: Payment declined.`,
    );
    expect(
      screen.getByText(/\(a declined payment cancels the order\)/),
    ).toBeInTheDocument();
    expect(reads).toBe(2);
  });

  it("aborts ended-order polling when unmounted (#10965)", async () => {
    const events = hops(14);
    events[13] = {
      ...events[13],
      chainEnded: true,
      pending: [CHECKOUT_TO_PAID[14].hop],
    };
    let reads = 0;
    let pollSignal: AbortSignal | undefined;
    const base = basket(() => ({ events }));
    const transport: typeof fetch = async (input, init = {}) => {
      const url = new URL(
        String(input instanceof Request ? input.url : input),
        "http://shop",
      );
      if (init.method === "GET" && /^\/eshop-ordering\/order\/[^/]+\/state$/.test(url.pathname)) {
        reads += 1;
        if (reads === 1) {
          return new Response(
            JSON.stringify(
              stateView("eshop-ordering", "order", ORDER, { status: "STOCK_CONFIRMED" }, "alice"),
            ),
            { status: 200, headers: { "content-type": "application/json" } },
          );
        }
        pollSignal = init.signal ?? undefined;
        return await new Promise<Response>((_resolve, reject) => {
          init.signal?.addEventListener(
            "abort",
            () => reject(new DOMException("Aborted", "AbortError")),
            { once: true },
          );
        });
      }
      return base.transport(input, init);
    };
    const { unmount } = renderShop("/basket", ALICE, transport);
    await userEvent.click(await screen.findByRole("button", { name: "Check out" }));
    await waitFor(() => expect(pollSignal).toBeDefined());
    expect(pollSignal?.aborted).toBe(false);
    unmount();
    expect(pollSignal?.aborted).toBe(true);
  });

  it("recovers from a failed initial read and transient poll error, and skips ended wording when already paid (#10965)", async () => {
    const events = hops(14);
    events[13] = {
      ...events[13],
      chainEnded: true,
      pending: [CHECKOUT_TO_PAID[14].hop],
    };
    let reads = 0;
    const base = basket(() => ({ events }));
    const transport: typeof fetch = async (input, init = {}) => {
      const url = new URL(
        String(input instanceof Request ? input.url : input),
        "http://shop",
      );
      if (init.method === "GET" && /^\/eshop-ordering\/order\/[^/]+\/state$/.test(url.pathname)) {
        reads += 1;
        // Read 1 (initial) fails, read 2 (poll 1) fails transiently, read 3 returns STOCK_CONFIRMED,
        // read 4 returns STOCK_CONFIRMED unchanged, read 5 settles to CANCELLED.
        if (reads <= 2) {
          return new Response(JSON.stringify({ status: 503 }), {
            status: 503,
            headers: { "content-type": "application/json" },
          });
        }
        const status = reads < 5 ? "STOCK_CONFIRMED" : "CANCELLED";
        return new Response(
          JSON.stringify(stateView("eshop-ordering", "order", ORDER, { status }, "alice")),
          { status: 200, headers: { "content-type": "application/json" } },
        );
      }
      return base.transport(input, init);
    };
    const { unmount } = renderShop("/basket", ALICE, transport);
    await userEvent.click(await screen.findByRole("button", { name: "Check out" }));
    expect(
      await screen.findByText(
        "The payment was declined, and order",
        { exact: false },
        { timeout: 3_000 },
      ),
    ).toHaveTextContent(`The payment was declined, and order ${ORDER} was cancelled.`);
    expect(reads).toBe(5);
    unmount();

    // An ended chain whose order is already PAID shows only its paid status, never "without paying the order".
    const paid = basket(() => ({ events }), ITEMS, { status: "PAID" });
    renderShop("/basket", ALICE, paid.transport);
    await userEvent.click(await screen.findByRole("button", { name: "Check out" }));
    expect(await screen.findByText(/is paid\./)).toHaveTextContent(
      `Order ${ORDER} is paid.`,
    );
    expect(screen.queryByText(/without paying the order/)).not.toBeInTheDocument();
  });

  it("stops ended-order polling after consecutive read failures and aborts an in-flight poll on a new checkout (#10965)", async () => {
    const events = hops(14);
    events[13] = {
      ...events[13],
      chainEnded: true,
      pending: [CHECKOUT_TO_PAID[14].hop],
    };
    let reads = 0;
    const base = basket(() => ({ events }));
    const failTransport: typeof fetch = async (input, init = {}) => {
      const url = new URL(
        String(input instanceof Request ? input.url : input),
        "http://shop",
      );
      if (init.method === "GET" && /^\/eshop-ordering\/order\/[^/]+\/state$/.test(url.pathname)) {
        reads += 1;
        return new Response(JSON.stringify({ status: 503 }), {
          status: 503,
          headers: { "content-type": "application/json" },
        });
      }
      return base.transport(input, init);
    };
    const first = renderShop("/basket", ALICE, failTransport);
    await userEvent.click(await screen.findByRole("button", { name: "Check out" }));
    // Initial read (1) + 3 consecutive failed polls (2, 3, 4), then polling stops.
    await waitFor(() => expect(reads).toBe(4), { timeout: 3_000 });
    await new Promise((resolve) => setTimeout(resolve, 260));
    expect(reads).toBe(4);
    first.unmount();

    // Starting a new checkout while a poll is held aborts the old poll signal.
    let checkoutAttempt = 0;
    let pollReads = 0;
    let heldPollSignal: AbortSignal | undefined;
    const retryBase = basket(() =>
      checkoutAttempt++ === 0 ? { events } : { events: hops(15) },
    );
    const retryTransport: typeof fetch = async (input, init = {}) => {
      const url = new URL(
        String(input instanceof Request ? input.url : input),
        "http://shop",
      );
      if (init.method === "GET" && /^\/eshop-ordering\/order\/[^/]+\/state$/.test(url.pathname)) {
        pollReads += 1;
        if (pollReads === 1) {
          return new Response(
            JSON.stringify(
              stateView("eshop-ordering", "order", ORDER, { status: "STOCK_CONFIRMED" }, "alice"),
            ),
            { status: 200, headers: { "content-type": "application/json" } },
          );
        }
        heldPollSignal = init.signal ?? undefined;
        return await new Promise<Response>((_resolve, reject) => {
          init.signal?.addEventListener(
            "abort",
            () => reject(new DOMException("Aborted", "AbortError")),
            { once: true },
          );
        });
      }
      return retryBase.transport(input, init);
    };
    renderShop("/basket", ALICE, retryTransport);
    await userEvent.click(await screen.findByRole("button", { name: "Check out" }));
    await waitFor(() => expect(heldPollSignal).toBeDefined());
    expect(heldPollSignal?.aborted).toBe(false);
    await userEvent.click(screen.getByRole("button", { name: "Check out" }));
    expect(heldPollSignal?.aborted).toBe(true);
    expect(await screen.findByText(/Paid:/)).toBeInTheDocument();
  });

  it("marks the hop that was rejected, with its code", async () => {
    const rejected = result({
      context: "eshop-ordering",
      hop: CHECKOUT_TO_PAID[2].hop,
      status: CommandResultStatus.REJECTED,
      error: { code: "eshop-ordering.order.empty", message: "No items" },
    });
    const { transport } = basket(() => ({ events: [...hops(2), rejected] }));
    renderShop("/basket", ALICE, transport);
    await userEvent.click(await screen.findByRole("button", { name: "Check out" }));
    expect(await screen.findByText("eshop-ordering.order.empty")).toBeInTheDocument();
    // The ordering refused the order itself: no order was created, so none is numbered or named.
    expect(screen.queryByRole("status")).not.toBeInTheDocument();
    const steps = screen.getAllByTestId("checkout-hop");
    expect(steps[2].dataset.state).toBe("failed");
    expect(steps[3].dataset.state).toBe("not-reached");
  });

  it("names the order that a rejected reservation cancels, by its number", async () => {
    const rejected = result({
      context: "eshop-inventory",
      aggregate: "stock",
      hop: CHECKOUT_TO_PAID[6].hop,
      status: CommandResultStatus.REJECTED,
      error: { code: "eshop-inventory.stock.insufficient", message: "Short" },
    });
    const { transport } = basket(() => ({ events: [...hops(6), rejected] }), ITEMS, {
      status: "CANCELLED",
    });
    renderShop("/basket", ALICE, transport);
    await userEvent.click(await screen.findByRole("button", { name: "Check out" }));
    expect(await screen.findByText("eshop-inventory.stock.insufficient")).toBeInTheDocument();
    expect(await screen.findByRole("status")).toHaveTextContent(
      `Order ${ORDER} was cancelled.`,
    );
    expect(screen.getAllByTestId("checkout-hop")[6].dataset.state).toBe("failed");
  });

  it("says a wait that ran out of time as still in progress, not cancelled (#9974)", async () => {
    const timeout = result({
      context: "eshop-payment",
      aggregate: "payment",
      hop: CHECKOUT_TO_PAID[11].hop,
      status: CommandResultStatus.FAILED,
      error: { code: "wow.wait.timeout", message: "The wait ran out of time" },
    });
    // The gateway answers after the wait: the order is still awaiting its payment.
    const { transport } = basket(() => ({ events: [...hops(11), timeout] }), ITEMS, {
      status: "STOCK_CONFIRMED",
    });
    renderShop("/basket", ALICE, transport);
    await userEvent.click(await screen.findByRole("button", { name: "Check out" }));
    expect(await screen.findByText(/is still in progress/)).toHaveTextContent(
      `Order ${ORDER} is still in progress`,
    );
    expect(screen.queryByText(/cancelled|declined/)).not.toBeInTheDocument();
  });

  it("says what the order's state says after a failed hop, not cancelled (#9974)", async () => {
    const failed = result({
      context: "eshop-inventory",
      aggregate: "stock",
      hop: CHECKOUT_TO_PAID[6].hop,
      status: CommandResultStatus.FAILED,
      error: { code: "eshop-inventory.unavailable", message: "Down" },
    });
    const { transport } = basket(() => ({ events: [...hops(6), failed] }), ITEMS, {
      status: "AWAITING_VALIDATION",
    });
    renderShop("/basket", ALICE, transport);
    await userEvent.click(await screen.findByRole("button", { name: "Check out" }));
    expect(await screen.findByText(/awaiting its stock/)).toHaveTextContent(
      `Order ${ORDER} is awaiting its stock.`,
    );
    expect(screen.queryByText(/cancelled/)).not.toBeInTheDocument();
  });

  it("keeps the hops reached when the stream is lost, and checks out again as the same request (#9974, #10691)", async () => {
    // Three hops, the order's among them, and no `end`: the outcome is unknown.
    const lost = hops(3)
      .map(
        (event, index) =>
          `id:${index}\nevent:${event.hop.stage.toLowerCase()}\ndata:${JSON.stringify(event)}\n\n`,
      )
      .join("");
    let sent = 0;
    const { transport, received } = basket(() =>
      sent++ === 0
        ? { stream: lost }
        : { events: [{ ...hops(1)[0], duplicate: true }] },
    );
    renderShop("/basket", ALICE, transport);
    await userEvent.click(await screen.findByRole("button", { name: "Check out" }));
    const again = await screen.findByRole("button", {
      name: "Check out again as the same request",
    });
    expect(screen.getByText("wow.command.unknown")).toBeInTheDocument();
    expect(screen.getByRole("link", { name: ORDER })).toBeInTheDocument();
    expect(screen.getByText(/3 of 15 hops/)).toBeInTheDocument();
    await userEvent.click(again);
    const status = await screen.findByRole("status");
    expect(status).toHaveTextContent(/already checked out/i);
    expect(within(status).getByRole("link", { name: /orders/i })).toHaveAttribute(
      "href",
      "/orders",
    );
    const checkouts = received.filter((r) => r.path.endsWith("checkout-basket"));
    expect(checkouts).toHaveLength(2);
    expect(checkouts[1].headers["wow-request-id"]).toBe(
      checkouts[0].headers["wow-request-id"],
    );
  });

  it("offers the same request when the connection is lost before the checkout response begins (#10691)", async () => {
    let attempts = 0;
    const base = basket(() => ({ events: hops(15) }));
    const transport: typeof fetch = async (input, init = {}) => {
      const url = new URL(
        String(input instanceof Request ? input.url : input),
        "http://shop",
      );
      if (init.method === "POST" && /checkout-basket$/.test(url.pathname)) {
        attempts += 1;
        if (attempts === 1) throw new TypeError("Failed to fetch");
      }
      return base.transport(input, init);
    };
    renderShop("/basket", ALICE, transport);
    await userEvent.click(await screen.findByRole("button", { name: "Check out" }));
    const again = await screen.findByRole("button", {
      name: "Check out again as the same request",
    });
    expect(screen.getByText("wow.command.unknown")).toBeInTheDocument();
    await userEvent.click(again);
    expect(await screen.findByText(/Paid:/)).toBeInTheDocument();
    expect(attempts).toBe(2);
  });

  it.each([
    ["a gateway in the service's place", "Request.Invalid", { status: 400, json: { code: "Request.Invalid" } }],
    [
      "admission",
      "wow.command.invalid",
      problemAnswer(400, "Command invalid", "wow.command.invalid", {
        retry: "none",
        result: result({
          status: CommandResultStatus.REJECTED,
          hop: { stage: Stage.ACCEPTED, context: "eshop-basket" },
        }),
      }),
    ],
    // The stream's head is out once the command is accepted: what comes after is its last result.
    [
      "a stream that ends in a refusal at admission",
      "wow.command.malformed",
      {
        events: [
          result({
            status: CommandResultStatus.REJECTED,
            hop: { stage: Stage.ACCEPTED, context: "eshop-basket" },
            error: { code: "wow.command.malformed", message: "Not read" },
          }),
        ],
      },
    ],
    [
      "a stream that ends unknown",
      "wow.command.unknown",
      {
        events: [
          result({
            status: CommandResultStatus.FAILED,
            hop: CHECKOUT_TO_PAID[0].hop,
            error: { code: "wow.command.unknown", message: "Not known" },
          }),
        ],
      },
    ],
    [
      "a stream that ends at a store out of reach",
      "wow.storage.unavailable",
      {
        events: [
          result({
            status: CommandResultStatus.FAILED,
            hop: CHECKOUT_TO_PAID[0].hop,
            error: { code: "wow.storage.unavailable", message: "Not reached" },
          }),
        ],
      },
    ],
  ])("keeps the request of a lost checkout when %s answers (#10541, #10749)", async (_who, code, answer) => {
    const lost = hops(3)
      .map((event) => `event:${event.hop.stage.toLowerCase()}\ndata:${JSON.stringify(event)}\n\n`)
      .join("");
    const answers: ReturnType<Parameters<typeof basket>[0]>[] = [
      { stream: lost },
      answer,
      { events: hops(15) },
    ];
    const { transport, received } = basket(() => answers.shift()!);
    renderShop("/basket", ALICE, transport);
    await userEvent.click(await screen.findByRole("button", { name: "Check out" }));
    const sameRequest = { name: "Check out again as the same request" };
    await userEvent.click(await screen.findByRole("button", sameRequest));
    expect(await screen.findByText(code)).toBeInTheDocument();
    await userEvent.click(await screen.findByRole("button", sameRequest));
    expect(await screen.findByText(/Paid:/)).toBeInTheDocument();
    const ids = received
      .filter((r) => r.path.endsWith("checkout-basket"))
      .map((r) => r.headers["wow-request-id"]);
    expect(ids).toHaveLength(3);
    expect(new Set(ids).size).toBe(1);
  });

  it("offers the same request after a first checkout whose stream ends unknown (#10749)", async () => {
    const answers: ReturnType<Parameters<typeof basket>[0]>[] = [
      {
        events: [
          result({
            status: CommandResultStatus.FAILED,
            hop: CHECKOUT_TO_PAID[0].hop,
            requestId: "checkout-1",
            error: { code: "wow.command.unknown", message: "Not known" },
          }),
        ],
      },
      { events: hops(15) },
    ];
    const { transport, received } = basket(() => answers.shift()!);
    renderShop("/basket", ALICE, transport);
    await userEvent.click(await screen.findByRole("button", { name: "Check out" }));
    await userEvent.click(
      await screen.findByRole("button", { name: "Check out again as the same request" }),
    );
    expect(await screen.findByText(/Paid:/)).toBeInTheDocument();
    const [, again] = received.filter((r) => r.path.endsWith("checkout-basket"));
    expect(again.headers["wow-request-id"]).toBe("checkout-1");
  });

  it.each([
    [
      "a status of a later release",
      { ...hops(1)[0], status: "deferred" as CommandResultStatus },
    ],
    [
      "a wait that ran out before the commit",
      result({
        status: CommandResultStatus.FAILED,
        hop: { stage: Stage.ACCEPTED, context: "eshop-basket" },
        requestId: "checkout-1",
        error: { code: "wow.wait.timeout", message: "Not in time" },
      }),
    ],
  ])("offers the same request after a checkout and its retry that end with %s (#10749)", async (_what, last) => {
    const answers: ReturnType<Parameters<typeof basket>[0]>[] = [
      { events: [last] },
      { events: [last] },
      { events: hops(15) },
    ];
    const { transport, received } = basket(() => answers.shift()!);
    renderShop("/basket", ALICE, transport);
    await userEvent.click(await screen.findByRole("button", { name: "Check out" }));
    const sameRequest = { name: "Check out again as the same request" };
    await userEvent.click(await screen.findByRole("button", sameRequest));
    await userEvent.click(await screen.findByRole("button", sameRequest));
    expect(await screen.findByText(/Paid:/)).toBeInTheDocument();
    const [, ...again] = received.filter((r) => r.path.endsWith("checkout-basket"));
    expect(again.map((r) => r.headers["wow-request-id"])).toEqual([last.requestId, last.requestId]);
  });

  it("offers no second checkout once a retry reached its commit, though its wait ran out", async () => {
    const lost = hops(1)
      .map((event) => `event:${event.hop.stage.toLowerCase()}\ndata:${JSON.stringify(event)}\n\n`)
      .join("");
    const timedOut = result({
      status: CommandResultStatus.FAILED,
      hop: CHECKOUT_TO_PAID[2].hop,
      error: { code: "wow.wait.timeout", message: "Not in time" },
    });
    const answers: ReturnType<Parameters<typeof basket>[0]>[] = [
      { stream: lost },
      { events: [...hops(2), timedOut] },
    ];
    const { transport } = basket(() => answers.shift()!);
    renderShop("/basket", ALICE, transport);
    await userEvent.click(await screen.findByRole("button", { name: "Check out" }));
    const sameRequest = { name: "Check out again as the same request" };
    await userEvent.click(await screen.findByRole("button", sameRequest));
    expect(await screen.findByText("wow.wait.timeout")).toBeInTheDocument();
    expect(screen.queryByRole("button", sameRequest)).toBeNull();
  });

  it("keeps the request of a first checkout lost before its first hop (#10541)", async () => {
    const answers: ReturnType<Parameters<typeof basket>[0]>[] = [
      { status: 502, json: { code: "BAD_GATEWAY" } },
      { events: hops(15) },
    ];
    const { transport, received } = basket(() => answers.shift()!);
    renderShop("/basket", ALICE, transport);
    await userEvent.click(await screen.findByRole("button", { name: "Check out" }));
    await userEvent.click(
      await screen.findByRole("button", { name: "Check out again as the same request" }),
    );
    expect(await screen.findByText(/Paid:/)).toBeInTheDocument();
    const ids = received
      .filter((r) => r.path.endsWith("checkout-basket"))
      .map((r) => r.headers["wow-request-id"]);
    expect(ids).toHaveLength(2);
    expect(new Set(ids).size).toBe(1);
  });

  it("shows the problem of a checkout refused at admission", async () => {
    const { transport } = basket(
      () =>
        problemAnswer(422, "Unprocessable Content", "eshop-basket.basket.empty", {
          detail: "An empty basket cannot be checked out.",
        }),
    );
    renderShop("/basket", ALICE, transport);
    await userEvent.click(await screen.findByRole("button", { name: "Check out" }));
    expect(await screen.findByText("eshop-basket.basket.empty")).toBeInTheDocument();
    expect(screen.getByText("Unprocessable Content (422)")).toBeInTheDocument();
    expect(screen.queryAllByTestId("checkout-hop")).toHaveLength(0);
  });

  it("is a buyer's page", async () => {
    renderShop("/basket", ERIN, fakeServices([]).transport);
    expect(await screen.findByText("Baskets are the buyers'")).toBeInTheDocument();
  });

  it("aborts an in-flight checkout stream when unmounted", async () => {
    let checkoutSignal: AbortSignal | undefined;
    const base = basket(() => ({ events: [] }));
    const transport: typeof fetch = async (input, init = {}) => {
      const url = new URL(
        String(input instanceof Request ? input.url : input),
        "http://shop",
      );
      if (init.method === "POST" && /checkout-basket$/.test(url.pathname)) {
        checkoutSignal = init.signal ?? undefined;
        return await new Promise<Response>((_resolve, reject) => {
          init.signal?.addEventListener(
            "abort",
            () => reject(new DOMException("Aborted", "AbortError")),
            { once: true },
          );
        });
      }
      return base.transport(input, init);
    };
    const { unmount } = renderShop("/basket", ALICE, transport);
    await userEvent.click(await screen.findByRole("button", { name: "Check out" }));
    await waitFor(() => expect(checkoutSignal).toBeDefined());
    expect(checkoutSignal?.aborted).toBe(false);
    unmount();
    expect(checkoutSignal?.aborted).toBe(true);
  });
});

describe("the basket after an answer was lost", () => {
  const CHECKOUT = /checkout-basket$/;
  const SAME_REQUEST = { name: "Check out again as the same request" };
  const checkOut = async () =>
    userEvent.click(await screen.findByRole("button", { name: "Check out" }));

  /** The first `count` hops as a stream, and no `end` after them. */
  const cut = (count: number) =>
    hops(count)
      .map((event) => `event:${event.hop.stage.toLowerCase()}\ndata:${JSON.stringify(event)}\n\n`)
      .join("");

  it("checks the same basket out as the same request, from the main button too, until it is settled", async () => {
    const { transport, sent } = loseAnswers(basket(() => ({ events: hops(15) })).transport, CHECKOUT);
    renderShop("/basket", ALICE, transport);
    await checkOut();
    await screen.findByRole("button", SAME_REQUEST);
    await checkOut();
    expect(await screen.findByText(/Paid:/)).toBeInTheDocument();
    expect(screen.queryByRole("button", SAME_REQUEST)).toBeNull();
    await checkOut();
    await waitFor(() => expect(sent).toHaveLength(3));
    expect(sent[0].id).toBeTruthy();
    expect(sent[1].id).toBe(sent[0].id);
    expect(sent[2].id).not.toBe(sent[0].id);
  });

  it("checks a basket that changed out as another request", async () => {
    const items = [...ITEMS];
    const { transport, sent } = loseAnswers(basket(() => ({ events: hops(15) }), items).transport, CHECKOUT);
    renderShop("/basket", ALICE, transport);
    await screen.findByRole("button", { name: "Check out" });
    items.push({ productId: "pen", unitPrice: 1, quantity: 1 });
    await checkOut();
    await screen.findByRole("button", SAME_REQUEST);
    await waitFor(() => expect(screen.getAllByTestId("basket-item")).toHaveLength(3));
    await checkOut();
    await waitFor(() => expect(sent).toHaveLength(2));
    expect(sent[1].id).not.toBe(sent[0].id);
  });

  it.each([
    ["before its first hop", 0],
    ["after its order was submitted", 3],
  ])("keeps the checkout of a buyer who left the page %s", async (_when, reached) => {
    const base = basket(() => ({ events: hops(15) }));
    let streams = 0;
    const { transport, sent } = loseAnswers(
      async (input, init = {}) => {
        if (!CHECKOUT.test(String(input)) || streams++ > 0) return base.transport(input, init);
        // The stream goes on until the page stops reading it.
        const body = new ReadableStream<Uint8Array>({
          start: (controller) => controller.enqueue(new TextEncoder().encode(`:open\n\n${cut(reached)}`)),
        });
        return new Response(body, { headers: { "Content-Type": "text/event-stream" } });
      },
      CHECKOUT,
      [],
    );
    renderShop("/basket", ALICE, transport);
    await checkOut();
    await waitFor(() => expect(streams).toBe(1));
    if (reached > 0) await screen.findByText(new RegExp(`${reached} of 15 hops`));
    await userEvent.click(screen.getByRole("link", { name: "Orders" }));
    await userEvent.click(screen.getByRole("link", { name: "Basket" }));
    expect(await screen.findByRole("button", SAME_REQUEST)).toBeInTheDocument();
    await checkOut();
    expect(await screen.findByText(/Paid:/)).toBeInTheDocument();
    expect(sent).toHaveLength(2);
    expect(sent[1].id).toBe(sent[0].id);
  });

  it("falls back to the id it sent when the result that leaves the outcome unknown names none", async () => {
    const unknown = result({
      status: CommandResultStatus.FAILED,
      hop: CHECKOUT_TO_PAID[0].hop,
      error: { code: "wow.command.unknown", message: "Not known" },
    });
    const answers: ReturnType<Parameters<typeof basket>[0]>[] = [
      { events: [{ ...unknown, requestId: "" }] },
      { events: hops(15) },
    ];
    const { transport, sent } = loseAnswers(basket(() => answers.shift()!).transport, CHECKOUT, []);
    renderShop("/basket", ALICE, transport);
    await checkOut();
    await userEvent.click(await screen.findByRole("button", SAME_REQUEST));
    expect(await screen.findByText(/Paid:/)).toBeInTheDocument();
    expect(sent[0].id).toBeTruthy();
    expect(sent[1].id).toBe(sent[0].id);
  });

  it("changes a quantity as the same request until it is answered, and a removal as another", async () => {
    const { transport, sent } = loseAnswers(
      basket(() => ({ events: [] })).transport,
      /(change-basket-item-quantity|remove-basket-item)$/,
      ["gateway", "network", "gateway", "gateway"],
    );
    renderShop("/basket", ALICE, transport);
    const press = async (name: string) => {
      const count = sent.length;
      const button = await screen.findByRole("button", { name });
      await waitFor(() => expect(button).toHaveAttribute("aria-disabled", "false"));
      await userEvent.click(button);
      await waitFor(() => expect(sent).toHaveLength(count + 1));
    };
    await press("One mug more");
    // The change was lost before the service, so the row still shows 2 and the next press says the same.
    expect(await screen.findByRole("alert")).toHaveTextContent(
      /if it did not change, pressing again sends the same request/i,
    );
    await press("One mug more");
    await press("Remove mug");
    // A removal says the same whatever the row shows.
    expect(await screen.findByRole("alert")).toHaveTextContent(/no need to check before sending it again/i);
    await press("One mug more");
    await press("One mug more");
    await press("One mug more");
    const ids = sent.map((request) => request.id);
    expect(ids[1]).toBe(ids[0]);
    // The removal says something else, and the change after it is not the one before it.
    expect(new Set([ids[0], ids[2], ids[3]]).size).toBe(3);
    expect(ids[4]).toBe(ids[3]);
    expect(ids[5]).not.toBe(ids[4]);
  });

  it.each([
    ["One mug more", 2, 3, 4],
    ["One mug less", 3, 2, 1],
  ])("asks to check the row before pressing %s again, as the lost change may show in it", async (name, from, to, next) => {
    const CHANGE = /change-basket-item-quantity$/;
    const items = [{ productId: "mug", unitPrice: 8.5, quantity: from }];
    const { transport, sent } = loseAnswers(basket(() => ({ events: [] }), items).transport, CHANGE);
    // The service carries each change out; the gateway loses the first one's answer.
    renderShop("/basket", ALICE, async (input, init = {}) => {
      if (CHANGE.test(String(input))) items[0].quantity = JSON.parse(String(init.body)).quantity;
      return transport(input, init);
    });
    await userEvent.click(await screen.findByRole("button", { name }));
    const alert = await screen.findByRole("alert");
    await waitFor(() => expect(screen.getByTestId("quantity")).toHaveTextContent(String(to)));
    expect(alert).toHaveTextContent(
      "Check the current state before pressing again: if it did not change, pressing again sends the same request.",
    );
    expect(alert).not.toHaveTextContent(/no need to check|trying again sends the same request|never carried out twice/i);
    // Why it asks: from the row as it is now, the same press is another request and changes the quantity again.
    const button = screen.getByRole("button", { name });
    await waitFor(() => expect(button).toHaveAttribute("aria-disabled", "false"));
    await userEvent.click(button);
    await waitFor(() => expect(screen.getByTestId("quantity")).toHaveTextContent(String(next)));
    expect(sent).toHaveLength(2);
    expect(sent[1].id).not.toBe(sent[0].id);
  });

  it.each([
    ["is another request once a checkout emptied the basket", { events: hops(15) }, false],
    ["is another request once a checkout whose stream was lost had committed", { stream: cut(1) }, false],
    [
      "is the same request after a checkout the basket rejected",
      {
        events: [
          result({
            status: CommandResultStatus.REJECTED,
            hop: CHECKOUT_TO_PAID[0].hop,
            error: { code: "eshop-basket.basket.empty", message: "Empty" },
          }),
        ],
      },
      true,
    ],
  ])("an item whose adding was lost %s", async (_what, answer, same) => {
    const mug = snapshot("mug", { name: "Wow mug", description: "", price: 8.5, status: "PUBLISHED" });
    const services = fakeServices([
      ["POST", /category\/snapshot\/query$/, () => ({ json: { list: [], limited: false } })],
      [
        "POST",
        /product\/snapshot\/query$/,
        () => ({ json: { total: 1, exact: true, list: [mug], limited: false } }),
      ],
      [
        "POST",
        /stock\/snapshot\/query$/,
        () => ({ json: { list: [snapshot("mug", { available: 5, onHand: 5 })], limited: false } }),
      ],
      [
        "GET",
        /basket\/state$/,
        () => ({ json: stateView("eshop-basket", "basket", "alice", { checkouts: 0, items: ITEMS }, "alice") }),
      ],
      ["POST", CHECKOUT, () => answer],
      ["POST", /add-basket-item$/, () => ({ json: result() })],
    ]);
    const { transport, sent } = loseAnswers(services.transport, /add-basket-item$/);
    renderShop("/", ALICE, transport);
    const add = async () => {
      const button = await screen.findByRole("button", { name: "Add Wow mug to the basket" });
      await waitFor(() => expect(button).toBeEnabled());
      await userEvent.click(button);
    };
    await add();
    await screen.findByRole("alert");
    await userEvent.click(screen.getByRole("link", { name: "Basket" }));
    await checkOut();
    await screen.findByText(/of 15 hops/);
    await waitFor(() =>
      expect(screen.getByRole("button", { name: "Check out" })).toHaveAttribute("aria-disabled", "false"),
    );
    await userEvent.click(screen.getByRole("link", { name: "Shop" }));
    await add();
    await waitFor(() => expect(sent).toHaveLength(2));
    expect(sent[1].id === sent[0].id).toBe(same);
  });
});

describe("the basket when the catalog's names read does not answer (#9107)", () => {
  it("names the catalog, shows each item by its id meanwhile, and its retry names them", async () => {
    let namesDown = true;
    const { transport } = fakeServices([
      [
        "GET",
        /^\/eshop-basket\/basket\/state$/,
        () => ({
          json: stateView("eshop-basket", "basket", "alice", { checkouts: 0, items: ITEMS }, "alice"),
        }),
      ],
      [
        "POST",
        /^\/eshop-catalog\/product\/snapshot\/query$/,
        () =>
          namesDown
            ? { status: 502, json: { title: "Bad Gateway", status: 502 } }
            : {
                json: {
                  list: [
                    snapshot("mug", { name: "Wow mug" }),
                    snapshot("cap", { name: "Wow cap" }),
                  ],
                  limited: false,
                },
              },
      ],
    ]);
    renderShop("/basket", ALICE, transport);
    expect(await screen.findByRole("alert")).toHaveTextContent(
      "The catalog service did not answer (502 Bad Gateway).",
    );
    const rows = screen.getAllByTestId("basket-item");
    expect(within(rows[0]).getByText("mug")).toBeInTheDocument();
    namesDown = false;
    await userEvent.click(screen.getByRole("button", { name: "Try again" }));
    expect(await screen.findByText("Wow mug")).toBeInTheDocument();
    expect(screen.queryByRole("alert")).toBeNull();
  });
});

/**
 * A basket of one item whose reads can be held: `basket.items` is what the
 * next read answers. The controls of a row act on the quantity it shows, so
 * between a change's answer and the basket read again they are held (#9108).
 */
function heldBasket(quantity = 2) {
  const basket = { items: [{ productId: "mug", unitPrice: 8.5, quantity }] };
  const services = fakeServices([
    [
      "GET",
      /^\/eshop-basket\/basket\/state$/,
      () => ({
        json: stateView("eshop-basket", "basket", "alice", { checkouts: 0, items: basket.items }, "alice"),
      }),
    ],
    [
      "POST",
      /^\/eshop-catalog\/product\/snapshot\/query$/,
      () => ({ json: { list: [], limited: false } }),
    ],
    ["POST", /(change-basket-item-quantity|remove-basket-item)$/, () => ({ json: result() })],
    ["POST", /checkout-basket$/, () => ({ events: [] })],
  ]);
  const reads = holdReads(services.transport, "GET", /^\/eshop-basket\/basket\/state$/);
  const commands = () =>
    services.received.filter((r) => r.method === "POST" && !r.path.endsWith("/query"));
  return { basket, reads, commands, received: services.received };
}

describe("the basket while it is read again after a change (#9108)", () => {
  it("holds One more until the change shows, then builds the next press on it", async () => {
    const { basket, reads, commands } = heldBasket();
    renderShop("/basket", ALICE, reads.transport);
    const more = await screen.findByRole("button", { name: "One mug more" });
    reads.hold();
    await userEvent.click(more);
    await waitFor(() => expect(reads.held).toBeGreaterThan(0));
    expect(commands()).toHaveLength(1);
    // The first change answered; the row still shows 2 while the basket is read again.
    expect(screen.getByTestId("quantity")).toHaveTextContent("2");
    expect(more).toHaveAttribute("aria-disabled", "true");
    await userEvent.click(more);
    expect(commands()).toHaveLength(1);
    basket.items = [{ productId: "mug", unitPrice: 8.5, quantity: 3 }];
    reads.release();
    await waitFor(() => expect(screen.getByTestId("quantity")).toHaveTextContent("3"));
    expect(more).toHaveAttribute("aria-disabled", "false");
    await userEvent.click(more);
    await waitFor(() => expect(commands()).toHaveLength(2));
    expect(commands().map((r) => r.body)).toEqual([
      { productId: "mug", quantity: 3 },
      { productId: "mug", quantity: 4 },
    ]);
  });

  it("holds One less until the change shows", async () => {
    const { basket, reads, commands } = heldBasket(3);
    renderShop("/basket", ALICE, reads.transport);
    const less = await screen.findByRole("button", { name: "One mug less" });
    reads.hold();
    await userEvent.click(less);
    await waitFor(() => expect(reads.held).toBeGreaterThan(0));
    expect(less).toHaveAttribute("aria-disabled", "true");
    await userEvent.click(less);
    expect(commands().map((r) => r.body)).toEqual([{ productId: "mug", quantity: 2 }]);
    basket.items = [{ productId: "mug", unitPrice: 8.5, quantity: 2 }];
    reads.release();
    await waitFor(() => expect(screen.getByTestId("quantity")).toHaveTextContent("2"));
    await userEvent.click(less);
    await waitFor(() => expect(commands()).toHaveLength(2));
    expect(commands()[1].body).toEqual({ productId: "mug", quantity: 1 });
  });

  it("sends nothing for the row of an item removed until the basket shows it gone", async () => {
    const { basket, reads, commands } = heldBasket();
    renderShop("/basket", ALICE, reads.transport);
    await screen.findByRole("button", { name: "Remove mug" });
    reads.hold();
    await userEvent.click(screen.getByRole("button", { name: "Remove mug" }));
    await waitFor(() => expect(reads.held).toBeGreaterThan(0));
    // The removed item's row is still shown; none of its controls acts.
    expect(screen.getByRole("button", { name: "One mug more" })).toHaveAttribute(
      "aria-disabled",
      "true",
    );
    await userEvent.click(screen.getByRole("button", { name: "One mug more" }));
    await userEvent.click(screen.getByRole("button", { name: "Remove mug" }));
    expect(commands().map((r) => r.path)).toEqual(["/eshop-basket/basket/remove-basket-item"]);
    basket.items = [];
    reads.release();
    expect(await screen.findByText(/Your basket is empty/)).toBeInTheDocument();
  });

  it("holds Check out until the change shows", async () => {
    const { reads, commands } = heldBasket();
    renderShop("/basket", ALICE, reads.transport);
    const more = await screen.findByRole("button", { name: "One mug more" });
    reads.hold();
    await userEvent.click(more);
    await waitFor(() => expect(reads.held).toBeGreaterThan(0));
    const checkOut = screen.getByRole("button", { name: "Check out" });
    expect(checkOut).toHaveAttribute("aria-disabled", "true");
    await userEvent.click(checkOut);
    expect(commands().map((r) => r.path)).toEqual([
      "/eshop-basket/basket/change-basket-item-quantity",
    ]);
    reads.release();
    await waitFor(() => expect(checkOut).toHaveAttribute("aria-disabled", "false"));
    await userEvent.click(checkOut);
    await waitFor(() => expect(commands()).toHaveLength(2));
    expect(commands()[1].path).toBe("/eshop-basket/basket/checkout-basket");
  });

  it("names the basket when the read again fails, and its retry gives the controls back", async () => {
    const { basket, reads, commands } = heldBasket();
    renderShop("/basket", ALICE, reads.transport);
    const more = await screen.findByRole("button", { name: "One mug more" });
    reads.hold();
    await userEvent.click(more);
    await waitFor(() => expect(reads.held).toBeGreaterThan(0));
    basket.items = [{ productId: "mug", unitPrice: 8.5, quantity: 3 }];
    reads.fail();
    expect(await screen.findByRole("alert")).toHaveTextContent(
      "The basket service did not answer (502 Bad Gateway).",
    );
    await userEvent.click(screen.getByRole("button", { name: "Try again" }));
    await waitFor(() => expect(screen.getByTestId("quantity")).toHaveTextContent("3"));
    const again = screen.getByRole("button", { name: "One mug more" });
    expect(again).toHaveAttribute("aria-disabled", "false");
    await userEvent.click(again);
    await waitFor(() => expect(commands()).toHaveLength(2));
    expect(commands()[1].body).toEqual({ productId: "mug", quantity: 4 });
  });
});
