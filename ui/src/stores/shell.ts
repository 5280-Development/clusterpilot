import { create } from "zustand";
import { persist } from "zustand/middleware";

interface ShellState {
  context: string | null;
  /** null = all namespaces */
  namespace: string | null;
  /** deployment mode from /api/me — gates local-only features */
  mode: "local" | "hosted" | null;
  globalFilter: string;
  setContext: (ctx: string) => void;
  setNamespace: (ns: string | null) => void;
  setGlobalFilter: (q: string) => void;
  setMode: (m: "local" | "hosted") => void;
}

export const useShell = create<ShellState>()(
  persist(
    (set) => ({
      context: null,
      namespace: null,
      mode: null,
      globalFilter: "",
      setContext: (context) => set({ context, namespace: null }),
      setNamespace: (namespace) => set({ namespace }),
      setGlobalFilter: (globalFilter) => set({ globalFilter }),
      setMode: (mode) => set({ mode }),
    }),
    {
      name: "clusterpilot:shell",
      // Persist the last selected context/namespace so a reload reconnects;
      // mode and the filter are session state.
      partialize: (s) => ({ context: s.context, namespace: s.namespace }),
    },
  ),
);
