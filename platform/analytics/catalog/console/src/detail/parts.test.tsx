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

import {
  CommandRejectedError,
  CommandResultStatus,
  WowProblemError,
} from "@ahoo-wang/wow-client";
import { commandResultOf } from "@ahoo-wang/wow-client/testing";
import { act, render, renderHook, screen } from "@testing-library/react";
import { describe, expect, it, vi } from "vitest";
import type { ReactNode } from "react";
import { ServicesProvider } from "@/app/services.tsx";
import { APPROVER, EDITOR } from "@/app/testing.tsx";
import { CallerStore, type CatalogCaller } from "@/services/caller.ts";
import type { CatalogServices } from "@/services/catalog.ts";
import { SaveBar, useEdition, useSaving, type Saving } from "./parts.tsx";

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

describe("a save whose outcome is unknown", () => {
  const problem = (status: number, code: string, detail: string) =>
    new WowProblemError({
      type: `urn:wow:error:${code}`,
      title: detail,
      status,
      detail,
      code,
    });
  const TIMEOUT = problem(
    504,
    "wow.wait.timeout",
    "Timed out waiting for snapshot.",
  );
  const SIGNED_OUT = problem(
    401,
    "wow.access.unauthenticated",
    "The token ran out.",
  );
  const MISMATCH = problem(
    412,
    "wow.aggregate.version-mismatch",
    "The aggregate is at version 4, not 3.",
  );
  /** The command was handled, and refused: it says so of every attempt under its request id. */
  const REFUSED = new CommandRejectedError({
    ...commandResultOf(
      {
        type: { context: "analytics-catalog", name: "source" },
        tenantId: "(platform)",
        id: "s-1",
      },
      { status: CommandResultStatus.REJECTED },
    ),
    error: { code: "analytics-catalog.source.refused", message: "Not now." },
  });

  /** An editor's saving, and the request id each save went under. */
  function editorSaving() {
    const refresh = vi.fn();
    const { result } = renderHook(
      () => {
        const edition = useEdition("s-1", 3, refresh);
        return { edition, saving: useSaving(refresh, edition) };
      },
      { wrapper: calledBy(EDITOR) },
    );
    const sent: string[] = [];
    /** Saves `intentKey`, which is answered with `answer`: an error is thrown. */
    const save = (answer: unknown, intentKey?: string) =>
      act(async () =>
        result.current.saving.save(async (_expectedVersion, requestId) => {
          sent.push(requestId);
          if (answer instanceof Error) throw answer;
          return answer;
        }, intentKey),
      );
    return { result, refresh, sent, save };
  }

  it("preserves requestId on unknown outcome without claiming success, reuses it on retry, and resets after settlement", async () => {
    const { result, refresh, sent, save } = editorSaving();

    // 1. First attempt ends in an unknown outcome: keep its requestId, do not claim saved.
    await save(TIMEOUT);
    expect(result.current.saving).toMatchObject({
      busy: false,
      saved: false,
      conflict: false,
      unknown: true,
    });
    expect(result.current.saving.error).toContain("wow.wait.timeout");
    expect(result.current.edition).toMatchObject({ base: 3, behind: false });
    expect(refresh).not.toHaveBeenCalled();
    expect(sent[0]).toBeTruthy();

    // 2. Retrying after unknown outcome reuses the exact same requestId and settles on success.
    await save({ version: 3 });
    expect(sent[1]).toBe(sent[0]);
    expect(result.current.saving).toMatchObject({
      busy: false,
      saved: true,
      unknown: false,
      error: null,
    });

    // 3. A subsequent save after settlement mints a fresh requestId.
    await save({ version: 3 });
    expect(sent[2]).toBeTruthy();
    expect(sent[2]).not.toBe(sent[0]);
  });

  it("stays unknown when a later attempt is refused for itself alone", async () => {
    const { result, sent, save } = editorSaving();
    await save(TIMEOUT, "a");
    // Neither says whether the first attempt was carried out.
    for (const refusal of [SIGNED_OUT, MISMATCH]) {
      await save(refusal, "a");
      expect(result.current.saving).toMatchObject({
        saved: false,
        conflict: false,
        unknown: true,
      });
      expect(result.current.saving.error).toContain(refusal.code);
    }
    await save({ version: 3 }, "a");
    expect(new Set(sent).size).toBe(1);
    expect(result.current.saving).toMatchObject({ saved: true, unknown: false });
  });

  it("is let go for another intent, which goes under a request id of its own", async () => {
    const { result, sent, save } = editorSaving();
    await save(TIMEOUT, "a");
    // Refused at once, and nothing of its own is open: known.
    await save(MISMATCH, "b");
    expect(result.current.saving).toMatchObject({
      conflict: true,
      unknown: false,
    });
    await save({ version: 3 }, "a");
    expect(new Set(sent).size).toBe(3);
  });

  it("is settled by the refusal of the command itself", async () => {
    const { result, sent, save } = editorSaving();
    await save(TIMEOUT, "a");
    await save(REFUSED, "a");
    expect(sent[1]).toBe(sent[0]);
    expect(result.current.saving).toMatchObject({
      saved: false,
      unknown: false,
    });
    expect(result.current.saving.error).toContain("Not now.");
    await save({ version: 3 }, "a");
    expect(sent[2]).not.toBe(sent[0]);
  });

  it("is not one that was refused the first time", async () => {
    const { result, sent, save } = editorSaving();
    await save(SIGNED_OUT, "a");
    expect(result.current.saving).toMatchObject({
      saved: false,
      unknown: false,
    });
    await save({ version: 3 }, "a");
    expect(sent[1]).not.toBe(sent[0]);
  });

  it("is said beside the button as neither saved nor refused", () => {
    const saving: Saving = {
      save: () => {},
      busy: false,
      error: "Timed out waiting for snapshot. (wow.wait.timeout)",
      conflict: false,
      unknown: true,
      saved: false,
    };
    render(<SaveBar saving={saving} reload={() => {}} />, {
      wrapper: calledBy(EDITOR),
    });
    expect(screen.getByRole("alert")).toHaveTextContent(
      "Whether this was carried out is unknown. Send it again unchanged to find out: the same request is never carried out twice. What came back: Timed out waiting for snapshot. (wow.wait.timeout)",
    );
    expect(screen.queryByRole("status")).toBeNull();
    // Reloading would drop what is typed, and the way to find out with it.
    expect(screen.queryByRole("button", { name: "Reload" })).toBeNull();
    expect(screen.getByRole("button", { name: "Save" })).toBeEnabled();
  });
});
