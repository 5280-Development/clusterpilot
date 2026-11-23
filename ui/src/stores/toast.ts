import { create } from "zustand";

export interface Toast {
  id: number;
  title: string;
  description?: string;
  variant?: "default" | "error";
}

interface ToastState {
  toasts: Toast[];
  push: (t: Omit<Toast, "id">) => number;
  dismiss: (id: number) => void;
}

let nextId = 1;

export const useToasts = create<ToastState>((set) => ({
  toasts: [],
  push: (t) => {
    const id = nextId++;
    set((s) => ({ toasts: [...s.toasts, { ...t, id }] }));
    return id;
  },
  dismiss: (id) =>
    set((s) => ({ toasts: s.toasts.filter((t) => t.id !== id) })),
}));

/** Imperative convenience for non-component callers (mutations, hooks). */
export const toast = (t: Omit<Toast, "id">) => useToasts.getState().push(t);
