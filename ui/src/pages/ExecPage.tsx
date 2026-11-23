import { useEffect, useRef, useState } from "react";
import { useParams, useSearchParams } from "react-router";
import { Input } from "@/components/ui/input";
import { CHANNEL_ATTACH, CHANNEL_EXEC, type Frame } from "@/ws/client";
import { useSocket } from "@/ws/context";
import { useShell } from "@/stores/shell";

interface ExecFrame {
  stream?: string;
  data?: string;
  notice?: string;
}

function decode(b64?: string): string {
  if (!b64) return "";
  try {
    return atob(b64);
  } catch {
    return "";
  }
}

/**
 * Exec/attach terminal over the `exec`/`attach` channels — stdout/stderr
 * frames append to a buffer; keystrokes send base64 `exec-input`.
 */
export function ExecPage() {
  const { kind, namespace, name } = useParams<{
    kind: string;
    namespace: string;
    name: string;
  }>();
  const context = useShell((s) => s.context);
  const attach = kind === "attach";
  const channel = attach ? CHANNEL_ATTACH : CHANNEL_EXEC;
  const [params] = useSearchParams();
  const [container, setContainer] = useState(params.get("container") ?? "");

  return (
    <Terminal
      key={`${context}/${kind}/${namespace}/${name}/${container}`}
      context={context}
      channel={channel}
      attach={attach}
      namespace={namespace}
      name={name}
      container={container}
      onContainerChange={setContainer}
    />
  );
}

function Terminal({
  context,
  channel,
  attach,
  namespace,
  name,
  container,
  onContainerChange,
}: {
  context: string | null;
  channel: string;
  attach: boolean;
  namespace: string | undefined;
  name: string | undefined;
  container: string;
  onContainerChange: (c: string) => void;
}) {
  const socket = useSocket();
  const [output, setOutput] = useState<string[]>([]);
  const [notice, setNotice] = useState<string | null>(null);
  const preRef = useRef<HTMLPreElement>(null);

  useEffect(() => {
    if (!socket || !context || !namespace || !name) return;
    const sub = socket.subscribe({
      channel,
      context,
      namespace,
      kind: name,
      params: {
        pod: name,
        ...(container ? { container } : {}),
        ...(attach
          ? {}
          : { command: ["/bin/sh", "-c", "exec /bin/sh || exec /bin/bash"] }),
      },
    });
    const off = socket.onFrame(channel, (frame: Frame) => {
      const p = frame.payload as ExecFrame | undefined;
      if (!p) return;
      if (p.notice) setNotice(p.notice);
      const text = decode(p.data);
      if (text) setOutput((prev) => [...prev, text]);
    });
    return () => {
      off();
      socket.unsubscribe(sub);
    };
  }, [socket, context, namespace, name, channel, container, attach]);

  useEffect(() => {
    preRef.current?.scrollTo(0, preRef.current.scrollHeight);
  }, [output]);

  const sendInput = (text: string) => {
    socket?.sendMessage({
      type: attach ? "attach-input" : "exec-input",
      channel,
      context,
      namespace,
      kind: name,
      params: { pod: name, data: btoa(text) },
    });
  };

  return (
    <div className="flex h-full flex-col">
      <div className="flex items-center gap-2 border-b px-3 py-2">
        <span className="text-sm font-medium">
          {attach ? "attach" : "exec"} {name}
        </span>
        <Input
          value={container}
          onChange={(e) => onContainerChange(e.target.value)}
          placeholder="container (optional)"
          className="h-7 w-48"
          aria-label="container"
        />
        {notice && (
          <span className="text-xs text-muted-foreground">{notice}</span>
        )}
      </div>
      <pre
        ref={preRef}
        className="min-h-0 flex-1 overflow-auto bg-black p-3 font-mono text-xs text-green-200"
        data-testid="terminal"
        tabIndex={0}
        onKeyDown={(e) => {
          if (e.key === "Enter") sendInput("\n");
          else if (e.key === "Backspace") sendInput("\x7f");
          else if (e.key.length === 1) sendInput(e.key);
          else if (e.key === "c" && e.ctrlKey) sendInput("\x03");
        }}
      >
        {output.join("")}
      </pre>
    </div>
  );
}
