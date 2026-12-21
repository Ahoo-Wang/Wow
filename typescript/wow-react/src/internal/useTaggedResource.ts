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

import { dequal } from 'dequal';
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
  toWowProblemError,
  WowProblemError,
} from '@ahoo-wang/wow-client';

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

function useContentStable<T>(value: T): T {
  const [kept, setKept] = useState(value);
  if (kept === value || dequal(kept, value)) return kept;
  setKept(value);
  return value;
}

async function failureOf(thrown: unknown): Promise<Error> {
  const problem = await toWowProblemError(thrown);
  if (problem) return problem;
  return thrown instanceof Error
    ? thrown
    : new Error(String(thrown), { cause: thrown });
}

/**
 * Shared ETag-aware fetch state machine for dataset discovery, query
 * descriptors, and dataset reference actions (internal).
 *
 * - Latest-wins with `AbortController` and StrictMode safety.
 * - Zero HTTP requests when `active` is `false`.
 * - Sends held `version` as `If-None-Match` on `reload()`, preserving cached
 *   `data` on `304 Not Modified`, and resets cached state whenever `owner` or
 *   `subKey` changes or `clearWhenInactive` clears an absent target.
 */
export function useTaggedResource<T>(params: {
  readonly active: boolean;
  readonly owner: unknown;
  readonly subKey?: string;
  readonly clearWhenInactive?: boolean;
  readonly requestOptions?: Omit<RequestOptions, 'signal'>;
  readonly fetch: (
    version: string | undefined,
    options: RequestOptions & { readonly signal: AbortSignal },
  ) => Promise<TaggedFetchResult<T>>;
}): TaggedResourceReturn<T> {
  const { active, owner, subKey, clearWhenInactive = true } = params;
  const stableOptions = useContentStable(params.requestOptions);
  const [state, setState] = useState<ResourceState<T>>(() => ({
    data: undefined,
    version: undefined,
    loading: active,
    error: undefined,
  }));
  const [tracked, setTracked] = useState({
    active,
    owner,
    subKey,
  });

  if (
    tracked.active !== active ||
    tracked.owner !== owner ||
    tracked.subKey !== subKey
  ) {
    const targetChanged = tracked.owner !== owner || tracked.subKey !== subKey;
    setTracked({ active, owner, subKey });
    if (!active) {
      setState(previous =>
        clearWhenInactive
          ? EMPTY_STATE
          : previous.loading
            ? { ...previous, loading: false }
            : previous,
      );
    } else if (targetChanged) {
      setState({
        data: undefined,
        version: undefined,
        loading: true,
        error: undefined,
      });
    }
  }

  const latest = useRef(params);
  const request = useRef<{ id: number; controller?: AbortController }>({
    id: 0,
  });
  const versionRef = useRef<string | undefined>(undefined);
  const mounted = useRef(false);
  const lastTarget = useRef<{
    owner: unknown;
    subKey: string | undefined;
    options: Omit<RequestOptions, 'signal'> | undefined;
  }>({
    owner,
    subKey,
    options: stableOptions,
  });

  useLayoutEffect(() => {
    latest.current = params;
  });

  const cancel = useCallback(() => {
    const { controller } = request.current;
    request.current = { id: request.current.id + 1 };
    controller?.abort();
  }, []);

  const runFetch = useCallback(async (resetVersion: boolean) => {
    if (!mounted.current || !latest.current.active) return;
    request.current.controller?.abort();
    const controller = new AbortController();
    const id = request.current.id + 1;
    request.current = { id, controller };
    if (resetVersion) {
      versionRef.current = undefined;
    }
    setState(previous =>
      previous.loading && previous.error === undefined
        ? previous
        : { ...previous, loading: true, error: undefined },
    );
    try {
      const result = await latest.current.fetch(versionRef.current, {
        ...latest.current.requestOptions,
        signal: controller.signal,
      });
      if (
        !mounted.current ||
        request.current.id !== id ||
        controller.signal.aborted
      ) {
        return;
      }
      if (result.notModified) {
        versionRef.current = result.version;
        setState(previous => ({
          ...previous,
          version: result.version,
          loading: false,
          error: undefined,
        }));
      } else {
        versionRef.current = result.version;
        setState({
          data: result.data,
          version: result.version,
          loading: false,
          error: undefined,
        });
      }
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
      setState(previous => ({
        ...previous,
        loading: false,
        error,
      }));
    } finally {
      if (request.current.controller === controller) {
        request.current = { id: request.current.id };
      }
    }
  }, []);

  const reload = useCallback(() => runFetch(false), [runFetch]);

  useEffect(() => {
    mounted.current = true;
    return () => {
      mounted.current = false;
      cancel();
    };
  }, [cancel]);

  useEffect(() => {
    const targetChanged =
      lastTarget.current.owner !== owner ||
      lastTarget.current.subKey !== subKey ||
      lastTarget.current.options !== stableOptions;
    lastTarget.current = { owner, subKey, options: stableOptions };
    if (!active) {
      cancel();
      if (clearWhenInactive) {
        versionRef.current = undefined;
      }
      return;
    }
    void runFetch(targetChanged);
  }, [
    active,
    owner,
    subKey,
    clearWhenInactive,
    stableOptions,
    cancel,
    runFetch,
  ]);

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
