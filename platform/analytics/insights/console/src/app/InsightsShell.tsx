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
import {
  Code2Icon,
  CompassIcon,
  GlobeIcon,
  LayoutDashboardIcon,
  MoonIcon,
  SparklesIcon,
  SunIcon,
} from "lucide-react";
import { NavLink, Outlet } from "react-router";
import { useI18n } from "@/i18nContext.ts";
import type { EmbedRolePreset } from "@/lib/embedSnippets.ts";
import { useInsights } from "./insightsStore.ts";

const ROLE_OPTIONS: readonly EmbedRolePreset[] = ["viewer", "analyst", "admin"];

export function InsightsShell() {
  const { locale, messages, engineMessages, toggleLocale } = useI18n();
  const {
    services,
    rolePreset,
    setRolePreset,
    colorMode,
    toggleColorMode,
  } = useInsights();
  const viewRouter = useReactRouter();

  const navItems = [
    { to: "/plaza", label: messages.nav.plaza, icon: CompassIcon },
    { to: "/explore", label: messages.nav.explore, icon: SparklesIcon },
    {
      to: "/dashboards",
      label: messages.nav.dashboards,
      icon: LayoutDashboardIcon,
    },
    { to: "/embed", label: messages.nav.embed, icon: Code2Icon },
  ];

  return (
    <div className="flex min-h-svh flex-col bg-background text-foreground">
      <header className="sticky top-0 z-30 border-b border-border bg-card/95 backdrop-blur">
        <div className="mx-auto flex h-14 max-w-[1440px] items-center justify-between gap-4 px-4 sm:px-6">
          <div className="flex items-center gap-6">
            <NavLink
              to="/plaza"
              className="flex items-center gap-2.5 text-foreground no-underline"
            >
              <img
                src="/logo.svg"
                alt=""
                aria-hidden="true"
                className="h-7 w-7 rounded-md"
              />
              <div className="leading-tight">
                <div className="text-sm font-semibold tracking-tight">
                  {messages.brandTitle}
                </div>
                <div className="hidden text-[11px] text-muted-foreground sm:block">
                  {messages.brandSubtitle}
                </div>
              </div>
            </NavLink>

            <nav
              aria-label="Primary"
              className="flex items-center gap-1 overflow-x-auto"
            >
              {navItems.map(({ to, label, icon: Icon }) => (
                <NavLink
                  key={to}
                  to={to}
                  className={({ isActive }) =>
                    [
                      "inline-flex items-center gap-1.5 rounded-md px-3 py-1.5 text-sm font-medium whitespace-nowrap transition-colors",
                      isActive
                        ? "bg-accent text-accent-foreground"
                        : "text-muted-foreground hover:bg-muted hover:text-foreground",
                    ].join(" ")
                  }
                >
                  <Icon className="h-4 w-4 shrink-0" aria-hidden="true" />
                  <span>{label}</span>
                </NavLink>
              ))}
            </nav>
          </div>

          <div className="flex items-center gap-2">
            <label className="hidden items-center gap-1.5 text-xs text-muted-foreground md:inline-flex">
              <span>{messages.role.label}</span>
              <select
                aria-label={messages.role.label}
                value={rolePreset}
                onChange={(event) =>
                  setRolePreset(event.target.value as EmbedRolePreset)
                }
                className="h-8 rounded-md border border-input bg-background px-2 text-xs text-foreground focus:outline-none focus:ring-2 focus:ring-ring"
              >
                {ROLE_OPTIONS.map((option) => (
                  <option key={option} value={option}>
                    {messages.role[option]}
                  </option>
                ))}
              </select>
            </label>

            <button
              type="button"
              onClick={toggleLocale}
              aria-label={locale === "zh-CN" ? "Switch to English" : "切换为中文"}
              className="inline-flex h-8 items-center gap-1 rounded-md border border-border bg-background px-2.5 text-xs font-medium text-foreground transition-colors hover:bg-muted"
            >
              <GlobeIcon className="h-3.5 w-3.5" aria-hidden="true" />
              <span>{locale === "zh-CN" ? "EN" : "中文"}</span>
            </button>

            <button
              type="button"
              onClick={toggleColorMode}
              aria-label={messages.theme.toggleLabel}
              className="inline-flex h-8 w-8 items-center justify-center rounded-md border border-border bg-background text-foreground transition-colors hover:bg-muted"
            >
              {colorMode === "dark" ? (
                <SunIcon className="h-4 w-4" aria-hidden="true" />
              ) : (
                <MoonIcon className="h-4 w-4" aria-hidden="true" />
              )}
            </button>
          </div>
        </div>
      </header>

      <main className="mx-auto flex min-h-0 w-full max-w-[1440px] flex-1 flex-col px-4 py-5 sm:px-6">
        <ViewHost
          app={services.app}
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
      </main>
    </div>
  );
}
