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
  createContext,
  createElement,
  useContext,
  useEffect,
  useRef,
  type ReactElement,
  type ReactNode,
} from 'react';
import {
  SurfaceScope,
  useSurfaceHost,
  ViewSurfaceHostContext,
  type ViewSurfaceHost,
} from '@ahoo-wang/wow-view-engine/react/surface-host';
import type { FormToolHandle, ViewToolRegistry } from '../view/types.js';

/**
 * Context cascading an active {@link ViewToolRegistry} from a host shell to nested surfaces and forms.
 * @experimental
 */
export const ToolRegistryContext =
  /* @__PURE__ */ createContext<ViewToolRegistry | null>(null);

/** Whether a {@link ToolSurfaceScope} above is inactive: nothing below it registers, anywhere. */
const InactiveScopeContext = /* @__PURE__ */ createContext(false);

function asViewToolRegistry(
  host: ViewSurfaceHost | null,
): ViewToolRegistry | null {
  if (
    host !== null &&
    typeof (host as Partial<ViewToolRegistry>).registerForm === 'function' &&
    typeof (host as Partial<ViewToolRegistry>).resolveSurface === 'function'
  ) {
    return host as ViewToolRegistry;
  }
  return null;
}

/**
 * Props for {@link ToolRegistryProvider}.
 * @experimental
 */
export interface ToolRegistryProviderProps {
  /** Active tool registry provided to nested view surfaces and forms, or `null` to disable. */
  readonly registry: ViewToolRegistry | null;
  /** Subtree receiving {@link ViewSurfaceHostContext} so mounted view surfaces and tool hooks share one registry. */
  readonly children?: ReactNode;
}

/**
 * Provides a {@link ViewToolRegistry} through `@ahoo-wang/wow-view-engine`'s
 * `ViewSurfaceHostContext` so mounted workbenches, embeds, dashboards, action
 * dialogs, and `@ahoo-wang/wow-ai-tools` hooks share one registry with zero
 * boilerplate.
 * @experimental
 */
export function ToolRegistryProvider(
  props: ToolRegistryProviderProps,
): ReactElement {
  return createElement(
    ViewSurfaceHostContext.Provider,
    { value: props.registry },
    props.children,
  );
}

/**
 * Returns an explicit `own` registry if provided, otherwise the nearest
 * {@link ToolRegistryContext} or `ViewSurfaceHostContext` registry; `null`
 * inside an inactive {@link ToolSurfaceScope}, an explicit one included.
 * @experimental
 */
export function useToolRegistry(
  own?: ViewToolRegistry | null,
): ViewToolRegistry | null {
  const inheritedTool = useContext(ToolRegistryContext);
  const inheritedHost = asViewToolRegistry(useSurfaceHost());
  return useContext(InactiveScopeContext)
    ? null
    : (own ?? inheritedTool ?? inheritedHost);
}

/**
 * Returns the nearest active {@link ViewToolRegistry} while `active` is true, or `null` when inactive or inside an inactive {@link ToolSurfaceScope}.
 * @experimental
 */
export function useScopedToolRegistry(
  active: boolean,
): ViewToolRegistry | null {
  const inherited = useToolRegistry();
  return active ? inherited : null;
}

/**
 * Props for {@link ToolSurfaceScope}.
 * @experimental
 */
export interface ToolSurfaceScopeProps {
  /** Whether surfaces and forms inside this subtree remain registered in the active {@link ViewToolRegistry}. */
  readonly active: boolean;
  /** Subtree whose tool registrations follow `active`. */
  readonly children?: ReactNode;
}

/**
 * Scopes both {@link ToolRegistryContext} and `wow-view-engine`'s
 * `SurfaceScope` so inactive KeepAlive or multi-tab subtrees unregister
 * surfaces and forms without unmounting state, also those given a registry of
 * their own.
 * @experimental
 */
export function ToolSurfaceScope(props: ToolSurfaceScopeProps): ReactElement {
  const scoped = useScopedToolRegistry(props.active);
  const outerInactive = useContext(InactiveScopeContext);
  return createElement(
    ToolRegistryContext.Provider,
    { value: scoped },
    createElement(
      InactiveScopeContext.Provider,
      { value: outerInactive || !props.active },
      createElement(SurfaceScope, { active: props.active }, props.children),
    ),
  );
}

/**
 * Registers a mounted command or action form handle into the active {@link ViewToolRegistry}.
 * @experimental
 */
export function useRegisterForm(
  handle: FormToolHandle | null,
  registry?: ViewToolRegistry | null,
): void {
  const activeRegistry = useToolRegistry(registry);
  const formId = handle?.formId ?? null;
  const latestRef = useRef<FormToolHandle | null>(handle);

  useEffect(() => {
    latestRef.current = handle;
  }, [handle]);

  useEffect(() => {
    if (!activeRegistry || formId === null) return;
    const current = latestRef.current;
    if (!current || current.formId !== formId) return;
    return activeRegistry.registerForm(current);
  }, [activeRegistry, formId]);

  useEffect(() => {
    if (!activeRegistry || !handle) return;
    activeRegistry.updateForm(handle);
  }, [activeRegistry, handle]);
}
