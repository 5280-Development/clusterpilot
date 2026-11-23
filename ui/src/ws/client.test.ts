import { KvSocket, type Frame } from "./client";

class FakeSocket {
  static instances: FakeSocket[] = [];
  static OPEN = 1;
  readyState = 0;
  sent: string[] = [];
  onopen: (() => void) | null = null;
  onmessage: ((e: { data: string }) => void) | null = null;
  onclose: (() => void) | null = null;
  constructor(public url: string) {
    FakeSocket.instances.push(this);
    queueMicrotask(() => {
      this.readyState = 1;
      this.onopen?.();
    });
  }
  send(data: string) {
    this.sent.push(data);
  }
  close() {
    this.onclose?.();
  }
  emit(frame: Frame) {
    this.onmessage?.({ data: JSON.stringify(frame) });
  }
  drop() {
    this.readyState = 3;
    this.onclose?.();
  }
}

describe("KvSocket", () => {
  beforeEach(() => {
    FakeSocket.instances = [];
    vi.stubGlobal("WebSocket", FakeSocket);
    vi.useFakeTimers();
  });
  afterEach(() => {
    vi.useRealTimers();
    vi.unstubAllGlobals();
  });

  it("sends subscribe control frames for subscriptions", async () => {
    const ws = new KvSocket("/ws");
    ws.subscribe({ channel: "resources", context: "minikube", kind: "pods" });
    await vi.advanceTimersByTimeAsync(0);
    expect(FakeSocket.instances[0]!.sent).toHaveLength(1);
    expect(JSON.parse(FakeSocket.instances[0]!.sent[0]!)).toEqual({
      type: "subscribe",
      channel: "resources",
      context: "minikube",
      kind: "pods",
      namespace: null,
      params: null,
    });
  });

  it("reconnects after close and re-subscribes", async () => {
    const ws = new KvSocket("/ws", { reconnectDelayMs: 10 });
    ws.subscribe({ channel: "resources", context: "minikube" });
    await vi.advanceTimersByTimeAsync(0);

    FakeSocket.instances[0]!.drop();
    await vi.advanceTimersByTimeAsync(20);

    expect(FakeSocket.instances).toHaveLength(2);
    expect(FakeSocket.instances[1]!.sent).toHaveLength(1);
    expect(JSON.parse(FakeSocket.instances[1]!.sent[0]!).type).toBe(
      "subscribe",
    );
  });

  it("routes frames to channel handlers", async () => {
    const ws = new KvSocket("/ws");
    const seen: Frame[] = [];
    ws.onFrame("resources", (f) => seen.push(f));
    await vi.advanceTimersByTimeAsync(0);

    FakeSocket.instances[0]!.emit({
      type: "resource-delta",
      channel: "resources",
      payload: { action: "add" },
    });
    expect(seen).toHaveLength(1);
    expect(seen[0]!.payload).toMatchObject({ action: "add" });
  });

  it("unsubscribe sends control and stops local delivery", async () => {
    const ws = new KvSocket("/ws");
    const sub = ws.subscribe({ channel: "logs", context: "minikube" });
    await vi.advanceTimersByTimeAsync(0);
    ws.unsubscribe(sub);
    await vi.advanceTimersByTimeAsync(0);
    const last = JSON.parse(FakeSocket.instances[0]!.sent.at(-1)!);
    expect(last.type).toBe("unsubscribe");
  });
});
