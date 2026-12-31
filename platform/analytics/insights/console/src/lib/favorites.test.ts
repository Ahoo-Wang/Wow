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

import { act, renderHook } from "@testing-library/react";
import { StrictMode } from "react";
import { afterEach, describe, expect, it, vi } from "vitest";
import { useFavoriteDatasets } from "./favorites.ts";

interface TestCaller {
  readonly tenant: string;
  readonly user: string;
  readonly roles?: readonly string[];
}

const ALICE: TestCaller = { tenant: "t1", user: "alice", roles: ["r1"] };
const BOB: TestCaller = { tenant: "t1", user: "bob", roles: ["r1"] };

/** The hook drawn for `caller`, and what every render of it returned, by who it was for. */
function drawn(caller: TestCaller | null) {
  const renders: { user: string | null; favorites: string[] }[] = [];
  const view = renderHook(
    (props: { caller: TestCaller | null }) => {
      const hook = useFavoriteDatasets(props.caller);
      renders.push({
        user: props.caller?.user ?? null,
        favorites: [...hook.favorites],
      });
      return hook;
    },
    { initialProps: { caller }, wrapper: StrictMode },
  );
  return {
    ...view,
    renders,
    toggle: (id: string) => act(() => view.result.current.toggleFavorite(id)),
    favorites: () => [...view.result.current.favorites],
  };
}

function kept(caller: TestCaller): unknown {
  const key = `wow-insights-favorites:${JSON.stringify([caller.tenant, caller.user])}`;
  return JSON.parse(window.localStorage.getItem(key) ?? "null");
}

afterEach(() => {
  vi.restoreAllMocks();
  window.localStorage.clear();
});

describe("useFavoriteDatasets", () => {
  it("isolates favorites per tenant and user, and updates when caller switches", () => {
    const aliceT2: TestCaller = { ...ALICE, tenant: "t2" };
    const { toggle, favorites, rerender } = drawn(ALICE);

    toggle("orders.sales");
    expect(favorites()).toEqual(["orders.sales"]);

    // Another user in the same tenant sees none of Alice's favorites.
    rerender({ caller: BOB });
    expect(favorites()).toEqual([]);
    toggle("inventory.stock");
    expect(favorites()).toEqual(["inventory.stock"]);

    // Same user in a different tenant sees none of t1's favorites.
    rerender({ caller: aliceT2 });
    expect(favorites()).toEqual([]);

    // Original caller returns (with updated roles) and keeps their favorites.
    rerender({ caller: { ...ALICE, roles: ["r1", "r2"] } });
    expect(favorites()).toEqual(["orders.sales"]);

    // Bob's favorites remain intact under Bob's key.
    rerender({ caller: BOB });
    expect(favorites()).toEqual(["inventory.stock"]);
    expect(kept(ALICE)).toEqual(["orders.sales"]);
    expect(kept(BOB)).toEqual(["inventory.stock"]);
    expect(kept(aliceT2)).toBeNull();
  });

  it("never renders one caller with another's favorites, signing in, out and over", () => {
    const { toggle, rerender, renders } = drawn(ALICE);
    toggle("orders.sales");
    renders.length = 0;
    rerender({ caller: BOB });
    rerender({ caller: null });
    rerender({ caller: ALICE });
    rerender({ caller: null });
    expect(new Set(renders.map(({ user }) => user))).toEqual(
      new Set(["alice", "bob", null]),
    );
    for (const { user, favorites } of renders)
      expect(favorites).toEqual(user === "alice" ? ["orders.sales"] : []);
  });

  it("marks nothing by a toggle drawn for an earlier caller", () => {
    const { result, toggle, favorites, rerender } = drawn(ALICE);
    toggle("orders.sales");
    const alices = result.current.toggleFavorite;
    rerender({ caller: BOB });
    act(() => alices("inventory.stock"));
    expect(favorites()).toEqual([]);
    expect(kept(ALICE)).toEqual(["orders.sales"]);
    expect(kept(BOB)).toBeNull();
  });

  it.each([
    ["another caller", BOB],
    ["nobody", null],
  ])(
    "marks nothing by a toggle drawn before %s was in between, though its caller is back",
    (_who, between) => {
      const { result, toggle, favorites, rerender } = drawn(ALICE);
      toggle("orders.sales");
      const earlier = result.current.toggleFavorite;
      rerender({ caller: between });
      rerender({ caller: ALICE });
      expect(favorites()).toEqual(["orders.sales"]);
      act(() => earlier("orders.sales"));
      act(() => earlier("inventory.stock"));
      expect(favorites()).toEqual(["orders.sales"]);
      expect(kept(ALICE)).toEqual(["orders.sales"]);
      // The toggle drawn since marks as ever.
      toggle("inventory.stock");
      expect(favorites()).toEqual(["orders.sales", "inventory.stock"]);
      expect(kept(ALICE)).toEqual(["orders.sales", "inventory.stock"]);
    },
  );

  it("returns the same favorites and toggle while nothing changed", () => {
    const { result, toggle, rerender } = drawn(ALICE);
    toggle("orders.sales");
    const before = result.current;
    // The same person, renewed or given another role.
    rerender({ caller: { ...ALICE, roles: ["r2"] } });
    expect(result.current.favorites).toBe(before.favorites);
    expect(result.current.toggleFavorite).toBe(before.toggleFavorite);

    rerender({ caller: null });
    const nobodys = result.current.favorites;
    rerender({ caller: null });
    expect(result.current.favorites).toBe(nobodys);
  });

  it("takes several toggles at once, and a mark back", () => {
    const { result, toggle, favorites } = drawn(ALICE);
    act(() => {
      result.current.toggleFavorite("orders.sales");
      result.current.toggleFavorite("inventory.stock");
    });
    expect(favorites()).toEqual(["orders.sales", "inventory.stock"]);
    toggle("orders.sales");
    expect(favorites()).toEqual(["inventory.stock"]);
    expect(kept(ALICE)).toEqual(["inventory.stock"]);
  });

  it("distinguishes callers whose tenant and user contain delimiters", () => {
    const { toggle, favorites, rerender } = drawn({ tenant: "a:b", user: "c" });
    toggle("ds.one");
    expect(favorites()).toEqual(["ds.one"]);

    rerender({ caller: { tenant: "a", user: "b:c" } });
    expect(favorites()).toEqual([]);
  });

  it("ignores and removes the legacy shared wow-insights-favorites key", () => {
    window.localStorage.setItem(
      "wow-insights-favorites",
      JSON.stringify(["orders.sales"]),
    );

    const { favorites } = drawn(ALICE);

    expect(favorites()).toEqual([]);
    expect(window.localStorage.getItem("wow-insights-favorites")).toBeNull();
  });

  it("returns empty favorites and writes nothing when signed out", () => {
    window.localStorage.setItem(
      "wow-insights-favorites",
      JSON.stringify(["orders.sales"]),
    );

    const { toggle, favorites } = drawn(null);
    expect(favorites()).toEqual([]);
    expect(window.localStorage.getItem("wow-insights-favorites")).toBeNull();

    toggle("orders.sales");
    expect(favorites()).toEqual([]);
    expect(window.localStorage.length).toBe(0);
  });

  it("writes each mark once, and nothing on reading or a change of caller", () => {
    const write = vi.spyOn(window.localStorage, "setItem");
    // Drawn under StrictMode, which runs a state updater twice.
    const { result, toggle, rerender } = drawn(ALICE);
    expect(write).not.toHaveBeenCalled();
    toggle("orders.sales");
    expect(write).toHaveBeenCalledTimes(1);
    expect(kept(ALICE)).toEqual(["orders.sales"]);

    rerender({ caller: { ...ALICE, roles: ["r2"] } });
    rerender({ caller: BOB });
    rerender({ caller: null });
    rerender({ caller: ALICE });
    expect(write).toHaveBeenCalledTimes(1);

    // Marks made at once are drawn once.
    act(() => {
      result.current.toggleFavorite("inventory.stock");
      result.current.toggleFavorite("orders.sales");
    });
    expect(write).toHaveBeenCalledTimes(2);
    expect(kept(ALICE)).toEqual(["inventory.stock"]);
  });

  it("writes nothing by a toggle kept after the page is gone", () => {
    // Nothing marked before: React then runs a state updater at once, even
    // that of a page that is gone.
    const { result, unmount } = drawn(ALICE);
    const { toggleFavorite } = result.current;
    unmount();
    act(() => toggleFavorite("orders.sales"));
    expect(kept(ALICE)).toBeNull();
  });

  it("reads anything but a list of ids as none", () => {
    const key = `wow-insights-favorites:${JSON.stringify(["t1", "alice"])}`;
    for (const [stored, read] of [
      ["{not json", []],
      ['{"orders.sales":true}', []],
      ['["orders.sales",1,null]', ["orders.sales"]],
    ] as const) {
      window.localStorage.setItem(key, stored);
      const { favorites, unmount } = drawn(ALICE);
      expect(favorites()).toEqual(read);
      unmount();
    }
  });

  it("works for the visit where the browser refuses its storage", () => {
    vi.spyOn(window, "localStorage", "get").mockImplementation(() => {
      throw new DOMException("blocked", "SecurityError");
    });
    const { toggle, favorites } = drawn(ALICE);
    expect(favorites()).toEqual([]);
    toggle("orders.sales");
    expect(favorites()).toEqual(["orders.sales"]);
  });
});
