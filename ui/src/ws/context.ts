import { createContext, useContext } from "react";
import { KvSocket } from "./client";

export const SocketContext = createContext<KvSocket | null>(null);

export function useSocket(): KvSocket | null {
  return useContext(SocketContext);
}

/** Socket URL honoring the Vite dev proxy's /ws upgrade. */
export function wsUrl(): string {
  const proto = globalThis.location?.protocol === "https:" ? "wss:" : "ws:";
  return `${proto}//${globalThis.location?.host ?? ""}/ws`;
}
