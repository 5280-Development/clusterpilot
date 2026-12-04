import { render, screen } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { MemoryRouter, Route, Routes } from "react-router";
import { ConnectPage } from "./ConnectPage";
import { useShell } from "@/stores/shell";

const CONTEXTS = [{ name: "minikube" }, { name: "prod" }];

function renderConnect() {
  const qc = new QueryClient({
    defaultOptions: { queries: { retry: false } },
  });
  return render(
    <QueryClientProvider client={qc}>
      <MemoryRouter initialEntries={["/connect"]}>
        <Routes>
          <Route path="/connect" element={<ConnectPage />} />
          <Route path="/board" element={<div>Health board</div>} />
        </Routes>
      </MemoryRouter>
    </QueryClientProvider>,
  );
}

describe("ConnectPage", () => {
  beforeEach(() => {
    useShell.setState({ context: null, namespace: null, globalFilter: "" });
    vi.stubGlobal(
      "fetch",
      vi.fn((input: RequestInfo | URL) => {
        const url = input instanceof Request ? input.url : String(input);
        const body = url.endsWith("/api/contexts") ? CONTEXTS : [];
        return Promise.resolve(
          new Response(JSON.stringify(body), { status: 200 }),
        );
      }),
    );
  });

  afterEach(() => vi.unstubAllGlobals());

  it("lists kubeconfig contexts with a connect action each", async () => {
    renderConnect();
    expect(await screen.findByText("minikube")).toBeInTheDocument();
    expect(screen.getByText("prod")).toBeInTheDocument();
    expect(
      screen.getByRole("button", { name: "connect minikube" }),
    ).toBeInTheDocument();
    expect(
      screen.getByRole("button", { name: "connect prod" }),
    ).toBeInTheDocument();
  });

  it("connect sets the shell context, posts connect, and lands on the board", async () => {
    const fetchMock = vi.fn((input: RequestInfo | URL, init?: RequestInit) => {
      const url = input instanceof Request ? input.url : String(input);
      const method = init?.method ?? (input instanceof Request ? input.method : "GET");
      if (method === "POST" && url.includes("/connect"))
        return Promise.resolve(new Response("{}", { status: 200 }));
      const body = url.endsWith("/api/contexts") ? CONTEXTS : [];
      return Promise.resolve(
        new Response(JSON.stringify(body), { status: 200 }),
      );
    });
    vi.stubGlobal("fetch", fetchMock);
    renderConnect();

    await userEvent.click(
      await screen.findByRole("button", { name: "connect minikube" }),
    );

    expect(useShell.getState().context).toBe("minikube");
    const posted = fetchMock.mock.calls.some(([req]) => {
      const url = req instanceof Request ? req.url : String(req);
      const method = req instanceof Request ? req.method : "GET";
      return (
        url.includes("/api/clusters/minikube/connect") && method === "POST"
      );
    });
    expect(posted).toBe(true);
    expect(await screen.findByText("Health board")).toBeInTheDocument();
  });
});
