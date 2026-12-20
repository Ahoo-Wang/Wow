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

import { ConsoleCallerForm } from "@ahoo-wang/wow-console-kit/app";
import { useI18n } from "@/i18n.tsx";
import { OPERATOR_ROLE } from "@/services/caller.ts";
import { useCaller, useServices } from "./services.tsx";

/**
 * Signs in with a CoSec access token, which a deployment of the ops service
 * verifies and reads the operator from; or, for a local run, names the
 * caller the console sends as headers (`Wow-User`, `Wow-Tenant`, `Wow-Roles`), the
 * ops service's stand-in for CoSec, kept on this machine.
 */
export function CallerForm({ onDone }: { onDone?: () => void }) {
  const { callers } = useServices();
  const caller = useCaller();
  const { t } = useI18n();
  return (
    <ConsoleCallerForm
      callers={callers}
      caller={caller}
      defaultRole={OPERATOR_ROLE}
      onDone={onDone}
      labels={{
        signInTitle: t("signInTitle"),
        signedInAs: (user) => t("signedInAs", { user }),
        signOutToken: t("signOutToken"),
        signInDescription: t("signInDescription"),
        token: t("token"),
        tokenRefused: t("tokenRefused"),
        signIn: t("signIn"),
        callerTitle: t("callerTitle"),
        callerDescription: t("callerDescription"),
        user: t("user"),
        tenant: t("tenant"),
        roles: t("roles"),
        rolesHint: t("rolesHint"),
        save: t("save"),
        signOut: t("signOut"),
      }}
    />
  );
}
