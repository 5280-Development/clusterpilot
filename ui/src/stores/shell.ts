import { create } from "zustand";

interface ShellState {
  context: string | null;
  /** null = all namespaces */
  namespace: string | null;
  globalFilter: string;
  setContext: (ctx: string) => void;
  setNamespace: (ns: string | null) => void;
  setGlobalFilter: (q: string) => void;
}

export const useShell = create<ShellState>((set) => ({
  context: null,
  namespace: null,
  globalFilter: "",
  setContext: (context) => set({ context, namespace: null }),
  setNamespace: (namespace) => set({ namespace }),
  setGlobalFilter: (globalFilter) => set({ globalFilter }),
}));
