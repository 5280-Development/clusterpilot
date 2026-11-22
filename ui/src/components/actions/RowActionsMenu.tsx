import { useState } from "react";
import { useNavigate } from "react-router";
import { MoreHorizontal } from "lucide-react";
import { Button } from "@/components/ui/button";
import {
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuItem,
  DropdownMenuLabel,
  DropdownMenuSeparator,
  DropdownMenuTrigger,
} from "@/components/ui/dropdown-menu";
import { ActionDialog } from "./ActionDialog";
import { RolloutDialog } from "./RolloutDialog";
import { KvDialog } from "./KvDialog";
import { verbsFor, isMutatingVerb, type VerbDef } from "@/lib/verbs";
import { useCanI } from "@/hooks/api";
import type { RawTarget } from "@/api/raw";

interface Props {
  context: string;
  target: RawTarget;
  protection?: string;
  labels?: Record<string, string>;
  annotations?: Record<string, string>;
  onDone?: () => void;
}

export function RowActionsMenu({ context, target, protection, labels, annotations, onDone }: Props) {
  const navigate = useNavigate();
  const [active, setActive] = useState<VerbDef | null>(null);
  const readOnly = protection === "READ_ONLY" || protection === "PROTECTED";

  const verbs = verbsFor(target.kind);
  // can-i gates mutations for this resource; one verdict covers the menu.
  const { data: verdict } = useCanI(
    context,
    "update",
    target.kind,
    target.namespace,
    target.name,
  );
  const canI = verdict?.allowed !== false;

  const disabledFor = (v: VerbDef): string | null => {
    if (!isMutatingVerb(v.id)) return null;
    if (readOnly) return `Connection is ${protection?.toLowerCase()}`;
    if (!canI)
      return verdict?.reason ?? "Not permitted on this connection";
    return null;
  };

  const pick = (v: VerbDef) => {
    if (v.navigate === "exec") {
      navigate(`/exec/${target.kind}/${target.namespace}/${target.name}`);
      return;
    }
    if (v.navigate === "cp") {
      navigate(`/cp/${target.kind}/${target.namespace}/${target.name}`);
      return;
    }
    setActive(v);
  };

  let lastGroup: string | undefined;

  return (
    <>
      <DropdownMenu>
        <DropdownMenuTrigger asChild>
          <Button variant="ghost" size="icon" aria-label="actions">
            <MoreHorizontal className="size-4" />
          </Button>
        </DropdownMenuTrigger>
        <DropdownMenuContent align="end">
          <DropdownMenuLabel>{target.name}</DropdownMenuLabel>
          {verbs.map((v) => {
            const sep =
              v.group && v.group !== lastGroup ? (
                <DropdownMenuSeparator key={`sep-${v.id}`} />
              ) : null;
            lastGroup = v.group ?? lastGroup;
            const reason = disabledFor(v);
            return (
              <span key={v.id}>
                {sep}
                <DropdownMenuItem
                  disabled={!!reason}
                  title={reason ?? undefined}
                  className={v.danger ? "text-destructive" : undefined}
                  onSelect={() => pick(v)}
                >
                  {v.label}
                </DropdownMenuItem>
              </span>
            );
          })}
        </DropdownMenuContent>
      </DropdownMenu>

      {active?.viewer && (
        <RolloutDialog
          context={context}
          target={target}
          verb={active}
          onClose={() => setActive(null)}
        />
      )}
      {active && !active.viewer && active.fields?.some((f) => f.type === "kv") && (
        <KvDialog
          context={context}
          target={target}
          verb={active}
          initial={
            active.id === "edit-annotations"
              ? (annotations ?? {})
              : (labels ?? {})
          }
          onDone={onDone}
          onClose={() => setActive(null)}
        />
      )}
      {active && !active.viewer && !active.fields?.some((f) => f.type === "kv") && (
        <ActionDialog
          context={context}
          target={target}
          verb={active}
          onDone={onDone}
          onClose={() => setActive(null)}
        />
      )}
    </>
  );
}
