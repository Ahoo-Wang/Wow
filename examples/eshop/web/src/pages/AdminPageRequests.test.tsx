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

import { fireEvent, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { describe, expect, it } from "vitest";
import {
  ERIN,
  fakeServices,
  loseAnswers,
  problemAnswer,
  renderShop,
  result,
  snapshot,
  type Loss,
} from "@/test/fakeShop";

/** A catalog of one brand, one category and one product, whose commands fail as `losses` say, one each. */
function catalog(losses?: readonly Loss[], status: "DRAFT" | "PUBLISHED" = "DRAFT") {
  const list = (id: string, state: object) => () => ({
    json: { list: [snapshot(id, state)], limited: false },
  });
  const mug = {
    name: "Wow mug",
    description: "",
    price: 8.5,
    status,
    brandId: "wow",
    categoryId: "mugs",
  };
  const { transport } = fakeServices([
    ["POST", /\/brand\/snapshot\/query$/, list("wow", { name: "Wow" })],
    ["POST", /\/category\/snapshot\/query$/, list("mugs", { name: "Mugs" })],
    ["POST", /\/product\/snapshot\/query$/, list("mug", mug)],
    ["POST", /\/stock\/snapshot\/query$/, list("mug", { available: 7, onHand: 10 })],
    ["POST", /\/(brand|category|product|stock)\/[^/]+\/[a-z-]+$/, () => ({ json: result() })],
  ]);
  return loseAnswers(
    transport,
    /\/(brand|category|product|stock)\/(?!snapshot\/)[^/]+\/[a-z-]+$/,
    losses,
  );
}

/** Fills the fields of the form named `form` and presses its button, once the row takes actions. */
async function submit(form: string, values: Record<string, string>) {
  const shown = await screen.findByRole<HTMLFormElement>("form", { name: form });
  const button = shown.querySelector("button")!;
  await waitFor(() => expect(button).not.toHaveAttribute("aria-disabled", "true"));
  for (const [name, value] of Object.entries(values))
    fireEvent.change(shown.elements.namedItem(name) as HTMLInputElement, { target: { value } });
  await userEvent.click(button);
}

async function press(name: string) {
  const button = await screen.findByRole("button", { name });
  await waitFor(() => expect(button).not.toHaveAttribute("aria-disabled", "true"));
  await userEvent.click(button);
}

/** The value the field `name` of the form named `form` shows. */
const shownIn = (form: string, name: string) =>
  (
    screen.getByRole<HTMLFormElement>("form", { name: form }).elements.namedItem(name) as
      | HTMLInputElement
      | HTMLSelectElement
  ).value;

const UNKNOWN = /trying again sends the same request/i;

/** Each command a form of the page sends: its form, what is typed, and what is typed instead. */
const FORMS: [string, string, Record<string, string>, Record<string, string>][] = [
  ["create-brand", "New brand", { id: "acme", name: "Acme" }, { name: "Acme!" }],
  ["rename-brand", "Rename Wow", { name: "Wow!" }, { name: "Wow?" }],
  ["create-category", "New category", { id: "cups", name: "Cups" }, { id: "cup" }],
  ["rename-category", "Rename Mugs", { name: "Cups" }, { name: "Beakers" }],
  ["create-product", "New product", { id: "cup", name: "Wow cup", price: "4.25", brandId: "wow" }, { price: "4.5" }],
  ["change-product-price", "Price of mug", { price: "9" }, { price: "10" }],
  ["receive-stock", "Stock of mug", { quantity: "5" }, { quantity: "6" }],
  ["update-product", "Edit mug", { name: "Wow mug XL", brandId: "" }, { brandId: "wow" }],
  ["discontinue-product", "Discontinue mug", { reason: "Not made" }, { reason: "Not made any more" }],
];

const EDITED = ["update-product", "discontinue-product"];

describe("a change of the catalog whose answer was lost", () => {
  it.each(FORMS)(
    "%s goes out as the same request from the form as it stands, until it is answered",
    async (command, form, typed) => {
      const { transport, sent } = catalog(["gateway", "network"]);
      renderShop("/admin", ERIN, transport);
      if (EDITED.includes(command)) await press("Edit Wow mug");
      await submit(form, typed);
      expect(await screen.findByRole("alert")).toHaveTextContent(UNKNOWN);
      for (const [name, value] of Object.entries(typed)) expect(shownIn(form, name)).toBe(value);
      await submit(form, {});
      await waitFor(() => expect(sent).toHaveLength(2));
      expect(await screen.findByRole("alert")).toHaveTextContent(UNKNOWN);
      await submit(form, {});
      expect(await screen.findByRole("status")).toBeInTheDocument();
      // Carried out: the same thing once more is another request.
      await submit(form, typed);
      await waitFor(() => expect(sent).toHaveLength(4));
      const ids = sent.map((request) => request.id);
      expect(sent.every((request) => request.path.endsWith(command))).toBe(true);
      expect(ids[0]).toBeTruthy();
      expect(new Set(ids.slice(0, 3)).size).toBe(1);
      expect(ids[3]).not.toBe(ids[0]);
    },
  );

  it.each(FORMS)("%s is another request once it says something else", async (command, form, typed, instead) => {
    const { transport, sent } = catalog(["gateway", "gateway"]);
    renderShop("/admin", ERIN, transport);
    if (EDITED.includes(command)) await press("Edit Wow mug");
    await submit(form, typed);
    await screen.findByRole("alert");
    await submit(form, instead);
    await waitFor(() => expect(sent).toHaveLength(2));
    await screen.findByRole("alert");
    await submit(form, {});
    await waitFor(() => expect(sent).toHaveLength(3));
    expect(sent[1].id).not.toBe(sent[0].id);
    expect(sent[2].id).toBe(sent[1].id);
  });

  it.each([
    ["publish-product", "Publish Wow mug", "DRAFT"],
    ["delist-product", "Delist Wow mug", "PUBLISHED"],
  ] as const)("%s goes out as the same request until it is answered", async (command, button, status) => {
    const { transport, sent } = catalog(["gateway"], status);
    renderShop("/admin", ERIN, transport);
    await press(button);
    expect(await screen.findByRole("alert")).toHaveTextContent(UNKNOWN);
    await press(button);
    expect(await screen.findByRole("status")).toBeInTheDocument();
    await press(button);
    await waitFor(() => expect(sent).toHaveLength(3));
    expect(sent.every((request) => request.path.endsWith(command))).toBe(true);
    expect(sent[1].id).toBe(sent[0].id);
    expect(sent[2].id).not.toBe(sent[0].id);
  });

  it("holds each change of a product apart, and across pages", async () => {
    const { transport, sent } = catalog(["gateway", "gateway"]);
    renderShop("/admin", ERIN, transport);
    await submit("Price of mug", { price: "9" });
    await screen.findByRole("alert");
    await submit("Stock of mug", { quantity: "5" });
    await waitFor(() => expect(sent).toHaveLength(2));
    await userEvent.click(screen.getByRole("link", { name: "Shop" }));
    await userEvent.click(screen.getByRole("link", { name: "Catalog admin" }));
    await submit("Price of mug", { price: "9" });
    await waitFor(() => expect(sent).toHaveLength(3));
    await submit("Stock of mug", { quantity: "5" });
    await waitFor(() => expect(sent).toHaveLength(4));
    const [price, stock, priceAgain, stockAgain] = sent.map((request) => request.id);
    expect(stock).not.toBe(price);
    expect(priceAgain).toBe(price);
    expect(stockAgain).toBe(stock);
  });

  it("takes a new request after a refusal, and leaves the form to be corrected", async () => {
    const { transport, sent } = catalog([problemAnswer(409, "Conflict", "eshop-catalog.brand.name-taken")]);
    renderShop("/admin", ERIN, transport);
    await submit("New brand", { id: "acme", name: "Wow" });
    expect(await screen.findByRole("alert")).not.toHaveTextContent(UNKNOWN);
    expect(shownIn("New brand", "name")).toBe("Wow");
    await submit("New brand", {});
    await waitFor(() => expect(sent).toHaveLength(2));
    expect(sent[1].id).not.toBe(sent[0].id);
  });
});
