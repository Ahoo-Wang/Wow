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
import { describe, expect, it, vi } from "vitest";
import type { ReactNode } from "react";
import { ServicesProvider } from "@/app/services.tsx";
import { APPROVER, EDITOR } from "@/app/testing.tsx";
import { CallerStore, type CatalogCaller } from "@/services/caller.ts";
import type { CatalogServices } from "@/services/catalog.ts";
import { useEdition, useSaving } from "./parts.tsx";

/** A saving form's surroundings, of which it asks who calls. */
const calledBy = (caller: CatalogCaller) => {
  const callers = new CallerStore(null);
  callers.set(caller);
  return ({ children }: { children: ReactNode }) => (
    <ServicesProvider services={{ callers } as CatalogServices}>
      {children}
    </ServicesProvider>
  );
};

describe("a record's forms' version (#9971)", () => {
  it("is the one they were seeded at, then the one any of their own saves left", async () => {
    const { result } = renderHook(() => {
      const edition = useEdition("a", 3, () => {});
      return {
        edition,
        scope: useSaving(() => {}, edition),
        sensitivity: useSaving(() => {}, edition),
      };
    }, { wrapper: calledBy(EDITOR) });
    const sent: (number | undefined)[] = [];
    await act(async () =>
      result.current.scope.save(async (expectedVersion) => {
        sent.push(expectedVersion);
        return { version: 4 };
      }),
    );
    // Another form of the record goes on from the version that save left.
    await act(async () =>
      result.current.sensitivity.save(async (expectedVersion) => {
        sent.push(expectedVersion);
        return {};
      }),
    );
    expect(sent).toEqual([3, 4]);
    // Not seeded again: what is typed stays.
    expect(result.current.edition.seed).toBe(3);
  });

  it("sends nothing for a caller who is no editor, however the form was submitted", async () => {
    const { result } = renderHook(() => useSaving(() => {}), {
      wrapper: calledBy(APPROVER),
    });
    const command = vi.fn(async () => ({}));
    await act(async () => result.current.save(command));
    expect(command).not.toHaveBeenCalled();
    expect(result.current.busy).toBe(false);
  });

  it("is seeded again only when reloaded, or for another record", () => {
    const refresh = vi.fn();
    const { result, rerender } = renderHook(
      ({ id, version }: { id: string; version: number | undefined }) =>
        useEdition(id, version, refresh),
      { initialProps: { id: "a", version: undefined as number | undefined } },
    );
    expect(result.current.seed).toBeUndefined();
    // Read whole: seeded at its version.
    rerender({ id: "a", version: 3 });
    expect(result.current).toMatchObject({ seed: 3, base: 3 });
    // Another editor's save: the forms keep what they were opened from.
    rerender({ id: "a", version: 4 });
    expect(result.current).toMatchObject({ seed: 3, base: 3 });
    // Reloaded: seeded at the version the record is read at.
    act(() => result.current.reload());
    expect(refresh).toHaveBeenCalledTimes(1);
    expect(result.current).toMatchObject({ seed: 4, base: 4 });
    rerender({ id: "a", version: 5 });
    expect(result.current.seed).toBe(4);
    // Reloaded while the record read again has not arrived: seeded once it does.
    act(() => result.current.reload());
    rerender({ id: "a", version: 5 });
    expect(result.current.seed).toBe(5);
    rerender({ id: "b", version: 1 });
    expect(result.current).toMatchObject({ seed: 1, base: 1 });
  });

  it("says a save once the record is read at the version it left", async () => {
    const { result, rerender } = renderHook(
      ({ version }: { version: number }) => {
        const edition = useEdition("a", version, () => {});
        return { edition, saving: useSaving(() => {}, edition) };
      },
      { initialProps: { version: 3 }, wrapper: calledBy(EDITOR) },
    );
    await act(async () =>
      result.current.saving.save(async () => ({ version: 4 })),
    );
    // What the detail shows is still the record before the save.
    expect(result.current.edition.behind).toBe(true);
    expect(result.current.saving).toMatchObject({ busy: false, saved: false });
    rerender({ version: 4 });
    expect(result.current.edition.behind).toBe(false);
    expect(result.current.saving.saved).toBe(true);
  });
});
