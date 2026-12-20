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
import type { FormToolHandle, ViewToolRegistry } from '../tools/types.js';

/** Context cascading an active {@link ViewToolRegistry} from `ViewHost` or a host shell to nested surfaces. */
export const ToolRegistryContext =
  /* @__PURE__ */ createContext<ViewToolRegistry | null>(null);

/** Whether a {@link ToolSurfaceScope} above is inactive: nothing below it registers, anywhere. */
const InactiveScopeContext = /* @__PURE__ */ createContext(false);

/**
 * Returns an explicit `own` registry if provided, otherwise the nearest
 * {@link ToolRegistryContext} registry; `null` inside an inactive
 * {@link ToolSurfaceScope}, an explicit one included.
 */
export function useToolRegistry(
  own?: ViewToolRegistry | null,
): ViewToolRegistry | null {
  const inherited = useContext(ToolRegistryContext);
  return useContext(InactiveScopeContext) ? null : (own ?? inherited);
}

/** Returns the nearest {@link ToolRegistryContext} registry while `active` is true, or `null` when inactive or inside an inactive {@link ToolSurfaceScope}. */
export function useScopedToolRegistry(
  active: boolean,
): ViewToolRegistry | null {
  const inherited = useToolRegistry();
  return active ? inherited : null;
}

/** Props for {@link ToolSurfaceScope}. */
export interface ToolSurfaceScopeProps {
  /** Whether surfaces and forms inside this subtree remain registered in the active {@link ViewToolRegistry}. */
  readonly active: boolean;
  /** Subtree whose tool registrations follow `active`. */
  readonly children?: ReactNode;
}

/** Scopes {@link ToolRegistryContext} so inactive KeepAlive or multi-tab subtrees unregister surfaces and forms without unmounting state, also those given a registry of their own. */
export function ToolSurfaceScope(props: ToolSurfaceScopeProps): ReactElement {
  const scoped = useScopedToolRegistry(props.active);
  const outerInactive = useContext(InactiveScopeContext);
  return createElement(
    ToolRegistryContext.Provider,
    { value: scoped },
    createElement(
      InactiveScopeContext.Provider,
      { value: outerInactive || !props.active },
      props.children,
    ),
  );
}

/** Registers a mounted command or action form handle into the active {@link ViewToolRegistry}. */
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
