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

import { Fragment, useState } from "react";
import { Link } from "react-router";
import { TruckIcon } from "lucide-react";
import { desc } from "@ahoo-wang/wow-client/dsl";
import type { OrderState } from "@/generated/ordering/eshop-ordering";
import { Badge } from "@/components/ui/badge";
import { Button } from "@/components/ui/button";
import {
  Empty,
  EmptyDescription,
  EmptyHeader,
  EmptyTitle,
} from "@/components/ui/empty";
import { Skeleton } from "@/components/ui/skeleton";
import {
  Table,
  TableBody,
  TableCell,
  TableHead,
  TableHeader,
  TableRow,
} from "@/components/ui/table";
import { Spinner } from "@/components/ui/spinner";
import { readWholeList } from "@/shop/lists";
import { ProblemAlert } from "@/shop/problems";
import { shipSlot } from "@/shop/sameRequest";
import { useSession } from "@/shop/session";
import { money, useLoad, useTitle } from "@/shop/useLoad";

/** An order's status as a badge. */
export function OrderStatus({ status }: { status: OrderState["status"] }) {
  const variant =
    status === "CANCELLED"
      ? "destructive"
      : status === "PAID" || status === "SHIPPED"
        ? "default"
        : "secondary";
  return (
    <Badge variant={variant} data-testid="order-status">
      {status}
    </Badge>
  );
}

/**
 * The orders the caller may read, newest first: a buyer's own (the ordering
 * service scopes the query to its owner), every order for an employee, who
 * ships the paid ones.
 */
export function OrdersPage() {
  useTitle("Orders");
  const { user, clients, requests } = useSession();
  const [orders, reload] = useLoad(
    // Every order, newest first, page by page through the service's cursor;
    // past the read's bound the page says that it lists only the newest.
    (signal) => readWholeList(clients.ordering.order.snapshots, [desc("firstEventTime")], signal),
    `orders:${user.id}`,
  );
  const [problems, setProblems] = useState<Readonly<Record<string, unknown>>>({});
  // The orders being shipped: each one's button is busy until its own ship
  // answers, so a second press sends nothing.
  const [shipping, setShipping] = useState<ReadonlySet<string>>(new Set());
  // Until the list read after a ship lands, a row still offers Ship for the
  // order it shipped: every Ship does nothing meanwhile, and keeps its focus.
  const refreshing = orders.status === "loaded" && orders.refreshing === true;

  async function ship(id: string) {
    if (refreshing) return;
    setProblems((current) => {
      if (!(id in current)) return current;
      const next = { ...current };
      delete next[id];
      return next;
    });
    setShipping((current) => new Set(current).add(id));
    try {
      await requests.send(shipSlot(id), {}, (requestId) =>
        clients.ordering.order.commands.shipOrder(id, {}, { requestId }),
      );
    } catch (error) {
      setProblems((current) => ({ ...current, [id]: error }));
    } finally {
      setShipping((current) => {
        const next = new Set(current);
        next.delete(id);
        return next;
      });
    }
    reload();
  }

  const columns = user.role === "employee" ? 6 : 5;
  return (
    <div className="flex flex-col gap-4">
      {orders.status === "loading" && <Skeleton className="h-32 w-full" />}
      {orders.status === "failed" && (
        <ProblemAlert
          error={orders.error}
          service="ordering"
          retrying={orders.retrying}
          onRetry={reload}
        />
      )}
      {orders.status === "loaded" && orders.value.cut && (
        <p className="text-sm text-muted-foreground">
          {orders.value.rows.length === 0
            ? "No orders are listed: the ordering service says it has some."
            : `The ${orders.value.rows.length} newest orders are listed: older ones are not.`}
        </p>
      )}
      {orders.status === "loaded" && orders.value.rows.length === 0 && !orders.value.cut && (
        <Empty>
          <EmptyHeader>
            <EmptyTitle>No orders</EmptyTitle>
            <EmptyDescription>
              {user.role === "buyer"
                ? "Check a basket out to place one."
                : "No buyer has placed an order yet."}
            </EmptyDescription>
          </EmptyHeader>
        </Empty>
      )}
      {orders.status === "loaded" && orders.value.rows.length > 0 && (
        <Table aria-label="Orders">
          <TableHeader>
            <TableRow>
              <TableHead>Order</TableHead>
              <TableHead>Buyer</TableHead>
              <TableHead>Status</TableHead>
              <TableHead>Items</TableHead>
              <TableHead className="text-right">Total</TableHead>
              {user.role === "employee" && <TableHead />}
            </TableRow>
          </TableHeader>
          <TableBody>
            {orders.value.rows.map((order) => {
              const orderProblem = problems[order.aggregateId];
              return (
                <Fragment key={order.aggregateId}>
                  <TableRow data-testid="order">
                    <TableCell>
                      <Link to={`/orders/${encodeURIComponent(order.aggregateId)}`}>
                        {order.aggregateId}
                      </Link>
                    </TableCell>
                    <TableCell>{order.ownerId}</TableCell>
                    <TableCell>
                      <OrderStatus status={order.state.status} />
                    </TableCell>
                    <TableCell>
                      {order.state.items.reduce((sum, item) => sum + item.quantity, 0)}
                    </TableCell>
                    <TableCell className="text-right">
                      {money(order.state.totalAmount)}
                    </TableCell>
                    {user.role === "employee" && (
                      <TableCell>
                        {order.state.status === "PAID" && (
                          <Button
                            size="sm"
                            onClick={() => ship(order.aggregateId)}
                            disabled={shipping.has(order.aggregateId)}
                            aria-disabled={refreshing}
                            aria-label={`Ship ${order.aggregateId}`}
                          >
                            {shipping.has(order.aggregateId) ? (
                              <Spinner data-icon="inline-start" />
                            ) : (
                              <TruckIcon data-icon="inline-start" />
                            )}
                            Ship
                          </Button>
                        )}
                      </TableCell>
                    )}
                  </TableRow>
                  {orderProblem !== undefined && (
                    <TableRow data-testid={`order-problem-${order.aggregateId}`}>
                      <TableCell colSpan={columns} className="whitespace-normal">
                        <ProblemAlert
                          error={orderProblem}
                          service="ordering"
                          subject={`Order ${order.aggregateId}`}
                        />
                      </TableCell>
                    </TableRow>
                  )}
                </Fragment>
              );
            })}
          </TableBody>
        </Table>
      )}
    </div>
  );
}
