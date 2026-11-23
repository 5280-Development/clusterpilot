import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { api } from "@/api/client";
import { toast } from "@/stores/toast";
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

/** Kubeconfig contexts available to connect — the picker's source. */
export function useContexts() {
  return useQuery({
    queryKey: ["contexts"],
    queryFn: async () => {
      const { data, error } = await api.GET("/api/contexts");
      return unwrap(data, error);
    },
  });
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
    onSuccess: (_d, context) => {
      qc.invalidateQueries({ queryKey: ["clusters"] });
      toast({ title: `Connected to ${context}` });
    },
    onError: (e, context) =>
      toast({
        title: `Connect failed: ${context}`,
        description: e.message,
        variant: "error",
      }),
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

export function useKindTable(
  context: string | null,
  kind: string | undefined,
  namespace?: string,
) {
  return useQuery({
    queryKey: ["table", context, kind, namespace],
    enabled: !!context && !!kind,
    queryFn: async () => {
      const { data, error } = await api.GET(
        "/api/clusters/{context}/kinds/{kind}/table",
        {
          params: {
            path: { context: context!, kind: kind! },
            query: namespace ? { namespace } : {},
          },
        },
      );
      return unwrap(data, error);
    },
  });
}

export function useSearch(context: string | null, q: string) {
  return useQuery({
    queryKey: ["search", context, q],
    enabled: !!context && q.length > 0,
    queryFn: async () => {
      const { data, error } = await api.GET(
        "/api/clusters/{context}/search",
        { params: { path: { context: context! }, query: { q } } },
      );
      return unwrap(data, error);
    },
  });
}

export function useDetail(
  context: string | null,
  kind: string | undefined,
  namespace: string | undefined,
  name: string | undefined,
) {
  return useQuery({
    queryKey: ["detail", context, kind, namespace, name],
    enabled: !!context && !!kind && !!name,
    queryFn: async () => {
      const { data, error } = await api.GET(
        "/api/clusters/{context}/kinds/{kind}/{namespace}/{name}/detail",
        {
          params: {
            path: {
              context: context!,
              kind: kind!,
              namespace: namespace ?? "_all",
              name: name!,
            },
          },
        },
      );
      return unwrap(data, error);
    },
  });
}

/** Caller identity — 401 means hosted mode with no session (sign in). */
export function useMe() {
  return useQuery({
    queryKey: ["me"],
    retry: false,
    queryFn: async () => {
      const res = await api.GET("/api/me");
      if (res.response.status === 401) throw new Error("unauthorized");
      return unwrap(res.data, res.error);
    },
  });
}

export function useCanI(
  context: string | null,
  verb: string,
  resource: string | undefined,
  namespace?: string,
  name?: string,
) {
  return useQuery({
    queryKey: ["can-i", context, verb, resource, namespace, name],
    enabled: !!context && !!resource,
    queryFn: async () => {
      const { data, error } = await api.GET("/api/clusters/{ctx}/can-i", {
        params: {
          path: { ctx: context! },
          query: { verb, resource, namespace, name },
        },
      });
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
