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

import { useEffect, useRef, useState, type ReactNode } from "react";
import type { RecordKey, RecordRow } from "@ahoo-wang/wow-view-engine";
import { Check, Copy } from "lucide-react";
import { Badge, Button } from "@ahoo-wang/wow-console-kit/ui";
import { useI18n } from "@/i18n.tsx";
import { PARKED_WORDS } from "@/views/parked.ts";
import {
  entryOf,
  formatDuration,
  formatTime,
  optionWord,
  type ParkedField,
} from "./parkedEntry.ts";

const STATUS_VARIANT: Record<string, "destructive" | "secondary" | "outline"> =
  {
    exhausted: "destructive",
    unrecoverable: "destructive",
    scheduled: "secondary",
    resolved: "outline",
  };

function Section({ title, children }: { title: string; children: ReactNode }) {
  return (
    <section className="flex flex-col gap-2">
      <h3 className="text-sm font-semibold">{title}</h3>
      {children}
    </section>
  );
}

function Facts({ rows }: { rows: [string, ReactNode][] }) {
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

/** What was copied: the entry's cause, and which entry it is of. */
type Copied = { entry: RecordKey; value: string };

/**
 * Copies `value`, the cause of `entry`, to the clipboard, and says so for a
 * moment: only while it shows that entry and that value, not after a step to
 * another entry, even one of the same cause.
 */
function CopyButton({ entry, value }: { entry: RecordKey; value: string }) {
  const { t } = useI18n();
  const [shown, setCopied] = useState<Copied | null>(null);
  const mounted = useRef(true);
  useEffect(() => {
    mounted.current = true;
    return () => {
      mounted.current = false;
    };
  }, []);
  useEffect(() => {
    if (!shown) return;
    const id = setTimeout(() => setCopied(null), 1500);
    return () => clearTimeout(id);
  }, [shown]);
  const copied = shown?.entry === entry && shown.value === value;
  return (
    <Button
      type="button"
      variant="ghost"
      size="icon-sm"
      aria-label={t("copyCause")}
      title={t("copyCause")}
      onClick={() => {
        void navigator.clipboard
          ?.writeText(value)
          .then(() => {
            if (mounted.current) setCopied({ entry, value });
          })
          .catch(() => {
            // Clipboard permission can be denied; ignore without an unhandled rejection.
          });
      }}
    >
      {copied ? <Check /> : <Copy />}
    </Button>
  );
}

/**
 * Why the entry is parked, the 9.x dashboard's error view: the error type
 * (`state.errorType`) and the whole reason, as the owning service recorded it.
 * The service records no stack trace, so there is none to show.
 */
function Failure({
  entry,
  type,
  reason,
}: {
  entry: RecordKey;
  type: string | undefined;
  reason: string | undefined;
}) {
  const { locale, t } = useI18n();
  if (!type && !reason)
    return <p className="text-sm text-muted-foreground">{t("none")}</p>;
  return (
    <div className="flex flex-col gap-2" data-testid="parked-failure">
      <div className="flex items-center gap-2">
        <span className="text-xs text-muted-foreground">
          {PARKED_WORDS[locale].errorType}
        </span>
        <code className="min-w-0 flex-1 break-words font-mono text-sm font-semibold">
          {type || t("none")}
        </code>
        {reason ? <CopyButton entry={entry} value={reason} /> : null}
      </div>
      {reason && reason !== type ? (
        <pre className="max-h-64 overflow-auto rounded-md bg-muted p-3 font-mono text-xs whitespace-pre-wrap">
          {reason}
        </pre>
      ) : null}
    </div>
  );
}

/**
 * A parked entry read the way an operator asks of it (the 9.x dashboard's
 * reading of a failed execution): why it is parked, where — the owning
 * service, its subscription and the aggregate it parks — how far its
 * retries went and by which spec, what an operator last asked of it, and
 * how it was resolved, then its history (`history`). The actions are the
 * engine's, in the same panel.
 */
export function ParkedReading({
  row,
  history,
}: {
  row: RecordRow;
  history?: ReactNode;
}) {
  const { locale, t } = useI18n();
  const words = PARKED_WORDS[locale];
  const entry = entryOf(row);
  const option = (kind: string, value: string | null | undefined) =>
    value ? optionWord(locale, kind, value) : undefined;
  // An epoch-millisecond Long reads as its exact text (review R4-Q, Q-9).
  const time = (value: string | number | null | undefined) =>
    formatTime(
      value === null || value === undefined ? value : Number(value),
      locale,
    );
  const label = (key: ParkedField) => words[key];
  // Said for a reader, the stored text on hover.
  const duration = (value: string | null | undefined) =>
    value ? (
      <span title={value}>{formatDuration(value, locale)}</span>
    ) : undefined;
  const spec = entry.retrySpec;
  const aggregate = entry.aggregate;

  return (
    <div className="flex flex-col gap-5" data-testid="parked-reading">
      <div className="flex flex-wrap items-center gap-2">
        {entry.status ? (
          <Badge variant={STATUS_VARIANT[entry.status] ?? "secondary"}>
            {option("status", entry.status)}
          </Badge>
        ) : null}
        {entry.recoverable ? (
          // Named, since its words alone (「未知」, "Unrecoverable") read as a
          // second status beside the first.
          <Badge variant="outline">
            {t("labelled", {
              label: words.recoverable,
              value: option("recoverable", entry.recoverable) ?? "",
            })}
          </Badge>
        ) : null}
      </div>
      <Section title={t("cause")}>
        <Failure entry={row.key} type={entry.errorType} reason={entry.reason} />
      </Section>
      <Section title={t("owner")}>
        <Facts
          rows={[
            [label("service"), entry.service],
            [label("context"), entry.context],
            [label("subscription"), entry.subscription],
            [
              label("aggregateName"),
              aggregate ? `${aggregate.context}.${aggregate.name}` : undefined,
            ],
            [label("aggregateId"), aggregate?.id],
            [label("aggregateTenant"), aggregate?.tenantId],
            [label("parkingId"), entry.parkingId],
            [label("fromVersion"), entry.fromVersion],
            [t("position"), entry.fromPosition],
          ]}
        />
      </Section>
      <Section title={t("attempts")}>
        <Facts
          rows={[
            [
              label("retries"),
              entry.retries === undefined
                ? undefined
                : t("retriesOf", {
                    retries: entry.retries,
                    max: spec?.maxRetries ?? t("none"),
                  }),
            ],
            [label("lastRetryAt"), time(entry.lastRetryAt)],
            [label("nextRetryAt"), time(entry.nextRetryAt)],
          ]}
        />
      </Section>
      <Section title={t("retrySpec")}>
        <Facts
          rows={[
            [label("maxRetries"), spec?.maxRetries],
            [label("initialBackoff"), duration(spec?.initialBackoff)],
            [label("claimTtl"), duration(spec?.claimTtl)],
            ...(spec?.applied ? [[t("applied"), "✓"] as [string, string]] : []),
          ]}
        />
      </Section>
      {entry.requested ? (
        <Section title={t("request")}>
          <Facts
            rows={[[label("requested"), option("requested", entry.requested)]]}
          />
          <p className="text-sm text-muted-foreground">{t("pendingRequest")}</p>
        </Section>
      ) : null}
      {entry.refusedAction ? (
        <Section title={t("refusal")}>
          <Facts
            rows={[
              [
                label("refusedAction"),
                option("refusedAction", entry.refusedAction),
              ],
              [label("refusalCode"), entry.refusalCode ?? undefined],
              [label("refusalReason"), entry.refusalReason ?? undefined],
            ]}
          />
          <p
            className="text-sm text-muted-foreground"
            data-testid="parked-refusal"
          >
            {t("refusalHint")}
          </p>
        </Section>
      ) : null}
      {entry.outcome ? (
        <Section title={t("resolution")}>
          <Facts
            rows={[
              [label("outcome"), option("outcome", entry.outcome)],
              [label("resolvedAt"), time(entry.resolvedAt)],
            ]}
          />
        </Section>
      ) : null}
      <Section title={t("times")}>
        <Facts
          rows={[
            [label("failedAt"), time(entry.failedAt)],
            [label("recordedAt"), time(entry.recordedAt)],
          ]}
        />
      </Section>
      {history}
    </div>
  );
}
