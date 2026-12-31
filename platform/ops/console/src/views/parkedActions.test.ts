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

import { Fetcher } from "@ahoo-wang/fetcher";
import {
  CommandRejectedError,
  CommandResultStatus,
  WowHeaders,
  WowProblemError,
} from "@ahoo-wang/wow-client";
import { commandResultOf } from "@ahoo-wang/wow-client/testing";
import {
  ActionInputError,
  text,
  textKeyOf,
  type ActionInput,
  type RecordActions,
  type RecordRow,
} from "@ahoo-wang/wow-view-engine";
import { useRecordActions } from "@ahoo-wang/wow-view-engine/react";
import { actionHarness } from "@ahoo-wang/wow-view-engine/testing";
import { act, renderHook, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";
import { parked } from "./parked.ts";
import {
  PARKED_ACTION_WORDS,
  parkedActions,
  retrySpecOf,
} from "./parkedActions.ts";
import { RETRY_SPEC_INPUTS } from "./fixtures/retrySpecInputs.ts";
import { parkedCommands, type ParkedCommands } from "./parkedCommands.ts";

function row(key: string, status: string, recoverable = "unknown"): RecordRow {
  return {
    key,
    data: {
      aggregateId: key,
      state: { status, recoverable, parkingId: `park-${key}` },
    },
  } as RecordRow;
}

const ROWS = [
  row("exhausted", "exhausted"),
  row("unrecoverable", "unrecoverable", "unrecoverable"),
  row("resolved", "resolved"),
];

function commands() {
  return {
    retry: vi.fn<ParkedCommands["retry"]>(async () => ({})),
    skip: vi.fn(async () => ({})),
    markRecoverable: vi.fn(async () => ({})),
    applyRetrySpec: vi.fn(async () => ({})),
  } satisfies ParkedCommands;
}

describe("the operator's actions", () => {
  it("offer retry in the row and the rest behind its menu, everywhere", () => {
    const harness = actionHarness(parkedActions(commands(), () => true), ROWS);
    expect(harness.ids).toEqual([
      "retry",
      "skip",
      "markRecoverable",
      "applyRetrySpec",
    ]);
    for (const place of ["row", "bulk", "detail"] as const)
      expect(harness.at(place)).toEqual(harness.ids);
  });

  it("are not offered to a caller who may not act, nor while that is unknown (#9965)", () => {
    let mayAct = false;
    const harness = actionHarness(
      parkedActions(commands(), () => mayAct),
      ROWS,
    );
    for (const id of harness.ids)
      expect(harness.state(id, "exhausted").hidden).toBe(true);
    mayAct = true;
    for (const id of harness.ids)
      expect(harness.state(id, "exhausted").hidden).toBe(false);
  });

  it("take no resolved entry: nothing is parked to act on", () => {
    const harness = actionHarness(parkedActions(commands(), () => true), ROWS);
    for (const id of harness.ids) {
      expect(harness.state(id, "exhausted").available).toBe(true);
      expect(
        harness.state(id, "resolved", { recoverable: "recoverable" }),
      ).toMatchObject({
        available: false,
        reason: text("parkedActions.resolved"),
      });
    }
    expect(harness.bulk("skip", ["exhausted", "resolved"]).able).toEqual([
      "exhausted",
    ]);
  });

  it("turns off Retry alone on a skip-only entry, while a resolved skip-only entry still says resolved (#10658)", () => {
    const skipOnlyRow = {
      key: "skip-only",
      data: {
        aggregateId: "skip-only",
        state: {
          status: "unrecoverable",
          recoverable: "unknown",
          skipOnly: true,
          parkingId: "park-1",
        },
      },
    } as RecordRow;
    const resolvedSkipOnly = {
      key: "resolved-skip-only",
      data: {
        aggregateId: "resolved-skip-only",
        state: {
          status: "resolved",
          recoverable: "unknown",
          skipOnly: true,
          parkingId: "park-1",
        },
      },
    } as RecordRow;
    const harness = actionHarness(parkedActions(commands(), () => true), [
      ...ROWS,
      skipOnlyRow,
      resolvedSkipOnly,
    ]);
    expect(harness.state("retry", "skip-only")).toMatchObject({
      available: false,
      reason: text("parkedActions.skipOnly"),
    });
    expect(harness.state("skip", "skip-only").available).toBe(true);
    expect(
      harness.state("markRecoverable", "skip-only", {
        recoverable: "recoverable",
      }).available,
    ).toBe(true);
    expect(harness.state("applyRetrySpec", "skip-only").available).toBe(true);
    expect(harness.state("retry", "resolved-skip-only")).toMatchObject({
      available: false,
      reason: text("parkedActions.resolved"),
    });
    expect(harness.bulk("retry", ["exhausted", "skip-only"]).able).toEqual([
      "exhausted",
    ]);
    expect(parked.record?.rowFields).toEqual(
      expect.arrayContaining(["state.skipOnly", "state.errorType"]),
    );
  });

  it("act only on a parking the row shows, which each of them names", async () => {
    const holding = (key: string, parking: Record<string, unknown>) =>
      ({
        key,
        data: { aggregateId: key, state: { status: "exhausted", ...parking } },
      }) as RecordRow;
    const sent = commands();
    const harness = actionHarness(parkedActions(sent, () => true), [
      ...ROWS,
      // When it failed names no parking: two may share the millisecond.
      holding("unnamed", { failedAt: "1760000000000" }),
      holding("blank", { parkingId: "  " }),
    ]);
    // None is sent without one: it would act on whichever parking the entry
    // holds by then.
    const input = { recoverable: "recoverable" };
    for (const id of harness.ids) {
      for (const key of ["unnamed", "blank"]) {
        expect(harness.state(id, key)).toMatchObject({
          available: false,
          reason: text("parkedActions.noParking"),
        });
        await expect(harness.run(id, key, input)).rejects.toThrow();
      }
      expect(
        harness.bulk(id, ["exhausted", "unnamed", "blank"], input).able,
      ).toEqual(["exhausted"]);
    }
    for (const command of Object.values(sent))
      expect(command).not.toHaveBeenCalled();
    await harness.run("skip", "exhausted", { reason: "by hand" });
    expect(sent.skip).toHaveBeenCalledWith(
      "exhausted",
      "by hand",
      "park-exhausted",
    );
  });

  it("do not mark an entry as it is marked already", () => {
    const harness = actionHarness(parkedActions(commands(), () => true), ROWS);
    expect(
      harness.choice("markRecoverable")?.map((option) => option.value),
    ).toEqual(["recoverable", "unrecoverable", "unknown"]);
    expect(
      harness.state("markRecoverable", "unrecoverable", {
        recoverable: "unrecoverable",
      }),
    ).toMatchObject({
      available: false,
      reason: text("parkedActions.alreadyMarked"),
    });
    expect(
      harness.state("markRecoverable", "unrecoverable", {
        recoverable: "recoverable",
      }).available,
    ).toBe(true);
  });

  it("ask first, an unrecoverable mark and a skip as the dangerous ones", () => {
    const harness = actionHarness(parkedActions(commands(), () => true), ROWS);
    expect(harness.asks("retry", "row").asks).toBe(true);
    expect(
      harness.asks("markRecoverable", "row", { recoverable: "unrecoverable" })
        .confirm,
    ).toMatchObject({ tone: "danger" });
    expect(
      harness.asks("markRecoverable", "row", { recoverable: "recoverable" })
        .confirm?.tone,
    ).toBeUndefined();
    expect(harness.missing("retry", {})).toEqual([]);
    expect(harness.form("applyRetrySpec")?.map((field) => field.name)).toEqual([
      "maxRetries",
      "initialBackoff",
      "claimTtl",
    ]);
  });

  it("say where the entries they are asked over are parked, a selection's by place (#9966)", () => {
    // One aggregate, parked by a projector and by a saga.
    const at = (key: string, subscription: string, status = "exhausted") =>
      ({
        key,
        data: {
          state: {
            service: "orders",
            context: "shop",
            subscription,
            aggregate: { id: "order-42" },
            status,
            parkingId: "park-1",
          },
        },
      }) as RecordRow;
    const harness = actionHarness(
      parkedActions(commands(), () => true),
      [
        at("a", "OrderSaga"),
        at("b", "OrderProjector"),
        at("c", "OrderProjector"),
        at("d", "OrderSaga", "resolved"),
      ],
    );
    const input = { recoverable: "recoverable" };
    for (const id of harness.ids) {
      const asked = (place: "row" | "bulk", keys: string[]) =>
        harness.asks(id, place, input, keys).confirm;
      expect(asked("row", ["a"])?.values).toEqual({
        where: "orders · shop · OrderSaga",
      });
      // The resolved one is not sent, so neither counted nor named.
      expect(asked("bulk", ["a", "b", "c", "d"])?.values).toEqual({
        where:
          "orders · shop · OrderProjector ×2; orders · shop · OrderSaga ×1",
      });
      const body = textKeyOf(asked("row", ["a"])!.body!)!.split(".")[1];
      for (const words of Object.values(PARKED_ACTION_WORDS))
        expect(words[body as keyof typeof words]).toContain("{where}");
    }
    // What the question reads is fetched whichever columns the view shows.
    expect(parked.record?.rowFields).toEqual(
      expect.arrayContaining([
        "state.service",
        "state.context",
        "state.subscription",
      ]),
    );
  });

  it("send each command for the entry, with what the form says", async () => {
    const sent = commands();
    const harness = actionHarness(parkedActions(sent, () => true), ROWS);
    await harness.run("retry", "exhausted", { reason: " back " });
    await harness.run("skip", "exhausted", { reason: "" });
    await harness.run("markRecoverable", "exhausted", {
      recoverable: "unrecoverable",
    });
    await harness.run("applyRetrySpec", "exhausted", {
      maxRetries: 5,
      initialBackoff: " 2m ",
      claimTtl: "",
    });
    // Each, the four alike, names the parking the row shows, which the
    // service refuses once the entry was parked again (`ops.parked.stale`).
    expect(sent.retry).toHaveBeenCalledWith(
      "exhausted",
      "back",
      "park-exhausted",
    );
    expect(sent.skip).toHaveBeenCalledWith(
      "exhausted",
      undefined,
      "park-exhausted",
    );
    expect(sent.markRecoverable).toHaveBeenCalledWith(
      "exhausted",
      "unrecoverable",
      "park-exhausted",
    );
    expect(sent.applyRetrySpec).toHaveBeenCalledWith(
      "exhausted",
      { maxRetries: 5, initialBackoff: "2m" },
      "park-exhausted",
    );
  });

  it("name the parking as the row shows it, never trimmed", async () => {
    const sent = commands();
    const harness = actionHarness(
      parkedActions(sent, () => true),
      [
        {
          key: "padded",
          data: {
            aggregateId: "padded",
            state: {
              status: "exhausted",
              recoverable: "unknown",
              parkingId: " park-1 ",
            },
          },
        } as RecordRow,
      ],
    );
    await harness.run("retry", "padded", {});
    await harness.run("skip", "padded", {});
    await harness.run("markRecoverable", "padded", {
      recoverable: "unrecoverable",
    });
    await harness.run("applyRetrySpec", "padded", { maxRetries: 5 });
    expect(sent.retry).toHaveBeenCalledWith("padded", undefined, " park-1 ");
    expect(sent.skip).toHaveBeenCalledWith("padded", undefined, " park-1 ");
    expect(sent.markRecoverable).toHaveBeenCalledWith(
      "padded",
      "unrecoverable",
      " park-1 ",
    );
    expect(sent.applyRetrySpec).toHaveBeenCalledWith(
      "padded",
      { maxRetries: 5 },
      " park-1 ",
    );
  });

  it("report the service's refusal in its own words", async () => {
    const sent = commands();
    sent.retry.mockRejectedValue(
      new WowProblemError({
        type: "urn:wow:error:wow.auth.forbidden",
        title: "Forbidden",
        status: 403,
        detail: "victor may not wow.ledger.RetryParked: it needs ops.operator.",
        code: "wow.auth.forbidden",
      }),
    );
    const harness = actionHarness(parkedActions(sent, () => true), ROWS);
    await expect(harness.run("retry", "exhausted")).rejects.toThrow(
      "victor may not wow.ledger.RetryParked: it needs ops.operator. (wow.auth.forbidden)",
    );
  });
});

describe("the retry spec of the form", () => {
  it("leaves out what was left blank", () => {
    expect(retrySpecOf({})).toEqual({});
    expect(retrySpecOf({ maxRetries: "7", claimTtl: "PT3M" })).toEqual({
      maxRetries: 7,
      claimTtl: "PT3M",
    });
    expect(
      retrySpecOf({ maxRetries: Number.NaN, initialBackoff: "  " }),
    ).toEqual({});
  });
});

describe("what the console checks before the service would refuse it", () => {
  it("refuses the retry count the service refuses, in the form, and only that", () => {
    const apply = parkedActions(commands(), () => true).find(
      (action) => action.id === "applyRetrySpec",
    )!;
    const { maxRetries, initialBackoff, claimTtl } = apply.form!;
    // The service's own table (ApplyRetrySpecInputTest holds it to it too).
    const { maxRetries: counts } = RETRY_SPEC_INPUTS;
    const count = text("parkedActions.wholeNumber");
    for (const taken of counts.taken) {
      expect(maxRetries.check!(taken)).toBe(true);
      expect(maxRetries.check!(String(taken))).toBe(true);
    }
    for (const refused of counts.refused)
      expect(maxRetries.check!(refused)).toBe(count);
    expect(maxRetries.check!(1.5)).toBe(count);
    // A duration is the service's to judge: the form sends it as typed.
    expect(initialBackoff.check).toBeUndefined();
    expect(claimTtl.check).toBeUndefined();
  });

  it.each(["retry-duration", "RetryDuration"])(
    "says a duration the service refuses (%s) under its field, in the console's own words",
    async (code) => {
      const violations = [
        {
          path: "claimTtl",
          code,
          message: "must be a duration such as PT3M, not negative",
        },
        {
          path: "initialBackoff",
          code,
          message: "must be a duration such as PT3M, not negative",
        },
        {
          path: "maxRetries",
          code: "positive-or-zero",
          message: "must be greater than or equal to 0",
        },
      ];
      const problem = new WowProblemError({
        type: "urn:wow:error:wow.command.invalid",
        title: "Invalid command",
        status: 400,
        code: "wow.command.invalid",
        violations,
      });
      const rejected = new CommandRejectedError({
        ...commandResultOf(
          {
            type: { context: "ops", name: "parked" },
            tenantId: "(platform)",
            id: "exhausted",
          },
          { status: CommandResultStatus.REJECTED },
        ),
        error: {
          code: "wow.command.invalid",
          message: "Invalid command",
          violations,
        },
      });
      for (const refusal of [problem, rejected]) {
        const sent = commands();
        sent.applyRetrySpec.mockRejectedValue(refusal);
        const declared = parkedActions(sent, () => true);
        const { result, unmount } = renderHook(() =>
          useRecordActions({
            actions: declared,
            table: {
              rows: ROWS,
              selection: [],
              selectedRows: [],
              select: vi.fn(),
              refresh: vi.fn(),
            },
          }),
        );
        act(() => result.current.start("applyRetrySpec", "row", ROWS[0]));
        act(() => result.current.setInput("maxRetries", 1));
        act(() => result.current.setInput("initialBackoff", "PT1.5M"));
        act(() => result.current.setInput("claimTtl", "soon"));
        act(() => result.current.confirm());
        // The form comes back. What it marks a field with is a key, which the
        // dialog says in the reader's language (`messages.say`), and the
        // service's own words where the console has none.
        await waitFor(() =>
          expect(result.current.pending?.invalid).toEqual({
            initialBackoff: text("parkedActions.duration"),
            claimTtl: text("parkedActions.duration"),
            maxRetries: "must be greater than or equal to 0",
          }),
        );
        expect(sent.applyRetrySpec).toHaveBeenCalledWith(
          "exhausted",
          { maxRetries: 1, initialBackoff: "PT1.5M", claimTtl: "soon" },
          "park-exhausted",
        );
        unmount();
      }
    },
  );

  it("hands the form back when the service refuses what it sent, the field it names marked", async () => {
    const sent = commands();
    sent.applyRetrySpec.mockRejectedValue(
      new WowProblemError({
        type: "urn:wow:error:wow.command.invalid",
        title: "Invalid command",
        status: 400,
        code: "wow.command.invalid",
        violations: [
          {
            path: "maxRetries",
            code: "PositiveOrZero",
            message: "must be greater than or equal to 0",
          },
        ],
      }),
    );
    const harness = actionHarness(parkedActions(sent, () => true), ROWS);
    const refused = await harness
      .run("applyRetrySpec", "exhausted", { maxRetries: 1 })
      .catch((error: unknown) => error);
    expect(refused).toBeInstanceOf(ActionInputError);
    expect(refused).toMatchObject({
      reason:
        "Invalid command must be greater than or equal to 0 (wow.command.invalid)",
      fields: { maxRetries: "must be greater than or equal to 0" },
    });
  });

  it("says an action was sent to the owning service, not done: the service runs it", () => {
    for (const action of parkedActions(commands(), () => true))
      expect(action.done).toBe(text("parkedActions.sent"));
  });

  describe("a retry after a lost answer whose earlier press was already taken (#10658)", () => {
    afterEach(() => vi.unstubAllGlobals());

    const lost = () =>
      new Response("{", {
        status: 200,
        headers: { "Content-Type": "application/json" },
      });

    const ok = (duplicate?: boolean) => () =>
      new Response(
        JSON.stringify({
          ...commandResultOf({
            type: { context: "ops", name: "parked" },
            tenantId: "(0)",
            id: "exhausted",
          }),
          ...(duplicate === undefined ? {} : { duplicate }),
        }),
        { status: 200, headers: { "Content-Type": "application/json" } },
      );

    const busy429 = () =>
      new Response(
        JSON.stringify({
          type: "urn:wow:error:wow.command.busy",
          title: "Too Many Requests",
          status: 429,
          detail: "Node is busy.",
          code: "wow.command.busy",
          retry: "same-request",
        }),
        {
          status: 429,
          headers: { "Content-Type": "application/problem+json" },
        },
      );

    async function runOnce(
      declared: RecordActions,
      actionId: string,
      input: ActionInput = {},
    ) {
      const { result, unmount } = renderHook(() =>
        useRecordActions({
          actions: declared,
          table: {
            rows: ROWS,
            selection: ["exhausted"],
            selectedRows: [ROWS[0]],
            select: vi.fn(),
            refresh: vi.fn(),
          },
        }),
      );
      try {
        act(() =>
          result.current.start(
            actionId,
            "bulk",
            undefined,
            actionId === "markRecoverable" ? input : undefined,
          ),
        );
        if (actionId !== "markRecoverable") {
          for (const [name, value] of Object.entries(input))
            act(() => result.current.setInput(name, value));
        }
        act(() => result.current.confirm());
        await waitFor(() => expect(result.current.outcome).not.toBeNull());
        return result.current.outcome!;
      } finally {
        unmount();
      }
    }

    it.each([
      ["retry", {}],
      ["skip", { reason: "done" }],
      ["markRecoverable", { recoverable: "recoverable" }],
      ["applyRetrySpec", { maxRetries: 5 }],
    ] as const)(
      "is not told as sent for %s when the service answers duplicate: true, and the next press uses a new request id",
      async (actionId, input) => {
        const sentIds: (string | null)[] = [];
        const answers = [lost, ok(true), ok()];
        vi.stubGlobal(
          "fetch",
          vi.fn(async (inputArg: RequestInfo | URL, init?: RequestInit) => {
            const request = new Request(inputArg, init);
            sentIds.push(request.headers.get(WowHeaders.REQUEST_ID));
            return answers.shift()!();
          }),
        );
        const declared = parkedActions(
          parkedCommands(new Fetcher({ baseURL: "http://ops.test" })),
          () => true,
        );

        const first = await runOnce(declared, actionId, input);
        expect(first.unknown).toHaveLength(1);
        expect(first.kept).toEqual([]);

        const second = await runOnce(declared, actionId, input);
        expect(second.succeeded).toEqual([]);
        expect(second.unknown).toEqual([]);
        expect(second.failed).toEqual([
          { key: "exhausted", reason: text("parkedActions.alreadySent") },
        ]);
        expect(second.kept).toEqual(["exhausted"]);

        const third = await runOnce(declared, actionId, input);
        expect(third.succeeded).toEqual(["exhausted"]);
        expect(sentIds[1]).toBe(sentIds[0]);
        expect(sentIds[2]).not.toBe(sentIds[0]);
      },
    );

    it("still settles as done on duplicate: true from a first press or after busy 429, and keeps busy 429 code", async () => {
      const answers = [ok(true), busy429, ok(true)];
      vi.stubGlobal(
        "fetch",
        vi.fn(async () => answers.shift()!()),
      );
      const declared = parkedActions(
        parkedCommands(new Fetcher({ baseURL: "http://ops.test" })),
        () => true,
      );

      // Service-mesh retry of a first press legitimately answers duplicate: true.
      const first = await runOnce(declared, "retry");
      expect(first.succeeded).toEqual(["exhausted"]);

      // Busy 429 did nothing, fails with its code, and its kept id is not open.
      const second = await runOnce(declared, "retry");
      expect(second.unknown).toEqual([]);
      expect(second.failed).toEqual([
        { key: "exhausted", reason: "Node is busy. (wow.command.busy)" },
      ]);

      const third = await runOnce(declared, "retry");
      expect(third.succeeded).toEqual(["exhausted"]);
    });

    it("has matching EN and ZH keys for PARKED_ACTION_WORDS", () => {
      expect(Object.keys(PARKED_ACTION_WORDS["zh-CN"]).sort()).toEqual(
        Object.keys(PARKED_ACTION_WORDS.en).sort(),
      );
    });
  });
});
