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
  CommandResultStatus,
  formatWaitPlan,
  FrameworkErrorCodes,
  FunctionKind,
  requestIdOf,
  Stage,
  WaitPlan,
  WowProblemError,
} from "@ahoo-wang/wow-client";
import { describe, expect, it } from "vitest";
import { ALICE, fakeServices, problemAnswer, result } from "@/test/fakeShop";
import { shopClients } from "./clients";
import {
  checkout,
  checkoutOnce,
  CHECKOUT_TO_PAID,
  isPaid,
  orderIdOf,
  resultsByStep,
  stepsReached,
  type CheckoutProgress,
} from "./checkout";
import { basketItemSlot, CHECKOUT_SLOT, SameRequests } from "./sameRequest";

/** The README's checkout wait, "Waiting for the order", hop for hop. */
const README_CHAIN =
  "committed(eshop-basket) > handled(eshop-basket/BasketCheckoutSaga.onBasketCheckedOut) > committed(eshop-ordering)" +
  " > handled(eshop-ordering/OrderProcessSaga.onOrderSubmitted) > committed(eshop-ordering)" +
  " > handled(eshop-ordering/OrderProcessSaga.onOrderAwaitingValidation) > committed(eshop-inventory)" +
  " > handled(eshop-ordering/OrderProcessSaga.onReserveCommitted) > committed(eshop-ordering)" +
  " > handled(eshop-payment/OrderPaymentSaga.onOrderStockConfirmed) > committed(eshop-payment)" +
  " > handled(eshop-payment/PaymentGatewaySaga.onPaymentRequested) > committed(eshop-payment)" +
  " > handled(eshop-payment/OrderPaymentSaga.onPaymentSucceeded) > committed(eshop-ordering)";

/** The number the ordering gives the order. */
const ORDER = "SO-261031-1";

/** The results of the first `count` hops of the chain, the basket's first. */
function hops(count: number) {
  return CHECKOUT_TO_PAID.slice(0, count).map((step, index) =>
    result({
      context: step.hop.context ?? "eshop-basket",
      aggregate: index < 2 ? "basket" : "order",
      id: index < 2 ? "alice" : ORDER,
      hop: step.hop,
    }),
  );
}

describe("the checkout", () => {
  it("waits for the 15 hops of the README, from the basket to the paid order", () => {
    expect(CHECKOUT_TO_PAID).toHaveLength(15);
    expect(
      formatWaitPlan(WaitPlan.of(...CHECKOUT_TO_PAID.map((step) => step.hop))),
    ).toBe(
      README_CHAIN,
    );
  });

  it("sends the chain as Wow-Wait and reports each hop's result as it streams", async () => {
    const { transport, received } = fakeServices([
      ["POST", /checkout-basket$/, () => ({ events: hops(15) })],
    ]);
    const seen: CheckoutProgress[] = [];
    const progress = await checkout(shopClients(ALICE, transport), (p) =>
      seen.push(p),
    );
    expect(received[0].path).toBe("/eshop-basket/basket/checkout-basket");
    expect(received[0].headers["wow-wait"]).toBe(README_CHAIN);
    expect(received[0].headers["wow-wait-timeout"]).toBe("30s");
    expect(received[0].headers.accept).toBe("text/event-stream");
    expect(received[0].headers["wow-user"]).toBe("alice");
    expect(progress).toMatchObject({ orderId: ORDER, done: true });
    expect(progress.results).toHaveLength(15);
    expect(progress.failure).toBeUndefined();
    expect(seen.map((p) => p.results.length)).toEqual([
      1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 15,
    ]);
  });

  it("ends at a hop that did not succeed", async () => {
    const rejected = result({
      context: "eshop-inventory",
      aggregate: "stock",
      status: CommandResultStatus.REJECTED,
      error: { code: "eshop-inventory.stock.insufficient", message: "Short" },
    });
    const { transport } = fakeServices([
      ["POST", /checkout-basket$/, () => ({ events: [...hops(6), rejected] })],
    ]);
    const progress = await checkout(shopClients(ALICE, transport), () => {});
    expect(progress.results).toHaveLength(7);
    expect(progress.failure).toBe(progress.results[6]);
    expect(progress.done).toBe(true);
  });

  it("ends where the server says the chain ended, short of its plan", async () => {
    const events = hops(14);
    const ended = {
      ...events[13],
      chainEnded: true,
      pending: [CHECKOUT_TO_PAID[14].hop],
    };
    const { transport } = fakeServices([
      ["POST", /checkout-basket$/, () => ({ events: [...events.slice(0, 13), ended] })],
    ]);
    const progress = await checkout(shopClients(ALICE, transport), () => {});
    expect(progress.results).toHaveLength(14);
    expect(progress.ended).toEqual(ended);
    expect(progress.failure).toBeUndefined();
    expect(progress.done).toBe(true);
    expect(isPaid(progress)).toBe(false);
  });

  it("is paid only when the chain reached its plan's last hop", async () => {
    const { transport } = fakeServices([
      ["POST", /checkout-basket$/, () => ({ events: hops(15) })],
    ]);
    const progress = await checkout(shopClients(ALICE, transport), () => {});
    expect(isPaid(progress)).toBe(true);
    expect(isPaid({ ...progress, done: false })).toBe(false);
    expect(isPaid({ results: [], done: true })).toBe(false);
  });

  it("rejects with the problem when the checkout is refused at admission", async () => {
    const { transport } = fakeServices([
      [
        "POST",
        /checkout-basket$/,
        () => problemAnswer(422, "Unprocessable", "eshop-basket.basket.empty"),
      ],
    ]);
    const failure = checkout(shopClients(ALICE, transport), () => {});
    await expect(failure).rejects.toBeInstanceOf(WowProblemError);
    await expect(failure).rejects.toMatchObject({
      code: "eshop-basket.basket.empty",
      status: 422,
    });
  });

  it("groups the results by hop and function, so a basket of two products reaches each hop once (UI-45)", () => {
    const at = (step: number, name: string, id = ORDER) =>
      result({
        context: CHECKOUT_TO_PAID[step].hop.context ?? "eshop-basket",
        aggregate: "order",
        id,
        hop: CHECKOUT_TO_PAID[step].hop,
        function: {
          kind: FunctionKind.COMMAND,
          context: CHECKOUT_TO_PAID[step].hop.context ?? "eshop-basket",
          processor: "order",
          name,
        },
      });
    // Two reservations and their confirmations, each pair arriving together, then the payment requested once.
    const results = [
      at(6, "ReserveStock", "mug"),
      at(6, "ReserveStock", "cap"),
      at(7, "onReserveCommitted", "mug"),
      at(7, "onReserveCommitted", "cap"),
      at(8, "ConfirmOrderStock"),
      at(8, "ConfirmOrderStock"),
      at(10, "RequestPayment"),
      at(4, "AwaitStockValidation"),
    ];
    const steps = resultsByStep(results);
    expect(steps.map((step) => step.length)).toEqual([0, 0, 0, 0, 1, 0, 2, 2, 2, 0, 1, 0, 0, 0, 0]);
    // A committed(eshop-ordering) result is the step its command names, wherever it arrived.
    expect(steps[4][0].function.name).toBe("AwaitStockValidation");
    expect(stepsReached({ results, done: false })).toBe(5);
    // A function no step of its hop names takes the first of them that has none yet.
    expect(resultsByStep([at(14, "Unknown")]).findIndex((step) => step.length > 0)).toBe(2);
  });

  it("reads the order's number from a hop of the order, and none from the basket's", () => {
    expect(
      orderIdOf(result({ context: "eshop-ordering", aggregate: "order", id: "SO-261031-3" })),
    ).toBe("SO-261031-3");
    expect(orderIdOf(result({ context: "eshop-basket", aggregate: "basket", id: "bob" }))).toBeUndefined();
    expect(orderIdOf(result())).toBeUndefined();
  });

  it("cancels and releases the stream reader on early exit", async () => {
    let cancelled = false;
    const rejected = result({
      context: "eshop-inventory",
      aggregate: "stock",
      status: CommandResultStatus.REJECTED,
      error: { code: "eshop-inventory.stock.insufficient", message: "Short" },
    });
    const stream = new ReadableStream({
      start(controller) {
        controller.enqueue(rejected);
        // Keep the stream open after the failing hop to verify early cancellation.
      },
      cancel() {
        cancelled = true;
      },
    });
    const clients = {
      basket: {
        basket: {
          commands: {
            checkoutBasketOwnStream: async () => stream,
          },
        },
      },
    } as unknown as ReturnType<typeof shopClients>;

    const progress = await checkout(clients, () => {});
    expect(progress.failure).toBe(rejected);
    expect(progress.done).toBe(true);
    expect(cancelled).toBe(true);
    expect(stream.locked).toBe(false);
  });

  it("forwards AbortSignal, cancels the reader on abort, and stops reporting progress", async () => {
    let forwardedSignal: AbortSignal | undefined;
    let cancelled = false;
    let push: ((value: ReturnType<typeof result>) => void) | undefined;
    const stream = new ReadableStream({
      start(controller) {
        push = (value) => controller.enqueue(value);
      },
      cancel() {
        cancelled = true;
      },
    });
    const clients = {
      basket: {
        basket: {
          commands: {
            checkoutBasketOwnStream: async (
              _body: unknown,
              options?: { signal?: AbortSignal },
            ) => {
              forwardedSignal = options?.signal;
              return stream;
            },
          },
        },
      },
    } as unknown as ReturnType<typeof shopClients>;

    const controller = new AbortController();
    const seen: CheckoutProgress[] = [];
    const pending = checkout(
      clients,
      (progress) => {
        seen.push(progress);
        if (seen.length === 1) controller.abort();
      },
      controller.signal,
    );
    await Promise.resolve();
    push?.(hops(1)[0]);

    await expect(pending).rejects.toMatchObject({ name: "AbortError" });
    expect(forwardedSignal).toBe(controller.signal);
    expect(cancelled).toBe(true);
    expect(stream.locked).toBe(false);
    expect(seen).toHaveLength(1);
    expect(seen[0].done).toBe(false);
  });

  it.each([
    ["no results", false],
    ["only an accepted result", true],
  ])(
    "releases pending count on an ended unsettled stream (%s) so a settled retry closes the slot",
    async (_label, withAccepted) => {
      let attempt = 0;
      const { transport, received } = fakeServices([
        [
          "POST",
          /checkout-basket$/,
          (request) => {
            attempt += 1;
            if (attempt > 1) return { events: hops(15) };
            return {
              events: withAccepted
                ? [
                    result({
                      context: "eshop-basket",
                      aggregate: "basket",
                      id: "alice",
                      requestId: request.headers["wow-request-id"],
                      hop: { stage: Stage.ACCEPTED, context: "eshop-basket" },
                    }),
                  ]
                : [],
            };
          },
        ],
      ]);
      const clients = shopClients(ALICE, transport);
      const requests = new SameRequests();
      const basket = { items: [], checkouts: 0 };

      if (withAccepted) {
        await checkoutOnce(clients, requests, basket, () => {});
      } else {
        const error = await checkoutOnce(
          clients,
          requests,
          basket,
          () => {},
        ).catch((caught: unknown) => caught);
        expect(error).toBeInstanceOf(WowProblemError);
        expect(error).toMatchObject({
          code: FrameworkErrorCodes.COMMAND_UNKNOWN,
        });
        expect(requestIdOf(error)).toBe(received[0].headers["wow-request-id"]);
      }
      expect(requests.isOpen(CHECKOUT_SLOT)).toBe(true);

      const retried = await checkoutOnce(clients, requests, basket, () => {});
      expect(isPaid(retried)).toBe(true);
      expect(requests.isOpen(CHECKOUT_SLOT)).toBe(false);
      expect(received).toHaveLength(2);
      expect(received[1].headers["wow-request-id"]).toBe(
        received[0].headers["wow-request-id"],
      );
    },
  );

  it("keeps item requests lost after a lost checkout when retrying that checkout settles", async () => {
    let attempt = 0;
    const { transport } = fakeServices([
      [
        "POST",
        /checkout-basket$/,
        () => {
          attempt += 1;
          if (attempt === 1) {
            return { status: 502, json: { title: "Bad Gateway", status: 502 } };
          }
          return { events: hops(15) };
        },
      ],
    ]);
    const clients = shopClients(ALICE, transport);
    const requests = new SameRequests();

    const mugBefore = requests.begin(basketItemSlot("mug"), { productId: "mug", quantity: 1 });
    mugBefore.failed(
      new WowProblemError({ type: "about:blank", title: "Bad Gateway", status: 502 }),
    );

    await expect(
      checkoutOnce(clients, requests, { items: [], checkouts: 0 }, () => {}),
    ).rejects.toBeInstanceOf(WowProblemError);

    const penAfter = requests.begin(basketItemSlot("pen"), { productId: "pen", quantity: 1 });
    penAfter.failed(
      new WowProblemError({ type: "about:blank", title: "Bad Gateway", status: 502 }),
    );

    const retried = await checkoutOnce(clients, requests, undefined, () => {});
    expect(isPaid(retried)).toBe(true);
    expect(requests.isOpen(CHECKOUT_SLOT)).toBe(false);
    expect(requests.isOpen(basketItemSlot("mug"))).toBe(false);
    expect(requests.isOpen(basketItemSlot("pen"))).toBe(true);
    expect(
      requests.begin(basketItemSlot("pen"), { productId: "pen", quantity: 1 }).requestId,
    ).toBe(penAfter.requestId);
  });
});
