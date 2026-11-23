import { create } from "zustand";
import { persist } from "zustand/middleware";

const MAX_RECENTS = 10;

interface PrefsState {
  favorites: string[];
  recents: string[];
  collapsed: string[];
  /** kind → column ids hidden in its table */
  hiddenColumns: Record<string, string[]>;
  toggleFavorite: (kind: string) => void;
  pushRecent: (kind: string) => void;
  toggleCollapsed: (group: string) => void;
  toggleColumn: (kind: string, columnId: string) => void;
}

export const usePrefs = create<PrefsState>()(
  persist(
    (set) => ({
      favorites: [],
      recents: [],
      collapsed: [],
      hiddenColumns: {},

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
    { name: "kubeview:prefs" },
  ),
);
