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
import { describe, expect, it, vi } from "vitest";
import type * as Lists from "@/shop/lists";
import { ERIN, fakeServices, listAnswer, renderShop, snapshot } from "@/test/fakeShop";

// Three ids a query instead of 200, so that a few products take several queries.
vi.mock("@/shop/lists", async (importOriginal) => ({
  ...(await importOriginal<typeof Lists>()),
  IDS_PER_READ: 3,
}));

/** `count` drafts `p-0000`…, whose names run the other way from their ids, and the stock of each. */
function catalogOf(count: number) {
  const id = (index: number) => `p-${String(index).padStart(4, "0")}`;
  const products = Array.from({ length: count }, (_, index) =>
    snapshot(id(index), {
      name: `Product ${String(count - 1 - index).padStart(4, "0")}`,
      description: "",
      price: 8.5,
      status: "DRAFT",
      brandId: null,
      categoryId: null,
    }),
  );
  const stock = Array.from({ length: count }, (_, index) =>
    snapshot(id(index), { available: index, onHand: index, reservations: {} }),
  );
  return fakeServices([
    ["POST", /^\/eshop-catalog\/(brand|category)\/snapshot\/query$/, ({ body }) => listAnswer([], body)],
    ["POST", /^\/eshop-catalog\/product\/snapshot\/query$/, ({ body }) => listAnswer(products, body)],
    ["POST", /^\/eshop-inventory\/stock\/snapshot\/query$/, ({ body }) => listAnswer(stock, body)],
  ]);
}

describe("the catalog admin's stock past one query (#9120)", () => {
  it("reads the stock of every product listed, a query per IDS_PER_READ ids", async () => {
    const { transport, received } = catalogOf(7);
    renderShop("/admin", ERIN, transport);
    const table = await screen.findByRole("table", { name: "Catalog products" });
    await waitFor(() =>
      expect(within(within(table).getAllByTestId("admin-product")[0]).getByTestId("stock")).toHaveTextContent(
        "6 / 6",
      ),
    );
    expect(within(within(table).getAllByTestId("admin-product")[6]).getByTestId("stock")).toHaveTextContent("0 / 0");
    const reads = received.filter((r) => r.path === "/eshop-inventory/stock/snapshot/query");
    expect(
      reads.map((r) => (r.body as { filter: { values: string[] }; limit: number })).map(
        (body) => [body.filter.values.length, body.limit],
      ),
    ).toEqual([
      [3, 3],
      [3, 3],
      [1, 1],
    ]);
  });
});
