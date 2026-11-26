import { create } from "zustand";
import { persist } from "zustand/middleware";

export interface WorkTab {
  id: string;
  kind: string;
  namespace?: string;
  pinned: boolean;
}

function tabId(kind: string, namespace?: string) {
  return namespace ? `${kind}@${namespace}` : kind;
}

interface TabsState {
  tabs: WorkTab[];
  activeId: string | null;
  openTab: (t: { kind: string; namespace?: string }) => string;
  closeTab: (id: string) => void;
  closeOthers: (id: string) => void;
  pinTab: (id: string) => void;
  setActive: (id: string) => void;
}

export const useTabs = create<TabsState>()(
  persist(
    (set, get) => ({
      tabs: [],
      activeId: null,

      openTab: ({ kind, namespace }) => {
        const id = tabId(kind, namespace);
        const { tabs } = get();
        if (!tabs.some((t) => t.id === id)) {
          const scratch = tabs.find((t) => !t.pinned);
          set((s) => ({
            tabs: scratch
              ? s.tabs.map((t) =>
                  t.id === scratch.id ? { id, kind, namespace, pinned: false } : t,
                )
              : [...s.tabs, { id, kind, namespace, pinned: false }],
          }));
        }
        set({ activeId: id });
        return id;
      },

      closeTab: (id) =>
        set((s) => {
          if (s.tabs.find((t) => t.id === id)?.pinned) return s;
          const idx = s.tabs.findIndex((t) => t.id === id);
          const tabs = s.tabs.filter((t) => t.id !== id);
          const activeId =
            s.activeId === id
              ? (tabs[Math.max(0, idx - 1)]?.id ?? null)
              : s.activeId;
          return { tabs, activeId };
        }),

      closeOthers: (id) =>
        set((s) => ({
          tabs: s.tabs.filter((t) => t.id === id || t.pinned),
          activeId: s.tabs.some((t) => t.id === s.activeId) ? s.activeId : id,
        })),

      pinTab: (id) =>
        set((s) => {
          const tab = s.tabs.find((t) => t.id === id);
          if (!tab) return s;
          const rest = s.tabs.filter((t) => t.id !== id);
          const split = rest.findIndex((t) => !t.pinned);
          const idx = split === -1 ? rest.length : split;
          const updated = { ...tab, pinned: !tab.pinned };
          return { tabs: [...rest.slice(0, idx), updated, ...rest.slice(idx)] };
        }),

      setActive: (id) => set({ activeId: id }),
    }),
    { name: "clusterpilot:tabs" },
  ),
);
