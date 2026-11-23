import { create } from "zustand";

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

export const useShell = create<ShellState>((set) => ({
  context: null,
  namespace: null,
  mode: null,
  globalFilter: "",
  setContext: (context) => set({ context, namespace: null }),
  setNamespace: (namespace) => set({ namespace }),
  setGlobalFilter: (globalFilter) => set({ globalFilter }),
  setMode: (mode) => set({ mode }),
}));
