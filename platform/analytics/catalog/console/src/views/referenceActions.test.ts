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

import { Fetcher, FetchTimeoutError } from "@ahoo-wang/fetcher";
import { WowProblemError } from "@ahoo-wang/wow-client";
import {
  text,
  type ActionInput,
  type RecordActions,
  type RecordRow,
} from "@ahoo-wang/wow-view-engine";
import { useRecordActions } from "@ahoo-wang/wow-view-engine/react";
import { actionHarness } from "@ahoo-wang/wow-view-engine/testing";
import { act, renderHook, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";
import { ORDER_ACTIONS } from "@/app/testing.tsx";
import {
  bodyOf,
  formOf,
  REFERENCE_WORDS,
  referenceActionMessages,
  referenceActions,
  referenceRoutes,
  textNumbersOf,
  type CommandInput,
  type ReferenceActions,
} from "./referenceActions.ts";

function row(key: string, customer: string | null): RecordRow {
  return { key, data: { id: key, customer } } as RecordRow;
}

const ROWS = [row("o-1", "c-1"), row("o-2", null)];

const INPUTS: CommandInput[] = [
  { name: "reason", type: "string", required: true, description: "Why" },
  { name: "days", type: "integer", required: false },
  { name: "rate", type: "number", required: false },
  { name: "notify", type: "boolean", required: false },
  {
    name: "until",
    type: "string",
    required: true,
    nullable: true,
    options: ["WEEK", "EVER"],
  },
];

describe("the row actions on referenced aggregates", () => {
  it("draw each input as its type asks", () => {
    expect(formOf(INPUTS)).toEqual({
      reason: { label: "Why", required: true },
      days: { label: "days", required: false, input: "number" },
      rate: { label: "rate", required: false, input: "number" },
      notify: { label: "notify", required: false, input: "boolean" },
      until: {
        label: "until",
        required: false,
        options: [
          { value: "", label: "None" },
          { value: "WEEK", label: "WEEK" },
          { value: "EVER", label: "EVER" },
        ],
      },
    });
  });

  it("send what the form gives, each value as its input's type", () => {
    expect(
      bodyOf(INPUTS, {
        reason: "spam",
        days: "3",
        rate: 1.5,
        notify: true,
        until: "WEEK",
      }),
    ).toEqual({
      reason: "spam",
      days: 3,
      rate: 1.5,
      notify: true,
      until: "WEEK",
    });
    expect(
      bodyOf(INPUTS, { reason: "spam", days: "", notify: "false" }),
    ).toEqual({
      reason: "spam",
      notify: false,
      until: null,
    });
  });

  /** An input of each type a command's body takes, and a value of it as a form gives it. */
  const EACH_TYPE: [string, Partial<CommandInput>, unknown, unknown][] = [
    ["string", { type: "string" }, "x", "x"],
    ["number", { type: "number" }, "1.5", 1.5],
    ["integer", { type: "integer" }, 3, 3],
    ["boolean", { type: "boolean" }, "false", false],
    ["options", { type: "string", options: ["WEEK"] }, "WEEK", "WEEK"],
    ["int64", { type: "integer", format: "int64" }, " 7 ", "7"],
    ["bigint", { type: "integer", format: "bigint" }, "8", "8"],
    ["decimal", { type: "number", format: "decimal" }, "1.10", "1.10"],
  ];

  it.each(EACH_TYPE)(
    "may leave a required input that may be null blank, and send null (%s)",
    (_, input, given, sent) => {
      const nullable = [
        { name: "x", required: true, nullable: true, ...input },
      ] as CommandInput[];
      expect(formOf(nullable).x.required).toBe(false);
      for (const blank of [undefined, null, "", "  "])
        expect(bodyOf(nullable, { x: blank } as ActionInput)).toEqual({
          x: null,
        });
      expect(bodyOf(nullable, { x: given } as ActionInput)).toEqual({ x: sent });
    },
  );

  it.each(EACH_TYPE)(
    "takes a value for a required input that may not be null, and leaves an optional one out when blank (%s)",
    (_, input, given, sent) => {
      const required = [{ name: "x", required: true, ...input }] as CommandInput[];
      expect(formOf(required).x.required).toBe(true);
      expect(formOf(required).x.options?.map(({ value }) => value)).toEqual(
        input.options,
      );
      expect(bodyOf(required, { x: given } as ActionInput)).toEqual({ x: sent });
      const optional = [
        { name: "x", required: false, nullable: true, ...input },
      ] as CommandInput[];
      expect(formOf(optional).x.required).toBe(false);
      for (const one of [required, optional])
        for (const blank of [undefined, null, "", "  "])
          expect(bodyOf(one, { x: blank } as ActionInput)).toEqual({});
    },
  );

  it.each(["number", "integer"] as const)(
    "never sends 0, nor what is no number, for a blank %s",
    (type) => {
      const optional: CommandInput[] = [{ name: "x", type, required: false }];
      for (const none of ["   ", "\t", Number.NaN, Infinity, "abc"])
        expect(bodyOf(optional, { x: none })).toEqual({});
      expect(bodyOf(optional, { x: 0 })).toEqual({ x: 0 });
      expect(bodyOf(optional, { x: " 0 " })).toEqual({ x: 0 });
    },
  );

  it("allows submitting blank required nullable inputs through the view engine action runner", async () => {
    const nullableInputs: CommandInput[] = [
      { name: "reason", type: "string", required: true, nullable: true },
      { name: "count", type: "integer", required: true, nullable: true },
      { name: "until", type: "string", required: true, nullable: true, options: ["WEEK", "EVER"] },
    ];
    const served: ReferenceActions = {
      dataset: "shop.order_wide",
      fields: [
        {
          field: "customer",
          context: "crm",
          aggregate: "customer",
          commands: [{ name: "ClearFields", inputs: nullableInputs }],
        },
      ],
    };
    const send = vi.fn(async () => ({}));
    const declared: RecordActions = referenceActions(served, send);
    const target = ROWS[0];
    const { result, unmount } = renderHook(() =>
      useRecordActions({
        actions: declared,
        table: {
          rows: ROWS,
          selection: [target.key],
          selectedRows: [target],
          select: vi.fn(),
          refresh: vi.fn(),
        },
      }),
    );
    try {
      act(() => result.current.start("customer.ClearFields", "bulk"));
      expect(result.current.pending?.missing).toEqual([]);
      act(() => result.current.confirm());
      await waitFor(() => expect(result.current.outcome).not.toBeNull());
      expect(send).toHaveBeenCalledWith(
        "shop.order_wide",
        "customer",
        "c-1",
        "ClearFields",
        { reason: null, count: null, until: null },
      );
    } finally {
      unmount();
    }
  });

  it("offer a field's commands on the rows that refer to an aggregate", async () => {
    const send = vi.fn(async () => ({}));
    const harness = actionHarness(referenceActions(ORDER_ACTIONS, send), ROWS);
    expect(harness.ids).toEqual(["customer.SuspendCustomer"]);
    expect(harness.state("customer.SuspendCustomer", "o-1").available).toBe(
      true,
    );
    expect(harness.state("customer.SuspendCustomer", "o-2")).toMatchObject({
      available: false,
      reason: "This row refers to no crm.customer.",
    });
    expect(
      harness.form("customer.SuspendCustomer")?.map((field) => field.name),
    ).toEqual(["reason", "days"]);
    await harness.run("customer.SuspendCustomer", "o-1", {
      reason: "spam",
      days: 2,
    });
    expect(send).toHaveBeenCalledWith(
      "shop.order_wide",
      "customer",
      "c-1",
      "SuspendCustomer",
      {
        reason: "spam",
        days: 2,
      },
    );
  });

  it("speak the console's language, and take no form without inputs", () => {
    const actions = referenceActions(
      {
        ...ORDER_ACTIONS,
        fields: [
          {
            ...ORDER_ACTIONS.fields[0],
            commands: [{ name: "Wake", inputs: [] }],
          },
        ],
      },
      vi.fn(),
      REFERENCE_WORDS["zh-CN"],
    );
    const harness = actionHarness(actions, ROWS);
    expect(harness.form("customer.Wake")).toBeNull();
    expect(harness.state("customer.Wake", "o-2")).toMatchObject({
      reason: "此行没有引用 crm.customer。",
    });
    expect(
      referenceActionMessages({ "shop.order_wide": ORDER_ACTIONS }),
    ).toEqual({
      "referenceActions.shop.order_wide.customer.SuspendCustomer.confirm":
        "SuspendCustomer · customer on {count} rows?",
      "referenceActions.shop.order_wide.customer.SuspendCustomer.confirm-one":
        "SuspendCustomer · customer on {count} row?",
    });
    expect(
      referenceActionMessages(
        { "shop.order_wide": ORDER_ACTIONS },
        REFERENCE_WORDS["zh-CN"],
      ),
    ).toEqual({
      "referenceActions.shop.order_wide.customer.SuspendCustomer.confirm":
        "对 {count} 行执行 SuspendCustomer · customer？",
      "referenceActions.shop.order_wide.customer.SuspendCustomer.confirm-one":
        "对 {count} 行执行 SuspendCustomer · customer？",
    });
  });

  it("say the owning service's refusal in its words", async () => {
    const send = vi.fn(async () => {
      throw new WowProblemError({
        type: "urn:wow:error:wow.auth.forbidden",
        title: "Forbidden",
        status: 403,
        detail: "mary may not suspend a customer.",
        code: "wow.auth.forbidden",
      });
    });
    const harness = actionHarness(referenceActions(ORDER_ACTIONS, send), ROWS);
    await expect(
      harness.run("customer.SuspendCustomer", "o-1", { reason: "x" }),
    ).rejects.toThrow("mary may not suspend a customer. (wow.auth.forbidden)");
  });
});

describe("the catalog's relay", () => {
  afterEach(() => vi.unstubAllGlobals());

  function service(status: number, body: unknown) {
    const sent: Request[] = [];
    vi.stubGlobal(
      "fetch",
      vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
        sent.push(new Request(input, init));
        return new Response(JSON.stringify(body), {
          status,
          headers: {
            "Content-Type":
              status < 300 ? "application/json" : "application/problem+json",
          },
        });
      }),
    );
    return sent;
  }

  const fetcher = () => new Fetcher({ baseURL: "http://catalog.test" });

  it("lists a dataset's row actions, and sends one of them", async () => {
    const sent = service(200, ORDER_ACTIONS);
    const routes = referenceRoutes(fetcher());
    expect(await routes.actions("shop.order_wide")).toEqual(ORDER_ACTIONS);
    await routes.send(
      "shop.order_wide",
      "customer",
      "c 1",
      "SuspendCustomer",
      { reason: "x" },
    );
    expect(
      sent.map((request) => [request.method, new URL(request.url).pathname]),
    ).toEqual([
      ["GET", "/analytics-catalog/datasets/shop.order_wide/reference-actions"],
      [
        "POST",
        "/analytics-catalog/datasets/shop.order_wide/rows/customer/c%201/SuspendCustomer",
      ],
    ]);
    expect(await sent[1].json()).toEqual({ reason: "x" });
  });

  it("reads a refusal as the problem it is", async () => {
    service(400, {
      type: "urn:wow:error:wow.command.unhandled",
      title: "Bad Request",
      status: 400,
      code: "wow.command.unhandled",
    });
    const routes = referenceRoutes(fetcher());
    await expect(routes.actions("shop.order_wide")).rejects.toBeInstanceOf(
      WowProblemError,
    );
    await expect(
      routes.send(
        "shop.order_wide",
        "customer",
        "c-1",
        "Burn",
        {},
      ),
    ).rejects.toMatchObject({ code: "wow.command.unhandled" });
  });

  it("sends exact decimals and 64-bit integers past double precision as unquoted JSON numbers", async () => {
    const exactInputs: CommandInput[] = [
      {
        name: "price",
        type: "number",
        format: "decimal",
        required: true,
        nullable: true,
      },
      { name: "limit", type: "integer", format: "int64", required: false },
      { name: "sequence", type: "integer", format: "bigint", required: false },
      { name: "days", type: "integer", format: "int32", required: false },
      { name: "reason", type: "string", required: false },
    ];
    const form = formOf(exactInputs);
    expect(form.price.input).toBeUndefined();
    expect(form.limit.input).toBeUndefined();
    expect(form.sequence.input).toBeUndefined();
    expect(form.days.input).toBe("number");
    expect(form.price.check?.("9999999999999999.99")).toBe(true);
    expect(form.price.check?.("10.1234567890123456789")).toBe(true);
    expect(form.price.check?.("10.25")).toBe(true);
    expect(form.price.check?.("not-a-number")).toBe("Enter a valid number.");
    expect(form.price.check?.("01")).toBe("Enter a valid number.");
    expect(form.limit.check?.("9007199254740993")).toBe(true);
    expect(form.limit.check?.("-9223372036854775808")).toBe(true);
    expect(form.limit.check?.("10.5")).toBe("Enter a whole number.");
    expect(form.sequence.check?.("123456789012345678901234567890")).toBe(true);
    expect(form.sequence.check?.("1e5")).toBe("Enter a whole number.");

    const zhForm = formOf(exactInputs, REFERENCE_WORDS["zh-CN"]);
    expect(zhForm.price.check?.("bad")).toBe("请输入有效的数字。");
    expect(zhForm.limit.check?.("1.5")).toBe("请输入整数。");

    expect(textNumbersOf(INPUTS)).toBeUndefined();
    expect(textNumbersOf(exactInputs)).toEqual({
      price: true,
      limit: true,
      sequence: true,
    });

    expect(
      bodyOf(exactInputs, {
        price: " 9999999999999999.99 ",
        limit: "9007199254740993",
        sequence: "123456789012345678901234567890",
        days: "3",
        reason: "reprice",
      }),
    ).toEqual({
      price: "9999999999999999.99",
      limit: "9007199254740993",
      sequence: "123456789012345678901234567890",
      days: 3,
      reason: "reprice",
    });
    expect(bodyOf(exactInputs, { price: "   ", limit: "  " })).toEqual({
      price: null,
    });

    const served: ReferenceActions = {
      dataset: "shop.order_wide",
      fields: [
        {
          field: "customer",
          context: "eshop-catalog",
          aggregate: "product",
          commands: [{ name: "ChangeProductPrice", inputs: exactInputs }],
        },
      ],
    };
    const sent = service(200, {});
    const routes = referenceRoutes(fetcher());
    const harness = actionHarness(referenceActions(served, routes.send), ROWS);

    await harness.run("customer.ChangeProductPrice", "o-1", {
      price: "9999999999999999.99",
      limit: "9007199254740993",
      sequence: "123456789012345678901234567890",
      days: 3,
      reason: "promo",
    });
    await harness.run("customer.ChangeProductPrice", "o-1", {
      price: "10.1234567890123456789",
    });
    await harness.run("customer.ChangeProductPrice", "o-1", {
      price: "10.25",
    });
    await harness.run("customer.ChangeProductPrice", "o-1", {
      price: "",
    });

    expect(await Promise.all(sent.map((request) => request.text()))).toEqual([
      '{"price":9999999999999999.99,"limit":9007199254740993,"sequence":123456789012345678901234567890,"days":3,"reason":"promo"}',
      '{"price":10.1234567890123456789}',
      '{"price":10.25}',
      '{"price":null}',
    ]);
  });

  async function runBulk(
    declared: RecordActions,
    actionId: string,
    target: RecordRow,
    input: ActionInput = {},
  ) {
    const { result, unmount } = renderHook(() =>
      useRecordActions({
        actions: declared,
        table: {
          rows: ROWS,
          selection: [target.key],
          selectedRows: [target],
          select: vi.fn(),
          refresh: vi.fn(),
        },
      }),
    );
    try {
      act(() => result.current.start(actionId, "bulk"));
      for (const [name, value] of Object.entries(input))
        act(() => result.current.setInput(name, value));
      act(() => result.current.confirm());
      await waitFor(() => expect(result.current.outcome).not.toBeNull());
      return result.current.outcome!;
    } finally {
      unmount();
    }
  }

  it.each([
    [
      "wow.command.unknown",
      async () =>
        new Response(
          JSON.stringify({
            type: "urn:wow:error:wow.command.unknown",
            title: "Command outcome unknown",
            status: 503,
            detail: "Answer lost.",
            code: "wow.command.unknown",
          }),
          { status: 503, headers: { "Content-Type": "application/problem+json" } },
        ),
      "Answer lost.",
    ],
    [
      "504 wow.wait.timeout",
      async () =>
        new Response(
          JSON.stringify({
            type: "urn:wow:error:wow.wait.timeout",
            title: "Gateway Timeout",
            status: 504,
            detail: "Timed out waiting for snapshot.",
            code: "wow.wait.timeout",
          }),
          { status: 504, headers: { "Content-Type": "application/problem+json" } },
        ),
      "Timed out waiting for snapshot.",
    ],
    [
      "plain gateway 502",
      async () =>
        new Response("Bad Gateway", {
          status: 502,
          headers: { "Content-Type": "text/plain" },
        }),
      "HTTP 502",
    ],
    [
      "dropped connection",
      async () => {
        throw new TypeError("Failed to fetch");
      },
      text("decisions.unanswered"),
    ],
    [
      "cut 200 body",
      async () =>
        new Response("{", {
          status: 200,
          headers: { "Content-Type": "application/json" },
        }),
      text("decisions.unanswered"),
    ],
    [
      "HTML 200 body",
      async () =>
        new Response("<html><body>Sign in</body></html>", {
          status: 200,
          headers: { "Content-Type": "text/html" },
        }),
      text("decisions.unanswered"),
    ],
    [
      "timeout",
      async (input: RequestInfo | URL, init?: RequestInit) => {
        const request = new Request(input, init);
        throw new FetchTimeoutError({ url: request.url, timeout: 30_000 });
      },
      text("decisions.unanswered"),
    ],
  ])(
    "leaves an unknown relay outcome (%s) unknown to the view engine without leaking URLs (#10658)",
    async (_what, respond, expectedReason) => {
      vi.stubGlobal("fetch", vi.fn(respond));
      const routes = referenceRoutes(fetcher());
      const outcome = await runBulk(
        referenceActions(ORDER_ACTIONS, routes.send),
        "customer.SuspendCustomer",
        ROWS[0],
        { reason: "x" },
      );
      expect(outcome.failed).toEqual([]);
      expect(outcome.unknown).toEqual([{ key: "o-1", reason: expectedReason }]);
      expect(outcome.kept).toEqual([]);
      expect(outcome.unknown[0].reason).not.toContain("http://catalog.test");
    },
  );

  it.each([
    [
      "403 refusal",
      403,
      {
        type: "urn:wow:error:wow.auth.forbidden",
        title: "Forbidden",
        status: 403,
        detail: "mary may not suspend a customer.",
        code: "wow.auth.forbidden",
      },
      "mary may not suspend a customer. (wow.auth.forbidden)",
    ],
    [
      "busy 429",
      429,
      {
        type: "urn:wow:error:wow.command.busy",
        title: "Too Many Requests",
        status: 429,
        detail: "Node is busy.",
        code: "wow.command.busy",
        retry: "same-request",
      },
      "Node is busy. (wow.command.busy)",
    ],
  ])(
    "keeps a definite relay refusal (%s) failed with its words and code (#10658)",
    async (_what, status, body, expectedReason) => {
      service(status, body);
      const routes = referenceRoutes(fetcher());
      const outcome = await runBulk(
        referenceActions(ORDER_ACTIONS, routes.send),
        "customer.SuspendCustomer",
        ROWS[0],
        { reason: "x" },
      );
      expect(outcome.unknown).toEqual([]);
      expect(outcome.failed).toEqual([{ key: "o-1", reason: expectedReason }]);
      expect(outcome.kept).toEqual(["o-1"]);
    },
  );
});
