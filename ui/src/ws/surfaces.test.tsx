import { render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { MemoryRouter, Route, Routes } from "react-router";
import { SocketContext } from "./context";
import { KvSocket, type Frame } from "./client";
import { useWatchBridge } from "./bridge";
import { LogsPage } from "@/pages/LogsPage";
import { useShell } from "@/stores/shell";
import type { components } from "@/api/schema";

type TableModel = components["schemas"]["TableModel"];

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

function qc() {
  return new QueryClient({ defaultOptions: { queries: { retry: false } } });
}

describe("useWatchBridge", () => {
  beforeEach(() => {
    FakeSocket.instances = [];
    vi.stubGlobal("WebSocket", FakeSocket);
    useShell.setState({ context: "minikube", namespace: "default" });
  });
  afterEach(() => vi.unstubAllGlobals());

  function Bridge() {
    useWatchBridge("minikube", "pods", "default");
    return null;
  }

  it("subscribes to resources and patches the table cache on deltas", async () => {
    const client = qc();
    client.setQueryData<TableModel>(["table", "minikube", "pods", "default"], {
      columns: [],
      rows: [{ name: "a", uid: "1" }],
    });
    const socket = new KvSocket("ws://x/ws");
    render(
      <QueryClientProvider client={client}>
        <SocketContext.Provider value={socket}>
          <Bridge />
        </SocketContext.Provider>
      </QueryClientProvider>,
    );

    await waitFor(() =>
      expect(FakeSocket.instances[0]!.sent[0]!).toContain('"subscribe"'),
    );

    FakeSocket.instances[0]!.emit({
      type: "resource-delta",
      channel: "resources",
      context: "minikube",
      kind: "pods",
      payload: {
        action: "add",
        row: { name: "b", uid: "2" },
      },
    });

    await waitFor(() => {
      const m = client.getQueryData<TableModel>([
        "table",
        "minikube",
        "pods",
        "default",
      ]);
      expect(m?.rows?.map((r) => r.name)).toEqual(["a", "b"]);
    });
  });
});

describe("LogsPage", () => {
  beforeEach(() => {
    FakeSocket.instances = [];
    vi.stubGlobal("WebSocket", FakeSocket);
    useShell.setState({ context: "minikube", namespace: "default" });
  });
  afterEach(() => vi.unstubAllGlobals());

  function renderLogs(socket: KvSocket) {
    return render(
      <QueryClientProvider client={qc()}>
        <SocketContext.Provider value={socket}>
          <MemoryRouter initialEntries={["/logs/pods/default/web"]}>
            <Routes>
              <Route
                path="/logs/:kind/:namespace/:name"
                element={<LogsPage />}
              />
            </Routes>
          </MemoryRouter>
        </SocketContext.Provider>
      </QueryClientProvider>,
    );
  }

  it("subscribes to the logs channel and renders lines", async () => {
    const socket = new KvSocket("ws://x/ws");
    renderLogs(socket);
    await waitFor(() => expect(FakeSocket.instances[0]!.sent[0]!).toBeTruthy());

    const sub = JSON.parse(FakeSocket.instances[0]!.sent[0]!);
    expect(sub).toMatchObject({
      type: "subscribe",
      channel: "logs",
      context: "minikube",
      namespace: "default",
    });
    expect(sub.params).toMatchObject({ source: "pods", name: "web" });

    FakeSocket.instances[0]!.emit({
      type: "log",
      channel: "logs",
      context: "minikube",
      namespace: "default",
      payload: { pod: "web", container: "app", line: "hello world" },
    });
    expect(await screen.findByText("hello world")).toBeInTheDocument();
  });

  it("pause buffers lines, resume flushes", async () => {
    const socket = new KvSocket("ws://x/ws");
    renderLogs(socket);
    await waitFor(() => expect(FakeSocket.instances[0]!.sent).toHaveLength(1));

    await userEvent.click(screen.getByRole("button", { name: "Pause" }));
    FakeSocket.instances[0]!.emit({
      type: "log",
      channel: "logs",
      context: "minikube",
      namespace: "default",
      payload: { line: "while-paused" },
    });
    expect(screen.queryByText("while-paused")).not.toBeInTheDocument();

    await userEvent.click(screen.getByRole("button", { name: "Resume" }));
    expect(await screen.findByText("while-paused")).toBeInTheDocument();
  });
});
