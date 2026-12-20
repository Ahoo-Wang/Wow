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

import { WowProblemError } from "@ahoo-wang/wow-client";
import {
  ActionInputError,
  text,
  textKeyOf,
  type RecordRow,
} from "@ahoo-wang/wow-view-engine";
import { actionHarness } from "@ahoo-wang/wow-view-engine/testing";
import { describe, expect, it, vi } from "vitest";
import { parked } from "./parked.ts";
import {
  PARKED_ACTION_WORDS,
  parkedActions,
  retrySpecOf,
} from "./parkedActions.ts";
import { RETRY_SPEC_INPUTS } from "./fixtures/retrySpecInputs.ts";
import type { ParkedCommands } from "./parkedCommands.ts";

function row(key: string, status: string, recoverable = "unknown"): RecordRow {
  return {
    key,
    data: {
      aggregateId: key,
      state: { status, recoverable, failedAt: "1760000000000" },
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

  it("skip only a parking the row shows, which the skip names", async () => {
    const unnamed = {
      key: "unnamed",
      data: { aggregateId: "unnamed", state: { status: "exhausted" } },
    } as RecordRow;
    const sent = commands();
    const harness = actionHarness(parkedActions(sent, () => true), [...ROWS, unnamed]);
    expect(harness.state("skip", "unnamed")).toMatchObject({
      available: false,
      reason: text("parkedActions.noParking"),
    });
    // The other actions act on the parking the entry holds.
    expect(harness.state("retry", "unnamed").available).toBe(true);
    expect(harness.bulk("skip", ["exhausted", "unnamed"]).able).toEqual([
      "exhausted",
    ]);
    await harness.run("skip", "exhausted", { reason: "by hand" });
    expect(sent.skip).toHaveBeenCalledWith(
      "exhausted",
      "by hand",
      "1760000000000",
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
            failedAt: "1760000000000",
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
      "1760000000000",
    );
    expect(sent.skip).toHaveBeenCalledWith(
      "exhausted",
      undefined,
      "1760000000000",
    );
    expect(sent.markRecoverable).toHaveBeenCalledWith(
      "exhausted",
      "unrecoverable",
      "1760000000000",
    );
    expect(sent.applyRetrySpec).toHaveBeenCalledWith(
      "exhausted",
      { maxRetries: 5, initialBackoff: "2m" },
      "1760000000000",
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
  it("refuses what the service refuses, in the form, and only that", () => {
    const apply = parkedActions(commands(), () => true).find(
      (action) => action.id === "applyRetrySpec",
    )!;
    const { maxRetries, initialBackoff, claimTtl } = apply.form!;
    // The service's own table (ApplyRetrySpecInputTest holds it to it too).
    const { durations, maxRetries: counts } = RETRY_SPEC_INPUTS;
    const count = text("parkedActions.wholeNumber");
    for (const taken of counts.taken) {
      expect(maxRetries.check!(taken)).toBe(true);
      expect(maxRetries.check!(String(taken))).toBe(true);
    }
    for (const refused of counts.refused)
      expect(maxRetries.check!(refused)).toBe(count);
    expect(maxRetries.check!(1.5)).toBe(count);
    const duration = text("parkedActions.duration");
    for (const field of [initialBackoff, claimTtl]) {
      for (const taken of durations.taken)
        expect(field.check!(taken)).toBe(true);
      // A blank field is left out of the spec, never checked.
      for (const refused of durations.refused.filter((text) => text.trim()))
        expect(field.check!(refused)).toBe(duration);
    }
  });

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
});
