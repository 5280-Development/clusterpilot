/**
 * Typed client for the `/ws` hub (protocol in `WsFrames`): JSON
 * `{type,channel,context,namespace,kind,payload}` frames over a plain
 * WebSocket; `{type:subscribe|unsubscribe,...}` control messages in.
 * The hub isn't fully representable in OpenAPI, hence the hand client.
 */

export interface Subscription {
  channel: string;
  /** Null/omitted = all contexts (wildcard match, e.g. connection-status). */
  context?: string;
  namespace?: string;
  kind?: string;
  params?: Record<string, unknown>;
}

export interface Frame {
  type: string;
  channel?: string;
  context?: string;
  namespace?: string;
  kind?: string;
  payload?: unknown;
}

type FrameHandler = (frame: Frame) => void;

interface Options {
  reconnectDelayMs?: number;
}

export const CHANNEL_RESOURCES = "resources";
export const CHANNEL_CONNECTION_STATUS = "connection-status";
export const CHANNEL_LOGS = "logs";
export const CHANNEL_EXEC = "exec";
export const CHANNEL_ATTACH = "attach";

export class KvSocket {
  private ws: WebSocket | null = null;
  private subs = new Set<Subscription>();
  private handlers = new Map<string, Set<FrameHandler>>();
  private closed = false;
  private reconnectDelay: number;

  constructor(
    private url: string,
    opts: Options = {},
  ) {
    this.reconnectDelay = opts.reconnectDelayMs ?? 1500;
    this.open();
  }

  subscribe(sub: Subscription): Subscription {
    this.subs.add(sub);
    this.sendControl("subscribe", sub);
    return sub;
  }

  unsubscribe(sub: Subscription) {
    this.subs.delete(sub);
    this.sendControl("unsubscribe", sub);
  }

  /** Non-control client message (exec-input, exec-resize, attach-input). */
  sendMessage(msg: Record<string, unknown>) {
    this.send(JSON.stringify(msg));
  }

  onFrame(channel: string, handler: FrameHandler): () => void {
    const set =
      this.handlers.get(channel) ?? new Set<FrameHandler>();
    set.add(handler);
    this.handlers.set(channel, set);
    return () => set.delete(handler);
  }

  close() {
    this.closed = true;
    this.ws?.close();
  }

  private open() {
    const ws = new WebSocket(this.url);
    this.ws = ws;
    ws.onopen = () => {
      for (const sub of this.subs) this.sendControl("subscribe", sub);
    };
    ws.onmessage = (e) => {
      let frame: Frame;
      try {
        frame = JSON.parse(e.data);
      } catch {
        return;
      }
      this.dispatch(frame);
    };
    ws.onclose = () => {
      if (!this.closed) setTimeout(() => this.open(), this.reconnectDelay);
    };
  }

  private sendControl(type: string, sub: Subscription) {
    this.send(
      JSON.stringify({
        type,
        channel: sub.channel,
        context: sub.context ?? null,
        namespace: sub.namespace ?? null,
        kind: sub.kind ?? null,
        params: sub.params ?? null,
      }),
    );
  }

  private send(raw: string) {
    if (this.ws?.readyState === WebSocket.OPEN) this.ws.send(raw);
  }

  private dispatch(frame: Frame) {
    const channel = frame.channel ?? "";
    for (const h of this.handlers.get(channel) ?? []) h(frame);
    for (const h of this.handlers.get("*") ?? []) h(frame);
  }
}
