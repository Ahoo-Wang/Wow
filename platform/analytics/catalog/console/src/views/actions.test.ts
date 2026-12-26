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
  CommandResultStatus,
  Stage,
  WowProblemError,
} from "@ahoo-wang/wow-client";
import { commandResultOf } from "@ahoo-wang/wow-client/testing";
import { text, type RecordActions, type RecordRow } from "@ahoo-wang/wow-view-engine";
import { useRecordActions } from "@ahoo-wang/wow-view-engine/react";
import { actionHarness } from "@ahoo-wang/wow-view-engine/testing";
import { act, renderHook, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";
import { commandsStub, SETTINGS } from "@/app/testing.tsx";
import { translate } from "@/i18n.tsx";
import {
  ADMIN_ROLE,
  APPROVER_ROLE,
  EDITOR_ROLE,
  VIEWER_ROLE,
} from "@/services/caller.ts";
import { DECISION_WORDS } from "./actionSupport.ts";
import { catalogCommands } from "./catalogCommands.ts";
import { DATASET_ACTION_WORDS, datasetActions } from "./datasetActions.ts";
import { SOURCE_ACTION_WORDS, sourceActions } from "./sourceActions.ts";

/** A caller holding `roles`, where the catalog's roles decide. */
const holding =
  (...roles: string[]) =>
  () =>
    roles;

/** A caller of every role, whom no role rules out of anything. */
const ALL = holding(ADMIN_ROLE, APPROVER_ROLE, EDITOR_ROLE);

/** The version every row here shows. */
const SEEN = 7;

function row(
  key: string,
  state: Record<string, unknown>,
  version: number | undefined = SEEN,
): RecordRow {
  return { key, data: { aggregateId: key, version, state } } as RecordRow;
}

const SOURCES = [
  row("draft", {
    kind: "ANALYST",
    status: "DRAFT",
    approved: false,
    missing: false,
  }),
  row("reviewed", {
    kind: "ANALYST",
    status: "REVIEWED",
    approved: false,
    missing: false,
  }),
  row("gone", { kind: "ANALYST", status: "DRAFT", missing: true }),
  row("wow", {
    kind: "WOW",
    status: "ADOPTED",
    approved: true,
    missing: false,
    sensitivity: [{ path: "phone", level: "confidential" }],
    claimed: [],
    pending: ["phone"],
  }),
  row("wow-settled", {
    kind: "WOW",
    status: "ADOPTED",
    approved: true,
    missing: false,
    pending: [],
  }),
  row("wow-held", {
    kind: "WOW",
    status: "ADOPTED",
    approved: true,
    missing: false,
    pending: [],
    governedBy: ["The wow_catalog row of moved says a policy."],
  }),
];

const versions = (...numbers: number[]) =>
  numbers.map((version) => ({ artifact: { version } }));

const DATASETS = [
  row("draft", { status: "DRAFT", current: 0 }),
  row("published", { status: "PUBLISHED", current: 2 }),
  row("retired", { status: "RETIRED", current: 2 }),
  row("requested", {
    status: "PUBLISHED",
    current: 1,
    requestReasons: [
      {
        kind: "sensitive-read",
        use: "COLUMN",
        name: "masked_phone",
        values: [{ ref: "c.phone", level: "display" }],
      },
    ],
  }),
  // As the detail reads them: the whole record, its versions with it.
  row("whole", { status: "PUBLISHED", current: 2, versions: versions(1, 2) }),
  row("only", { status: "PUBLISHED", current: 1, versions: versions(1) }),
  row("revising", {
    status: "NEEDS_REVISION",
    current: 1,
    versions: versions(1),
  }),
];

describe("the actions on a source", () => {
  it("mark an analyst's draft reviewed, and nothing else", () => {
    const harness = actionHarness(sourceActions(commandsStub(), ALL), SOURCES);
    expect(harness.ids).toEqual(["markReviewed", "approve", "approveLower"]);
    expect(harness.state("markReviewed", "draft").available).toBe(true);
    expect(harness.state("markReviewed", "reviewed")).toMatchObject({
      available: false,
      reason: text("sourceActions.notDraft"),
    });
    expect(harness.state("markReviewed", "gone")).toMatchObject({
      reason: text("sourceActions.tableGone"),
    });
    expect(harness.state("markReviewed", "wow")).toMatchObject({
      reason: text("sourceActions.wowTable"),
    });
  });

  it("approve a reviewed or adopted source once", () => {
    const harness = actionHarness(sourceActions(commandsStub(), ALL), SOURCES);
    expect(harness.state("approve", "reviewed").available).toBe(true);
    expect(harness.state("approve", "draft")).toMatchObject({
      reason: text("sourceActions.draft"),
    });
    expect(harness.state("approve", "wow")).toMatchObject({
      reason: text("sourceActions.alreadyApproved"),
    });
    // An approval ends a claim no row makes any more, so it is offered again.
    expect(harness.state("approve", "wow-held").available).toBe(true);
  });

  it("accept a lower protection of a Wow table only, as a danger", () => {
    const harness = actionHarness(sourceActions(commandsStub(), ALL), SOURCES);
    expect(harness.state("approveLower", "wow").available).toBe(true);
    expect(harness.state("approveLower", "draft")).toMatchObject({
      reason: text("sourceActions.analystTable"),
    });
    // Nothing a row lowered awaits an approver: nothing to accept.
    expect(harness.state("approveLower", "wow-settled")).toMatchObject({
      reason: text("sourceActions.nothingPending"),
    });
    expect(harness.asks("approveLower", "row").confirm).toMatchObject({
      tone: "danger",
    });
  });

  it("name the values whose lower protection is approved, with both protections, while sending bare keys (#9966, #10662)", async () => {
    const wow2 = row("wow-2", {
      kind: "WOW",
      status: "ADOPTED",
      sensitivity: [
        {
          event: "OrderCreated",
          revision: 1,
          path: "phone",
          level: "confidential",
        },
        {
          event: "OrderCreated",
          revision: 1,
          path: "email",
          level: "confidential",
        },
        {
          event: "OrderCreated",
          revision: 1,
          path: "token",
          level: "display",
          strategy: "maskToken",
        },
      ],
      claimed: [
        {
          event: "OrderCreated",
          revision: 1,
          path: "email",
          level: "display",
          keepPrefix: 3,
          keepSuffix: 4,
        },
        {
          event: "OrderCreated",
          revision: 1,
          path: "token",
          level: "display",
          keepPrefix: 0,
          keepSuffix: 4,
        },
      ],
      pending: [
        "phone@OrderCreated#1",
        "email@OrderCreated#1",
        "token@OrderCreated#1",
      ],
    });
    const sent = commandsStub();
    const harness = actionHarness(sourceActions(sent, ALL), [...SOURCES, wow2]);
    const asked = (place: "row" | "bulk", keys: string[]) =>
      harness.asks("approveLower", place, {}, keys).confirm?.values;
    expect(asked("row", ["wow-2"])).toEqual({
      pending:
        "phone@OrderCreated#1: confidential → none, email@OrderCreated#1: confidential → display (keep first 3, last 4), token@OrderCreated#1: display (strategy maskToken) → display (keep first 0, last 4)",
    });
    expect(asked("bulk", ["wow", "wow-2", "draft"])).toEqual({
      pending:
        "wow: phone: confidential → none; wow-2: phone@OrderCreated#1: confidential → none, email@OrderCreated#1: confidential → display (keep first 3, last 4), token@OrderCreated#1: display (strategy maskToken) → display (keep first 0, last 4)",
    });
    const zh = actionHarness(sourceActions(sent, ALL, "zh-CN"), [wow2]);
    expect(zh.asks("approveLower", "row", {}, ["wow-2"]).confirm?.values).toEqual(
      {
        pending:
          "phone@OrderCreated#1: 机密 → 无, email@OrderCreated#1: 机密 → 脱敏显示（保留前 3 位、后 4 位）, token@OrderCreated#1: 脱敏显示（策略 maskToken） → 脱敏显示（保留前 0 位、后 4 位）",
      },
    );
    // `run` still sends only the bare keys, never the worded transitions.
    await harness.run("approveLower", "wow-2", {});
    expect(sent.approveSensitivityChange).toHaveBeenCalledWith(
      "wow-2",
      ["phone@OrderCreated#1", "email@OrderCreated#1", "token@OrderCreated#1"],
      SEEN,
    );
    for (const words of Object.values(SOURCE_ACTION_WORDS))
      expect(words.approveLowerBody).toContain("{pending}");
  });

  it("send each command for the source", async () => {
    const sent = commandsStub();
    const harness = actionHarness(sourceActions(sent, ALL), SOURCES);
    await harness.run("markReviewed", "draft", {});
    await harness.run("approve", "reviewed", {});
    await harness.run("approveLower", "wow", {});
    expect(sent.markReviewed).toHaveBeenCalledWith("draft", SEEN);
    expect(sent.approveSource).toHaveBeenCalledWith("reviewed", SEEN);
    // Only what the row showed pending, over the version it showed it at.
    expect(sent.approveSensitivityChange).toHaveBeenCalledWith(
      "wow",
      ["phone"],
      SEEN,
    );
  });

  it("send nothing over a row that shows no version", async () => {
    const sent = commandsStub();
    const unread = SOURCES.map(({ key, data }) => ({
      key,
      data: { ...data, version: undefined },
    })) as RecordRow[];
    const harness = actionHarness(sourceActions(sent, ALL), unread);
    for (const [id, key] of [
      ["markReviewed", "draft"],
      ["approve", "reviewed"],
      ["approveLower", "wow"],
    ])
      await expect(harness.run(id, key, {})).rejects.toThrow(
        text("decisions.unread"),
      );
    expect(sent.markReviewed).not.toHaveBeenCalled();
    expect(sent.approveSource).not.toHaveBeenCalled();
    expect(sent.approveSensitivityChange).not.toHaveBeenCalled();
  });

  it("are offered disabled, with why, where the caller's roles rule them out", () => {
    const editor = actionHarness(
      sourceActions(commandsStub(), holding(EDITOR_ROLE)),
      SOURCES,
    );
    expect(editor.state("markReviewed", "draft")).toMatchObject({
      available: false,
      reason: text("sourceActions.reviewersOnly"),
    });
    for (const [id, key] of [
      ["approve", "reviewed"],
      ["approveLower", "wow"],
    ])
      expect(editor.state(id, key)).toMatchObject({
        available: false,
        reason: text("sourceActions.approversOnly"),
      });
    // An admin reviews; only an approver approves.
    const admin = actionHarness(
      sourceActions(commandsStub(), holding(ADMIN_ROLE)),
      SOURCES,
    );
    expect(admin.state("markReviewed", "draft").available).toBe(true);
    expect(admin.state("approve", "reviewed")).toMatchObject({
      reason: text("sourceActions.approversOnly"),
    });
    const approver = actionHarness(
      sourceActions(commandsStub(), holding(APPROVER_ROLE)),
      SOURCES,
    );
    for (const [id, key] of [
      ["markReviewed", "draft"],
      ["approve", "reviewed"],
      ["approveLower", "wow"],
    ])
      expect(approver.state(id, key).available).toBe(true);
  });
});

describe("a caller whose roles are not known", () => {
  it("is offered no action a role is documented for, each saying the role", () => {
    const sources = actionHarness(sourceActions(commandsStub()), SOURCES);
    const datasets = actionHarness(datasetActions(commandsStub()), DATASETS);
    for (const [harness, key] of [
      [sources, "draft"],
      [datasets, "requested"],
    ] as const)
      for (const id of harness.ids) {
        const state = harness.state(id, key);
        expect(state.available).toBe(false);
        expect(state.reason).toMatch(/(editors|approvers|reviewers)Only/);
      }
  });
});

describe("the actions on a dataset", () => {
  it("roll back and retire only what was published and is not retired", () => {
    const harness = actionHarness(datasetActions(commandsStub(), { roles: ALL }), DATASETS);
    expect(harness.ids).toEqual([
      "publish",
      "approve",
      "refuse",
      "rollback",
      "retire",
    ]);
    for (const id of ["rollback", "retire"]) {
      expect(harness.state(id, "published").available).toBe(true);
      expect(harness.state(id, "draft")).toMatchObject({
        reason: text("datasetActions.notPublished"),
      });
      expect(harness.state(id, "retired")).toMatchObject({
        reason: text("datasetActions.retired"),
      });
    }
    expect(harness.form("rollback")?.map((field) => field.name)).toEqual([
      "version",
    ]);
    expect(harness.form("refuse")?.map((field) => field.name)).toEqual([
      "reason",
    ]);
  });

  it("decide only a publication that awaits an approver", () => {
    const harness = actionHarness(datasetActions(commandsStub(), { roles: ALL }), DATASETS);
    for (const id of ["approve", "refuse"]) {
      expect(harness.state(id, "requested").available).toBe(true);
      expect(harness.state(id, "published")).toMatchObject({
        available: false,
        reason: text("datasetActions.nothingRequested"),
      });
    }
  });

  it("roll back to a version published that is not the current one", () => {
    const harness = actionHarness(datasetActions(commandsStub(), { roles: ALL }), DATASETS);
    expect(harness.state("rollback", "whole", { version: 1 }).available).toBe(
      true,
    );
    expect(harness.state("rollback", "whole", { version: 2 })).toMatchObject({
      reason: text("datasetActions.alreadyCurrent"),
    });
    expect(harness.state("rollback", "whole", { version: 9 })).toMatchObject({
      reason: text("datasetActions.neverPublished"),
    });
    // A list's row holds no versions: only the current one is refused.
    expect(
      harness.state("rollback", "published", { version: 2 }),
    ).toMatchObject({ reason: text("datasetActions.alreadyCurrent") });
    expect(
      harness.state("rollback", "published", { version: 9 }).available,
    ).toBe(true);
    // Nothing to go back to; but a dataset that needs revision gets the
    // view of its current version created again.
    expect(harness.state("rollback", "only")).toMatchObject({
      reason: text("datasetActions.onlyVersion"),
    });
    expect(
      harness.state("rollback", "revising", { version: 1 }).available,
    ).toBe(true);
  });

  it("are offered disabled, with why, where the caller's roles rule them out", () => {
    const approver = actionHarness(
      datasetActions(commandsStub(), { roles: holding(APPROVER_ROLE) }),
      DATASETS,
    );
    for (const id of ["publish", "rollback", "retire"])
      expect(approver.state(id, "published")).toMatchObject({
        available: false,
        reason: text("datasetActions.editorsOnly"),
      });
    expect(approver.state("approve", "requested").available).toBe(true);
    for (const roles of [[EDITOR_ROLE], [ADMIN_ROLE], [VIEWER_ROLE]]) {
      const harness = actionHarness(
        datasetActions(commandsStub(), { roles: holding(...roles) }),
        DATASETS,
      );
      for (const id of ["approve", "refuse"])
        expect(harness.state(id, "requested")).toMatchObject({
          available: false,
          reason: text("datasetActions.approversOnly"),
        });
    }
    const admin = actionHarness(
      datasetActions(commandsStub(), { roles: holding(ADMIN_ROLE) }),
      DATASETS,
    );
    expect(admin.state("publish", "published").available).toBe(true);
  });

  it("say a publication may only await an approver, and that every one does where the catalog says so", () => {
    const publish = (settings = SETTINGS) =>
      datasetActions(commandsStub(), { settings }).find(
        (action) => action.id === "publish",
      );
    expect(publish()?.done).toBe(text("datasetActions.publishDone"));
    const approved = publish({ ...SETTINGS, requirePublicationApproval: true });
    expect(approved?.done).toBe(text("datasetActions.publishRequested"));
    expect(approved?.confirm).toMatchObject({
      body: text("datasetActions.publishBodyApproval"),
    });
  });

  it("say what a requested publication takes an approver for and its requested title, in English and Chinese, before it is decided (#9966, #10483)", () => {
    const requestedTitled = row("requested-titled", {
      status: "PUBLISHED",
      title: "Orders draft",
      requestTitle: "Orders v1",
      requestReasons: [
        { kind: "policy-exempted", alias: "m", aggregate: "shop.member" },
        { kind: "every-publication" },
      ],
    });
    const requestedUntitled = row("requested-untitled", {
      status: "PUBLISHED",
      title: "Orders draft",
      requestTitle: null,
      requestReasons: [{ kind: "every-publication" }],
    });
    const rows = [...DATASETS, requestedTitled, requestedUntitled];
    const harness = actionHarness(
      datasetActions(commandsStub(), { roles: ALL }),
      rows,
    );
    const zhHarness = actionHarness(
      datasetActions(commandsStub(), { roles: ALL, locale: "zh-CN" }),
      rows,
    );
    const reasonsTwo =
      "The join of m exempts row-level access policy (REFERENCE_ONLY) on shop.member. Every publication takes an approver (wow.analytics.catalog.require-publication-approval).";
    const zhReasonsTwo =
      "连接 m 豁免了 shop.member 的行级访问策略（REFERENCE_ONLY）。 此目录的每次发布都需要审批（wow.analytics.catalog.require-publication-approval）。";

    expect(
      harness.asks("approve", "row", {}, ["requested-titled"]).confirm?.values,
    ).toEqual({
      title: "Orders v1",
      reasons: reasonsTwo,
    });
    expect(
      harness.asks("approve", "row", {}, ["requested-untitled"]).confirm
        ?.values,
    ).toEqual({
      title: "—",
      reasons:
        "Every publication takes an approver (wow.analytics.catalog.require-publication-approval).",
    });
    expect(
      harness.asks("approve", "bulk", {}, [
        "requested-titled",
        "requested-untitled",
        "draft",
      ]).confirm?.values,
    ).toEqual({
      title: "requested-titled: Orders v1; requested-untitled: —",
      reasons: `requested-titled: ${reasonsTwo}; requested-untitled: Every publication takes an approver (wow.analytics.catalog.require-publication-approval).`,
    });
    expect(
      zhHarness.asks("approve", "row", {}, ["requested-titled"]).confirm
        ?.values,
    ).toEqual({
      title: "Orders v1",
      reasons: zhReasonsTwo,
    });
    expect(
      zhHarness.asks("approve", "row", {}, ["requested-untitled"]).confirm
        ?.values,
    ).toEqual({
      title: "—",
      reasons:
        "此目录的每次发布都需要审批（wow.analytics.catalog.require-publication-approval）。",
    });

    expect(
      harness.asks("refuse", "row", {}, ["requested-titled"]).confirm?.values,
    ).toEqual({ reasons: reasonsTwo });
    expect(
      harness.asks("refuse", "bulk", {}, [
        "requested",
        "requested-titled",
        "draft",
      ]).confirm?.values,
    ).toEqual({
      reasons: `requested: Column masked_phone computes from sensitive values (c.phone (display)).; requested-titled: ${reasonsTwo}`,
    });
    expect(
      zhHarness.asks("refuse", "row", {}, ["requested-titled"]).confirm?.values,
    ).toEqual({ reasons: zhReasonsTwo });

    for (const words of Object.values(DATASET_ACTION_WORDS)) {
      expect(words.approveBody).toContain("{title}");
      for (const body of [words.approveBody, words.refuseBody])
        expect(body).toContain("{reasons}");
    }
  });

  it("say what becomes the current version, not what queries read (#10657)", () => {
    for (const [locale, current, queries] of [
      ["en", "current", /quer(y|ies)|serv/i],
      ["zh-CN", "当前版本", /查询|提供/],
    ] as const) {
      const words = DATASET_ACTION_WORDS[locale];
      for (const said of [
        words.publishBody,
        words.publishBodyApproval,
        words.rollbackBody,
        words.alreadyCurrent,
        words.onlyVersion,
        translate(locale, "rollBackAsk", { version: 1 }),
      ]) {
        expect(said).toContain(current);
        expect(said).not.toMatch(queries);
      }
    }
  });

  it("send each command for the dataset, with what the form says", async () => {
    const sent = commandsStub();
    const harness = actionHarness(datasetActions(sent, { roles: ALL }), DATASETS);
    await harness.run("publish", "draft", {});
    await harness.run("approve", "requested", {});
    await harness.run("refuse", "requested", { reason: " Not yet. " });
    await harness.run("refuse", "requested", {});
    await harness.run("rollback", "published", { version: 1 });
    await harness.run("retire", "published", {});
    expect(sent.publish).toHaveBeenCalledWith("draft", SEEN);
    expect(sent.approvePublication).toHaveBeenCalledWith("requested", SEEN);
    expect(sent.refusePublication).toHaveBeenNthCalledWith(
      1,
      "requested",
      "Not yet.",
      SEEN,
    );
    expect(sent.refusePublication).toHaveBeenNthCalledWith(
      2,
      "requested",
      "",
      SEEN,
    );
    expect(sent.rollback).toHaveBeenCalledWith("published", 1, SEEN);
    expect(sent.retire).toHaveBeenCalledWith("published", SEEN);
  });

  it("say that the record changed, in the console's words, when it did", async () => {
    const sent = commandsStub();
    sent.approvePublication.mockRejectedValue(
      new WowProblemError({
        type: "about:blank",
        title: "Precondition Failed",
        status: 412,
        detail: "The aggregate is at version 8, not 7.",
        code: "wow.aggregate.version-mismatch",
      }),
    );
    const harness = actionHarness(datasetActions(sent, { roles: ALL }), DATASETS);
    await expect(harness.run("approve", "requested", {})).rejects.toThrow(
      text("decisions.moved"),
    );
  });

  it("report the catalog's refusal in its own words", async () => {
    const sent = commandsStub();
    sent.publish.mockRejectedValue(
      new WowProblemError({
        type: "about:blank",
        title: "Bad Request",
        status: 400,
        detail: "nothing is not a column.",
        code: "analytics.catalog.definition-invalid",
      }),
    );
    const harness = actionHarness(datasetActions(sent, { roles: ALL }), DATASETS);
    await expect(harness.run("publish", "draft", {})).rejects.toThrow(
      "nothing is not a column. (analytics.catalog.definition-invalid)",
    );
  });
});

describe("catalog action outcomes through the client (#10658)", () => {
  afterEach(() => vi.unstubAllGlobals());

  const commands = () =>
    catalogCommands(new Fetcher({ baseURL: "http://catalog.test" }));

  async function runBulk(
    declared: RecordActions,
    actionId: string,
    target: RecordRow,
  ) {
    const { result, unmount } = renderHook(() =>
      useRecordActions({
        actions: declared,
        table: {
          rows: DATASETS,
          selection: [target.key],
          selectedRows: [target],
          select: vi.fn(),
          refresh: vi.fn(),
        },
      }),
    );
    try {
      act(() => result.current.start(actionId, "bulk"));
      act(() => result.current.confirm());
      await waitFor(() => expect(result.current.outcome).not.toBeNull());
      return result.current.outcome!;
    } finally {
      unmount();
    }
  }

  it.each([
    [
      "cut 200 (wow.command.unknown)",
      async () =>
        new Response("{", {
          status: 200,
          headers: { "Content-Type": "application/json" },
        }),
    ],
    [
      "504 wow.wait.timeout",
      async () =>
        new Response(
          JSON.stringify({
            type: "urn:wow:error:wow.wait.timeout",
            title: "Gateway Timeout",
            status: 504,
            detail: "Snapshot wait timed out.",
            code: "wow.wait.timeout",
          }),
          {
            status: 504,
            headers: { "Content-Type": "application/problem+json" },
          },
        ),
    ],
    [
      "dropped connection",
      async () => {
        throw new TypeError("Failed to fetch");
      },
    ],
  ])(
    "leaves an unknown decision outcome (%s) unknown to the view engine",
    async (_what, respond) => {
      vi.stubGlobal("fetch", vi.fn(respond));
      const outcome = await runBulk(
        datasetActions(commands(), { roles: ALL }),
        "approve",
        DATASETS[3],
      );
      expect(outcome.failed).toEqual([]);
      expect(outcome.unknown).toHaveLength(1);
      expect(outcome.kept).toEqual([]);
    },
  );

  it("does not report a later-handler version mismatch as 'nothing was done'", async () => {
    vi.stubGlobal(
      "fetch",
      vi.fn(
        async () =>
          new Response(
            JSON.stringify({
              type: "urn:wow:error:wow.aggregate.version-mismatch",
              title: "Precondition Failed",
              status: 412,
              detail: "A downstream aggregate changed version.",
              code: "wow.aggregate.version-mismatch",
              result: commandResultOf(
                {
                  type: { context: "analytics-catalog", name: "dataset" },
                  tenantId: "(platform)",
                  id: "requested",
                },
                {
                  status: CommandResultStatus.REJECTED,
                  hop: {
                    stage: Stage.HANDLED,
                    context: "analytics-catalog",
                    subscription: "catalog.sync",
                  },
                  error: {
                    code: "wow.aggregate.version-mismatch",
                    message: "A downstream aggregate changed version.",
                  },
                },
              ),
            }),
            {
              status: 412,
              headers: { "Content-Type": "application/problem+json" },
            },
          ),
      ),
    );
    const outcome = await runBulk(
      datasetActions(commands(), { roles: ALL }),
      "approve",
      DATASETS[3],
    );
    expect(outcome.failed).toEqual([]);
    expect(outcome.unknown).toHaveLength(1);
    expect(outcome.unknown[0].reason).not.toBe(text("decisions.moved"));
    expect(outcome.kept).toEqual([]);
  });

  it("formats a 404 without reason phrase as HTTP 404 (HTTP/2)", async () => {
    vi.stubGlobal(
      "fetch",
      vi.fn(async () => new Response("", { status: 404, statusText: "" })),
    );
    const outcome = await runBulk(
      datasetActions(commands(), { roles: ALL }),
      "publish",
      DATASETS[0],
    );
    expect(outcome.unknown).toEqual([]);
    expect(outcome.failed).toEqual([{ key: "draft", reason: "HTTP 404" }]);
    expect(outcome.kept).toEqual(["draft"]);
  });

  it("has matching EN and ZH keys for DECISION_WORDS", () => {
    expect(Object.keys(DECISION_WORDS["zh-CN"]).sort()).toEqual(
      Object.keys(DECISION_WORDS.en).sort(),
    );
  });
});
