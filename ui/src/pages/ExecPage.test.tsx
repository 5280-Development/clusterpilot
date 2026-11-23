import { render, waitFor } from "@testing-library/react";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { MemoryRouter, Route, Routes } from "react-router";
import { SocketContext } from "@/ws/context";
import { KvSocket, type Frame } from "@/ws/client";
import { useShell } from "@/stores/shell";

interface TermState {
  writes: Uint8Array[];
  onData?: (d: string) => void;
  onResize?: (d: { cols: number; rows: number }) => void;
}
const terms: TermState[] = [];

vi.mock("@xterm/xterm", () => ({
  Terminal: class {
    state: TermState = { writes: [] };
    constructor() {
      terms.push(this.state);
    }
    loadAddon() {}
    open() {}
    write(d: Uint8Array) {
      this.state.writes.push(d);
    }
    onData(cb: (d: string) => void) {
      this.state.onData = cb;
      return { dispose() {} };
    }
    onResize(cb: (d: { cols: number; rows: number }) => void) {
      this.state.onResize = cb;
      return { dispose() {} };
    }
    dispose() {}
  },
}));
vi.mock("@xterm/addon-fit", () => ({
  FitAddon: class {
    fit() {}
  },
}));
vi.mock("@xterm/xterm/css/xterm.css", () => ({}));

const { ExecPage } = await import("./ExecPage");

class FakeSocket {
  static instances: FakeSocket[] = [];
  static OPEN = 1;
  readyState = 1;
  sent: string[] = [];
  onopen: (() => void) | null = null;
  onmessage: ((e: { data: string }) => void) | null = null;
  onclose: (() => void) | null = null;
  constructor(public url: string) {
    FakeSocket.instances.push(this);
    queueMicrotask(() => this.onopen?.());
  }
  send(d: string) {
    this.sent.push(d);
  }
  close() {}
  emit(f: Frame) {
    this.onmessage?.({ data: JSON.stringify(f) });
  }
}

describe("ExecPage", () => {
  beforeEach(() => {
    FakeSocket.instances = [];
    terms.length = 0;
    vi.stubGlobal("WebSocket", FakeSocket);
    useShell.setState({ context: "minikube", namespace: "default" });
  });
  afterEach(() => vi.unstubAllGlobals());

  function renderExec(route = "/exec/pods/default/web") {
    const socket = new KvSocket("ws://x/ws");
    return render(
      <QueryClientProvider
        client={new QueryClient({ defaultOptions: { queries: { retry: false } } })}
      >
        <SocketContext.Provider value={socket}>
          <MemoryRouter initialEntries={[route]}>
            <Routes>
              <Route path="/exec/:kind/:namespace/:name" element={<ExecPage />} />
            </Routes>
          </MemoryRouter>
        </SocketContext.Provider>
      </QueryClientProvider>,
    );
  }

  it("subscribes exec with pod + shell command and writes frames to xterm", async () => {
    renderExec();
    await waitFor(() => expect(FakeSocket.instances[0]!.sent[0]).toBeTruthy());
    const sub = JSON.parse(FakeSocket.instances[0]!.sent[0]!);
    expect(sub).toMatchObject({ type: "subscribe", channel: "exec", context: "minikube" });
    expect(sub.params).toMatchObject({ pod: "web" });

    FakeSocket.instances[0]!.emit({
      type: "exec",
      channel: "exec",
      payload: { stream: "stdout", data: btoa("hello> ") },
    });
    await waitFor(() => expect(terms[0]!.writes).toHaveLength(1));
    expect(new TextDecoder().decode(terms[0]!.writes[0])).toBe("hello> ");
  });

  it("sends typed input as base64 exec-input and resize messages", async () => {
    renderExec();
    await waitFor(() => expect(FakeSocket.instances[0]!.sent).toHaveLength(1));

    const msgs = () =>
      FakeSocket.instances[0]!.sent.map((s) => JSON.parse(s));

    terms[0]!.onData?.("ls\n");
    const input = msgs().find((m) => m.type === "exec-input");
    expect(input).toMatchObject({ channel: "exec" });
    expect(atob(input.params.data)).toBe("ls\n");

    terms[0]!.onResize?.({ cols: 120, rows: 40 });
    const resize = msgs().find((m) => m.type === "exec-resize");
    expect(resize.params).toMatchObject({ cols: 120, rows: 40 });
  });
});
