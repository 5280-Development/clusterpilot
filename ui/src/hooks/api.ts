import {
  useMutation,
  useQueries,
  useQuery,
  useQueryClient,
} from "@tanstack/react-query";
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

/** The caller's managed kubeconfig copies (owner-scoped; local + hosted). */
export function useSavedKubeconfigs() {
  return useQuery({
    queryKey: ["savedKubeconfigs"],
    queryFn: async () =>
      unwrap(
        ...(await api.GET("/api/kubeconfigs/saved").then((r) => [
          r.data,
          r.error,
        ] as const)),
      ),
  });
}

export function useSaveKubeconfig() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async (file: File) => {
      const name = file.name.replace(/\.(ya?ml|json|conf|kubeconfig)$/i, "");
      // openapi-fetch only sends multipart for a real FormData instance —
      // a plain object would be JSON.stringify'd.
      const fd = new FormData();
      fd.append("file", file);
      const { data, error } = await api.POST("/api/kubeconfigs/saved", {
        params: { query: { name } },
        body: fd as unknown as { file: string },
      });
      return unwrap(data, error);
    },
    onSuccess: (d) => {
      qc.invalidateQueries({ queryKey: ["savedKubeconfigs"] });
      qc.invalidateQueries({ queryKey: ["contexts"] });
      toast({ title: `Saved kubeconfig: ${d?.name ?? "uploaded"}` });
    },
    onError: (e) =>
      toast({
        title: "Kubeconfig upload failed",
        description: e.message,
        variant: "error",
      }),
  });
}

export function useDeleteKubeconfig() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async (name: string) => {
      const { error } = await api.DELETE("/api/kubeconfigs/saved/{name}", {
        params: { path: { name } },
      });
      if (error) throw new Error(JSON.stringify(error));
    },
    onSuccess: (_d, name) => {
      qc.invalidateQueries({ queryKey: ["savedKubeconfigs"] });
      qc.invalidateQueries({ queryKey: ["contexts"] });
      toast({ title: `Deleted kubeconfig: ${name}` });
    },
    onError: (e) =>
      toast({
        title: "Kubeconfig delete failed",
        description: e.message,
        variant: "error",
      }),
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

/** Tables for `childKinds` filtered to rows owned by `ownerUid` — one query per kind. */
export function useOwnedResources(
  context: string | null,
  childKinds: string[],
  namespace: string | undefined,
  ownerUid: string | undefined,
  enabled: boolean,
) {
  return useQueries({
    queries: childKinds.map((kind) => ({
      queryKey: ["table", context, kind, namespace, ownerUid],
      enabled: enabled && !!context && !!ownerUid,
      queryFn: async () => {
        const { data, error } = await api.GET(
          "/api/clusters/{context}/kinds/{kind}/table",
          {
            params: {
              path: { context: context!, kind },
              query: {
                ...(namespace ? { namespace } : {}),
                owner: ownerUid!,
              },
            },
          },
        );
        return unwrap(data, error);
      },
    })),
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
