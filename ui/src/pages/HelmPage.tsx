import { useState } from "react";
import { useParams } from "react-router";
import { useQueryClient } from "@tanstack/react-query";
import { Button } from "@/components/ui/button";
import { Input } from "@/components/ui/input";
import {
  Table,
  TableBody,
  TableCell,
  TableHead,
  TableHeader,
  TableRow,
} from "@/components/ui/table";
import { apiRequest } from "@/api/raw";
import { useHelmOp, useHelmRelease, useHelmReleases } from "@/hooks/tools";
import { useShell } from "@/stores/shell";
import type { components } from "@/api/schema";

type HelmOpStatus = components["schemas"]["HelmOpStatus"];

type Op = "install" | "upgrade" | "rollback" | "uninstall";

async function runOp(ctx: string, op: Op, body: Record<string, unknown>) {
  const res = await apiRequest("POST", `/api/clusters/{ctx}/helm/${op}`, ctx, {}, body);
  const data = res.data as HelmOpStatus | undefined;
  return data?.id ?? null;
}

export function HelmPage() {
  const context = useShell((s) => s.context);
  const qc = useQueryClient();
  const { data: releases } = useHelmReleases(context);
  const [opId, setOpId] = useState<string | null>(null);
  const { data: op } = useHelmOp(context, opId);

  const doOp = async (o: Op, body: Record<string, unknown>) => {
    if (!context) return;
    setOpId(await runOp(context, o, body));
    qc.invalidateQueries({ queryKey: ["helm", context] });
  };

  return (
    <div className="flex h-full flex-col">
      <div className="flex items-center gap-2 border-b px-3 py-2 text-sm font-medium">
        Helm releases
        {op && (
          <span className="text-xs text-muted-foreground" data-testid="op-status">
            op {op.op}: {op.state}
            {op.progress ? ` — ${op.progress}` : ""}
          </span>
        )}
      </div>
      <Table>
        <TableHeader>
          <TableRow>
            <TableHead>Name</TableHead>
            <TableHead>Namespace</TableHead>
            <TableHead>Chart</TableHead>
            <TableHead>Rev</TableHead>
            <TableHead>Status</TableHead>
            <TableHead />
          </TableRow>
        </TableHeader>
        <TableBody>
          {(releases ?? []).map((r) => (
            <TableRow key={`${r.namespace}/${r.name}`}>
              <TableCell>{r.name}</TableCell>
              <TableCell>{r.namespace}</TableCell>
              <TableCell>
                {r.chart}-{r.chartVersion}
              </TableCell>
              <TableCell>{r.revision}</TableCell>
              <TableCell>{r.status}</TableCell>
              <TableCell>
                <Button
                  variant="ghost"
                  size="sm"
                  onClick={() =>
                    doOp("uninstall", { name: r.name, namespace: r.namespace })
                  }
                >
                  Uninstall
                </Button>
              </TableCell>
            </TableRow>
          ))}
        </TableBody>
      </Table>
    </div>
  );
}

export function HelmDetailPage() {
  const { namespace, name } = useParams<{ namespace: string; name: string }>();
  const context = useShell((s) => s.context);
  const { data: d } = useHelmRelease(context, namespace, name);
  const qc = useQueryClient();
  const [opId, setOpId] = useState<string | null>(null);
  const { data: op } = useHelmOp(context, opId);
  const [revision, setRevision] = useState("");

  const doOp = async (o: Op, body: Record<string, unknown>) => {
    if (!context) return;
    setOpId(await runOp(context, o, body));
    qc.invalidateQueries({ queryKey: ["helm", context] });
  };

  if (!d) return <div className="p-4 text-sm text-muted-foreground">Loading…</div>;
  const r = d.release;
  return (
    <div className="h-full overflow-auto p-4 text-sm">
      <h2 className="font-medium">
        {r?.namespace}/{r?.name} — {r?.chart}-{r?.chartVersion}
      </h2>
      {op && (
        <p className="text-xs text-muted-foreground" data-testid="op-status">
          op {op.op}: {op.state}
        </p>
      )}
      <div className="my-2 flex gap-2">
        <Input
          value={revision}
          onChange={(e) => setRevision(e.target.value)}
          placeholder="revision"
          className="h-7 w-24"
          aria-label="revision"
        />
        <Button
          size="sm"
          variant="outline"
          onClick={() =>
            doOp("rollback", {
              name,
              namespace,
              revision: Number(revision),
            })
          }
        >
          Rollback
        </Button>
      </div>
      <h3 className="mt-3 font-medium">History</h3>
      {(d.history ?? []).map((h) => (
        <p key={h.revision} className="text-xs">
          r{h.revision} — {h.status} — {h.updated}
        </p>
      ))}
      <h3 className="mt-3 font-medium">Values</h3>
      <pre className="text-xs">{d.values ?? "—"}</pre>
    </div>
  );
}
