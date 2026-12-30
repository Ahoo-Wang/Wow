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

import {
  useCallback,
  useEffect,
  useId,
  useRef,
  useState,
  type ReactNode,
} from "react";
import { useCaller } from "@/app/services.tsx";
import { isUnknownOutcome, problemText } from "@ahoo-wang/wow-console-kit";
import { Button } from "@ahoo-wang/wow-console-kit/ui";
import { useI18n } from "@/i18n.tsx";
import { callerKey, isEditor } from "@/services/caller.ts";
import {
  newRequestId,
  settlesCommand,
  type CommandResult,
} from "@ahoo-wang/wow-client";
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
   *
   * `requestId` is what the command is to be sent under. `intentKey` says
   * what is asked for, its target and payload: the same one saved again
   * after an unknown outcome goes under the same request id, another one,
   * or any save once the outcome is known, under a new one.
   */
  save(command: SaveCommand, intentKey?: string): void;
  busy: boolean;
  /** What the service or the call answered the last save, when it did not succeed. */
  error: string | null;
  /** The last save was refused because the record moved on since the form opened. */
  conflict: boolean;
  /**
   * Whether the last save was carried out is unknown: it may have been.
   * Neither saved nor refused, until the same intent sent again settles it.
   */
  unknown: boolean;
  /**
   * The last save was a retry after an unknown outcome, and the earlier
   * request had been taken: this press carried out nothing, and what the
   * record holds now may come from later edits. The next save is a new request.
   */
  duplicate: boolean;
  saved: boolean;
}

/** Whether a command's answer is that of an earlier request under its request id. */
export function isDuplicate(result: unknown): boolean {
  return (result as Partial<CommandResult> | null)?.duplicate === true;
}

/** Nothing sent, or nothing to say of it. */
const IDLE: Omit<Saving, "save"> = {
  busy: false,
  error: null,
  conflict: false,
  unknown: false,
  duplicate: false,
  saved: false,
};

/** A save's command: made from `expectedVersion`, sent under `requestId`. */
export type SaveCommand = (
  expectedVersion: number | undefined,
  requestId: string,
) => Promise<unknown>;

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
 *
 * A save whose outcome is unknown (`isUnknownOutcome`) may have been carried
 * out: it is neither saved nor refused, and its request id is kept, so that
 * the same intent sent again is the same request, carried out at most once.
 * It stays unknown until an answer settles it (`settlesCommand`): a refusal
 * of the second attempt alone, such as of a token that ran out, says nothing
 * of the first. A retry answered as the duplicate of the earlier request is
 * no save of its own (`Saving.duplicate`).
 *
 * All of it is one caller's: another one starts with nothing sent, and an
 * answer to the earlier caller is let go.
 */
export function useSaving(refresh: () => void, edition?: Edition): Saving {
  const caller = useCaller();
  const editor = isEditor(caller);
  const who = caller ? callerKey(caller) : null;
  const [last, setLast] = useState({ ...IDLE, who });
  if (last.who !== who) setLast({ ...IDLE, who });
  /** The save whose outcome is unknown, if the last one's is. */
  const open = useRef<{ requestId: string; intentKey?: string } | null>(null);
  /** Moved on with the caller: a save sent in an earlier turn is not theirs. */
  const turn = useRef(0);
  useEffect(() => {
    turn.current += 1;
    open.current = null;
  }, [who]);
  const base = edition?.base;
  const advance = edition?.advance;
  const form = edition !== undefined;
  const save = useCallback(
    (command: SaveCommand, intentKey?: string) => {
      if (!editor) return;
      const retried =
        open.current?.intentKey === intentKey ? open.current : null;
      const requestId = retried?.requestId ?? newRequestId();
      const sentIn = turn.current;
      setLast({ ...IDLE, who, busy: true });
      command(base, requestId).then(
        (result) => {
          if (turn.current !== sentIn) return;
          open.current = null;
          const duplicate = retried !== null && isDuplicate(result);
          const after = (result as Partial<CommandResult> | null)?.version;
          if (!duplicate && typeof after === "number") advance?.(after);
          setLast({ ...IDLE, who, duplicate, saved: !duplicate });
          refresh();
        },
        (cause: unknown) => {
          if (turn.current !== sentIn) return;
          const lost =
            !settlesCommand(cause) &&
            (retried !== null || isUnknownOutcome(cause));
          open.current = lost ? { requestId, intentKey } : null;
          const moved = !lost && isVersionConflict(cause);
          const error = problemText(cause);
          setLast({ ...IDLE, who, unknown: lost, conflict: moved, error });
          // A form keeps what was typed and offers to reload; a command
          // without one is decided anew over the record as it is now.
          if (moved && !form) refresh();
        },
      );
    },
    [editor, who, refresh, form, base, advance],
  );
  // Said once the record is read again: what is done next is decided over it.
  return { ...last, save, saved: last.saved && edition?.behind !== true };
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
 * service's refusal, that its outcome is unknown, that the earlier request had
 * been taken, or `done` — what was saved and where to find it — in place of
 * 「已保存」, so a save is said once. Every edit and draft takes an editor
 * (`AnalyticsCatalogAuthorizer`): for anybody else the button is held off and
 * says the role.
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
      ) : saving.unknown ? (
        <p role="alert" className="text-sm text-destructive">
          {t("outcomeUnknown", { answer: saving.error ?? "" })}
        </p>
      ) : saving.error ? (
        <p role="alert" className="text-sm text-destructive">
          {saving.error}
        </p>
      ) : saving.duplicate ? (
        <p role="alert" className="text-sm text-destructive">
          {t("earlierRequestTaken")}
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
