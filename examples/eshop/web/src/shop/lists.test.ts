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

import { asc } from "@ahoo-wang/wow-client/dsl";
import { describe, expect, it } from "vitest";
import { snapshot } from "@/test/fakeShop";
import { READS_PER_LIST, readWholeList } from "./lists";

const named = (id: string) => snapshot(id, { name: id });

/** A cursor whose pages answer in turn; records the cursor each request sent. */
function pages(...answers: { list: ReturnType<typeof named>[]; nextCursor: string | null }[]) {
  const cursors: (string | undefined)[] = [];
  return {
    cursors,
    records: {
      cursor: async (query: { cursor?: string | null }) => {
        cursors.push(query.cursor ?? undefined);
        const answer = answers.shift();
        if (!answer) throw new Error("no more pages");
        return answer as never;
      },
    },
  };
}

describe("readWholeList", () => {
  it("reads each page where the one before ended, until the last", async () => {
    const { records, cursors } = pages(
      { list: [named("a"), named("b")], nextCursor: "after-b" },
      { list: [named("c")], nextCursor: null },
    );
    const read = await readWholeList(records, [asc("state.name")], new AbortController().signal);
    expect(read.rows.map((row) => row.aggregateId)).toEqual(["a", "b", "c"]);
    expect(read.cut).toBe(false);
    expect(cursors).toEqual([undefined, "after-b"]);
  });

  it("keeps a record a later page answers again once, where it was first read", async () => {
    // "a" renamed past "b" while the list is read: the second page holds it again.
    const { records } = pages(
      { list: [named("a"), named("b")], nextCursor: "after-b" },
      { list: [named("a"), named("c")], nextCursor: null },
    );
    const read = await readWholeList(records, [asc("state.name")], new AbortController().signal);
    expect(read.rows.map((row) => row.aggregateId)).toEqual(["a", "b", "c"]);
  });

  it("is cut past its bound of pages", async () => {
    const { records, cursors } = pages(
      ...Array.from({ length: READS_PER_LIST + 1 }, (_, index) => ({
        list: [named(`r-${index}`)],
        nextCursor: `after-${index}`,
      })),
    );
    const read = await readWholeList(records, [asc("state.name")], new AbortController().signal);
    expect(read.cut).toBe(true);
    expect(read.rows).toHaveLength(READS_PER_LIST);
    expect(cursors).toHaveLength(READS_PER_LIST);
  });
});

describe("the fake services' cursor answers", () => {
  it("fail the test whose fixture answers a cursor query with a list that says more matched", async () => {
    const { fakeServices } = await import("@/test/fakeShop");
    const { takeFixtureErrors } = await import("@/test/fixtureErrors");
    const { transport } = fakeServices([
      ["POST", /snapshot\/query$/, () => ({ json: { list: [], limited: true } })],
    ]);
    await expect(
      transport("http://shop/eshop-catalog/product/snapshot/query", {
        method: "POST",
        body: JSON.stringify({ kind: "cursor" }),
      }),
    ).rejects.toThrow(/answers no cursor query/);
    // Taken here, so that this test, which made the mistake on purpose, passes.
    expect(takeFixtureErrors()).toEqual([
      expect.stringMatching(/^\/eshop-catalog\/product\/snapshot\/query: a list answer that says more matched/),
    ]);
  });
});
