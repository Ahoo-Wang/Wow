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

import { useEffect, useRef, useState } from "react";
import { Link } from "react-router";
import { MinusIcon, PlusIcon, Trash2Icon } from "lucide-react";
import type { BasketItem, BasketState } from "@/generated/basket/eshop-basket";
import { Button } from "@/components/ui/button";
import {
  Card,
  CardContent,
  CardDescription,
  CardFooter,
  CardHeader,
  CardTitle,
} from "@/components/ui/card";
import {
  Empty,
  EmptyDescription,
  EmptyHeader,
  EmptyTitle,
} from "@/components/ui/empty";
import { Skeleton } from "@/components/ui/skeleton";
import { Spinner } from "@/components/ui/spinner";
import {
  Table,
  TableBody,
  TableCell,
  TableFooter,
  TableHead,
  TableHeader,
  TableRow,
} from "@/components/ui/table";
import { nameOf, useProductNames } from "@/shop/catalog";
import { checkoutOnce, type CheckoutProgress } from "@/shop/checkout";
import { ProblemAlert } from "@/shop/problems";
import { basketItemSlot, CHECKOUT_SLOT } from "@/shop/sameRequest";
import { useSession } from "@/shop/session";
import { money, moneySum, useLoad, useTitle } from "@/shop/useLoad";
import { CheckoutSteps } from "./CheckoutSteps";

const TERMINAL_ORDER_STATUSES = new Set(["PAID", "SHIPPED", "CANCELLED"]);
const ENDED_ORDER_POLL_MS = 200;
const ENDED_ORDER_MAX_POLLS = 75;
const ENDED_ORDER_MAX_ERRORS = 3;

/** The buyer's basket: its items, their quantities, and the checkout with its progress. */
export function BasketPage() {
  useTitle("Basket");
  const { user, clients, requests, basketChanged } = useSession();
  const [basket, reload] = useLoad(
    // A basket nobody has added to yet does not exist: it reads as empty.
    async (signal): Promise<BasketState> => {
      const state = (await clients.basket.basket.state.findOwn({ signal }))?.state;
      return { checkouts: state?.checkouts ?? 0, items: state?.items ?? [] };
    },
    `basket:${user.id}`,
  );
  const items = basket.status === "loaded" ? basket.value.items : [];
  const { names, read: namesRead, retry: retryNames } = useProductNames(
    items.map((item) => item.productId),
  );
  const [problem, setProblem] = useState<{ error: unknown; checkFirst?: boolean }>();
  const [progress, setProgress] = useState<CheckoutProgress>();
  const [sending, setSending] = useState(false);
  const checkingOut = sending && progress !== undefined && !progress.done;
  // A checkout whose outcome is unknown, this page's or one the buyer left the
  // page during: its answer or its stream was lost, so it may have committed.
  const unknownCheckout = !checkingOut && requests.isOpen(CHECKOUT_SLOT);
  // A change is held from its press until the basket read after it shows it:
  // each control sends a quantity computed from the row it is in.
  const busy = sending || (basket.status === "loaded" && basket.refreshing === true);
  // Where the focus goes once an item is removed: the basket's title stays, the item's row does not.
  const basketTitle = useRef<HTMLDivElement>(null);
  const checkoutController = useRef<AbortController | null>(null);

  useEffect(() => {
    return () => {
      checkoutController.current?.abort();
      checkoutController.current = null;
    };
  }, [user.id]);

  // When a checkout chain ends early (for example, a declined payment whose
  // CancelOrder runs asynchronously outside Wow-Wait), the initial state read
  // can observe a non-terminal status. Refresh the order until it settles.
  const endedOrderId =
    progress?.done &&
    progress.ended &&
    progress.orderId &&
    !TERMINAL_ORDER_STATUSES.has(progress.order?.status ?? "")
      ? progress.orderId
      : undefined;

  useEffect(() => {
    if (!endedOrderId) return;
    const controller = new AbortController();
    const { signal } = controller;
    let timer: ReturnType<typeof setTimeout> | undefined;
    let attempts = 0;
    let consecutiveErrors = 0;

    const schedule = () => {
      if (signal.aborted || attempts >= ENDED_ORDER_MAX_POLLS) return;
      timer = setTimeout(() => {
        void poll();
      }, ENDED_ORDER_POLL_MS);
    };

    const poll = async () => {
      if (signal.aborted) return;
      attempts += 1;
      try {
        const order = await clients.ordering.order.state.get(endedOrderId, {
          signal,
        });
        if (signal.aborted) return;
        consecutiveErrors = 0;
        const next = {
          status: order.state.status,
          cancelReason: order.state.cancelReason,
        };
        setProgress((current) => {
          if (
            !current ||
            !current.done ||
            !current.ended ||
            current.orderId !== endedOrderId
          ) {
            return current;
          }
          if (
            current.order?.status === next.status &&
            current.order?.cancelReason === next.cancelReason
          ) {
            return current;
          }
          return { ...current, order: next };
        });
        if (TERMINAL_ORDER_STATUSES.has(next.status)) return;
      } catch {
        if (signal.aborted) return;
        consecutiveErrors += 1;
        if (consecutiveErrors >= ENDED_ORDER_MAX_ERRORS) return;
      }
      schedule();
    };

    schedule();
    return () => {
      controller.abort();
      if (timer !== undefined) clearTimeout(timer);
    };
  }, [clients, endedOrderId]);

  async function act(
    action: () => Promise<unknown>,
    { signal, checkFirst }: { signal?: AbortSignal; checkFirst?: boolean } = {},
  ) {
    setProblem(undefined);
    setSending(true);
    try {
      await action();
    } catch (error) {
      if (!signal?.aborted) setProblem({ error, checkFirst });
    } finally {
      if (!signal?.aborted) {
        setSending(false);
        reload();
        basketChanged();
      }
    }
  }

  /**
   * Changes an item's quantity, or removes it at 0. A control pressed while
   * another change is sent, or before the basket read after it shows it,
   * does nothing, and stays focused: it is marked `aria-disabled`, not
   * disabled, so the keyboard keeps its place. `checkFirst` is for a quantity
   * computed from the row: once a change whose answer was lost shows there,
   * the same press asks for another quantity.
   */
  function changeQuantity(
    item: BasketItem,
    quantity: number,
    options?: { checkFirst?: boolean },
  ) {
    if (busy) return;
    if (quantity === 0) basketTitle.current?.focus();
    const { productId } = item;
    const commands = clients.basket.basket.commands;
    return act(
      () =>
        requests.send(basketItemSlot(productId), { productId, quantity }, (requestId) =>
          quantity === 0
            ? commands.removeBasketItemOwn({ productId }, { requestId })
            : commands.changeBasketItemQuantityOwn({ productId, quantity }, { requestId }),
        ),
      options,
    );
  }

  /**
   * Checks the basket out. While the outcome of a checkout is unknown, the
   * same basket again is the same request, answered as the duplicate of the
   * first if that one committed; `again` sends that request whatever the
   * basket holds by now.
   */
  function checkOut(again = false) {
    if (busy) return;
    checkoutController.current?.abort();
    const controller = new AbortController();
    checkoutController.current = controller;
    const { signal } = controller;
    setProgress({ results: [], done: false });
    let reached: CheckoutProgress | undefined;
    return act(async () => {
      try {
        await checkoutOnce(
          clients,
          requests,
          again || basket.status !== "loaded" ? undefined : basket.value,
          (next) => {
            reached = next;
            if (!signal.aborted) setProgress(next);
          },
          signal,
        );
      } catch (error) {
        if (signal.aborted) return;
        // Hops were reached and then the stream was lost: what was reached stays.
        setProgress(reached && { ...reached, done: true });
        throw error;
      } finally {
        if (checkoutController.current === controller) {
          checkoutController.current = null;
        }
      }
    }, { signal });
  }

  if (user.role !== "buyer")
    return (
      <Empty>
        <EmptyHeader>
          <EmptyTitle>Baskets are the buyers'</EmptyTitle>
          <EmptyDescription>Switch to a buyer to shop.</EmptyDescription>
        </EmptyHeader>
      </Empty>
    );

  return (
    <div className="flex flex-col gap-4">
      {problem && (
        <ProblemAlert
          error={problem.error}
          service="basket"
          checkFirst={problem.checkFirst}
        />
      )}
      {basket.status === "loading" && <Skeleton className="h-32 w-full" />}
      {basket.status === "failed" && (
        <ProblemAlert
          error={basket.error}
          service="basket"
          retrying={basket.retrying}
          onRetry={reload}
        />
      )}
      {/* The items are the basket's; their names, the catalog's: shown by id while it does not answer. */}
      {basket.status === "loaded" && namesRead.status === "failed" && (
        <ProblemAlert
          error={namesRead.error}
          service="catalog"
          subject="Catalog product names"
          retrying={namesRead.retrying}
          onRetry={retryNames}
        />
      )}
      {basket.status === "loaded" && (
        <Card>
          <CardHeader>
            <CardTitle ref={basketTitle} tabIndex={-1}>
              Your basket
            </CardTitle>
            <CardDescription>
              The basket of {user.id}, from the basket service.
            </CardDescription>
          </CardHeader>
          <CardContent>
            {items.length === 0 ? (
              <p className="text-sm text-muted-foreground">
                Your basket is empty. <Link to="/">Browse the shop</Link>.
              </p>
            ) : (
              <Table aria-label="Basket items">
                <TableHeader>
                  <TableRow>
                    <TableHead>Product</TableHead>
                    <TableHead className="hidden sm:table-cell">Unit price</TableHead>
                    <TableHead>Quantity</TableHead>
                    <TableHead className="text-right">Amount</TableHead>
                    <TableHead />
                  </TableRow>
                </TableHeader>
                <TableBody>
                  {items.map((item) => {
                    const name = nameOf(names, item.productId);
                    return (
                      <TableRow key={item.productId} data-testid="basket-item">
                        <TableCell>{name}</TableCell>
                        <TableCell className="hidden sm:table-cell">
                          {money(item.unitPrice)}
                        </TableCell>
                        <TableCell>
                          <div className="flex items-center gap-1">
                            <Button
                              variant="outline"
                              size="icon-xs"
                              aria-label={`One ${name} less`}
                              aria-disabled={busy}
                              onClick={() =>
                                changeQuantity(item, item.quantity - 1, { checkFirst: true })
                              }
                            >
                              <MinusIcon />
                            </Button>
                            <span data-testid="quantity">{item.quantity}</span>
                            <Button
                              variant="outline"
                              size="icon-xs"
                              aria-label={`One ${name} more`}
                              aria-disabled={busy}
                              onClick={() =>
                                changeQuantity(item, item.quantity + 1, { checkFirst: true })
                              }
                            >
                              <PlusIcon />
                            </Button>
                          </div>
                        </TableCell>
                        <TableCell className="text-right">
                          {money(
                            moneySum([
                              { amount: item.unitPrice, times: item.quantity },
                            ]),
                          )}
                        </TableCell>
                        <TableCell>
                          <Button
                            variant="ghost"
                            size="icon-xs"
                            aria-label={`Remove ${name}`}
                            aria-disabled={busy}
                            onClick={() => changeQuantity(item, 0)}
                          >
                            <Trash2Icon />
                          </Button>
                        </TableCell>
                      </TableRow>
                    );
                  })}
                </TableBody>
                <TableFooter>
                  <TableRow>
                    <TableCell colSpan={2} className="sm:hidden">
                      Total
                    </TableCell>
                    <TableCell colSpan={3} className="hidden sm:table-cell">
                      Total
                    </TableCell>
                    <TableCell className="text-right" data-testid="total">
                      {money(
                        moneySum(
                          items.map((item) => ({
                            amount: item.unitPrice,
                            times: item.quantity,
                          })),
                        ),
                      )}
                    </TableCell>
                    <TableCell />
                  </TableRow>
                </TableFooter>
              </Table>
            )}
          </CardContent>
          <CardFooter className="gap-2">
            {/* Disabled on an empty basket; busy, it keeps its focus and does nothing. */}
            <Button
              onClick={() => checkOut()}
              disabled={items.length === 0}
              aria-disabled={busy}
            >
              {checkingOut && (
                <Spinner data-icon="inline-start" />
              )}
              Check out
            </Button>
            {unknownCheckout && (
              <Button
                variant="outline"
                onClick={() => checkOut(true)}
                aria-disabled={busy}
              >
                Check out again as the same request
              </Button>
            )}
          </CardFooter>
        </Card>
      )}
      {progress && <CheckoutSteps progress={progress} />}
    </div>
  );
}
