import { useEffect, useState } from "react";

export type WorkspaceThemeMode = "light" | "dark" | "system";
export type ResolvedWorkspaceTheme = "light" | "dark";

const THEME_STORAGE_KEY = "farmap.theme.mode";

function readStoredThemeMode(): WorkspaceThemeMode {
  if (typeof window === "undefined") return "light";
  try {
    const raw = window.localStorage.getItem(THEME_STORAGE_KEY);
    if (raw === "light" || raw === "dark" || raw === "system") return raw;
  } catch {
    // ignore storage errors
  }
  return "light";
}

function getSystemTheme(): ResolvedWorkspaceTheme {
  if (typeof window === "undefined" || typeof window.matchMedia !== "function") return "light";
  return window.matchMedia("(prefers-color-scheme: dark)").matches ? "dark" : "light";
}

export function useWorkspaceTheme() {
  const [themeMode, setThemeMode] = useState<WorkspaceThemeMode>(readStoredThemeMode);
  const [systemTheme, setSystemTheme] = useState<ResolvedWorkspaceTheme>(getSystemTheme);

  useEffect(() => {
    if (typeof window === "undefined" || typeof window.matchMedia !== "function") return;
    const media = window.matchMedia("(prefers-color-scheme: dark)");
    const update = () => setSystemTheme(media.matches ? "dark" : "light");
    update();
    media.addEventListener?.("change", update);
    return () => media.removeEventListener?.("change", update);
  }, []);

  const resolvedTheme: ResolvedWorkspaceTheme = themeMode === "system" ? systemTheme : themeMode;

  useEffect(() => {
    try {
      window.localStorage.setItem(THEME_STORAGE_KEY, themeMode);
    } catch {
      // ignore storage errors
    }
    if (typeof document !== "undefined") {
      document.documentElement.setAttribute("data-theme", resolvedTheme);
      document.documentElement.style.colorScheme = resolvedTheme;
    }
  }, [themeMode, resolvedTheme]);

  return { themeMode, setThemeMode, resolvedTheme };
}
