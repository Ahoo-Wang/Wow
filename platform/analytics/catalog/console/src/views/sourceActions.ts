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
  actions,
  type RecordActions,
  type RecordRow,
} from "@ahoo-wang/wow-view-engine";
import { ADMIN_ROLE, APPROVER_ROLE } from "@/services/caller.ts";
import type { Locale } from "@/i18n.tsx";
import { pendingLines, sourceOf } from "@/detail/sourceRecord.ts";
import type { CatalogCommands } from "./catalogCommands.ts";
import {
  decided,
  firstRefusal,
  holds,
  saidBy,
  stateOf,
  UNKNOWN_ROLES,
  type CallerRoles,
} from "./actionSupport.ts";
import { textKeys, type Words } from "@ahoo-wang/wow-console-kit";

/** The words of the actions on a source, per language. */
export const SOURCE_ACTION_WORDS = {
  en: {
    markReviewed: "Mark reviewed",
    markReviewedConfirm: "Mark {count} sources reviewed?",
    "markReviewedConfirm-one": "Mark {count} source reviewed?",
    markReviewedBody:
      "Datasets may then read it. Its tenant column (or that it is a shared dimension) is declared and its string columns reviewed.",
    approve: "Approve for datasets",
    approveConfirm: "Approve {count} sources for the datasets?",
    "approveConfirm-one": "Approve {count} source for the datasets?",
    approveBody:
      "Where the catalog takes an approver for new sources, datasets read only approved ones. It also ends what a wow_catalog row said of a policy once no row says so.",
    approveLower: "Approve lower protection",
    approveLowerConfirm: "Approve the lower protection of {count} sources?",
    "approveLowerConfirm-one":
      "Approve the lower protection of {count} source?",
    approveLowerBody:
      "The values its wow_catalog row now protects less ({pending}) take the row's protection.",
    wowTable: "A Wow table: its wow_catalog row describes it.",
    draft: "A draft: it is reviewed first.",
    notDraft: "Already reviewed.",
    alreadyApproved: "Already approved.",
    tableGone: "Its table is gone.",
    analystTable:
      "An analyst's table: no wow_catalog row lowers its protection.",
    nothingPending: "No lower protection awaits an approver.",
    reviewersOnly:
      "Takes the role analytics.catalog.approver or analytics.catalog.admin.",
    approversOnly: "Takes the role analytics.catalog.approver.",
  },
  "zh-CN": {
    markReviewed: "标记已审查",
    markReviewedConfirm: "将 {count} 个数据源标记为已审查？",
    "markReviewedConfirm-one": "将 {count} 个数据源标记为已审查？",
    markReviewedBody:
      "此后数据集可读取它。须已声明租户列（或为共享维度），且字符串列均已审查。",
    approve: "审批供数据集使用",
    approveConfirm: "审批 {count} 个数据源供数据集使用？",
    "approveConfirm-one": "审批 {count} 个数据源供数据集使用？",
    approveBody: "目录要求审批新数据源时，数据集只读取已审批的数据源。若已没有 wow_catalog 行说明由策略决定，审批还会解除此前的这一记录。",
    approveLower: "审批降低的保护",
    approveLowerConfirm: "审批 {count} 个数据源降低的保护？",
    "approveLowerConfirm-one": "审批 {count} 个数据源降低的保护？",
    approveLowerBody:
      "其 wow_catalog 行现在保护较低的值（{pending}），采用该行的保护。",
    wowTable: "Wow 表：由其 wow_catalog 行描述。",
    draft: "草稿：须先审查。",
    notDraft: "已经审查。",
    alreadyApproved: "已经审批。",
    tableGone: "其表已不在。",
    analystTable: "分析师的表：没有 wow_catalog 行会降低其保护。",
    nothingPending: "没有待审批的降低保护。",
    reviewersOnly:
      "需要 analytics.catalog.approver 或 analytics.catalog.admin 角色。",
    approversOnly: "需要 analytics.catalog.approver 角色。",
  },
} satisfies Words;

const t = textKeys("sourceActions", SOURCE_ACTION_WORDS.en);

function analyst(row: RecordRow): true | string {
  return stateOf(row).kind === "WOW" ? t.wowTable : true;
}

/** Whether no dataset reads a Wow table for a row's policy, which an approval ends once no row says so. */
function held(row: RecordRow): boolean {
  const governedBy = stateOf(row).governedBy;
  return Array.isArray(governedBy) && governedBy.length > 0;
}

/** The values whose lower protection an approver has not yet accepted. */
function pendingOf(row: RecordRow): readonly string[] {
  const pending = stateOf(row).pending;
  return Array.isArray(pending) ? (pending as string[]) : [];
}

/** Whether a Wow table's row lowered a protection an approver has not yet accepted. */
function lowered(row: RecordRow): true | string {
  return pendingOf(row).length > 0 ? true : t.nothingPending;
}

/**
 * A data owner's actions on a source (D241, D251 ②): an approver marks an
 * analyst's table reviewed, approves a source for the datasets, and accepts
 * the lower protection a Wow table's row now gives. What the caller's roles
 * or the source rule out is offered disabled, with why; the service keeps
 * the last word: a source that is not complete is its refusal, said in its
 * words.
 */
export function sourceActions(
  commands: CatalogCommands,
  roles: CallerRoles = UNKNOWN_ROLES,
  locale: Locale = "en",
): RecordActions {
  const reviewer = () =>
    holds(roles, [APPROVER_ROLE, ADMIN_ROLE], t.reviewersOnly);
  const approver = () => holds(roles, [APPROVER_ROLE], t.approversOnly);
  return actions([
    {
      id: "markReviewed",
      label: t.markReviewed,
      primary: true,
      available: (row) =>
        firstRefusal(reviewer, () => {
          const kind = analyst(row);
          if (kind !== true) return kind;
          if (stateOf(row).missing === true) return t.tableGone;
          return stateOf(row).status === "DRAFT" ? true : t.notDraft;
        }),
      confirm: { title: t.markReviewedConfirm, body: t.markReviewedBody },
      run: (row) => decided(row, commands.markReviewed),
    },
    {
      id: "approve",
      label: t.approve,
      available: (row) =>
        firstRefusal(approver, () => {
          if (stateOf(row).status === "DRAFT") return t.draft;
          return stateOf(row).approved === true && !held(row)
            ? t.alreadyApproved
            : true;
        }),
      confirm: { title: t.approveConfirm, body: t.approveBody },
      run: (row) => decided(row, commands.approveSource),
    },
    {
      id: "approveLower",
      label: t.approveLower,
      available: (row) =>
        firstRefusal(
          approver,
          () => (stateOf(row).kind === "WOW" ? true : t.analystTable),
          () => lowered(row),
        ),
      // It names the values approved with both protections; `run` still sends only the bare keys.
      confirm: (_input, rows) => ({
        title: t.approveLowerConfirm,
        body: t.approveLowerBody,
        tone: "danger",
        values: {
          pending: saidBy(
            rows,
            (row) => pendingLines(sourceOf(row.data), locale),
            ", ",
          ),
        },
      }),
      run: (row) =>
        decided(row, (id, seen) =>
          commands.approveSensitivityChange(id, pendingOf(row), seen),
        ),
    },
  ]);
}
