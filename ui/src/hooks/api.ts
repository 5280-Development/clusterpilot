import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { api } from "@/api/client";
import type { components } from "@/api/schema";

export type ClusterConnection = components["schemas"]["ClusterConnection"];
export type KindInfo = components["schemas"]["KindInfo"];
export type TableModel = components["schemas"]["TableModel"];

function unwrap<T>(data: T | undefined, error: unknown): T {
  if (error || data === undefined) {
    throw error instanceof Error ? error : new Error("API request failed");
  }
  return data;
}

export function useClusters() {
  return useQuery({
    queryKey: ["clusters"],
    queryFn: async () => {
      const { data, error } = await api.GET("/api/clusters");
      return unwrap(data, error);
    },
  });
}

export function useConnect() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async (context: string) => {
      const { data, error } = await api.POST("/api/clusters/{context}/connect", {
        params: { path: { context } },
      });
      return unwrap(data, error);
    },
    onSuccess: () => qc.invalidateQueries({ queryKey: ["clusters"] }),
  });
}

export function useKinds(context: string | null) {
  return useQuery({
    queryKey: ["kinds", context],
    enabled: !!context,
    queryFn: async () => {
      const { data, error } = await api.GET(
        "/api/clusters/{context}/kinds",
        { params: { path: { context: context! } } },
      );
      return unwrap(data, error);
    },
  });
}

export function useNamespaces(context: string | null) {
  return useQuery({
    queryKey: ["namespaces", context],
    enabled: !!context,
    queryFn: async () => {
      const { data, error } = await api.GET(
        "/api/clusters/{context}/kinds/{kind}/table",
        { params: { path: { context: context!, kind: "namespaces" } } },
      );
      return unwrap(data, error);
    },
  });
}
