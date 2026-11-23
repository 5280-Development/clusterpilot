import { useEffect } from "react";
import { useParams, useSearchParams } from "react-router";
import { useTabs } from "@/stores/tabs";
import { useShell } from "@/stores/shell";
import { usePrefs } from "@/stores/prefs";
import { useKinds, useKindTable } from "@/hooks/api";
import { useWatchBridge } from "@/ws/bridge";
import { ResourceTable } from "@/components/table/ResourceTable";

export function KindPage() {
  const { kind } = useParams<{ kind: string }>();
  const [params] = useSearchParams();
  const openTab = useTabs((s) => s.openTab);
  const { context, namespace } = useShell();
  const pushRecent = usePrefs((s) => s.pushRecent);
  const { data: kinds } = useKinds(context);

  const ns = params.get("ns") ?? namespace ?? undefined;
  const kindInfo = kinds?.find((k) => k.kind === kind);
  const effectiveNs = kindInfo?.namespaced === false ? undefined : ns;

  const { data: model, isLoading, error } = useKindTable(
    context,
    kind,
    effectiveNs,
  );
  useWatchBridge(context, kind, effectiveNs);

  useEffect(() => {
    if (kind) {
      openTab({ kind, namespace: effectiveNs });
      pushRecent(kind);
    }
  }, [kind, effectiveNs, openTab, pushRecent]);

  if (!kind) return null;
  if (isLoading)
    return <div className="p-4 text-sm text-muted-foreground">Loading…</div>;
  if (error || !model)
    return (
      <div className="p-4 text-sm text-destructive">
        Failed to load {kind}.
      </div>
    );

  return <ResourceTable model={model} kind={kind} />;
}
