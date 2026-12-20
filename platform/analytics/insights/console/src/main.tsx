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

import "@ahoo-wang/wow-view-engine/styles.css";
import "@ahoo-wang/wow-view-engine/shadcn-bridge.css";
import "./index.css";

import { StrictMode } from "react";
import { createRoot } from "react-dom/client";
import { createBrowserRouter, RouterProvider } from "react-router";
import { InsightsProvider } from "@/app/InsightsContext.tsx";
import { I18nProvider } from "@/i18n.tsx";
import { insightsRoutes } from "@/router.tsx";
import { loadConsoleConfig } from "@ahoo-wang/wow-console-kit";
import { createInsightsServices } from "@/services/insights.ts";

async function bootstrap() {
  const config = await loadConsoleConfig();
  const services = createInsightsServices({ config });
  const router = createBrowserRouter(insightsRoutes);

  const rootElement = document.getElementById("root");
  if (!rootElement) {
    throw new Error("Root container #root not found.");
  }

  createRoot(rootElement).render(
    <StrictMode>
      <I18nProvider>
        <InsightsProvider services={services}>
          <RouterProvider router={router} />
        </InsightsProvider>
      </I18nProvider>
    </StrictMode>,
  );
}

void bootstrap();
