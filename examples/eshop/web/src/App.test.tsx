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

import { render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { createMemoryRouter, RouterProvider } from "react-router";
import { afterEach, describe, expect, it } from "vitest";
import { routes } from "@/App";
import { SessionProvider } from "@/shop/session";
import { ALICE, fakeServices, renderShop, stateView } from "@/test/fakeShop";

function renderApp() {
  const services = fakeServices([
    ["POST", /category\/snapshot\/query$/, () => ({ json: { list: [], limited: false } })],
    [
      "POST",
      /product\/snapshot\/query$/,
      () => ({ json: { total: 0, exact: true, list: [] } }),
    ],
  ]);
  render(
    <SessionProvider transport={services.transport}>
      <RouterProvider router={createMemoryRouter(routes)} />
    </SessionProvider>,
  );
  return services;
}

describe("a page", () => {
  it("names itself in the title", async () => {
    renderApp();
    await screen.findByText("No products");
    expect(document.title).toBe("Shop · Wow eShop");
  });

  it("not found is the shop's own, inside its header (UI-56)", async () => {
    const services = fakeServices([]);
    render(
      <SessionProvider transport={services.transport}>
        <RouterProvider router={createMemoryRouter(routes, { initialEntries: ["/nope"] })} />
      </SessionProvider>,
    );
    expect(await screen.findByText("Page not found")).toBeInTheDocument();
    expect(screen.getByRole("navigation", { name: "Main" })).toBeInTheDocument();
    expect(screen.getByRole("link", { name: "Browse the shop" })).toHaveAttribute("href", "/");
    expect(document.title).toBe("Not found · Wow eShop");
  });
});

describe("the user switcher", () => {
  afterEach(() => localStorage.clear());

  it("acts as the first buyer by default, with the buyer's pages", async () => {
    renderApp();
    expect(screen.getByLabelText("User")).toHaveValue("alice");
    expect(screen.getByRole("link", { name: "Basket" })).toBeInTheDocument();
    expect(screen.queryByRole("link", { name: "Catalog admin" })).toBeNull();
    expect(await screen.findByText("No products")).toBeInTheDocument();
  });

  it("switches to the employee, remembers it, and sends the employee's headers", async () => {
    const { received } = renderApp();
    await userEvent.selectOptions(screen.getByLabelText("User"), "erin");
    expect(localStorage.getItem("wow-eshop-web.user")).toBe("erin");
    expect(screen.getByRole("link", { name: "Catalog admin" })).toBeInTheDocument();
    expect(screen.queryByRole("link", { name: "Basket" })).toBeNull();
    await waitFor(() =>
      expect(received.at(-1)?.headers).toMatchObject({
        "wow-user": "erin",
        "wow-roles": "employee",
      }),
    );
  });

  it("starts as the user it remembers", () => {
    localStorage.setItem("wow-eshop-web.user", "bob");
    renderApp();
    expect(screen.getByLabelText("User")).toHaveValue("bob");
  });
});

describe("the basket's count in the header (#9107)", () => {
  /** The shop page, its basket read answering `items`, or a gateway's 502 when it is `"down"`. */
  function shopWithBasket(items: "down" | { productId: string; unitPrice: number; quantity: number }[]) {
    return fakeServices([
      ["POST", /category\/snapshot\/query$/, () => ({ json: { list: [], limited: false } })],
      [
        "POST",
        /product\/snapshot\/query$/,
        () => ({ json: { total: 0, exact: true, list: [] } }),
      ],
      [
        "GET",
        /^\/eshop-basket\/basket\/state$/,
        () =>
          items === "down"
            ? { status: 502, json: { title: "Bad Gateway", status: 502 } }
            : {
                json: stateView("eshop-basket", "basket", "alice", { checkouts: 0, items }, "alice"),
              },
      ],
    ]);
  }

  it("counts the items the basket holds", async () => {
    const { transport } = shopWithBasket([{ productId: "mug", unitPrice: 8.5, quantity: 3 }]);
    renderShop("/", ALICE, transport);
    expect(await screen.findByTestId("basket-count")).toHaveTextContent("3");
  });

  it("shows no count, never 0, when the basket does not answer", async () => {
    const { transport, received } = shopWithBasket("down");
    renderShop("/", ALICE, transport);
    await waitFor(() =>
      expect(received.some((r) => r.path === "/eshop-basket/basket/state")).toBe(true),
    );
    await screen.findByText("No products");
    expect(screen.queryByTestId("basket-count")).toBeNull();
    expect(screen.getByRole("link", { name: "Basket" })).not.toHaveTextContent("0");
  });
});
