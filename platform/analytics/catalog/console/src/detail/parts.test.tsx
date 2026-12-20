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
import { useReseed, useSaving } from "./parts.tsx";

describe("a form's version (#9971)", () => {
  it("is the one it was opened from, then the one its own save left", async () => {
    const { result } = renderHook(() => useSaving(() => {}, 3));
    const sent: (number | undefined)[] = [];
    await act(async () =>
      result.current.save(async (expectedVersion) => {
        sent.push(expectedVersion);
        return { version: 4 };
      }),
    );
    await act(async () =>
      result.current.save(async (expectedVersion) => {
        sent.push(expectedVersion);
        return {};
      }),
    );
    expect(sent).toEqual([3, 4]);
  });

  it("is seeded again only when reloaded, or for another record", () => {
    const refresh = vi.fn();
    const { result, rerender } = renderHook(
      ({ id, version }: { id: string; version: number | undefined }) =>
        useReseed(id, version, refresh),
      { initialProps: { id: "a", version: undefined as number | undefined } },
    );
    expect(result.current.seed).toBeUndefined();
    // Read whole: seeded at its version.
    rerender({ id: "a", version: 3 });
    expect(result.current.seed).toBe(3);
    // Another editor's save: the form keeps what it was opened from.
    rerender({ id: "a", version: 4 });
    expect(result.current.seed).toBe(3);
    // Reloaded: seeded at the version the record is read at.
    act(() => result.current.reload());
    expect(refresh).toHaveBeenCalledTimes(1);
    expect(result.current.seed).toBe(4);
    rerender({ id: "a", version: 5 });
    expect(result.current.seed).toBe(4);
    // Reloaded before the record read again arrives: seeded once it does.
    act(() => result.current.reload());
    rerender({ id: "a", version: 5 });
    expect(result.current.seed).toBe(5);
    rerender({ id: "b", version: 1 });
    expect(result.current.seed).toBe(1);
  });
});
