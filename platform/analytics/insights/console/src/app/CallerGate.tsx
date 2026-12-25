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

import { useReactRouter } from "@ahoo-wang/wow-view-engine/react-router";
import { ViewHost } from "@ahoo-wang/wow-view-engine/ui/workbench";
import { Outlet } from "react-router";
import { useI18n } from "@/i18nContext.ts";
import { usePortal, useSession } from "./insightsStore.ts";
import { SignIn } from "./SignIn.tsx";

/**
 * Holds every dataset-reading route behind a caller: without one, shows the
 * sign-in form in place so no anonymous request is sent; with one, mounts
 * `ViewHost` keyed by the session id so switching callers remounts cleanly.
 */
export function CallerGate() {
  const { locale, engineMessages } = useI18n();
  const { rolePreset, colorMode } = usePortal();
  const session = useSession();
  const viewRouter = useReactRouter();

  if (!session) return <SignIn />;

  return (
    <ViewHost
      key={session.id}
      app={session.app}
      router={viewRouter}
      locale={locale}
      messages={engineMessages}
      rolePreset={rolePreset}
      tokenSource="auto"
      colorMode={colorMode}
      height="auto"
    >
      <Outlet />
    </ViewHost>
  );
}
