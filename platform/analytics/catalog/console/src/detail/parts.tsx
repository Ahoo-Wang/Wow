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

/* eslint-disable react-refresh/only-export-components -- The parts and the hook they save with live together. */

import { useCallback, useId, useState, type ReactNode } from "react";
import { useCaller } from "@/app/services.tsx";
import { problemText } from "@ahoo-wang/wow-console-kit";
import { Button } from "@ahoo-wang/wow-console-kit/ui";
import { useI18n } from "@/i18n.tsx";
import { isEditor } from "@/services/caller.ts";
import type { CommandResult } from "@ahoo-wang/wow-client";
import { isVersionConflict } from "@/views/catalogCommands.ts";
import type { DefinitionError } from "./datasetRecord.ts";

export function Section({
  title,
  hint,
  children,
}: {
  title: string;
  hint?: string;
  children: ReactNode;
}) {
  return (
    <section className="flex flex-col gap-2" aria-label={title}>
      <h3 className="text-sm font-semibold">{title}</h3>
      {hint ? <p className="text-xs text-muted-foreground">{hint}</p> : null}
      {children}
    </section>
  );
}

export function Facts({ rows }: { rows: [string, ReactNode][] }) {
  const { t } = useI18n();
  return (
    <dl className="grid grid-cols-[minmax(8rem,auto)_1fr] gap-x-4 gap-y-1 text-sm">
      {rows.map(([label, value]) => (
        <div key={label} className="contents">
          <dt className="text-muted-foreground">{label}</dt>
          <dd className="min-w-0 break-words">
            {value === undefined || value === null || value === ""
              ? t("none")
              : value}
          </dd>
        </div>
      ))}
    </dl>
  );
}

/** A list of the service's sentences, or nothing without one. */
export function Lines({
  title,
  lines,
}: {
  title: string;
  lines: readonly string[];
}) {
  if (lines.length === 0) return null;
  return (
    <Section title={title}>
      <ul className="list-disc pl-5 text-sm">
        {lines.map((line) => (
          <li key={line}>{line}</li>
        ))}
      </ul>
    </Section>
  );
}

/** `yes` or `no`, in the console's language. */
export function useYesNo(): (value: unknown) => string {
  const { t } = useI18n();
  return (value) => (value === true ? t("yes") : t("no"));
}

export interface Saving {
  /**
   * Runs `command`, then reads the record again; its refusal is said. A
   * form that sends the version it was opened from passes that version,
   * and goes on from the one its own save left the record at.
   */
  save(command: (expectedVersion: number | undefined) => Promise<unknown>): void;
  busy: boolean;
  /** The service's refusal of the last save, in its words. */
  error: string | null;
  /** The last save was refused because the record moved on since the form opened. */
  conflict: boolean;
  saved: boolean;
}

/**
 * The version a record's forms edit from, shared by all of them: the
 * record's when they were seeded, moved on by each of their own saves (so a
 * source's scope saved, then its sensitivity, is not a conflict), and
 * seeded again on `reload` once the record is read at another version (a
 * key with `seed` in it changes). A record not yet read whole has no
 * version: its forms are seeded at the first one read, as they are for
 * another record.
 */
export interface Edition {
  /** The version the forms were seeded at: part of their keys. */
  seed: number | undefined;
  /** The version the next edit is sent as made from. */
  base: number | undefined;
  /**
   * An own save left the record at a version the detail has not read yet:
   * what it shows, and any action decided over it, is the record before.
   */
  behind: boolean;
  /** An own save left the record at `version`. */
  advance(version: number): void;
  reload(): void;
}

export function useEdition(
  id: string,
  version: number | undefined,
  refresh: () => void,
): Edition {
  const [state, setState] = useState({
    id,
    seed: version,
    base: version,
    waiting: false,
  });
  if (
    state.id !== id ||
    (state.seed === undefined && version !== undefined) ||
    (state.waiting && version !== state.seed)
  ) {
    setState({ id, seed: version, base: version, waiting: false });
  }
  const advance = useCallback(
    (after: number) =>
      setState((current) =>
        current.id === id ? { ...current, base: after } : current,
      ),
    [id],
  );
  const reload = useCallback(() => {
    setState((current) => ({ ...current, waiting: true }));
    refresh();
  }, [refresh]);
  const current = state.id === id;
  const base = current ? state.base : version;
  return {
    seed: current ? state.seed : version,
    base,
    behind: version !== undefined && base !== undefined && version < base,
    advance,
    reload,
  };
}

/**
 * A detail's edits: one at a time, the record read again after each. Each
 * is sent with the version the record's forms edit from (`edition`), so an
 * edit over another editor's is refused rather than written over it. All of
 * them take an editor: nothing is sent for anybody else, however the form
 * was submitted.
 */
export function useSaving(refresh: () => void, edition?: Edition): Saving {
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [conflict, setConflict] = useState(false);
  const [saved, setSaved] = useState(false);
  const base = edition?.base;
  const advance = edition?.advance;
  const form = edition !== undefined;
  const editor = isEditor(useCaller());
  const save = useCallback(
    (command: (expectedVersion: number | undefined) => Promise<unknown>) => {
      if (!editor) return;
      setBusy(true);
      setError(null);
      setConflict(false);
      setSaved(false);
      command(base).then(
        (result) => {
          const after = (result as Partial<CommandResult> | null)?.version;
          if (typeof after === "number") advance?.(after);
          setBusy(false);
          setSaved(true);
          refresh();
        },
        (cause: unknown) => {
          setBusy(false);
          const moved = isVersionConflict(cause);
          setConflict(moved);
          setError(problemText(cause));
          // A form keeps what was typed and offers to reload; a command
          // without one is decided anew over the record as it is now.
          if (moved && !form) refresh();
        },
      );
    },
    [editor, refresh, form, base, advance],
  );
  // Said once the record is read again: what is done next is decided over it.
  return {
    save,
    busy,
    error,
    conflict,
    saved: saved && edition?.behind !== true,
  };
}

/** The version of a record a detail read whole (its snapshot's), if it has one. */
export function versionOf(data: Record<string, unknown>): number | undefined {
  return typeof data.version === "number" ? data.version : undefined;
}

/**
 * The fields of an editor's form, held off for a caller who is none
 * (`SaveBar` says why beside the button).
 */
export function EditorFields({ children }: { children: ReactNode }) {
  return (
    <fieldset disabled={!isEditor(useCaller())} className="contents">
      {children}
    </fieldset>
  );
}

/**
 * An editor's form's save button, and what came of the last save: the
 * service's refusal, or `done` — what was saved and where to find it — in
 * place of 「已保存」, so a save is said once. Every edit and draft takes an
 * editor (`AnalyticsCatalogAuthorizer`): for anybody else the button is held
 * off and says the role.
 */
export function SaveBar({
  saving,
  disabled,
  label,
  done,
  reload,
}: {
  saving: Saving;
  disabled?: boolean;
  label?: string;
  done?: ReactNode;
  /** Reads the record again and seeds the form from it, offered when the record moved on. */
  reload?: () => void;
}) {
  const { t } = useI18n();
  const reasonId = useId();
  const editor = isEditor(useCaller());
  return (
    <div className="flex flex-wrap items-center gap-3">
      <Button
        type="submit"
        size="sm"
        disabled={!editor || disabled || saving.busy}
        aria-describedby={editor ? undefined : reasonId}
      >
        {saving.busy ? t("sending") : (label ?? t("send"))}
      </Button>
      {editor ? null : (
        <p id={reasonId} className="text-sm text-muted-foreground">
          {t("editorsOnly")}
        </p>
      )}
      {saving.conflict && reload ? (
        <>
          <p role="alert" className="text-sm text-destructive">
            {t("changedMeanwhile")}
          </p>
          <Button type="button" size="sm" variant="outline" onClick={reload}>
            {t("reload")}
          </Button>
        </>
      ) : saving.error ? (
        <p role="alert" className="text-sm text-destructive">
          {saving.error}
        </p>
      ) : saving.saved ? (
        <p role="status" className="text-sm text-muted-foreground">
          {done ?? t("saved")}
        </p>
      ) : null}
    </div>
  );
}

/** The input style of the shadcn input, for the native controls beside it. */
export const CONTROL =
  "h-8 rounded-lg border border-input bg-transparent px-2 text-sm outline-none focus-visible:border-ring focus-visible:ring-3 focus-visible:ring-ring/50 disabled:opacity-50";

/** Why the definition typed is not one, in the console's words. */
export function DefinitionProblem({ error }: { error: DefinitionError }) {
  const { t } = useI18n();
  return (
    <p role="alert" className="text-sm text-destructive">
      {error.kind === "object"
        ? t("definitionNotObject")
        : error.line !== undefined && error.column !== undefined
          ? t("definitionInvalidAt", { line: error.line, column: error.column })
          : t("definitionInvalid")}
    </p>
  );
}
