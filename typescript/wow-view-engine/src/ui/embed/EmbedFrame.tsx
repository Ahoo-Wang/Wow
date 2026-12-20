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
  useCallback,
  useEffect,
  useSyncExternalStore,
  type ReactNode,
} from 'react';
import type { ViewKind } from '../../model/index.js';
import type { AnyViewRuntime, ViewEngine } from '../../runtime/index.js';
import { isScopeRefusedQuery } from '../../runtime/failure/queryFailure.js';
import type { OpenViewState } from '../../react/index.js';
import { kindMismatch } from '../../react/issues.js';
import { retryableOpen } from '../../react/useOpenView.js';
import { Alert, AlertDescription, AlertTitle } from '../components/alert.js';
import { Skeleton } from '../components/skeleton.js';
import { kindWord, SurfaceKind } from '../kit/kinds.js';
import { useViewMessages } from '../kit/MessagesProvider.js';
import { RenderBoundary } from '../kit/RenderBoundary.js';
import { FailureSink } from '../kit/failureSink.js';
import { ViewSurface } from '../kit/ViewSurface.js';
import { Unopenable } from '../workbench/Unopenable.js';
import { resolveEmbedColorMode, type EmbedBaseProps } from './options.js';

/**
 * What both embeds are drawn inside: the surface — its mode, wording,
 * language and zone, and how tall it is (`data-embed-size`) — the opening
 * and what can go wrong with it, and one render boundary around the rest.
 *
 * Opening can go wrong three ways, each said here and nowhere else: the view
 * cannot be opened; it opened but is of a kind this entry does not draw (a
 * dashboard named to `EmbeddedView`, a record view to `EmbeddedDashboard` —
 * the two are split by resource, as the workbenches are); or the page's own
 * narrowing was refused, which is never shown in silence (D17-5).
 *
 * An entry that draws one kind says what it opens by that kind's word, here
 * and below (`SurfaceKind`): an embedded board that cannot be opened is a
 * dashboard that cannot be opened (Q34). One that draws several says view.
 */
export function EmbedFrame({
  engine,
  opened,
  kinds,
  props,
  children,
}: {
  engine: ViewEngine;
  opened: OpenViewState;
  /** The kinds this entry draws. */
  kinds: readonly ViewKind[];
  props: EmbedBaseProps;
  children(runtime: AnyViewRuntime): ReactNode;
}) {
  const {
    size = 'content',
    autoRefresh = true,
    colorMode,
    preset,
    density,
    tokens,
    messages: wording,
    locale,
    className,
    ref,
    onRenderFailure,
  } = props;
  const messages = useViewMessages(wording, locale);
  const runtime = opened.runtime;
  const wrongKind = kindMismatch(runtime, kinds);
  const unopenable = opened.error ?? wrongKind;
  const kind = kinds.length === 1 ? kinds[0] : undefined;
  const isHeld = useHeldForScope(runtime);
  // The host's word on the view's own timer, followed as it changes. Set
  // once the view is open; a timer is seconds long, so nothing fires first.
  useEffect(() => {
    runtime?.setAutoRefresh(autoRefresh);
  }, [runtime, autoRefresh]);

  return (
    <ViewSurface
      ref={ref}
      colorMode={resolveEmbedColorMode(colorMode)}
      preset={preset}
      density={density}
      tokens={tokens}
      messages={wording}
      locale={locale}
      timeZone={engine.environment.timeZone}
      clock={engine.environment}
      labels={runtime?.labels}
      className={className}
      data-embed-size={size}
      data-kind={runtime?.kind ?? kind}
    >
      {/* What the frame opens is named by its one kind, if it draws one:
          below, through `SurfaceKind`; its own lines, which the provider
          does not reach, by `kind` directly. */}
      <SurfaceKind.Provider value={kind}>
        {/* The same face the workbenches give a view they cannot open —
            an icon, the line, the reason and the way on — rather than a
            red strip: on a host's landing page, a reader without access
            otherwise met what read as a crash (second review R2-80). */}
        {unopenable && (
          <Unopenable
            issue={unopenable}
            // A store that could not be reached or answer may well the next
            // time; a page has no other way back short of a reload.
            onRetry={retryableOpen(opened.error) ? opened.retry : undefined}
          />
        )}
        {/*
          A refused narrowing is never shown in silence: the page asked for
          one customer's shipments. What was refused is the page's own
          condition, and the page is who can change it. On the first open
          nothing was asked, and this stands in the place of the result; later,
          it stands over the result of the narrowing before it (D17-5 as
          amended).
        */}
        {opened.scopeFilterIssues.length > 0 && (
          <Alert variant="destructive">
            <AlertTitle>
              {messages.label(kindWord('label.scope.refused', kind))}
            </AlertTitle>
            <AlertDescription>
              {messages.issues(opened.scopeFilterIssues)}
            </AlertDescription>
          </Alert>
        )}
        {/* Said as well as drawn (U-13), as the workbench's opening is: the
            embed's first moment is otherwise silent to a reader. */}
        {opened.status === 'loading' && (
          <div data-slot="embed-opening" aria-busy="true">
            <span role="status" className="fve:sr-only">
              {messages.label(kindWord('label.workbench.opening', kind))}
            </span>
            <Skeleton aria-hidden="true" className="fve:h-24 fve:w-full" />
          </div>
        )}
        {runtime && !wrongKind && !isHeld && (
          <FailureSink environment={engine.environment} runtime={runtime}>
            <RenderBoundary
              name="result"
              resetKeys={[runtime.id]}
              onFailure={onRenderFailure}
            >
              {children(runtime)}
            </RenderBoundary>
          </FailureSink>
        )}
      </SurfaceKind.Provider>
    </ViewSurface>
  );
}

/** Whether `runtime` asks nothing, the scope it opened on being refused. */
function useHeldForScope(runtime: AnyViewRuntime | null): boolean {
  const read = () => {
    const state = runtime?.getSnapshot();
    return (
      state !== undefined &&
      'query' in state &&
      isScopeRefusedQuery(state.query.error)
    );
  };
  const subscribe = useCallback(
    (listener: () => void) => runtime?.subscribe(listener) ?? (() => {}),
    [runtime],
  );
  return useSyncExternalStore(subscribe, read, read);
}
