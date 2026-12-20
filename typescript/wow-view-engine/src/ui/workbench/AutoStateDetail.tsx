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

import { useEffect, useState } from 'react';
import type {
  DatasetActionsClient,
  DatasetActionsSource,
} from '@ahoo-wang/wow-client';
import { isMaskedField } from '../../model/index.js';
import type { RecordRow } from '../../record/index.js';
import type { RecordDetailSection } from '../../react/index.js';
import { isFieldUnsaid, WITHHELD_TARGET } from '../../runtime/actionNeeds.js';
import { sourceReason } from '../../runtime/failure/sourceReason.js';
import { Skeleton } from '../components/skeleton.js';
import { useViewMessages } from '../kit/MessagesProvider.js';
import { StatusStrip } from '../kit/StatusStrip.js';
import type { RecordDetailOptions } from './RecordParts.js';

/** Reference target descriptor used to load live state via `{actionsPath}/{field}/state`. */
export interface AutoStateTarget {
  readonly entryOrPath: DatasetActionsSource;
  readonly field: string;
  readonly label?: string;
  readonly tenantField?: string;
}

/**
 * Builds {@link RecordDetailOptions} that renders live aggregate state previews
 * for referenced entities via `DatasetActionsClient.readState`
 * (`GET {actionsPath}/{field}/state?id={id}&tenantId={tenantId?}` — strictly
 * relative subpath, never an absolute `statePath`).
 */
export function buildAutoStateDetail(
  client: DatasetActionsClient,
  targets: readonly AutoStateTarget[],
  base?: RecordDetailOptions,
): RecordDetailOptions {
  return {
    ...base,
    sections: context => {
      const existing = base?.sections?.(context) ?? [];
      const dynamic: RecordDetailSection[] = [];
      // As the view on screen runs on it, its source's live masks included.
      const { definition } = context.runtime;
      for (const target of targets) {
        // A masked value is no id: there is no state to ask for by it.
        const field = definition.fields.find(
          ({ name }) => name === target.field,
        );
        if (field && isMaskedField(field, definition.access)) continue;
        const id = readStringValue(context.row.data, target.field);
        if (!id) continue;
        // A masked tenant is none: asked in it, the state is of nobody's.
        const isUnsaid =
          target.tenantField !== undefined &&
          isFieldUnsaid(target.tenantField, definition);
        const tenantId = target.tenantField
          ? (readStringValue(context.row.data, target.tenantField) ?? undefined)
          : undefined;
        dynamic.push({
          id: `auto-state:${target.field}`,
          title: target.label ?? target.field,
          render: () =>
            isUnsaid ? (
              <WithheldTarget />
            ) : (
              <AutoStatePreview
                client={client}
                entryOrPath={target.entryOrPath}
                field={target.field}
                id={id}
                tenantId={tenantId}
              />
            ),
        });
      }
      return [...existing, ...dynamic];
    },
  };
}

function WithheldTarget() {
  const messages = useViewMessages();
  return (
    <StatusStrip
      tone="warning"
      slot="auto-state-withheld"
      title={messages.label('label.dataset.state-unavailable', {
        reason: messages.say(WITHHELD_TARGET),
      })}
    />
  );
}

function AutoStatePreview({
  client,
  entryOrPath,
  field,
  id,
  tenantId,
}: {
  client: DatasetActionsClient;
  entryOrPath: DatasetActionsSource;
  field: string;
  id: string;
  tenantId?: string;
}) {
  const messages = useViewMessages();
  const [state, setState] = useState<{
    key: string;
    loading: boolean;
    data: Record<string, unknown> | null;
    error: string | null;
  }>({ key: '', loading: true, data: null, error: null });
  const requestKey = `${typeof entryOrPath === 'string' ? entryOrPath : (entryOrPath.actionsPath ?? '')}:${field}:${id}:${tenantId ?? ''}`;

  useEffect(() => {
    const controller = new AbortController();
    let cancelled = false;
    void client
      .readState<Record<string, unknown>>(
        entryOrPath,
        field,
        tenantId === undefined ? { id } : { id, tenantId },
        { signal: controller.signal },
      )
      .then(
        snapshot => {
          if (cancelled) return;
          const payload =
            snapshot &&
            typeof snapshot === 'object' &&
            'state' in snapshot &&
            typeof snapshot.state === 'object' &&
            snapshot.state !== null
              ? snapshot.state
              : (snapshot as unknown as Record<string, unknown>);
          setState({
            key: requestKey,
            loading: false,
            data: payload,
            error: null,
          });
        },
        async (error: unknown) => {
          if (cancelled) return;
          const reason = await sourceReason(error);
          if (cancelled) return;
          setState({
            key: requestKey,
            loading: false,
            data: null,
            error: reason,
          });
        },
      );
    return () => {
      cancelled = true;
      controller.abort();
    };
  }, [client, entryOrPath, field, id, tenantId, requestKey]);

  const loading = state.key !== requestKey || state.loading;
  if (loading) {
    return (
      <div
        data-slot="auto-state-loading"
        aria-busy="true"
        className="fve:flex fve:flex-col fve:gap-2"
      >
        <span className="fve:sr-only" role="status">
          {messages.label('label.dataset.state-loading')}
        </span>
        <Skeleton className="fve:h-4 fve:w-32" />
        <Skeleton className="fve:h-4 fve:w-full" />
      </div>
    );
  }
  if (state.error !== null) {
    return (
      <StatusStrip
        tone="warning"
        slot="auto-state-error"
        title={messages.label('label.dataset.state-unavailable', {
          reason: state.error,
        })}
      />
    );
  }
  const entries = Object.entries(state.data ?? {});
  return (
    <dl
      data-slot="auto-state-preview"
      aria-label={messages.label('label.dataset.state-preview')}
      className="fve:grid fve:grid-cols-[minmax(6rem,max-content)_minmax(0,1fr)] fve:gap-x-4 fve:gap-y-1.5 fve:text-sm"
    >
      {entries.map(([key, value]) => (
        <div key={key} className="fve:contents">
          <dt className="fve:text-muted-foreground">{key}</dt>
          <dd className="fve:min-w-0 fve:break-all">
            {formatPreviewValue(value)}
          </dd>
        </div>
      ))}
    </dl>
  );
}

function readStringValue(row: RecordRow['data'], path: string): string | null {
  let value: unknown = row;
  for (const segment of path.split('.')) {
    if (value === null || value === undefined || typeof value !== 'object')
      return null;
    value = (value as Record<string, unknown>)[segment];
  }
  if (typeof value === 'string') return value.trim() === '' ? null : value;
  if (typeof value === 'number' && Number.isFinite(value)) return String(value);
  return null;
}

function formatPreviewValue(value: unknown): string {
  if (value === null || value === undefined) return '—';
  if (
    typeof value === 'string' ||
    typeof value === 'number' ||
    typeof value === 'boolean' ||
    typeof value === 'bigint'
  ) {
    return String(value);
  }
  return JSON.stringify(value);
}
