import { useEffect } from "react";
import { useParams, useSearchParams } from "react-router";
import { useTabs } from "@/stores/tabs";
import { useShell } from "@/stores/shell";
import { usePrefs } from "@/stores/prefs";

/**
 * Deep-linkable kind list route — REQ-004 replaces the stub body with the
 * dense table view driven by table metadata.
 */
export function KindPage() {
  const { kind } = useParams<{ kind: string }>();
  const [params] = useSearchParams();
  const openTab = useTabs((s) => s.openTab);
  const namespace = useShell((s) => s.namespace);
  const pushRecent = usePrefs((s) => s.pushRecent);

  const ns = params.get("ns") ?? namespace ?? undefined;

  useEffect(() => {
    if (kind) {
      openTab({ kind, namespace: ns });
      pushRecent(kind);
    }
  }, [kind, ns, openTab, pushRecent]);

  if (!kind) return null;

  return (
    <div className="p-4 text-sm">
      <h1 className="text-base font-semibold">{kind} list</h1>
      {ns && <p className="text-muted-foreground">namespace: {ns}</p>}
      <p className="mt-4 text-muted-foreground">
        Dense table lands in REQ-004.
      </p>
    </div>
  );
}
