import { render, screen, waitFor } from "@testing-library/react";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { MemoryRouter, Route, Routes } from "react-router";
import { HelmPage } from "./HelmPage";
import { MetricsPage } from "./MetricsPage";
import { ForwardsPage } from "./ForwardsPage";
import { HealthPage } from "./HealthPage";
import { useShell } from "@/stores/shell";

function qc() {
  return new QueryClient({ defaultOptions: { queries: { retry: false } } });
}

function stubFetch(map: Record<string, unknown>) {
  vi.stubGlobal(
    "fetch",
    vi.fn((input: RequestInfo | URL) => {
      const url = input instanceof Request ? input.url : String(input);
      for (const [key, body] of Object.entries(map)) {
        if (url.includes(key))
          return Promise.resolve(
            new Response(JSON.stringify(body), { status: 200 }),
          );
      }
      return Promise.resolve(new Response("[]", { status: 200 }));
    }),
  );
}

function renderAt(el: React.ReactElement, route: string, path: string) {
  return render(
    <QueryClientProvider client={qc()}>
      <MemoryRouter initialEntries={[route]}>
        <Routes>
          <Route path={path} element={el} />
        </Routes>
      </MemoryRouter>
    </QueryClientProvider>,
  );
}

beforeEach(() => {
  useShell.setState({ context: "minikube", namespace: "default" });
});
afterEach(() => vi.unstubAllGlobals());

describe("HelmPage", () => {
  it("lists releases from the helm endpoint", async () => {
    stubFetch({
      "/helm/releases": [
        {
          name: "nginx",
          namespace: "web",
          chart: "nginx",
          chartVersion: "1.2.3",
          revision: 4,
          status: "deployed",
        },
      ],
    });
    renderAt(<HelmPage />, "/helm", "/helm");
    expect(await screen.findByText("nginx")).toBeInTheDocument();
    expect(screen.getByText("deployed")).toBeInTheDocument();
  });
});

describe("MetricsPage", () => {
  it("renders usage rows and unavailable reason", async () => {
    stubFetch({
      "/metrics/pods": {
        available: false,
        reason: "metrics-server not installed",
        items: [],
      },
      "/metrics/nodes": {
        available: true,
        items: [{ name: "n1", cpuMillicores: 500, memoryBytes: 104857600 }],
      },
    });
    renderAt(<MetricsPage />, "/metrics", "/metrics");
    expect(
      await screen.findByTestId("metrics-unavailable"),
    ).toHaveTextContent("metrics-server not installed");
    expect(await screen.findByText("n1")).toBeInTheDocument();
    expect(screen.getByText("500m")).toBeInTheDocument();
  });
});

describe("ForwardsPage", () => {
  it("lists tunnels and saved forwards", async () => {
    stubFetch({
      "/api/clusters/minikube/portforwards": [
        {
          id: "t1",
          targetKind: "pods",
          namespace: "default",
          name: "web",
          localPort: 8080,
          remotePort: 80,
          state: "RUNNING",
        },
      ],
      "/api/portforwards/saved": [
        {
          name: "web-8080",
          context: "minikube",
          kind: "pods",
          namespace: "default",
          target: "web",
          remotePort: 80,
          localPort: 8080,
        },
      ],
    });
    renderAt(<ForwardsPage />, "/forwards", "/forwards");
    await waitFor(() =>
      expect(screen.getByText("pods/default/web")).toBeInTheDocument(),
    );
    expect(screen.getByText("RUNNING")).toBeInTheDocument();
    expect(screen.getByText(/web-8080/)).toBeInTheDocument();
  });
});

describe("HealthPage", () => {
  it("groups findings by category with severity and resource links", async () => {
    stubFetch({
      "/health": {
        context: "minikube",
        sections: [
          {
            category: "failing-pods",
            items: [
              {
                kind: "pods",
                namespace: "default",
                name: "web-1",
                severity: "error",
                reason: "CrashLoopBackOff",
                message: "back-off restarting",
              },
            ],
          },
        ],
      },
    });
    renderAt(<HealthPage />, "/health", "/health");
    expect(await screen.findByText("failing-pods")).toBeInTheDocument();
    expect(screen.getByText("CrashLoopBackOff")).toBeInTheDocument();
    expect(screen.getByRole("link", { name: "pods/web-1" })).toHaveAttribute(
      "href",
      "/r/pods/default/web-1",
    );
  });
});
