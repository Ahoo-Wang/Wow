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

import { render, screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { describe, expect, it } from "vitest";
import { money, useLoad } from "@/shop/useLoad";
import {
  ALICE,
  type Answer,
  ERIN,
  fakeServices,
  listAnswer,
  holdReads,
  problemAnswer,
  renderShop,
  result,
  snapshot,
} from "@/test/fakeShop";

function catalog(
  createAnswer = (): Answer => ({ json: result() }),
  publishAnswer = (): Answer => ({ json: result() }),
) {
  return fakeServices([
    [
      "POST",
      /^\/eshop-catalog\/brand\/snapshot\/query$/,
      () => ({ json: { list: [snapshot("wow", { name: "Wow" })], limited: false } }),
    ],
    [
      "POST",
      /^\/eshop-catalog\/category\/snapshot\/query$/,
      () => ({ json: { list: [snapshot("mugs", { name: "Mugs" })], limited: false } }),
    ],
    [
      "POST",
      /^\/eshop-catalog\/product\/snapshot\/query$/,
      () => ({
        json: {
          list: [
            snapshot("mug", {
              name: "Wow mug",
              description: "",
              price: 8.5,
              status: "DRAFT",
              brandId: "wow",
              categoryId: "mugs",
            }),
          ],
          limited: false,
        },
      }),
    ],
    [
      "POST",
      /^\/eshop-inventory\/stock\/snapshot\/query$/,
      () => ({
        json: {
          list: [snapshot("mug", { available: 7, onHand: 10, reservations: {} })],
          limited: false,
        },
      }),
    ],
    ["POST", /create-product$/, createAnswer],
    ["POST", /publish-product$/, publishAnswer],
    [
      "POST",
      /\/(create-brand|create-category|rename-brand|rename-category|change-product-price|update-product|discontinue-product|receive-stock)$/,
      () => ({ json: result() }),
    ],
  ]);
}

describe("the catalog admin", () => {
  it("shows each product with its brand, category and stock, read in one query", async () => {
    const { transport, received } = catalog();
    renderShop("/admin", ERIN, transport);
    const row = await screen.findByTestId("admin-product");
    expect(within(row).getByText("mug · Wow · Mugs")).toBeInTheDocument();
    expect(await within(row).findByText("7 / 10")).toBeInTheDocument();
    expect(screen.getByRole("columnheader", { name: "Stock (available / on hand)" })).toBeInTheDocument();
    expect(
      received.filter((r) => r.path.startsWith("/eshop-inventory/")).map((r) => r.path),
    ).toEqual(["/eshop-inventory/stock/snapshot/query"]);
    expect(screen.getByRole("list", { name: "Brands" })).toHaveTextContent("Wow");
    expect(screen.getByRole("list", { name: "Categories" })).toHaveTextContent("Mugs");
  });

  it("creates a product as a draft of the brand and category chosen", async () => {
    const { transport, received } = catalog();
    renderShop("/admin", ERIN, transport);
    const form = await screen.findByRole("form", { name: "New product" });
    await waitFor(() =>
      expect(within(form).getAllByRole("option", { name: "Wow" })).toHaveLength(1),
    );
    await userEvent.type(within(form).getByLabelText("Id"), "cup");
    await userEvent.type(within(form).getByLabelText("Name"), "Wow cup");
    await userEvent.type(within(form).getByLabelText("Price"), "4.25");
    await userEvent.selectOptions(within(form).getByLabelText("Brand"), "wow");
    await userEvent.selectOptions(within(form).getByLabelText("Category"), "mugs");
    await userEvent.click(within(form).getByRole("button", { name: "Create product" }));
    await waitFor(() =>
      expect(received.some((r) => r.path.endsWith("create-product"))).toBe(true),
    );
    const create = received.find((r) => r.path.endsWith("create-product"));
    expect(create?.path).toBe("/eshop-catalog/product/cup/create-product");
    expect(create?.headers).toMatchObject({ "wow-user": "erin", "wow-roles": "employee" });
    expect(create?.body).toEqual({
      name: "Wow cup",
      price: 4.25,
      description: "",
      brandId: "wow",
      categoryId: "mugs",
    });
  });

  it("changes a price, publishes, and receives stock", async () => {
    const { transport, received } = catalog();
    renderShop("/admin", ERIN, transport);
    const row = await screen.findByTestId("admin-product");
    await userEvent.type(within(row).getByLabelText("New price of mug"), "9");
    await userEvent.click(within(row).getByRole("button", { name: "Change the price of Wow mug" }));
    expect(await screen.findByRole("status")).toHaveTextContent("Changed the price of Wow mug to $9.00.");
    expect(within(row).getByLabelText("New price of mug")).toHaveValue(null);
    await userEvent.click(within(row).getByRole("button", { name: "Publish Wow mug" }));
    await userEvent.type(within(row).getByLabelText("Quantity of mug received"), "5");
    await userEvent.click(within(row).getByRole("button", { name: "Receive stock of Wow mug" }));
    await waitFor(() =>
      expect(received.some((r) => r.path.endsWith("receive-stock"))).toBe(true),
    );
    const posts = received.filter((r) => r.method === "POST" && !r.path.endsWith("query"));
    expect(posts.map((r) => [r.path, r.body])).toEqual([
      ["/eshop-catalog/product/mug/change-product-price", { price: 9 }],
      ["/eshop-catalog/product/mug/publish-product", {}],
      ["/eshop-inventory/stock/mug/receive-stock", { quantity: 5 }],
    ]);
  });

  it("edits a product's brand and category, and discontinues it (UI-48)", async () => {
    const { transport, received } = catalog();
    renderShop("/admin", ERIN, transport);
    await userEvent.click(await screen.findByRole("button", { name: "Edit Wow mug" }));
    const edit = screen.getByRole("form", { name: "Edit mug" });
    await userEvent.clear(within(edit).getByLabelText("Name"));
    await userEvent.type(within(edit).getByLabelText("Name"), "Wow mug XL");
    await userEvent.selectOptions(within(edit).getByLabelText("Brand"), "");
    await userEvent.click(within(edit).getByRole("button", { name: "Save Wow mug" }));
    await waitFor(() =>
      expect(received.some((r) => r.path.endsWith("update-product"))).toBe(true),
    );
    expect(received.find((r) => r.path.endsWith("update-product"))).toMatchObject({
      path: "/eshop-catalog/product/mug/update-product",
      body: { name: "Wow mug XL", description: "", brandId: null, categoryId: "mugs" },
    });
    const discontinue = screen.getByRole("form", { name: "Discontinue mug" });
    await userEvent.type(within(discontinue).getByLabelText(/Discontinue for good/), "No longer made");
    await userEvent.click(within(discontinue).getByRole("button", { name: "Discontinue Wow mug" }));
    await waitFor(() =>
      expect(received.find((r) => r.path.endsWith("discontinue-product"))?.body).toEqual({
        reason: "No longer made",
      }),
    );
  });

  it("renames a brand in place", async () => {
    const { transport, received } = catalog();
    renderShop("/admin", ERIN, transport);
    const brands = await screen.findByRole("list", { name: "Brands" });
    await userEvent.type(within(brands).getByLabelText("New name of Wow"), "Wow!");
    await userEvent.click(within(brands).getByRole("button", { name: "Rename Wow" }));
    await waitFor(() =>
      expect(received.find((r) => r.path.endsWith("rename-brand"))).toMatchObject({
        path: "/eshop-catalog/brand/wow/rename-brand",
        body: { name: "Wow!" },
      }),
    );
    expect(await within(brands).findByRole("status")).toHaveTextContent("Renamed Wow to Wow!.");
  });

  it("shows a refusal under the row it answers, not at the top of the page (UI-47)", async () => {
    const { transport } = catalog(undefined, () =>
      problemAnswer(409, "Incomplete", "eshop-catalog.product.incomplete", {
        detail: "The product needs a brand and a category.",
      }),
    );
    renderShop("/admin", ERIN, transport);
    await userEvent.click(await screen.findByRole("button", { name: "Publish Wow mug" }));
    const alert = await screen.findByRole("alert");
    expect(alert).toHaveTextContent("eshop-catalog.product.incomplete");
    // The alert is in the product table, right after the row: where the employee pressed Publish.
    expect(screen.getByRole("table", { name: "Catalog products" })).toContainElement(alert);
  });

  it("shows an invalid command with its violations", async () => {
    const { transport } = catalog(() =>
      problemAnswer(400, "Bad Request", "wow.command.invalid", {
        detail: "CreateProduct is invalid.",
        violations: [{ path: "price", code: "positive", message: "must be greater than 0" }],
      }),
    );
    renderShop("/admin", ERIN, transport);
    const form = await screen.findByRole("form", { name: "New product" });
    await userEvent.type(within(form).getByLabelText("Name"), "Free mug");
    await userEvent.type(within(form).getByLabelText("Price"), "0");
    await userEvent.click(within(form).getByRole("button", { name: "Create product" }));
    expect(await screen.findByText("wow.command.invalid")).toBeInTheDocument();
    expect(screen.getByText("CreateProduct is invalid.")).toBeInTheDocument();
    expect(screen.getByText(/must be greater than 0/)).toBeInTheDocument();
  });

  it("tells a buyer the catalog refuses its changes", async () => {
    renderShop("/admin", ALICE, catalog().transport);
    expect(await screen.findByRole("note")).toHaveTextContent(
      "Only an employee changes the catalog and the stock",
    );
  });

  it("guards against double submission while an action is in flight and validates price/stock inputs (#8365)", async () => {
    let release!: () => void;
    let publishCalls = 0;
    const { transport } = catalog();
    const delayed: typeof transport = (input, init) => {
      if (String(input).includes("publish-product")) {
        publishCalls += 1;
        return new Promise<Response>((resolve) => {
          release = () => resolve(transport(input, init));
        });
      }
      return transport(input, init);
    };
    renderShop("/admin", ERIN, delayed);
    const publish = await screen.findByRole("button", { name: "Publish Wow mug" });
    const row = screen.getByTestId("admin-product");
    expect(within(row).getByLabelText("New price of mug")).toBeRequired();
    expect(within(row).getByLabelText("New price of mug")).toHaveAttribute("min", "0");
    expect(within(row).getByLabelText("Quantity of mug received")).toBeRequired();
    expect(within(row).getByLabelText("Quantity of mug received")).toHaveAttribute("min", "1");

    await userEvent.click(publish);
    await userEvent.click(publish);
    expect(publishCalls).toBe(1);
    release();
    expect(await screen.findByRole("status")).toHaveTextContent("Published Wow mug.");
  });

  it("allows submitting independent forms concurrently while guarding duplicate submissions of the same form", async () => {
    let releaseBrand!: () => void;
    let brandCalls = 0;
    let categoryCalls = 0;
    const { transport } = catalog();
    const delayed: typeof transport = (input, init) => {
      const path = String(input);
      if (path.includes("create-brand")) {
        brandCalls += 1;
        return new Promise<Response>((resolve) => {
          releaseBrand = () => resolve(transport(input, init));
        });
      }
      if (path.includes("create-category")) {
        categoryCalls += 1;
      }
      return transport(input, init);
    };
    renderShop("/admin", ERIN, delayed);
    const brandForm = await screen.findByRole("form", { name: "New brand" });
    const categoryForm = screen.getByRole("form", { name: "New category" });

    await userEvent.type(within(brandForm).getByLabelText("Id"), "acme");
    await userEvent.type(within(brandForm).getByLabelText("Name"), "Acme");
    await userEvent.click(within(brandForm).getByRole("button", { name: "Create brand" }));
    // Duplicate submission of the same in-flight form is ignored.
    await userEvent.click(within(brandForm).getByRole("button", { name: "Create brand" }));
    expect(brandCalls).toBe(1);

    // An independent form submits while the first is still in flight.
    await userEvent.type(within(categoryForm).getByLabelText("Id"), "cups");
    await userEvent.type(within(categoryForm).getByLabelText("Name"), "Cups");
    await userEvent.click(within(categoryForm).getByRole("button", { name: "Create category" }));
    await waitFor(() => expect(categoryCalls).toBe(1));

    releaseBrand();
    expect(await within(brandForm.parentElement!).findByRole("status")).toHaveTextContent(
      "Created Acme.",
    );
  });
});

/**
 * A product whose list reads can be held: `product.status` is what the next
 * read answers. A row offers Publish or Delist by the status it shows, so
 * the two are held until the list read after an action lands (#9108).
 */
function heldCatalog(status: "DRAFT" | "PUBLISHED") {
  const product = { status };
  const services = fakeServices([
    [
      "POST",
      /^\/eshop-catalog\/(brand|category)\/snapshot\/query$/,
      () => ({ json: { list: [], limited: false } }),
    ],
    [
      "POST",
      /^\/eshop-catalog\/product\/snapshot\/query$/,
      () => ({
        json: {
          list: [
            snapshot("mug", {
              name: "Wow mug",
              description: "",
              price: 8.5,
              status: product.status,
              brandId: null,
              categoryId: null,
            }),
          ],
          limited: false,
        },
      }),
    ],
    [
      "POST",
      /^\/eshop-inventory\/stock\/snapshot\/query$/,
      () => ({ json: { list: [], limited: false } }),
    ],
    ["POST", /(publish|delist|discontinue)-product$/, () => ({ json: result() })],
    ["POST", /receive-stock$/, () => ({ json: result() })],
  ]);
  const reads = holdReads(
    services.transport,
    "POST",
    /^\/eshop-catalog\/product\/snapshot\/query$/,
  );
  const actions = () =>
    services.received
      .filter((r) => /(publish|delist|discontinue)-product$|receive-stock$/.test(r.path))
      .map((r) => r.path);
  return { product, reads, actions };
}

describe("Publish and Delist while the products are read again (#9108)", () => {
  it("holds Publish until the row shows the product published", async () => {
    const { product, reads, actions } = heldCatalog("DRAFT");
    renderShop("/admin", ERIN, reads.transport);
    const publish = await screen.findByRole("button", { name: "Publish Wow mug" });
    reads.hold();
    await userEvent.click(publish);
    expect(await screen.findByRole("status")).toHaveTextContent("Published Wow mug.");
    await waitFor(() => expect(reads.held).toBeGreaterThan(0));
    expect(publish).toHaveAttribute("aria-disabled", "true");
    await userEvent.click(publish);
    expect(actions()).toEqual(["/eshop-catalog/product/mug/publish-product"]);
    product.status = "PUBLISHED";
    reads.release();
    expect(await screen.findByRole("button", { name: "Delist Wow mug" })).toHaveAttribute(
      "aria-disabled",
      "false",
    );
  });

  it("holds Delist until the row shows the product delisted", async () => {
    const { product, reads, actions } = heldCatalog("PUBLISHED");
    renderShop("/admin", ERIN, reads.transport);
    const delist = await screen.findByRole("button", { name: "Delist Wow mug" });
    reads.hold();
    await userEvent.click(delist);
    await waitFor(() => expect(reads.held).toBeGreaterThan(0));
    expect(delist).toHaveAttribute("aria-disabled", "true");
    await userEvent.click(delist);
    expect(actions()).toEqual(["/eshop-catalog/product/mug/delist-product"]);
    product.status = "DRAFT";
    reads.release();
    expect(await screen.findByRole("button", { name: "Publish Wow mug" })).toHaveAttribute(
      "aria-disabled",
      "false",
    );
  });

  it("receives nothing for a product discontinued until the list shows it gone", async () => {
    const { reads, actions } = heldCatalog("DRAFT");
    renderShop("/admin", ERIN, reads.transport);
    await userEvent.click(await screen.findByRole("button", { name: "Edit Wow mug" }));
    await userEvent.type(screen.getByLabelText("Discontinue for good, because"), "Gone");
    reads.hold();
    await userEvent.click(screen.getByRole("button", { name: "Discontinue Wow mug" }));
    await waitFor(() => expect(reads.held).toBeGreaterThan(0));
    // Its row is still shown: none of its actions does anything.
    const receive = screen.getByRole("button", { name: "Receive stock of Wow mug" });
    expect(receive).toHaveAttribute("aria-disabled", "true");
    await userEvent.type(screen.getByLabelText("Quantity of mug received"), "5");
    await userEvent.click(receive);
    expect(actions()).toEqual(["/eshop-catalog/product/mug/discontinue-product"]);
  });

  it("names the catalog when the read again fails, and its retry gives the row back", async () => {
    const { product, reads, actions } = heldCatalog("DRAFT");
    renderShop("/admin", ERIN, reads.transport);
    const publish = await screen.findByRole("button", { name: "Publish Wow mug" });
    reads.hold();
    await userEvent.click(publish);
    await waitFor(() => expect(reads.held).toBeGreaterThan(0));
    product.status = "PUBLISHED";
    reads.fail();
    const alert = await screen.findByText(/The catalog service did not answer \(502 Bad Gateway\)/);
    await userEvent.click(within(alert.closest("[role=alert]") as HTMLElement).getByRole("button", { name: "Try again" }));
    const delist = await screen.findByRole("button", { name: "Delist Wow mug" });
    expect(delist).toHaveAttribute("aria-disabled", "false");
    await userEvent.click(delist);
    await waitFor(() => expect(actions()).toHaveLength(2));
  });
});

describe("useLoad and money (#8365)", () => {
  it("formats exact decimal strings and numbers with cached USD formatter", () => {
    expect(money(12.5)).toBe("$12.50");
    expect(money("12345678901234567890.12")).toBe("$12,345,678,901,234,567,890.12");
    expect(money("invalid")).toBe("$NaN");
  });

  it("shows loading on retry from failure and refreshing on reload of loaded data", async () => {
    let calls = 0;
    let release!: (value: string) => void;
    function Probe() {
      const [loaded, reload] = useLoad(async () => {
        calls += 1;
        if (calls === 1) throw new Error("offline");
        return new Promise<string>((resolve) => {
          release = resolve;
        });
      }, "k");
      const label =
        loaded.status === "loaded"
          ? `${loaded.value}${loaded.refreshing ? ":refreshing" : ""}`
          : loaded.status;
      return (
        <div>
          <span data-testid="state">{label}</span>
          <button type="button" onClick={reload}>
            Reload
          </button>
        </div>
      );
    }
    render(<Probe />);
    expect(await screen.findByTestId("state")).toHaveTextContent("failed");
    await userEvent.click(screen.getByRole("button", { name: "Reload" }));
    expect(screen.getByTestId("state")).toHaveTextContent("loading");
    release("first");
    expect(await screen.findByTestId("state")).toHaveTextContent("first");
    await userEvent.click(screen.getByRole("button", { name: "Reload" }));
    expect(screen.getByTestId("state")).toHaveTextContent("first:refreshing");
    release("second");
    expect(await screen.findByTestId("state")).toHaveTextContent("second");
  });
});

/** Numbered ids and names: id `p-0000` is named by `name(0)`. */
function numbered<S>(count: number, prefix: string, state: (index: number) => S) {
  return Array.from({ length: count }, (_, index) =>
    snapshot(`${prefix}-${String(index).padStart(4, "0")}`, state(index)),
  );
}

/** A catalog whose queries answer as the service does: each list at most its limit, and whether more matched. */
function largeCatalog({
  brands = numbered(1, "b", () => ({ name: "Wow" })),
  categories = numbered(1, "c", () => ({ name: "Mugs" })),
  products = [] as object[],
  stock = [] as object[],
} = {}) {
  return fakeServices([
    ["POST", /^\/eshop-catalog\/brand\/snapshot\/query$/, ({ body }) => listAnswer(brands, body)],
    ["POST", /^\/eshop-catalog\/category\/snapshot\/query$/, ({ body }) => listAnswer(categories, body)],
    ["POST", /^\/eshop-catalog\/product\/snapshot\/query$/, ({ body }) => listAnswer(products, body)],
    ["POST", /^\/eshop-inventory\/stock\/snapshot\/query$/, ({ body }) => listAnswer(stock, body)],
    ["POST", /update-product$/, () => ({ json: result() })],
  ]);
}

/** `count` drafts, whose names run the other way from their ids. */
function products(count: number) {
  return numbered(count, "p", (index) => ({
    name: `Product ${String(count - 1 - index).padStart(4, "0")}`,
    description: "",
    price: 8.5,
    status: "DRAFT",
    brandId: null,
    categoryId: null,
  }));
}

describe("the catalog admin of a catalog past one answer (#9120)", () => {
  it("lists every product, by name, page by page through the service's cursor", async () => {
    const { transport, received } = largeCatalog({ products: products(240) });
    renderShop("/admin", ERIN, transport);
    const table = await screen.findByRole("table", { name: "Catalog products" });
    const rows = within(table).getAllByTestId("admin-product");
    expect(rows).toHaveLength(240);
    expect(rows[0]).toHaveTextContent("Product 0000");
    expect(rows[239]).toHaveTextContent("Product 0239");
    const reads = received.filter((r) => r.path === "/eshop-catalog/product/snapshot/query");
    expect(reads.map((r) => r.body)).toEqual([
      { kind: "cursor", filter: { op: "match-all" }, sort: [{ field: "state.name", direction: "asc" }] },
      { kind: "cursor", filter: { op: "match-all" }, sort: [{ field: "state.name", direction: "asc" }], cursor: "after-100" },
      { kind: "cursor", filter: { op: "match-all" }, sort: [{ field: "state.name", direction: "asc" }], cursor: "after-200" },
    ]);
    expect(screen.queryByText(/the catalog has more/)).toBeNull();
  });

  it("says which products it lists when the catalog says it has more and answers none", async () => {
    const two = products(2);
    let reads = 0;
    const { transport } = fakeServices([
      ["POST", /^\/eshop-catalog\/(brand|category)\/snapshot\/query$/, () => ({ json: { list: [], limited: false } })],
      [
        "POST",
        /^\/eshop-catalog\/product\/snapshot\/query$/,
        () => ({ json: { list: reads++ === 0 ? two : [], nextCursor: "more" } }),
      ],
      ["POST", /^\/eshop-inventory\/stock\/snapshot\/query$/, ({ body }) => listAnswer([], body)],
    ]);
    renderShop("/admin", ERIN, transport);
    const table = await screen.findByRole("table", { name: "Catalog products" });
    expect(within(table).getAllByTestId("admin-product")).toHaveLength(2);
    expect(screen.getByText("The first 2 products by name are listed: the catalog has more.")).toBeInTheDocument();
  });

  it("lists every brand and category, and offers each in a product's form", async () => {
    const { transport } = largeCatalog({
      brands: numbered(240, "b", (index) => ({ name: `Brand ${String(index).padStart(4, "0")}` })),
      categories: numbered(230, "c", (index) => ({ name: `Category ${String(index).padStart(4, "0")}` })),
    });
    renderShop("/admin", ERIN, transport);
    const brands = await screen.findByRole("list", { name: "Brands" });
    expect(within(brands).getAllByRole("listitem")).toHaveLength(240);
    expect(within(screen.getByRole("list", { name: "Categories" })).getAllByRole("listitem")).toHaveLength(230);
    const form = screen.getByRole("form", { name: "New product" });
    // "None" and every brand.
    expect(within(within(form).getByLabelText("Brand")).getAllByRole("option")).toHaveLength(241);
    expect(within(within(form).getByLabelText("Category")).getAllByRole("option")).toHaveLength(231);
  });

  it("reads the stock of every product listed, 200 ids a query at most", async () => {
    const stock = numbered(240, "p", (index) => ({ available: index, onHand: index, reservations: {} }));
    const { transport, received } = largeCatalog({ products: products(240), stock });
    renderShop("/admin", ERIN, transport);
    const table = await screen.findByRole("table", { name: "Catalog products" });
    await waitFor(() =>
      expect(within(within(table).getAllByTestId("admin-product")[0]).getByTestId("stock")).toHaveTextContent(
        "239 / 239",
      ),
    );
    const reads = received.filter((r) => r.path === "/eshop-inventory/stock/snapshot/query");
    expect(
      reads.map((r) => (r.body as { filter: { values: string[] }; limit: number })).map(
        (body) => [body.filter.values.length, body.limit],
      ),
    ).toEqual([
      [200, 200],
      [40, 40],
    ]);
  });

  it("says no product is listed, not that there are none, when the catalog says it has some and answers none", async () => {
    const { transport } = fakeServices([
      ["POST", /^\/eshop-catalog\/(brand|category)\/snapshot\/query$/, () => ({ json: { list: [], limited: false } })],
      [
        "POST",
        /^\/eshop-catalog\/product\/snapshot\/query$/,
        () => ({ json: { list: [], nextCursor: "more" } }),
      ],
    ]);
    renderShop("/admin", ERIN, transport);
    expect(await screen.findByText("No products are listed: the catalog says it has some.")).toBeInTheDocument();
    expect(screen.queryByText("No products yet")).toBeNull();
  });

  it("keeps a product's brand and category the lists do not hold when its edit is saved", async () => {
    const { transport, received } = largeCatalog({
      products: [
        snapshot("mug", {
          name: "Wow mug",
          description: "",
          price: 8.5,
          status: "DRAFT",
          brandId: "gone",
          categoryId: "past-the-cut",
        }),
      ],
    });
    renderShop("/admin", ERIN, transport);
    await userEvent.click(await screen.findByRole("button", { name: "Edit Wow mug" }));
    const form = screen.getByRole("form", { name: "Edit mug" });
    expect(within(form).getByLabelText("Brand")).toHaveValue("gone");
    expect(within(form).getByLabelText("Category")).toHaveValue("past-the-cut");
    await userEvent.click(within(form).getByRole("button", { name: "Save Wow mug" }));
    await waitFor(() => expect(received.some((r) => r.path.endsWith("update-product"))).toBe(true));
    expect(received.find((r) => r.path.endsWith("update-product"))?.body).toMatchObject({
      brandId: "gone",
      categoryId: "past-the-cut",
    });
  });
});
