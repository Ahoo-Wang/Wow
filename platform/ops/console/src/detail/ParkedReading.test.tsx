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

import type { RecordRow } from "@ahoo-wang/wow-view-engine";
import { render, screen } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { describe, expect, it, vi } from "vitest";
import { ServicesProvider } from "@/app/services.tsx";
import { I18nProvider, type Locale } from "@/i18n.tsx";
import type { OpsServices } from "@/services/ops.ts";
import { parkedDetail } from "./parkedDetail.tsx";
import { ParkedReading } from "./ParkedReading.tsx";
import {
  durationSeconds,
  formatDuration,
  formatTime,
  parkedTitle,
} from "./parkedEntry.ts";

const FAILED_AT = Date.parse("2026-10-01T08:00:00Z");

function rowOf(state: Record<string, unknown>): RecordRow {
  return { key: "k", data: { aggregateId: "k", state } } as RecordRow;
}

const PARKED = rowOf({
  service: "payment-service",
  context: "eshop-payment",
  subscription: "PaymentGatewaySaga.onPaymentRequested",
  aggregate: {
    context: "eshop-payment",
    name: "payment",
    tenantId: "(0)",
    id: "p-1",
  },
  parkingId: "park-2",
  // What the entry keeps for itself: no reader is told.
  resolvedParkingIds: ["park-1"],
  requestVersion: 5,
  fromVersion: 2,
  fromPosition: 41,
  errorType: "me.ahoo.wow.kernel.HandlerTimeoutException",
  reason:
    "me.ahoo.wow.kernel.HandlerTimeoutException: timed out after 10000 ms",
  failedAt: FAILED_AT,
  recordedAt: FAILED_AT + 1,
  retries: 3,
  lastRetryAt: FAILED_AT - 60_000,
  retrySpec: {
    maxRetries: 3,
    initialBackoff: "PT1M",
    claimTtl: "PT2M",
    applied: true,
  },
  recoverable: "recoverable",
  status: "exhausted",
  requested: "retry",
});

function read(row: RecordRow, locale: Locale = "en") {
  render(
    <I18nProvider initial={locale}>
      <ParkedReading row={row} />
    </I18nProvider>,
  );
  return screen.getByTestId("parked-reading");
}

describe("a parked entry's reading", () => {
  it("says why it is parked, where, how far its retries went and what was asked", () => {
    const reading = read(PARKED);
    const failure = screen.getByTestId("parked-failure");
    expect(failure).toHaveTextContent(
      "Error typeme.ahoo.wow.kernel.HandlerTimeoutException",
    );
    expect(failure.querySelector("pre")).toHaveTextContent(
      "me.ahoo.wow.kernel.HandlerTimeoutException: timed out after 10000 ms",
    );
    expect(reading).toHaveTextContent("payment-service");
    expect(reading).toHaveTextContent("eshop-payment.payment");
    expect(reading).toHaveTextContent("Parking IDpark-2");
    expect(reading).not.toHaveTextContent("park-1");
    expect(reading).toHaveTextContent("From position41");
    expect(reading).toHaveTextContent("3 of 3");
    // A duration is said for a reader, the stored text kept on hover.
    expect(reading).toHaveTextContent("Initial backoff1 min");
    expect(screen.getByTitle("PT1M")).toHaveTextContent("1 min");
    expect(reading).toHaveTextContent("Claim TTL2 min");
    expect(reading).toHaveTextContent("Applied by an operator");
    expect(reading).toHaveTextContent("Exhausted");
    // The recoverability badge says what it is, not a second status.
    expect(reading).toHaveTextContent("Recoverability: Recoverable");
    expect(reading).not.toHaveTextContent("AttemptsAttempts");
    expect(reading).toHaveTextContent("RequestedRetry");
    expect(reading).toHaveTextContent("Sent to the owning service");
    expect(reading).not.toHaveTextContent("Outcome");
  });

  it("says how a resolved entry came out", () => {
    const reading = read(
      rowOf({
        status: "resolved",
        outcome: "skipped",
        resolvedAt: FAILED_AT,
        // As an operator typed them, said alike.
        retrySpec: { maxRetries: 3, initialBackoff: "1m", claimTtl: "PT1H30M" },
      }),
      "zh-CN",
    );
    expect(reading).toHaveTextContent("已解决");
    expect(reading).toHaveTextContent("已跳过");
    expect(reading).toHaveTextContent("初始退避1 分钟");
    expect(reading).toHaveTextContent("认领租期1 小时 30 分钟");
    // What the row does not hold reads as nothing, not as a blank.
    expect(reading).toHaveTextContent("—");
  });

  it("says why the owning service refused the last request (D226)", () => {
    const reading = read(
      rowOf({
        refusedAction: "wow.ledger.SkipParked",
        refusalCode: "wow.auth.forbidden",
        refusalReason: "Taken from the ops context's saga alone.",
      }),
    );
    expect(reading).toHaveTextContent("Refused by the owning service");
    expect(reading).toHaveTextContent("Refused actionSkip");
    expect(reading).toHaveTextContent("Refusal codewow.auth.forbidden");
    expect(reading).toHaveTextContent(
      "Taken from the ops context's saga alone.",
    );
    expect(screen.getByTestId("parked-refusal")).toHaveTextContent(
      "did not run the operator's last request",
    );
  });

  it("shows no refusal when there is none", () => {
    read(PARKED);
    expect(screen.queryByTestId("parked-refusal")).toBeNull();
  });

  it("reads a cause that names no type as its own type without repeating it", () => {
    read(
      rowOf({
        errorType: "The gateway is down.",
        reason: "The gateway is down.",
      }),
    );
    const failure = screen.getByTestId("parked-failure");
    expect(failure).toHaveTextContent("Error typeThe gateway is down.");
    expect(failure.querySelector("pre")).toBeNull();
  });

  it("shows state.errorType and the whole reason for a skip-only entry, and handles missing errorType or reason (#10658)", () => {
    read(
      rowOf({
        skipOnly: true,
        errorType: "skip-only",
        reason: "orders gained partitions: cannot retry",
      }),
    );
    const skipFailure = screen.getByTestId("parked-failure");
    expect(skipFailure).toHaveTextContent("Error typeskip-only");
    expect(skipFailure.querySelector("pre")).toHaveTextContent(
      "orders gained partitions: cannot retry",
    );
  });

  it("shows a dash for an absent errorType while keeping the whole reason, and omits pre and copy when reason is empty (#10658)", () => {
    const { unmount } = render(
      <I18nProvider initial="en">
        <ParkedReading
          row={rowOf({ reason: "orders gained partitions: cannot retry" })}
        />
      </I18nProvider>,
    );
    const noType = screen.getByTestId("parked-failure");
    expect(noType).toHaveTextContent("Error type—");
    expect(noType.querySelector("pre")).toHaveTextContent(
      "orders gained partitions: cannot retry",
    );
    unmount();

    read(rowOf({ errorType: "skip-only", reason: "" }));
    const noReason = screen.getByTestId("parked-failure");
    expect(noReason).toHaveTextContent("Error typeskip-only");
    expect(noReason.querySelector("pre")).toBeNull();
    expect(screen.queryByRole("button", { name: "Copy the cause" })).toBeNull();
  });

  it("copies the whole cause", async () => {
    const writeText = vi.fn(async () => {});
    Object.defineProperty(navigator, "clipboard", {
      value: { writeText },
      configurable: true,
    });
    read(PARKED);
    await userEvent.click(
      screen.getByRole("button", { name: "Copy the cause" }),
    );
    expect(writeText).toHaveBeenCalledWith(
      "me.ahoo.wow.kernel.HandlerTimeoutException: timed out after 10000 ms",
    );
  });

  it("ignores a rejected clipboard write without unhandled rejection (#8365)", async () => {
    const writeText = vi.fn(async () => {
      throw new Error("clipboard denied");
    });
    Object.defineProperty(navigator, "clipboard", {
      value: { writeText },
      configurable: true,
    });
    read(PARKED);
    await userEvent.click(
      screen.getByRole("button", { name: "Copy the cause" }),
    );
    expect(writeText).toHaveBeenCalledTimes(1);
    // Flush microtasks to verify the rejection was caught.
    await Promise.resolve();
  });

  it("reads a value it has no word for as it is", () => {
    expect(
      read(rowOf({ status: "PAUSED", outcome: "LATER" })),
    ).toHaveTextContent("LATER");
  });
});

describe("the detail's title", () => {
  it("is the subscription on the aggregate", () => {
    expect(parkedTitle(PARKED)).toBe(
      "PaymentGatewaySaga.onPaymentRequested · p-1",
    );
    expect(parkedTitle(rowOf({ subscription: "Saga" }))).toBe("Saga");
    expect(parkedTitle(rowOf({}))).toBeUndefined();
    expect(parkedDetail.title).toBe(parkedTitle);
  });

  it("renders the reading and the entry's history", async () => {
    const history = vi.fn(async () => ({ streams: [], cut: false }));
    render(
      <I18nProvider initial="en">
        <ServicesProvider services={{ history } as unknown as OpsServices}>
          {parkedDetail.render?.({
            row: PARKED,
            complete: true,
            refresh: () => {},
            runtime: undefined as never,
          })}
        </ServicesProvider>
      </I18nProvider>,
    );
    expect(screen.getByTestId("parked-reading")).toBeVisible();
    expect(await screen.findByText("No history recorded.")).toBeVisible();
    expect(history).toHaveBeenCalledWith("k", expect.any(AbortSignal));
  });
});

describe("a time", () => {
  it("is written in the language in force, or not at all", () => {
    expect(formatTime(FAILED_AT, "en")).toMatch(/2026/);
    expect(formatTime(null, "en")).toBeUndefined();
    expect(formatTime(Number.NaN, "en")).toBeUndefined();
  });
});

describe("a duration as the ops service stores one", () => {
  it("reads ISO-8601 and Kotlin's forms alike, and leaves anything else as written", () => {
    expect(durationSeconds("PT3M")).toBe(180);
    expect(durationSeconds("3m")).toBe(180);
    expect(durationSeconds("1h 30m")).toBe(5400);
    expect(durationSeconds("P1DT2H")).toBe(93_600);
    expect(durationSeconds("soon")).toBeNull();
    expect(formatDuration("PT2M", "en")).toBe("2 min");
    expect(formatDuration("90s", "en")).toBe("1 min 30 s");
    expect(formatDuration("P1D", "zh-CN")).toBe("1 天");
    expect(formatDuration("1.5s", "en")).toBe("1.5 s");
    expect(formatDuration("soon", "en")).toBe("soon");
  });
});
