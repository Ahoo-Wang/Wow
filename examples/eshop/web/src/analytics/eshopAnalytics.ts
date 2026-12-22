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

import { actions, type ViewRolePreset } from "@ahoo-wang/wow-view-engine";
import {
  bindEntity,
  createWowViewApp,
  type WowViewApp,
} from "@ahoo-wang/wow-view-engine/ui";
import { WowViewStore } from "@ahoo-wang/wow-view-store";
import type { ShopClients } from "@/shop/clients";
import type { User } from "@/shop/session";

/** Maps eShop session roles to view-engine interaction presets. */
export function analyticsRolePreset(user: User): ViewRolePreset {
  return user.role === "employee" ? "analyst" : "viewer";
}

/**
 * Wires the eShop's dataset analytics app on the shared authenticated fetcher:
 * automatic dataset discovery, tiered view storage probing `/view-store/capabilities`
 * with browser-local fallback, and the shop's orders and products as entities:
 * their pages and the "Ship order" command. The workbench draws neither: of an
 * entity, the engine draws `renderChip` alone.
 */
export function createEshopAnalyticsApp(
  user: User,
  clients: ShopClients,
): WowViewApp {
  return createWowViewApp({
    fetcher: clients.fetcher,
    callerKey: user.id,
    datasets: {
      route: (dataset, instanceId) => {
        const query = new URLSearchParams({ dataset: dataset.id });
        if (instanceId !== null) query.set("view", instanceId);
        return `/analytics?${query.toString()}`;
      },
    },
    store: {
      kind: "auto",
      remote: new WowViewStore({ fetcher: clients.fetcher }),
      namespace: `eshop-analytics:${user.id}`,
      fallback: "local",
    },
    entities: [
      bindEntity("eshop-ordering.order", {
        route: (id) => `/orders/${encodeURIComponent(id)}`,
        actions: actions([
          {
            id: "shipOrder",
            label: "Ship order",
            primary: true,
            hidden: () => user.role !== "employee",
            available: (row) =>
              row.data.status === "PAID" || "Only paid orders can be shipped.",
            confirm: { title: "Ship {count} order(s)?", action: "Ship" },
            run: (row) =>
              clients.ordering.order.commands.shipOrder(String(row.key)),
          },
        ]),
      }),
      bindEntity("eshop-catalog.product", {
        route: (id) => `/admin?product=${encodeURIComponent(id)}`,
      }),
    ],
  });
}
