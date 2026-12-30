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

import { render, screen } from "@testing-library/react";
import {
  CommandRejectedError,
  CommandResultStatus,
  Stage,
  WowProblemError,
  requestIdOf,
} from "@ahoo-wang/wow-client";
import { describe, expect, it } from "vitest";
import { shopClients } from "@/shop/clients";
import { ALICE, result } from "@/test/fakeShop";
import { ProblemAlert, problemOf } from "./problems";

describe("a problem", () => {
  it("is read from an RFC 9457 problem with its code and violations", () => {
    const error = new WowProblemError({
      type: "urn:wow:error:eshop-catalog.brand.name-taken",
      title: "Conflict",
      status: 409,
      code: "eshop-catalog.brand.name-taken",
      detail: "The name Wow is taken.",
      violations: [{ path: "name", code: "taken", message: "is taken" }],
    });
    expect(problemOf(error)).toEqual({
      title: "Conflict",
      status: 409,
      code: "eshop-catalog.brand.name-taken",
      detail: "The name Wow is taken.",
      violations: [{ path: "name", code: "taken", message: "is taken" }],
    });
  });

  it("is read from a result rejected after admission", () => {
    expect(
      problemOf(
        result({
          status: CommandResultStatus.REJECTED,
          error: { code: "eshop-inventory.stock.insufficient", message: "Short" },
        }),
      ),
    ).toEqual({
      title: "Rejected",
      code: "eshop-inventory.stock.insufficient",
      detail: "Short",
      violations: [],
    });
    expect(problemOf(result({ status: CommandResultStatus.FAILED, error: null })).title).toBe("Failed");
  });

  it("names a status this client does not know as itself, not as a failure", () => {
    expect(problemOf(result({ status: "SUCCEEDED", error: null }))).toEqual({
      title: 'Unknown status "SUCCEEDED"',
      violations: [],
    });
  });

  it("is read from a rejection: the problem it came in, else its result", () => {
    const rejected = result({
      status: CommandResultStatus.REJECTED,
      error: { code: "eshop-basket.basket.empty", message: "Empty" },
    });
    const problem = new WowProblemError({
      type: "urn:wow:error:eshop-basket.basket.empty",
      title: "Unprocessable",
      status: 422,
      code: "eshop-basket.basket.empty",
      detail: "The basket is empty.",
    });
    expect(
      problemOf(
        new CommandRejectedError(rejected, {
          problem: problem.problem,
          cause: problem,
        }),
      ),
    ).toMatchObject({
      title: "Unprocessable",
      status: 422,
      code: "eshop-basket.basket.empty",
      detail: "The basket is empty.",
    });
    expect(problemOf(new CommandRejectedError(rejected))).toEqual({
      title: "Rejected",
      code: "eshop-basket.basket.empty",
      detail: "Empty",
      violations: [],
    });
  });

  it("says which service did not answer, for a gateway's 502, 503 or 504 (UI-62)", () => {
    const error = new WowProblemError({ type: "about:blank", title: "Bad Gateway", status: 502 });
    expect(problemOf(error, "payment")).toEqual({
      title: "Service unavailable",
      status: 502,
      detail: "The payment service did not answer (502 Bad Gateway). Try again in a moment.",
      violations: [],
    });
    expect(problemOf(error).detail).toBe(
      "The shop's service did not answer (502 Bad Gateway). Try again in a moment.",
    );
    // A Wow problem of such a status is that problem, not an unanswered service.
    const timeout = new WowProblemError({
      type: "urn:wow:error:wow.query.timeout",
      title: "Gateway Timeout",
      status: 504,
      code: "wow.query.timeout",
      detail: "The query took too long.",
    });
    expect(problemOf(timeout, "catalog").title).toBe("Gateway Timeout");
  });

  it("warns that a command answered with a bare 502, 503 or 504 may have been carried out (#10691)", async () => {
    for (const [status, title] of [
      [502, "Bad Gateway"],
      [503, "Service Unavailable"],
      [504, "Gateway Timeout"],
    ] as const) {
      const transport: typeof fetch = async () =>
        new Response(title, {
          status,
          statusText: title,
          headers: { "Content-Type": "text/plain" },
        });
      const clients = shopClients(ALICE, transport);
      const error = await clients.basket.basket.commands
        .addBasketItemOwn({ productId: "mug", unitPrice: "10", quantity: 1 })
        .catch((thrown: unknown) => thrown);
      expect(requestIdOf(error)).toBeTruthy();
      const shown = problemOf(error, "basket");
      expect(shown).toMatchObject({
        title: "Service unavailable",
        status,
      });
      expect(shown.detail).toContain("unknown");
      expect(shown.detail).toMatch(
        /no need to check before sending it again.*trying again sends the same request/i,
      );
      expect(shown.detail).not.toContain("Try again in a moment");
    }
  });

  it.each([
    ["wow.command.unknown", 503],
    ["wow.wait.timeout", 504],
  ])("says of %s that the outcome is unknown and trying again sends the same request", (code, status) => {
    const error = new WowProblemError({
      type: `urn:wow:error:${code}`,
      title: "Not known",
      status,
      code,
      detail: "Not answered in time.",
    });
    const shown = problemOf(error, "catalog");
    expect(shown).toMatchObject({ title: "Not known", status, code });
    expect(shown.detail).toMatch(/^Not answered in time\. Whether it was carried out is unknown\./);
    expect(shown.detail).toMatch(/trying again sends the same request/);
  });

  it("says it of a command no server answered, and of a result something after the command rejected", async () => {
    const lost = await shopClients(ALICE, async () => {
      throw new TypeError("Failed to fetch");
    })
      .basket.basket.commands.addBasketItemOwn({ productId: "mug", unitPrice: "10", quantity: 1 })
      .catch((thrown: unknown) => thrown);
    const later = new CommandRejectedError(
      result({
        status: CommandResultStatus.REJECTED,
        hop: { stage: Stage.HANDLED },
        error: { code: "eshop-ordering.order.items-invalid", message: "No such item" },
      }),
    );
    for (const error of [lost, later])
      expect(problemOf(error, "basket").detail).toMatch(/unknown.*trying again sends the same request/);
  });

  it("asks to check first when pressing again may say something else", () => {
    const error = new WowProblemError({
      type: "urn:wow:error:wow.command.unknown",
      title: "Not known",
      status: 503,
      code: "wow.command.unknown",
      detail: "Not answered in time.",
    });
    const detail =
      "Not answered in time. Whether it was carried out is unknown. " +
      "Check the current state before pressing again: " +
      "if it did not change, pressing again sends the same request.";
    expect(problemOf(error, "basket", { checkFirst: true }).detail).toBe(detail);
    render(<ProblemAlert error={error} service="basket" checkFirst />);
    expect(screen.getByRole("alert")).toHaveTextContent(detail);
    expect(screen.getByRole("alert")).not.toHaveTextContent(/no need to check|never carried out twice/i);
  });

  it("says nothing of an outcome for a refusal, or a read a gateway answered", () => {
    const refused = new CommandRejectedError(
      result({
        status: CommandResultStatus.REJECTED,
        hop: { stage: Stage.COMMITTED },
        error: { code: "eshop-basket.basket.empty", message: "Empty" },
      }),
    );
    const read = new WowProblemError({ type: "about:blank", title: "Bad Gateway", status: 502 });
    for (const error of [refused, read])
      for (const checkFirst of [false, true])
        expect(problemOf(error, "basket", { checkFirst }).detail).not.toMatch(/unknown|same request/);
  });

  it("is anything else's message", () => {
    expect(problemOf(new TypeError("Failed to fetch"))).toEqual({
      title: "Request failed",
      detail: "Failed to fetch",
      violations: [],
    });
    expect(problemOf("down").detail).toBe("down");
  });

  it("is shown as an alert", () => {
    render(
      <ProblemAlert
        error={
          new WowProblemError({
            type: "about:blank",
            title: "Forbidden",
            status: 403,
            code: "wow.command.unauthorized",
            violations: [{ path: "price", code: "min", message: "too low" }],
          })
        }
      />,
    );
    expect(screen.getByRole("alert")).toHaveTextContent("Forbidden (403)");
    expect(screen.getByTestId("problem-code")).toHaveTextContent(
      "wow.command.unauthorized",
    );
    expect(screen.getByText(/too low/)).toBeInTheDocument();
  });

  it("names the service or subject on every failure, not only a gateway's (#9167)", () => {
    const { rerender } = render(
      <ProblemAlert
        service="catalog"
        error={
          new WowProblemError({
            type: "about:blank",
            title: "Forbidden",
            status: 403,
            code: "wow.auth.forbidden",
          })
        }
      />,
    );
    expect(screen.getByRole("alert")).toHaveTextContent("Catalog service: Forbidden (403)");

    rerender(
      <ProblemAlert
        service="inventory"
        subject="Inventory stock"
        error={new TypeError("Failed to fetch")}
      />,
    );
    expect(screen.getByRole("alert")).toHaveTextContent("Inventory stock: Request failed");
  });
});
