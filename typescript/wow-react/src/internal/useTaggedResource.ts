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
  useLayoutEffect,
  useRef,
  useState,
} from 'react';
import {
  type Problem,
  type RequestOptions,
  WowProblemError,
} from '@ahoo-wang/wow-client';
import { failureOf, useContentStable } from './hookHelpers.js';

/** Outcome of an ETag-negotiated resource fetch (internal). */
export type TaggedFetchResult<T> =
  | { readonly notModified: false; readonly version?: string; readonly data: T }
  | { readonly notModified: true; readonly version: string };

/** State returned by {@link useTaggedResource} (internal). */
export interface TaggedResourceReturn<T> {
  readonly data: T | undefined;
  readonly version: string | undefined;
  readonly loading: boolean;
  readonly error: Error | undefined;
  readonly problem: Problem | undefined;
  readonly reload: () => Promise<void>;
}

interface ResourceState<T> {
  readonly data: T | undefined;
  readonly version: string | undefined;
  readonly loading: boolean;
  readonly error: Error | undefined;
}

const EMPTY_STATE: ResourceState<never> = {
  data: undefined,
  version: undefined,
  loading: false,
  error: undefined,
};

const PENDING_STATE: ResourceState<never> = { ...EMPTY_STATE, loading: true };

/** What is read, and for whom: one object from one change of it to the next. */
interface ResourceTarget {
  readonly active: boolean;
  readonly owner: unknown;
  readonly subKey: string | undefined;
  readonly key: string | undefined;
  readonly options: Omit<RequestOptions, 'signal'> | undefined;
}

/**
 * Shared ETag-aware fetch state machine for dataset discovery and query
 * descriptors (internal).
 *
 * - Latest-wins with `AbortController` and StrictMode safety.
 * - Zero HTTP requests when `active` is `false`.
 * - Sends held `version` as `If-None-Match` on `reload()`, preserving cached
 *   `data` on `304 Not Modified`.
 * - What was read belongs to its target: another `owner`, `subKey`, `key` or
 *   `requestOptions` may be another caller, so a change of any, or of `active`,
 *   shows none of it from that render on and sends none of its `version`. The
 *   request in flight is aborted, and an answer that still lands is not shown.
 */
export function useTaggedResource<T>(params: {
  readonly active: boolean;
  readonly owner: unknown;
  readonly subKey?: string;
  readonly key?: string;
  readonly requestOptions?: Omit<RequestOptions, 'signal'>;
  readonly fetch: (
    version: string | undefined,
    options: RequestOptions & { readonly signal: AbortSignal },
  ) => Promise<TaggedFetchResult<T>>;
}): TaggedResourceReturn<T> {
  const { active, owner, subKey, key } = params;
  const stableOptions = useContentStable(params.requestOptions);
  const [target, setTarget] = useState<ResourceTarget>(() => ({
    active,
    owner,
    subKey,
    key,
    options: stableOptions,
  }));
  if (
    target.active !== active ||
    target.owner !== owner ||
    target.subKey !== subKey ||
    target.key !== key ||
    target.options !== stableOptions
  ) {
    setTarget({ active, owner, subKey, key, options: stableOptions });
  }
  // Each state names the target it was read for, so no order of updates shows
  // one target's under another.
  const [landed, setLanded] = useState<{
    readonly target: ResourceTarget;
    readonly state: ResourceState<T>;
  } | null>(null);
  const untouched = target.active ? PENDING_STATE : EMPTY_STATE;
  const state = landed?.target === target ? landed.state : untouched;

  const latest = useRef({ target, fetch: params.fetch });
  const request = useRef<{ id: number; controller?: AbortController }>({
    id: 0,
  });
  const versionRef = useRef<string | undefined>(undefined);
  const mounted = useRef(false);

  useLayoutEffect(() => {
    latest.current = { target, fetch: params.fetch };
  });

  const cancel = useCallback(() => {
    const { controller } = request.current;
    request.current = { id: request.current.id + 1 };
    controller?.abort();
  }, []);

  const reload = useCallback(async () => {
    const { target, fetch } = latest.current;
    if (!mounted.current || !target.active) return;
    request.current.controller?.abort();
    const controller = new AbortController();
    const id = request.current.id + 1;
    request.current = { id, controller };
    const land = (next: (held: ResourceState<T>) => ResourceState<T>) =>
      setLanded(held => ({
        target,
        state: next(held?.target === target ? held.state : PENDING_STATE),
      }));
    // A target nothing landed for yet is shown as loading already.
    setLanded(held =>
      held?.target === target && !held.state.loading
        ? { target, state: { ...held.state, loading: true, error: undefined } }
        : held,
    );
    try {
      const result = await fetch(versionRef.current, {
        ...target.options,
        signal: controller.signal,
      });
      if (
        !mounted.current ||
        request.current.id !== id ||
        controller.signal.aborted
      ) {
        return;
      }
      versionRef.current = result.version;
      land(held => ({
        data: result.notModified ? held.data : result.data,
        version: result.version,
        loading: false,
        error: undefined,
      }));
    } catch (thrown) {
      if (
        !mounted.current ||
        request.current.id !== id ||
        controller.signal.aborted
      ) {
        return;
      }
      const error = await failureOf(thrown);
      if (!mounted.current || request.current.id !== id) return;
      land(held => ({ ...held, loading: false, error }));
    } finally {
      if (request.current.controller === controller) {
        request.current = { id: request.current.id };
      }
    }
  }, []);

  useEffect(() => {
    mounted.current = true;
    return () => {
      mounted.current = false;
      cancel();
    };
  }, [cancel]);

  useEffect(() => {
    cancel();
    versionRef.current = undefined;
    if (target.active) void reload();
  }, [target, cancel, reload]);

  return {
    data: state.data,
    version: state.version,
    loading: state.loading,
    error: state.error,
    problem:
      state.error instanceof WowProblemError ? state.error.problem : undefined,
    reload,
  };
}
