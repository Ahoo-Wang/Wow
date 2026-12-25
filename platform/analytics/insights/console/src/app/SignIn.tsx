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

import { COSEC_DEFAULT_TENANT } from "@ahoo-wang/wow-console-kit";
import { ConsoleCallerForm } from "@ahoo-wang/wow-console-kit/app";
import { Alert, AlertDescription } from "@ahoo-wang/wow-console-kit/ui";
import { UserRound } from "lucide-react";
import { useI18n } from "@/i18nContext.ts";
import { useCaller, usePortal, useSignedOut } from "./insightsStore.ts";

/**
 * Signs in with a CoSec access token, or names the caller headers for a local
 * development run. Says why the portal signed out when a 401 or expiry brought
 * the reader here.
 */
export function SignIn({ onDone }: { readonly onDone?: () => void }) {
  const { services } = usePortal();
  const caller = useCaller();
  const signedOut = useSignedOut();
  const { messages } = useI18n();

  return (
    <div className="flex flex-col items-center gap-4 overflow-auto py-6">
      {!caller ? (
        <Alert className="max-w-md">
          <UserRound />
          <AlertDescription>
            {signedOut ? (
              <span className="block font-medium" data-testid="signed-out">
                {messages.caller.signedOut[signedOut]}
              </span>
            ) : null}
            {messages.caller.needed}
          </AlertDescription>
        </Alert>
      ) : null}
      <ConsoleCallerForm
        callers={services.callers}
        caller={caller}
        defaultRole=""
        defaultTenant={COSEC_DEFAULT_TENANT}
        labels={messages.caller}
        onDone={onDone}
      />
    </div>
  );
}
