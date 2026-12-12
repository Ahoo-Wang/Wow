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

import { describe, expect, it, vi } from "vitest";
import { readPages, type PageAnswer } from "./readPages.ts";

/** Answers in turn, each starting where the request said; records where each request started. */
function answers(...pages: PageAnswer<number, number>[]) {
  const starts: (number | undefined)[] = [];
  const page = vi.fn(async (after: number | undefined) => {
    starts.push(after);
    const answer = pages.shift();
    if (!answer) throw new Error("no more answers");
    return answer;
  });
  return { page, starts };
}

describe("readPages", () => {
  it("reads one answer that is the last in one request", async () => {
    const { page, starts } = answers({ rows: [1, 2], next: undefined });
    expect(await readPages(page, 10)).toEqual({ rows: [1, 2], cut: false });
    expect(starts).toEqual([undefined]);
  });

  it("starts each request where the answer before said, until one is the last", async () => {
    const { page, starts } = answers(
      { rows: [1, 2], next: 2 },
      { rows: [3], next: undefined },
    );
    expect(await readPages(page, 10)).toEqual({ rows: [1, 2, 3], cut: false });
    expect(starts).toEqual([undefined, 2]);
  });

  it("reads a full answer that names more, then an empty last one, as the whole list", async () => {
    const { page } = answers(
      { rows: [1, 2], next: 2 },
      { rows: [], next: undefined },
    );
    expect(await readPages(page, 10)).toEqual({ rows: [1, 2], cut: false });
    expect(page).toHaveBeenCalledTimes(2);
  });

  it("stops at its bound and says the rows are cut", async () => {
    const { page } = answers(
      { rows: [1], next: 1 },
      { rows: [2], next: 2 },
      { rows: [3], next: 3 },
    );
    expect(await readPages(page, 2)).toEqual({ rows: [1, 2], cut: true });
    expect(page).toHaveBeenCalledTimes(2);
  });

  it("says the rows are cut when an answer names more and holds none to start past", async () => {
    const { page } = answers({ rows: [1], next: 1 }, { rows: [], next: 1 });
    expect(await readPages(page, 10)).toEqual({ rows: [1], cut: true });
    expect(page).toHaveBeenCalledTimes(2);
  });

  it("fails as a whole when a later request fails: no part of the list is taken for it", async () => {
    const page = vi
      .fn<(after: number | undefined) => Promise<PageAnswer<number, number>>>()
      .mockResolvedValueOnce({ rows: [1], next: 1 })
      .mockRejectedValueOnce(new Error("storage down"));
    await expect(readPages(page, 10)).rejects.toThrow("storage down");
  });

  it("sends no request once its signal is aborted, and hands each request the signal", async () => {
    const controller = new AbortController();
    const signals: (AbortSignal | undefined)[] = [];
    const page = vi.fn(
      async (_after: number | undefined, signal?: AbortSignal) => {
        signals.push(signal);
        controller.abort();
        return { rows: [1], next: 1 };
      },
    );
    await expect(readPages(page, 10, controller.signal)).rejects.toThrow();
    expect(page).toHaveBeenCalledTimes(1);
    expect(signals).toEqual([controller.signal]);
  });
});
