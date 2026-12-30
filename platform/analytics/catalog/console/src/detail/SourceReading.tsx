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

import { useState, type FormEvent } from "react";
import type { RecordDetailSectionContext } from "@ahoo-wang/wow-view-engine/react";
import { Badge, Input } from "@ahoo-wang/wow-console-kit/ui";
import type { FieldSensitivity, SourceState } from "@/generated/index.ts";
import { type Locale, type Message, useI18n } from "@/i18n.tsx";
import { SOURCE_WORDS } from "@/views/sources.ts";
import { isEditor } from "@/services/caller.ts";
import { useCaller, useServices } from "@/app/services.tsx";
import {
  CONTROL,
  EditorFields,
  Facts,
  Lines,
  SaveBar,
  Section,
  isDuplicate,
  useEdition,
  type Edition,
  useSaving,
  useYesNo,
  versionOf,
} from "./parts.tsx";
import {
  changedSensitivity,
  parseReferences,
  pendingLines,
  referencesText,
  sensitivityRows,
  sourceOf,
  type SensitivityRow,
} from "./sourceRecord.ts";

/** An analyst's table's scope and references, as the analyst declares them. */
function ScopeForm({
  id,
  state,
  edition,
  refresh,
}: {
  id: string;
  state: SourceState;
  /** The version the record's forms edit from. */
  edition: Edition;
  refresh: () => void;
}) {
  const { t } = useI18n();
  const { commands } = useServices();
  // The references are read, and scrolled, by every caller.
  const readOnly = !isEditor(useCaller());
  const saving = useSaving(refresh, edition);
  const [tenant, setTenant] = useState(state.tenantColumn ?? "");
  const [owner, setOwner] = useState(state.ownerColumn ?? "");
  const [space, setSpace] = useState(state.spaceColumn ?? "");
  const [tenantless, setTenantless] = useState(state.tenantless === true);
  const [references, setReferences] = useState(
    referencesText(state.references ?? []),
  );
  const parsed = parseReferences(references);
  const column = (value: string) => (value.trim() === "" ? null : value.trim());

  const submit = (event: FormEvent) => {
    event.preventDefault();
    if (!("references" in parsed)) return;
    const revision = {
      tenantColumn: tenantless ? null : column(tenant),
      ownerColumn: tenantless ? null : column(owner),
      spaceColumn: tenantless ? null : column(space),
      tenantless,
      references: parsed.references,
    };
    saving.save(
      (expectedVersion, requestId) =>
        commands.reviseSource(id, revision, expectedVersion, requestId),
      JSON.stringify([id, revision]),
    );
  };

  return (
    <form
      onSubmit={submit}
      aria-label={t("scope")}
      className="flex flex-col gap-3"
    >
      <EditorFields>
        <Section title={t("scope")} hint={t("scopeHint")}>
          <label className="flex items-center gap-2 text-sm">
            <input
              type="checkbox"
              checked={tenantless}
              onChange={(event) => setTenantless(event.target.checked)}
            />
            {t("tenantless")}
          </label>
          <div className="grid grid-cols-[minmax(8rem,auto)_1fr] items-center gap-2 text-sm">
            {(
              [
                ["tenantColumn", tenant, setTenant],
                ["ownerColumn", owner, setOwner],
                ["spaceColumn", space, setSpace],
              ] as const
            ).map(([key, value, set]) => (
              <label key={key} className="contents">
                <span className="text-muted-foreground">{t(key)}</span>
                <Input
                  value={tenantless ? "" : value}
                  disabled={tenantless}
                  list="source-columns"
                  onChange={(event) => set(event.target.value)}
                />
              </label>
            ))}
          </div>
          <datalist id="source-columns">
            {(state.columns ?? []).map((item) => (
              <option key={item.name} value={item.name} />
            ))}
          </datalist>
        </Section>
      </EditorFields>
      <Section title={t("references")} hint={t("referencesHint")}>
        <textarea
          aria-label={t("references")}
          readOnly={readOnly}
          className={`${CONTROL} h-20 py-1 font-mono`}
          value={references}
          onChange={(event) => setReferences(event.target.value)}
        />
        {"line" in parsed ? (
          <p role="alert" className="text-sm text-destructive">
            {t("referencesInvalid", { line: parsed.line })}
          </p>
        ) : null}
      </Section>
      <SaveBar saving={saving} disabled={"line" in parsed} reload={edition.reload} />
    </form>
  );
}

const LEVELS = ["", "display", "confidential"] as const;

/** The word of each level, as the select shows it. */
const LEVEL_WORDS = {
  "": "levelNone",
  display: "levelDisplay",
  confidential: "levelConfidential",
} as const satisfies Record<(typeof LEVELS)[number], Message>;

/** Each value's protection, as an analyst reviews it. */
function SensitivityForm({
  id,
  rows,
  edition,
  refresh,
}: {
  id: string;
  rows: SensitivityRow[];
  /** The version the record's forms edit from. */
  edition: Edition;
  refresh: () => void;
}) {
  const { t } = useI18n();
  const { commands } = useServices();
  const saving = useSaving(refresh, edition);
  const [edited, setEdited] = useState<Record<string, FieldSensitivity>>({});
  const changed = changedSensitivity(rows, edited);
  const edit = (row: SensitivityRow, change: Partial<FieldSensitivity>) =>
    setEdited((current) => ({
      ...current,
      [row.key]: { ...(current[row.key] ?? row.field), ...change },
    }));
  const count = (value: string) => Math.max(0, Number(value) || 0);

  const submit = (event: FormEvent) => {
    event.preventDefault();
    if (changed.length === 0) return;
    // Once saved, the record read again holds what was edited.
    saving.save(
      (expectedVersion, requestId) =>
        commands
          .reviewSensitivity(id, changed, expectedVersion, requestId)
          .then((result) => {
            if (!isDuplicate(result)) setEdited({});
            return result;
          }),
      JSON.stringify([id, changed]),
    );
  };

  return (
    <form onSubmit={submit} aria-label={t("sensitivity")}>
      <Section title={t("sensitivity")} hint={t("sensitivityHint")}>
        <EditorFields>
          <table className="w-full text-sm">
            <thead className="text-left text-muted-foreground">
              <tr>
                <th className="font-normal">{t("column")}</th>
                <th className="font-normal">{t("level")}</th>
                <th className="font-normal">{t("keepPrefix")}</th>
                <th className="font-normal">{t("keepSuffix")}</th>
              </tr>
            </thead>
            <tbody>
              {rows.map((row) => {
                const field = edited[row.key] ?? row.field;
                return (
                  <tr key={row.key}>
                    <td className="py-0.5 pr-2 font-mono">
                      {row.key}
                      {row.type ? (
                        <span className="ml-2 text-xs text-muted-foreground">
                          {row.type}
                        </span>
                      ) : null}
                      {row.reviewed ? null : (
                        <Badge variant="outline" className="ml-2">
                          {t("notReviewed")}
                        </Badge>
                      )}
                    </td>
                    <td className="pr-2">
                      <select
                        aria-label={`${t("level")} ${row.key}`}
                        className={CONTROL}
                        value={field.level ?? ""}
                        onChange={(event) =>
                          edit(row, {
                            level:
                              event.target.value === ""
                                ? null
                                : (event.target.value as
                                    "display" | "confidential"),
                            // What is redacted has a level: none ends both.
                            ...(event.target.value === "" && field.redact
                              ? { redact: false }
                              : {}),
                          })
                        }
                      >
                        {LEVELS.map((level) => (
                          <option key={level} value={level}>
                            {t(LEVEL_WORDS[level])}
                          </option>
                        ))}
                      </select>
                    </td>
                    {field.level && field.redact ? (
                      <td colSpan={2} className="pr-2 text-muted-foreground">
                        {t("redacted")}
                      </td>
                    ) : field.level === "display" && field.strategy?.trim() ? (
                      <td colSpan={2} className="pr-2 text-muted-foreground">
                        {t("strategy", { strategy: field.strategy.trim() })}
                      </td>
                    ) : (
                      (["keepPrefix", "keepSuffix"] as const).map((key) => (
                        <td key={key} className="pr-2">
                          <input
                            type="number"
                            min={0}
                            aria-label={`${t(key)} ${row.key}`}
                            className={`${CONTROL} w-16`}
                            disabled={field.level !== "display"}
                            value={field[key] ?? 0}
                            onChange={(event) =>
                              edit(row, { [key]: count(event.target.value) })
                            }
                          />
                        </td>
                      ))
                    )}
                  </tr>
                );
              })}
            </tbody>
          </table>
        </EditorFields>
        <SaveBar
          saving={saving}
          disabled={changed.length === 0}
          reload={edition.reload}
        />
      </Section>
    </form>
  );
}

/**
 * A source read the data owner's way: what it is and how it is scoped, its
 * columns' protection, and what awaits an approver; an analyst's table's
 * scope, references and protection edited in place.
 */
export function SourceReading({
  row,
  complete,
  refresh,
}: RecordDetailSectionContext) {
  const { t, locale } = useI18n();
  const yesNo = useYesNo();
  const state = sourceOf(row.data);
  const id = String(row.key);
  const analyst = state.kind !== "WOW";
  const edition = useEdition(
    id,
    complete ? versionOf(row.data) : undefined,
    refresh,
  );
  const enrichment = state.enrichment;
  return (
    <div className="flex flex-col gap-5">
      <Facts
        rows={[
          [t("connection"), state.connection],
          [t("table"), `${state.database}.${state.table}`],
          [t("tableEngine"), state.tableEngine],
          [
            t("status"),
            <Badge variant="secondary">
              {statusWord(state.status, locale)}
            </Badge>,
          ],
          [t("approved"), yesNo(state.approved)],
          [t("missing"), yesNo(state.missing)],
          [t("tenantless"), yesNo(state.tenantless)],
          [t("tenantColumn"), state.tenantColumn],
          [t("ownerColumn"), state.ownerColumn],
          [t("spaceColumn"), state.spaceColumn],
        ]}
      />
      {enrichment ? (
        <Section title={t("enrichment")}>
          <Facts
            rows={[
              [t("aggregate"), `${enrichment.context}.${enrichment.aggregate}`],
              [t("writer"), enrichment.writer],
              [t("time"), enrichment.writtenAt],
            ]}
          />
        </Section>
      ) : null}
      <Lines title={t("pending")} lines={pendingLines(state, locale)} />
      <Lines title={t("refusals")} lines={state.refusals ?? []} />
      <Lines title={t("governedBy")} lines={state.governedBy ?? []} />
      {!complete ? null : analyst ? (
        <ScopeForm
          key={`scope-${id}-${edition.seed}`}
          id={id}
          state={state}
          edition={edition}
          refresh={refresh}
        />
      ) : (
        <p className="text-sm text-muted-foreground">{t("readOnlySource")}</p>
      )}
      {complete ? (
        <SensitivityForm
          key={`sensitivity-${id}-${edition.seed}`}
          id={id}
          rows={sensitivityRows(state)}
          edition={edition}
          refresh={refresh}
        />
      ) : null}
    </div>
  );
}

/** The status, in the words its list view shows it; a status it does not know, as it came. */
const STATUS_WORDS: Readonly<Record<string, keyof (typeof SOURCE_WORDS)["en"]>> = {
  DRAFT: "statusDraft",
  REVIEWED: "statusReviewed",
  ADOPTED: "statusAdopted",
};

function statusWord(status: string, locale: Locale): string {
  const word = STATUS_WORDS[status];
  return word === undefined ? status : SOURCE_WORDS[locale][word];
}
