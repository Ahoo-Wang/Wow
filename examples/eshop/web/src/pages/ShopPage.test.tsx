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
  ERIN,
  fakeServices,
  listAnswer,
  loseAnswers,
  problemAnswer,
  renderShop,
  result,
  snapshot,
} from "@/test/fakeShop";
import { productFilter } from "./ShopPage";

const MUG = snapshot("mug", {
  name: "Wow mug",
  description: "A mug",
  price: 8.5,
  status: "PUBLISHED",
  brandId: "wow",
  categoryId: "mugs",
});

/** The product queries the shop sent, in order: the storefront's, not the stock's. */
function productQueries(received: { path: string; body: unknown }[]) {
  return received.filter((r) => r.path === "/eshop-catalog/product/snapshot/query");
}

function catalog(products: object[] = [MUG], stock: object[] = []) {
  return fakeServices([
    [
      "POST",
      /^\/eshop-catalog\/category\/snapshot\/query$/,
      () => ({ json: { list: [snapshot("mugs", { name: "Mugs" })], limited: false } }),
    ],
    [
      "POST",
      /^\/eshop-catalog\/product\/snapshot\/query$/,
      () => ({ json: { total: products.length, exact: true, list: products } }),
    ],
    [
      "POST",
      /^\/eshop-inventory\/stock\/snapshot\/query$/,
      () => ({ json: { list: stock, limited: false } }),
    ],
    ["POST", /add-basket-item$/, () => ({ json: result() })],
  ]);
}

describe("the shop", () => {
  it("lists the published products a buyer may buy, with the caller's headers", async () => {
    const { transport, received } = catalog();
    renderShop("/", ALICE, transport);
    expect(await screen.findByText("Wow mug")).toBeInTheDocument();
    expect(screen.getByText("$8.50")).toBeInTheDocument();
    const query = received.find((r) => r.path.startsWith("/eshop-catalog/product"));
    expect(query?.headers["wow-user"]).toBe("alice");
    expect(query?.headers["wow-owner"]).toBe("alice");
    expect(query?.headers["wow-roles"]).toBeUndefined();
    expect(query?.body).toMatchObject({
      kind: "paged",
      filter: { op: "eq", field: "state.status", value: "PUBLISHED" },
      sort: [{ field: "state.name", direction: "asc" }],
      pagination: { index: 1, size: 12 },
    });
  });

  it("searches by name and category with the query DSL", async () => {
    const { transport, received } = catalog();
    renderShop("/", ALICE, transport);
    await screen.findByText("Wow mug");
    await userEvent.selectOptions(await screen.findByLabelText("Category"), "mugs");
    await userEvent.type(screen.getByLabelText("Search"), "mug");
    await userEvent.selectOptions(screen.getByLabelText("Sort by"), "price-desc");
    await userEvent.click(screen.getByRole("button", { name: "Search" }));
    await waitFor(() =>
      expect(productQueries(received).at(-1)?.body).toMatchObject({
        filter: {
          op: "and",
          operands: [
            { op: "eq", field: "state.status", value: "PUBLISHED" },
            { op: "eq", field: "state.categoryId", value: "mugs" },
            {
              op: "contains",
              field: "state.name",
              value: "mug",
              stringComparison: "case-insensitive",
            },
          ],
        },
        sort: [{ field: "state.price", direction: "desc" }],
      }),
    );
  });

  it("keeps its search, category, sort and page in the address, so a link, a reload and Back show them (UI-56)", async () => {
    const { transport, received } = catalog();
    const { router } = renderShop("/?q=mug&category=mugs&sort=price-desc&page=2", ALICE, transport);
    await screen.findByText("Wow mug");
    expect(screen.getByLabelText("Search")).toHaveValue("mug");
    expect(productQueries(received).at(-1)?.body).toMatchObject({
      sort: [{ field: "state.price", direction: "desc" }],
      pagination: { index: 2, size: 12 },
    });
    await userEvent.selectOptions(screen.getByLabelText("Sort by"), "name");
    await waitFor(() =>
      expect(router.state.location.search).toBe("?q=mug&category=mugs"),
    );
    await router.navigate(-1);
    // The page renders the address it went back to after the router moves: wait for both.
    await waitFor(() => {
      expect(router.state.location.search).toBe("?q=mug&category=mugs&sort=price-desc&page=2");
      expect(screen.getByLabelText("Sort by")).toHaveValue("price-desc");
    });
  });

  it("shows each product's stock in one query, and offers no product that is out of it (UI-55)", async () => {
    const cup = snapshot("cup", { name: "Cup", description: "", price: 3, status: "PUBLISHED" });
    const { transport, received } = catalog(
      [MUG, cup],
      [snapshot("mug", { available: 3, onHand: 5, reservations: {} })],
    );
    renderShop("/", ALICE, transport);
    expect(await screen.findByText("3 in stock")).toBeInTheDocument();
    expect(await screen.findByText("Out of stock")).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Add Cup to the basket" })).toBeDisabled();
    expect(screen.getByRole("button", { name: "Add Wow mug to the basket" })).toBeEnabled();
    const stocks = received.filter((r) => r.path === "/eshop-inventory/stock/snapshot/query");
    expect(stocks).toHaveLength(1);
    expect(stocks[0].body).toMatchObject({ filter: { op: "ids", values: ["mug", "cup"] } });
  });

  it("adds a product to the buyer's basket at its price, saying so on its card", async () => {
    const { transport, received } = catalog([MUG], [
      snapshot("mug", { available: 3, onHand: 3, reservations: {} }),
    ]);
    renderShop("/", ALICE, transport);
    // The add is offered once the stock is read.
    await screen.findByText("3 in stock");
    await userEvent.click(screen.getByRole("button", { name: "Add Wow mug to the basket" }));
    expect(await screen.findByRole("status")).toHaveTextContent(
      "Added Wow mug to your basket.",
    );
    const add = received.find((r) => r.path.endsWith("add-basket-item"));
    expect(add?.path).toBe("/eshop-basket/basket/add-basket-item");
    expect(add?.body).toEqual({ productId: "mug", unitPrice: 8.5, quantity: 1 });
  });

  it("shows every status to an employee, who buys nothing", async () => {
    const draft = snapshot("cup", { name: "Cup", description: "", price: 3, status: "DRAFT" });
    const { transport, received } = catalog([MUG, draft]);
    renderShop("/", ERIN, transport);
    expect(await screen.findByText("DRAFT")).toBeInTheDocument();
    expect(screen.queryByRole("button", { name: /Add .* to the basket/ })).toBeNull();
    const query = received.find((r) => r.path.startsWith("/eshop-catalog/product"));
    expect(query?.headers["wow-roles"]).toBe("employee");
    expect(query?.body).toMatchObject({ filter: { op: "match-all" } });
  });

  it("shows the problem a query answers", async () => {
    const { transport } = fakeServices([
      [
        "POST",
        /snapshot\/query$/,
        () =>
          problemAnswer(400, "Bad Request", "wow.query.invalid", {
            detail: "No field state.colour",
          }),
      ],
    ]);
    renderShop("/", ALICE, transport);
    expect(await screen.findAllByRole("alert")).not.toHaveLength(0);
    expect(screen.getByText("wow.query.invalid")).toBeInTheDocument();
    expect(screen.getByText("No field state.colour")).toBeInTheDocument();
  });

  it("builds its filter from the search", () => {
    expect(productFilter("", "", false)).toEqual({ op: "match-all" });
    expect(productFilter(" mug ", "", false)).toMatchObject({
      op: "contains",
      value: "mug",
    });
  });
});

/** The shop of one product whose stock query answers `stock` (a gateway's 502 when it is `"down"`) until `stock` changes. */
function stockOf() {
  const answer = { stock: "down" as "down" | object[] };
  const services = fakeServices([
    [
      "POST",
      /^\/eshop-catalog\/category\/snapshot\/query$/,
      () => ({ json: { list: [], limited: false } }),
    ],
    [
      "POST",
      /^\/eshop-catalog\/product\/snapshot\/query$/,
      () => ({ json: { total: 1, exact: true, list: [MUG] } }),
    ],
    [
      "POST",
      /^\/eshop-inventory\/stock\/snapshot\/query$/,
      () =>
        answer.stock === "down"
          ? { status: 502, json: { title: "Bad Gateway", status: 502 } }
          : { json: { list: answer.stock, limited: false } },
    ],
    ["POST", /add-basket-item$/, () => ({ json: result() })],
  ]);
  return { answer, ...services };
}

describe("the shop when a read of another service does not answer (#9107)", () => {
  it("names the inventory when the stock read does not answer, and offers no add of a stock it could not read", async () => {
    const { answer, transport, received } = stockOf();
    renderShop("/", ALICE, transport);
    expect(await screen.findByRole("alert")).toHaveTextContent(
      "The inventory service did not answer (502 Bad Gateway).",
    );
    expect(screen.getByText("Stock unknown")).toBeInTheDocument();
    const add = screen.getByRole("button", { name: "Add Wow mug to the basket" });
    expect(add).toBeDisabled();
    await userEvent.click(add);
    expect(received.some((r) => r.path.endsWith("add-basket-item"))).toBe(false);
    answer.stock = [snapshot("mug", { available: 3, onHand: 3, reservations: {} })];
    await userEvent.click(screen.getByRole("button", { name: "Try again" }));
    expect(await screen.findByText("3 in stock")).toBeInTheDocument();
    expect(screen.queryByRole("alert")).toBeNull();
    expect(screen.getByRole("button", { name: "Add Wow mug to the basket" })).toBeEnabled();
  });

  it("offers the add once the stock is read, not while it is read", async () => {
    // Made before the read is sent, so that answering first is no answer lost.
    let answerStock: () => void = () => {};
    const stockAnswered = new Promise<void>((resolve) => (answerStock = resolve));
    const { answer, transport } = stockOf();
    answer.stock = [snapshot("mug", { available: 3, onHand: 3, reservations: {} })];
    const slow: typeof fetch = async (input, init) => {
      if (String(input).endsWith("/eshop-inventory/stock/snapshot/query")) await stockAnswered;
      return transport(input, init);
    };
    renderShop("/", ALICE, slow);
    const add = await screen.findByRole("button", { name: "Add Wow mug to the basket" });
    expect(add).toBeDisabled();
    expect(screen.getByText("Checking stock…")).toBeInTheDocument();
    answerStock();
    expect(await screen.findByText("3 in stock")).toBeInTheDocument();
    expect(add).toBeEnabled();
  });

  it("names the catalog when the categories read does not answer, and its retry fills the category list", async () => {
    let categoriesDown = true;
    const { transport } = fakeServices([
      [
        "POST",
        /^\/eshop-catalog\/category\/snapshot\/query$/,
        () =>
          categoriesDown
            ? { status: 502, json: { title: "Bad Gateway", status: 502 } }
            : { json: { list: [snapshot("mugs", { name: "Mugs" })], limited: false } },
      ],
      [
        "POST",
        /^\/eshop-catalog\/product\/snapshot\/query$/,
        () => ({ json: { total: 1, exact: true, list: [MUG] } }),
      ],
      [
        "POST",
        /^\/eshop-inventory\/stock\/snapshot\/query$/,
        () => ({ json: { list: [], limited: false } }),
      ],
    ]);
    renderShop("/", ALICE, transport);
    expect(await screen.findByText("Wow mug")).toBeInTheDocument();
    expect(await screen.findByRole("alert")).toHaveTextContent(
      "The catalog service did not answer (502 Bad Gateway).",
    );
    categoriesDown = false;
    await userEvent.click(screen.getByRole("button", { name: "Try again" }));
    expect(await screen.findByRole("option", { name: "Mugs" })).toBeInTheDocument();
    expect(screen.queryByRole("alert")).toBeNull();
  });

  it("names the catalog once when its products and categories reads both fail, and its retry reads both", async () => {
    let down = true;
    const { transport } = fakeServices([
      [
        "POST",
        /^\/eshop-catalog\/category\/snapshot\/query$/,
        () =>
          down
            ? { status: 502, json: { title: "Bad Gateway", status: 502 } }
            : { json: { list: [snapshot("mugs", { name: "Mugs" })], limited: false } },
      ],
      [
        "POST",
        /^\/eshop-catalog\/product\/snapshot\/query$/,
        () =>
          down
            ? { status: 502, json: { title: "Bad Gateway", status: 502 } }
            : { json: { total: 1, exact: true, list: [MUG] } },
      ],
      [
        "POST",
        /^\/eshop-inventory\/stock\/snapshot\/query$/,
        () => ({ json: { list: [], limited: false } }),
      ],
    ]);
    renderShop("/", ALICE, transport);
    // The products read has failed: its alert is the one shown, and the categories' is not another.
    expect(await screen.findByRole("alert")).toHaveTextContent("The catalog service did not answer");
    expect(screen.queryByText("No products")).toBeNull();
    expect(screen.getAllByRole("alert")).toHaveLength(1);
    down = false;
    await userEvent.click(screen.getByRole("button", { name: "Try again" }));
    expect(await screen.findByText("Wow mug")).toBeInTheDocument();
    expect(await screen.findByRole("option", { name: "Mugs" })).toBeInTheDocument();
    expect(screen.queryByRole("alert")).toBeNull();
  });

  it("reloads categories on retry even if categories is still loading when products fail", async () => {
    let down = true;
    let releaseInitialCategories: () => void = () => {};
    let categoryCalls = 0;
    const { transport } = fakeServices([
      [
        "POST",
        /^\/eshop-catalog\/category\/snapshot\/query$/,
        () =>
          down
            ? { status: 502, json: { title: "Bad Gateway", status: 502 } }
            : { json: { list: [snapshot("mugs", { name: "Mugs" })], limited: false } },
      ],
      [
        "POST",
        /^\/eshop-catalog\/product\/snapshot\/query$/,
        () =>
          down
            ? { status: 502, json: { title: "Bad Gateway", status: 502 } }
            : { json: { total: 1, exact: true, list: [MUG] } },
      ],
      [
        "POST",
        /^\/eshop-inventory\/stock\/snapshot\/query$/,
        () => ({ json: { list: [], limited: false } }),
      ],
    ]);
    const slowFirstCategories: typeof fetch = async (input, init) => {
      if (String(input).endsWith("/eshop-catalog/category/snapshot/query") && ++categoryCalls === 1) {
        await new Promise<void>((resolve) => {
          releaseInitialCategories = resolve;
          init?.signal?.addEventListener("abort", () => resolve(), { once: true });
        });
      }
      return transport(input, init);
    };
    renderShop("/", ALICE, slowFirstCategories);
    expect(await screen.findByRole("alert")).toHaveTextContent("The catalog service did not answer");
    down = false;
    await userEvent.click(screen.getByRole("button", { name: "Try again" }));
    releaseInitialCategories();
    expect(await screen.findByText("Wow mug")).toBeInTheDocument();
    expect(await screen.findByRole("option", { name: "Mugs" })).toBeInTheDocument();
    expect(screen.queryByRole("alert")).toBeNull();
  });
});

describe("the shop's categories past one answer (#9120)", () => {
  function shopOf(categories: (body: unknown) => object) {
    return fakeServices([
      ["POST", /^\/eshop-catalog\/category\/snapshot\/query$/, ({ body }) => categories(body) as never],
      [
        "POST",
        /^\/eshop-catalog\/product\/snapshot\/query$/,
        () => ({ json: { total: 1, exact: true, list: [MUG] } }),
      ],
      ["POST", /^\/eshop-inventory\/stock\/snapshot\/query$/, ({ body }) => listAnswer([], body)],
    ]);
  }

  it("offers every category, by name", async () => {
    const all = Array.from({ length: 7 }, (_, index) =>
      snapshot(`c-${String(index).padStart(4, "0")}`, { name: `Category ${String(6 - index).padStart(4, "0")}` }),
    );
    const { transport, received } = shopOf((body) => listAnswer(all, body, 3));
    renderShop("/", ALICE, transport);
    await waitFor(() =>
      expect(within(screen.getByLabelText("Category")).getAllByRole("option")).toHaveLength(8),
    );
    expect(
      within(screen.getByLabelText("Category"))
        .getAllByRole("option")
        .slice(1)
        .map((option) => option.textContent),
    ).toEqual(["Category 0000", "Category 0001", "Category 0002", "Category 0003", "Category 0004", "Category 0005", "Category 0006"]);
    expect(
      received
        .filter((r) => r.path === "/eshop-catalog/category/snapshot/query")
        .map((r) => (r.body as { cursor?: string }).cursor),
    ).toEqual([undefined, "after-3", "after-6"]);
  });

  it("says the categories offered are not all when the catalog says it has more and answers none", async () => {
    let reads = 0;
    const { transport } = shopOf(() => ({
      json: { list: reads++ === 0 ? [snapshot("mugs", { name: "Mugs" })] : [], nextCursor: "more" },
    }));
    renderShop("/", ALICE, transport);
    expect(
      await screen.findByRole("option", { name: "More categories than these are not offered" }),
    ).toBeDisabled();
    expect(screen.getByRole("option", { name: "Mugs" })).toBeInTheDocument();
  });

  it("keeps the address's category in the list when the list does not offer it", async () => {
    const { transport, received } = shopOf((body) => listAnswer([snapshot("mugs", { name: "Mugs" })], body));
    renderShop("/?category=past-the-cut", ALICE, transport);
    await screen.findByRole("option", { name: "Mugs" });
    expect(screen.getByLabelText("Category")).toHaveValue("past-the-cut");
    expect(productQueries(received).at(-1)?.body).toMatchObject({
      filter: { op: "and", operands: [{ op: "eq", field: "state.status" }, { op: "eq", value: "past-the-cut" }] },
    });
  });
});

describe("the shop past the last page (#9117)", () => {
  function onePage() {
    return fakeServices([
      [
        "POST",
        /^\/eshop-catalog\/category\/snapshot\/query$/,
        () => ({ json: { list: [snapshot("mugs", { name: "Mugs" })], limited: false } }),
      ],
      [
        "POST",
        /^\/eshop-catalog\/product\/snapshot\/query$/,
        ({ body }) => {
          const page = (body as { pagination?: { index: number } }).pagination?.index ?? 1;
          return {
            json: { total: 1, exact: true, list: page > 1 ? [] : [MUG] },
          };
        },
      ],
      [
        "POST",
        /^\/eshop-inventory\/stock\/snapshot\/query$/,
        () => ({ json: { list: [], limited: false } }),
      ],
    ]);
  }

  it("says the page has no products and links back to the first page while keeping the search", async () => {
    const { transport } = onePage();
    const { router } = renderShop("/?q=mug&page=99", ALICE, transport);
    await screen.findByText("No products");
    expect(screen.getByText("Page 99 has no products.")).toBeInTheDocument();
    expect(screen.queryByText("The catalog has no published products yet.")).toBeNull();
    const firstPage = screen.getByRole("link", { name: /first page/i });
    expect(firstPage).toHaveAttribute("href", "/?q=mug");
    await userEvent.click(firstPage);
    expect(await screen.findByText("Wow mug")).toBeInTheDocument();
    expect(router.state.location.search).toBe("?q=mug");
  });

  it("still says the catalog has no published products when total is 0", async () => {
    const { transport } = catalog([]);
    renderShop("/?page=99", ALICE, transport);
    await screen.findByText("No products");
    expect(screen.getByText("The catalog has no published products yet.")).toBeInTheDocument();
    expect(screen.queryByRole("link", { name: /first page/i })).toBeNull();
  });
});

describe("distinct alerts and focus on retry (#9167)", () => {
  it("distinguishes two reads that fail alike and keeps focus on Try again while retrying", async () => {
    let releaseStockRetry: (() => void) | undefined;
    let stockCalls = 0;
    const { transport } = fakeServices([
      [
        "POST",
        /^\/eshop-catalog\/category\/snapshot\/query$/,
        () => problemAnswer(403, "Forbidden", "wow.auth.forbidden"),
      ],
      [
        "POST",
        /^\/eshop-catalog\/product\/snapshot\/query$/,
        () => ({ json: { total: 1, exact: true, list: [MUG] } }),
      ],
      [
        "POST",
        /^\/eshop-inventory\/stock\/snapshot\/query$/,
        () => problemAnswer(403, "Forbidden", "wow.auth.forbidden"),
      ],
    ]);
    const slowStockRetry: typeof fetch = async (input, init) => {
      if (String(input).endsWith("/eshop-inventory/stock/snapshot/query")) {
        stockCalls += 1;
        if (stockCalls === 2) {
          await new Promise<void>((resolve) => (releaseStockRetry = resolve));
        }
      }
      return transport(input, init);
    };
    renderShop("/", ALICE, slowStockRetry);
    await waitFor(() => expect(screen.getAllByRole("alert")).toHaveLength(2));
    const alerts = screen.getAllByRole("alert");
    expect(alerts[0]).toHaveTextContent(/Catalog categories:.*Forbidden \(403\)/);
    expect(alerts[1]).toHaveTextContent(/Inventory stock:.*Forbidden \(403\)/);

    const retryStock = within(alerts[1]).getByRole("button", { name: "Try again" });
    retryStock.focus();
    expect(document.activeElement).toBe(retryStock);
    await userEvent.click(retryStock);
    await waitFor(() => expect(releaseStockRetry).toBeDefined());
    // While the retry is in flight, the alert stays mounted and focus does not drop to body.
    expect(retryStock).toHaveAttribute("aria-disabled", "true");
    expect(document.activeElement).toBe(retryStock);
    releaseStockRetry?.();
    await waitFor(() => expect(retryStock).toHaveAttribute("aria-disabled", "false"));
    expect(document.activeElement).toBe(retryStock);
  });

  it("reuses the same requestId when retrying add-to-basket after a 502 mayHaveCommitted error", async () => {
    let attempts = 0;
    const { transport, received } = fakeServices([
      [
        "POST",
        /^\/eshop-catalog\/category\/snapshot\/query$/,
        () => ({ json: { list: [snapshot("mugs", { name: "Mugs" })], limited: false } }),
      ],
      [
        "POST",
        /^\/eshop-catalog\/product\/snapshot\/query$/,
        () => ({ json: { total: 1, exact: true, list: [MUG] } }),
      ],
      [
        "POST",
        /^\/eshop-inventory\/stock\/snapshot\/query$/,
        () => ({
          json: {
            list: [snapshot("mug", { available: 5, onHand: 5 })],
            limited: false,
          },
        }),
      ],
      [
        "POST",
        /add-basket-item$/,
        () => {
          attempts += 1;
          if (attempts === 1) {
            return { status: 502, json: { title: "Bad Gateway", status: 502 } };
          }
          return { json: result() };
        },
      ],
    ]);
    renderShop("/", ALICE, transport);
    const addButton = await screen.findByRole("button", {
      name: "Add Wow mug to the basket",
    });
    await waitFor(() => expect(addButton).toBeEnabled());

    await userEvent.click(addButton);
    expect(await screen.findByRole("alert")).toBeInTheDocument();

    await userEvent.click(addButton);
    expect(await screen.findByRole("status")).toHaveTextContent("Added Wow mug to your basket.");

    const addRequests = received.filter((r) => r.path.endsWith("add-basket-item"));
    expect(addRequests).toHaveLength(2);
    expect(addRequests[0].headers["wow-request-id"]).toBeTruthy();
    expect(addRequests[1].headers["wow-request-id"]).toBe(
      addRequests[0].headers["wow-request-id"],
    );
  });
});

describe("adding to the basket again after an answer was lost", () => {
  const stocked = () => catalog([MUG], [snapshot("mug", { available: 5, onHand: 5 })]).transport;
  const ADD = /add-basket-item$/;

  async function pressAdd() {
    const add = await screen.findByRole("button", { name: "Add Wow mug to the basket" });
    await waitFor(() => expect(add).toBeEnabled());
    await userEvent.click(add);
  }

  it("sends the same request until one is answered, then another", async () => {
    const { transport, sent } = loseAnswers(stocked(), ADD, ["network", "gateway"]);
    renderShop("/", ALICE, transport);
    await pressAdd();
    expect(await screen.findByRole("alert")).toHaveTextContent(
      /unknown.*trying again sends the same request/i,
    );
    await pressAdd();
    await waitFor(() => expect(sent).toHaveLength(2));
    await pressAdd();
    expect(await screen.findByRole("status")).toHaveTextContent("Added Wow mug to your basket.");
    await pressAdd();
    await waitFor(() => expect(sent).toHaveLength(4));
    const ids = sent.map((request) => request.id);
    expect(ids[0]).toBeTruthy();
    expect(new Set(ids.slice(0, 3)).size).toBe(1);
    expect(ids[3]).not.toBe(ids[0]);
  });

  it("sends another request after a refusal, which added nothing", async () => {
    const { transport, sent } = loseAnswers(stocked(), ADD, [
      problemAnswer(422, "Unprocessable Content", "eshop-basket.basket.full"),
    ]);
    renderShop("/", ALICE, transport);
    await pressAdd();
    expect(await screen.findByText("eshop-basket.basket.full")).toBeInTheDocument();
    await pressAdd();
    await waitFor(() => expect(sent).toHaveLength(2));
    expect(sent[1].id).not.toBe(sent[0].id);
  });

  it("keeps the request while the buyer goes to another page and back, and apart from another buyer's", async () => {
    const { transport, sent } = loseAnswers(stocked(), ADD, ["gateway", "gateway"]);
    renderShop("/", ALICE, transport);
    await pressAdd();
    await screen.findByRole("alert");
    await userEvent.selectOptions(screen.getByRole("combobox", { name: "User" }), "bob");
    await pressAdd();
    await screen.findByRole("alert");
    await userEvent.selectOptions(screen.getByRole("combobox", { name: "User" }), "alice");
    await userEvent.click(screen.getByRole("link", { name: "Orders" }));
    await userEvent.click(screen.getByRole("link", { name: "Shop" }));
    await pressAdd();
    await waitFor(() => expect(sent).toHaveLength(3));
    expect(sent.map((request) => request.user)).toEqual(["alice", "bob", "alice"]);
    expect(sent[1].id).not.toBe(sent[0].id);
    expect(sent[2].id).toBe(sent[0].id);
  });

  it("takes a new request id for the next press once a retry succeeds while an earlier stalled add is still open", async () => {
    const base = stocked();
    const sent: string[] = [];
    let failFirst!: () => void;
    let calls = 0;
    const heldFirst: typeof fetch = async (input, init) => {
      if (ADD.test(String(input))) {
        calls += 1;
        const headers = new Headers(init?.headers);
        sent.push(headers.get("wow-request-id") ?? "");
        if (calls === 1) {
          await new Promise<void>((resolve) => {
            failFirst = resolve;
          });
          return new Response(
            JSON.stringify({ title: "Bad Gateway", status: 502 }),
            { status: 502, headers: { "content-type": "application/problem+json" } },
          );
        }
      }
      return base(input, init);
    };

    renderShop("/", ALICE, heldFirst);
    // 1. First press stalls while Alice navigates away and back.
    await pressAdd();
    await waitFor(() => expect(sent).toHaveLength(1));
    await userEvent.click(screen.getByRole("link", { name: "Orders" }));
    await userEvent.click(screen.getByRole("link", { name: "Shop" }));

    // 2. Second press reuses the stalled request's id and succeeds.
    await pressAdd();
    expect(await screen.findByRole("status")).toHaveTextContent(
      "Added Wow mug to your basket.",
    );
    expect(sent).toHaveLength(2);
    expect(sent[1]).toBe(sent[0]);

    // 3. Third press is a genuinely new add and must get a fresh request id.
    await pressAdd();
    await waitFor(() => expect(sent).toHaveLength(3));
    expect(sent[2]).toBeTruthy();
    expect(sent[2]).not.toBe(sent[0]);

    // 4. First stalled send failing with 502 later must not reopen the slot.
    failFirst();
    await pressAdd();
    await waitFor(() => expect(sent).toHaveLength(4));
    expect(sent[3]).not.toBe(sent[0]);
    expect(sent[3]).not.toBe(sent[2]);
  });
});
