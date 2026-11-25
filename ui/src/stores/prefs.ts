import { create } from "zustand";
import { persist } from "zustand/middleware";

const MAX_RECENTS = 10;

interface PrefsState {
  favorites: string[];
  recents: string[];
  collapsed: string[];
  /** kind → column ids hidden in its table */
  hiddenColumns: Record<string, string[]>;
  /** sidebar tree panel width in px */
  sidebarWidth: number;
  /** sidebar tree panel fully collapsed */
  sidebarCollapsed: boolean;
  toggleFavorite: (kind: string) => void;
  pushRecent: (kind: string) => void;
  toggleCollapsed: (group: string) => void;
  toggleColumn: (kind: string, columnId: string) => void;
  setSidebarWidth: (width: number) => void;
  toggleSidebar: () => void;
}

export const SIDEBAR_MIN_WIDTH = 160;
export const SIDEBAR_MAX_WIDTH = 480;
export const SIDEBAR_DEFAULT_WIDTH = 224;

export const usePrefs = create<PrefsState>()(
  persist(
    (set) => ({
      favorites: [],
      recents: [],
      collapsed: [],
      hiddenColumns: {},
      sidebarWidth: SIDEBAR_DEFAULT_WIDTH,
      sidebarCollapsed: false,

      setSidebarWidth: (width) =>
        set({
          sidebarWidth: Math.min(
            SIDEBAR_MAX_WIDTH,
            Math.max(SIDEBAR_MIN_WIDTH, Math.round(width)),
          ),
        }),

      toggleSidebar: () =>
        set((s) => ({ sidebarCollapsed: !s.sidebarCollapsed })),

      toggleColumn: (kind, columnId) =>
        set((s) => {
          const cur = s.hiddenColumns[kind] ?? [];
          const next = cur.includes(columnId)
            ? cur.filter((c) => c !== columnId)
            : [...cur, columnId];
          return { hiddenColumns: { ...s.hiddenColumns, [kind]: next } };
        }),

      toggleFavorite: (kind) =>
        set((s) => ({
          favorites: s.favorites.includes(kind)
            ? s.favorites.filter((k) => k !== kind)
            : [...s.favorites, kind],
        })),

      pushRecent: (kind) =>
        set((s) => ({
          recents: [kind, ...s.recents.filter((k) => k !== kind)].slice(
            0,
            MAX_RECENTS,
          ),
        })),

      toggleCollapsed: (group) =>
        set((s) => ({
          collapsed: s.collapsed.includes(group)
            ? s.collapsed.filter((g) => g !== group)
            : [...s.collapsed, group],
        })),
    }),
    { name: "clusterpilot:prefs" },
  ),
);
