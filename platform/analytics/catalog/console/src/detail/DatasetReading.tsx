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

import { useId, useState, type FormEvent, type ReactNode } from "react";
import type { RecordDetailSectionContext } from "@ahoo-wang/wow-view-engine/react";
import { Badge, Button, Input } from "@ahoo-wang/wow-console-kit/ui";
import type { DatasetArtifact, DatasetState } from "@/generated/index.ts";
import { type Locale, useI18n } from "@/i18n.tsx";
import { isEditor } from "@/services/caller.ts";
import { DATASET_WORDS } from "@/views/datasets.ts";
import { useCaller, useServices } from "@/app/services.tsx";
import {
  CONTROL,
  DefinitionProblem,
  Facts,
  Lines,
  SaveBar,
  Section,
  useEdition,
  type Edition,
  useSaving,
  versionOf,
  useYesNo,
  type Saving,
} from "./parts.tsx";
import {
  approvalText,
  datasetOf,
  definitionText,
  parseDefinition,
  pinsOf,
  versionsInOrder,
} from "./datasetRecord.ts";

/** A dataset's definition and title, as an analyst revises them. */
function DefinitionForm({
  id,
  state,
  edition,
  refresh,
}: {
  id: string;
  state: DatasetState;
  /** The version the record's forms edit from. */
  edition: Edition;
  refresh: () => void;
}) {
  const { t } = useI18n();
  const { commands } = useServices();
  // Read, and copied from, by every caller; revised by an editor.
  const readOnly = !isEditor(useCaller());
  const saving = useSaving(refresh, edition);
  const [title, setTitle] = useState(
    (state.requested ? state.requestTitle : state.title) ?? "",
  );
  const [text, setText] = useState(
    definitionText(state.requested ?? state.definition),
  );
  const parsed = parseDefinition(text);

  const submit = (event: FormEvent) => {
    event.preventDefault();
    if (!("definition" in parsed)) return;
    const { definition } = parsed;
    const titled = title.trim() === "" ? undefined : title.trim();
    saving.save(
      (expectedVersion, requestId) =>
        commands.reviseDataset(
          id,
          definition,
          titled,
          expectedVersion,
          requestId,
        ),
      JSON.stringify([id, definition, titled]),
    );
  };

  return (
    <form onSubmit={submit} aria-label={t("definition")}>
      <Section title={t("definition")} hint={t("definitionHint")}>
        <label className="grid grid-cols-[minmax(8rem,auto)_1fr] items-center gap-2 text-sm">
          <span className="text-muted-foreground">{t("title")}</span>
          <Input
            value={title}
            readOnly={readOnly}
            onChange={(event) => setTitle(event.target.value)}
          />
        </label>
        <textarea
          aria-label={t("definition")}
          spellCheck={false}
          readOnly={readOnly}
          className={`${CONTROL} h-72 py-1 font-mono text-xs`}
          value={text}
          onChange={(event) => setText(event.target.value)}
        />
        {"error" in parsed ? <DefinitionProblem error={parsed.error} /> : null}
        <SaveBar
          saving={saving}
          disabled={"error" in parsed}
          reload={edition.reload}
        />
      </Section>
    </form>
  );
}

/**
 * The way back to `version`, asked first. The catalog compiles its definition
 * against the sources as they are now: it is the current version again when it
 * compiles as it was published, its view created again if it is gone; otherwise
 * its definition is published as the next version, or awaits an approver. What
 * came of it is said above the versions (`RolledBack`), which outlives the
 * list reordered by it.
 */
function RollBack({
  version,
  seen,
  busy,
  onRollBack,
}: {
  version: number;
  /** The dataset's version as it reads now. */
  seen: number;
  busy: boolean;
  /** Sent as decided over `seen` as it was when the question was asked. */
  onRollBack: (version: number, seen: number) => void;
}) {
  const { t } = useI18n();
  const [asked, setAsked] = useState<number | null>(null);
  if (asked === null)
    return (
      <Button
        type="button"
        size="sm"
        variant="outline"
        className="self-start"
        disabled={busy}
        onClick={() => setAsked(seen)}
      >
        {t("rollBackTo", { version })}
      </Button>
    );
  return (
    <form
      className="flex flex-col gap-2"
      aria-label={t("rollBackTo", { version })}
      onSubmit={(event) => {
        event.preventDefault();
        setAsked(null);
        onRollBack(version, asked);
      }}
    >
      <p className="text-sm">{t("rollBackAsk", { version })}</p>
      <div className="flex flex-wrap items-center gap-2">
        <Button type="submit" size="sm" disabled={busy}>
          {t("rollBack")}
        </Button>
        <Button
          type="button"
          size="sm"
          variant="ghost"
          onClick={() => setAsked(null)}
        >
          {t("cancel")}
        </Button>
      </div>
    </form>
  );
}

/**
 * What came of the last rollback, from the dataset as it reads now: under way,
 * refused, of an outcome unknown, taken by an earlier request, the version
 * current again, its definition published as the version now current, or
 * awaiting an approver. `from` is the version current when it was first sent.
 */
function RolledBack({
  saving,
  version,
  from,
  state,
}: {
  saving: Saving;
  version: number;
  from: number | undefined;
  state: DatasetState;
}) {
  const { t } = useI18n();
  if (saving.unknown)
    return (
      <p role="alert" className="text-sm text-destructive">
        {t("outcomeUnknown", { answer: saving.error ?? "" })}
      </p>
    );
  if (saving.error)
    return (
      <p role="alert" className="text-sm text-destructive">
        {saving.conflict ? t("decidedOverOlder") : saving.error}
      </p>
    );
  // The dataset may have moved on since: nothing is concluded from where it is.
  if (saving.duplicate)
    return (
      <p role="alert" className="text-sm text-destructive">
        {t("earlierRequestTaken")}
      </p>
    );
  const said = saving.busy
    ? t("sending")
    : state.current === version
      ? t("rolledBack", { version })
      : state.current !== from
        ? t("rollbackPublished", { version, current: state.current ?? 0 })
        : state.requested
          ? t("rollbackRequested", { version })
          : t("sending");
  return (
    <p role="status" className="text-sm text-muted-foreground">
      {said}
    </p>
  );
}

/** A published version: its view, what it reads, its fields and its DDL. */
function Version({
  artifact,
  current,
  rollBack,
}: {
  artifact: DatasetArtifact;
  current: boolean;
  /** The way back to this version, where the dataset can be switched to it. */
  rollBack?: ReactNode;
}) {
  const { t } = useI18n();
  return (
    <div className="flex flex-col gap-2 rounded-lg border p-2 text-sm">
      <details open={current}>
        <summary className="cursor-pointer">
          {t("version", { version: artifact.version })}{" "}
          <span className="font-mono text-xs text-muted-foreground">
            {artifact.database}.{artifact.view}
          </span>
          {current ? (
            <Badge variant="secondary" className="ml-2">
              {t("currentBadge")}
            </Badge>
          ) : null}
        </summary>
        <div className="mt-2 flex flex-col gap-2">
          <Facts
            rows={[
              [t("sources"), artifact.sources.join(", ")],
              [t("eventTime"), artifact.eventTime],
            ]}
          />
          <table className="w-full text-xs" aria-label={t("fields")}>
            <tbody>
              {artifact.fields.map((field) => (
                <tr key={field.name}>
                  <td className="pr-2 font-mono">{field.name}</td>
                  <td className="pr-2 text-muted-foreground">
                    {field.reference
                      ? `→ ${field.reference.context}.${field.reference.aggregate}`
                      : null}
                  </td>
                  <td>{field.sensitivity?.level ?? null}</td>
                </tr>
              ))}
            </tbody>
          </table>
          <pre
            className="overflow-auto rounded bg-muted p-2 text-xs"
            aria-label={t("ddl")}
          >
            {artifact.ddl}
          </pre>
        </div>
      </details>
      {/* Outside the details: offered without opening an older version. */}
      {rollBack}
    </div>
  );
}

/**
 * A dataset read the data owner's way: what it is, its current version and the
 * versions pinned, why it needs revision or an approver, its definition
 * revised in place, and the versions published, the current one first, each
 * other one offering the way back to it. Which version a query reads is the
 * catalog's to decide (`DatasetState.serving`): the page says what the state
 * holds, under its names.
 */
export function DatasetReading({
  row,
  complete,
  refresh,
}: RecordDetailSectionContext) {
  const { t, locale } = useI18n();
  const yesNo = useYesNo();
  const caller = useCaller();
  const state = datasetOf(row.data);
  const id = String(row.key);
  // The page's row holds a version too, which may be older than the record's.
  const seen = complete ? versionOf(row.data) : undefined;
  const edition = useEdition(id, seen, refresh);
  const versions = versionsInOrder(state);
  const pins = pinsOf(state);
  const { commands } = useServices();
  const rolling = useSaving(refresh);
  // The rollback last asked for, of this dataset.
  const [rolled, setRolled] = useState<{
    id: string;
    version: number;
    from: number | undefined;
  } | null>(null);
  const rollBack = (version: number, over: number) => {
    // Sent again after an unknown outcome, it is told from where it began.
    const again =
      rolling.unknown && rolled?.id === id && rolled.version === version;
    if (!again) setRolled({ id, version, from: state.current });
    // Not over which version: it is the same rollback asked for over a record
    // read again, and must not be carried out twice.
    rolling.save(
      (_expectedVersion, requestId) =>
        commands.rollback(id, version, over, requestId),
      JSON.stringify([id, version]),
    );
  };
  // Only an editor rolls back, which is said once above the versions; a
  // dataset never published or retired has nothing to go back to here.
  const editor = isEditor(caller);
  const rollsBack =
    state.status === "PUBLISHED" || state.status === "NEEDS_REVISION";
  const editorsOnlyId = useId();
  return (
    <div className="flex flex-col gap-5">
      <Facts
        rows={[
          [t("name"), `${state.context}.${state.name}`],
          [t("title"), state.title],
          ...(state.requested
            ? [[t("requestTitle"), state.requestTitle] as [string, ReactNode]]
            : []),
          [
            t("status"),
            <Badge variant="secondary">
              {statusWord(state.status, locale)}
            </Badge>,
          ],
          [
            t("current"),
            state.current > 0 ? t("version", { version: state.current }) : null,
          ],
          ...(pins.length
            ? [
                [
                  t("pinned"),
                  pins
                    .map(({ kind, name, version }) =>
                      t(kind === "app" ? "pinnedApp" : "pinnedChannel", {
                        name,
                        version,
                      }),
                    )
                    .join(", "),
                ] as [string, ReactNode],
              ]
            : []),
          // A dataset that needs revision may have stopped serving.
          ...(state.status === "NEEDS_REVISION"
            ? [
                [t("stillServing"), yesNo(state.stillServing)] as [
                  string,
                  ReactNode,
                ],
              ]
            : []),
          [t("sources"), (state.sources ?? []).join(", ")],
        ]}
      />
      <Lines title={t("problems")} lines={state.problems ?? []} />
      {state.requested ? (
        <Lines
          title={t("requestReasons")}
          lines={
            state.requestReasons?.length
              ? state.requestReasons.map((reason) =>
                  approvalText(reason, locale),
                )
              : [t("requested")]
          }
        />
      ) : null}
      {complete ? (
        <DefinitionForm
          key={`definition-${id}-${edition.seed}`}
          id={id}
          state={state}
          edition={edition}
          refresh={refresh}
        />
      ) : null}
      {versions.length ? (
        <Section title={t("versions")}>
          {rolled?.id === id ? (
            <RolledBack
              saving={rolling}
              version={rolled.version}
              from={rolled.from}
              state={state}
            />
          ) : null}
          {rollsBack && !editor && versions.length > 1 ? (
            <p id={editorsOnlyId} className="text-xs text-muted-foreground">
              {t("rollBackEditorsOnly")}
            </p>
          ) : null}
          {versions.map(({ artifact }) => {
            const current = artifact.version === state.current;
            return (
              <Version
                key={artifact.version}
                artifact={artifact}
                current={current}
                rollBack={
                  !rollsBack || current || seen === undefined ? undefined : !editor ? (
                    <Button
                      type="button"
                      size="sm"
                      variant="outline"
                      className="self-start"
                      disabled
                      aria-describedby={editorsOnlyId}
                    >
                      {t("rollBackTo", { version: artifact.version })}
                    </Button>
                  ) : (
                    <RollBack
                      key={`${id}-${artifact.version}-${state.current}`}
                      version={artifact.version}
                      seen={seen}
                      busy={rolling.busy || edition.behind}
                      onRollBack={rollBack}
                    />
                  )
                }
              />
            );
          })}
        </Section>
      ) : null}
    </div>
  );
}

/** The status, in the words its list view shows it; a status it does not know, as it came. */
const STATUS_WORDS: Readonly<
  Record<string, keyof (typeof DATASET_WORDS)["en"]>
> = {
  DRAFT: "statusDraft",
  PUBLISHED: "statusPublished",
  NEEDS_REVISION: "statusNeedsRevision",
  RETIRED: "statusRetired",
};

function statusWord(status: string, locale: Locale): string {
  const word = STATUS_WORDS[status];
  return word === undefined ? status : DATASET_WORDS[locale][word];
}
