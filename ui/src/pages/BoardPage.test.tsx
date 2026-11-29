import { render, screen, within } from "@testing-library/react";
import { MemoryRouter } from "react-router";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { BoardPage } from "./BoardPage";
import { useShell } from "@/stores/shell";

function jsonResponse(body: unknown, status = 200) {
  return Promise.resolve(new Response(JSON.stringify(body), { status }));
}

const CLUSTERS = [
  { id: "1", context: "minikube", status: "CONNECTED", protection: "OPEN" },
  { id: "2", context: "prod", status: "DISCONNECTED", protection: "OPEN" },
  { id: "3", context: "staging", status: "CONNECTED", protection: "READ_ONLY" },
  { id: "4", context: "recon", status: "RECONNECTING", protection: "OPEN" },
];

const HEALTH_MINI = {
  kinds: [
    { kind: "pods", total: 8, healthy: 8, unhealthy: 0, eventsByType: { Normal: 12 } },
    { kind: "deployments", total: 2, healthy: 2, unhealthy: 0, eventsByType: {} },
  ],
  sections: [],
};

const HEALTH_STAGING = {
  kinds: [
    { kind: "pods", total: 5, healthy: 3, unhealthy: 2, eventsByType: { Warning: 4 } },
  ],
  sections: [],
};

type HealthMap = Record<string, { body: unknown; status?: number; defer?: boolean }>;

function stubFetch(clusters: unknown[], health: HealthMap) {
  vi.stubGlobal(
    "fetch",
    vi.fn((input: RequestInfo | URL) => {
      const url = input instanceof Request ? input.url : String(input);
      if (url.endsWith("/api/clusters")) return jsonResponse(clusters);
      const m = url.match(/\/api\/clusters\/([^/]+)\/health/);
      if (m) {
        const h = health[decodeURIComponent(m[1] ?? "")];
        if (h?.defer) return new Promise<Response>(() => {});
        if (h) return jsonResponse(h.body, h.status ?? 200);
      }
      return jsonResponse({}, 404);
    }),
  );
}

function renderBoard() {
  const qc = new QueryClient({
    defaultOptions: { queries: { retry: false } },
  });
  return render(
    <QueryClientProvider client={qc}>
      <MemoryRouter>
        <BoardPage />
      </MemoryRouter>
    </QueryClientProvider>,
  );
}

describe("BoardPage", () => {
  beforeEach(() => {
    useShell.setState({ context: null, namespace: null, globalFilter: "" });
  });

  afterEach(() => vi.unstubAllGlobals());

  it("renders a card per CONNECTED context only, in list order", async () => {
    stubFetch(CLUSTERS, { minikube: { body: HEALTH_MINI }, staging: { body: HEALTH_STAGING } });
    renderBoard();

    const mini = await screen.findByTestId("board-card-minikube");
    const staging = await screen.findByTestId("board-card-staging");
    expect(mini.compareDocumentPosition(staging)).toBe(
      Node.DOCUMENT_POSITION_FOLLOWING,
    );
    expect(screen.queryByTestId("board-card-prod")).not.toBeInTheDocument();
    expect(screen.queryByTestId("board-card-recon")).not.toBeInTheDocument();
  });

  it("each card shows its own context's kind counts", async () => {
    stubFetch(CLUSTERS, { minikube: { body: HEALTH_MINI }, staging: { body: HEALTH_STAGING } });
    renderBoard();

    const mini = await screen.findByTestId("board-card-minikube");
    expect(within(mini).getByText("8 healthy")).toBeInTheDocument();
    expect(within(mini).getByText("12 Normal")).toBeInTheDocument();

    const staging = await screen.findByTestId("board-card-staging");
    expect(within(staging).getByText("3 healthy")).toBeInTheDocument();
    expect(within(staging).getByText("2 unhealthy")).toBeInTheDocument();
    expect(within(staging).getByText("4 Warning")).toBeInTheDocument();
  });

  it("card header shows context name, status, and links to /health", async () => {
    stubFetch(CLUSTERS, { minikube: { body: HEALTH_MINI }, staging: { body: HEALTH_STAGING } });
    renderBoard();

    const mini = await screen.findByTestId("board-card-minikube");
    expect(within(mini).getByText("minikube")).toBeInTheDocument();
    expect(within(mini).getByText("CONNECTED")).toBeInTheDocument();
    const link = within(mini).getByRole("link", { name: /minikube/ });
    expect(link).toHaveAttribute("href", "/health");
  });

  it("a failed context fetch shows an error in its card only", async () => {
    stubFetch(CLUSTERS, {
      minikube: { body: HEALTH_MINI },
      staging: { body: { error: "boom" }, status: 500 },
    });
    renderBoard();

    const staging = await screen.findByTestId("board-card-staging");
    expect(
      await within(staging).findByText(/failed|error/i),
    ).toBeInTheDocument();

    const mini = await screen.findByTestId("board-card-minikube");
    expect(within(mini).getByText("8 healthy")).toBeInTheDocument();
    expect(within(mini).queryByText(/failed|error/i)).not.toBeInTheDocument();
  });

  it("pending fetch shows a loading skeleton inside that card", async () => {
    stubFetch(CLUSTERS, {
      minikube: { body: HEALTH_MINI },
      staging: { body: HEALTH_STAGING, defer: true },
    });
    renderBoard();

    const staging = await screen.findByTestId("board-card-staging");
    expect(
      await within(staging).findByTestId("card-skeleton"),
    ).toBeInTheDocument();

    const mini = await screen.findByTestId("board-card-minikube");
    expect(within(mini).getByText("8 healthy")).toBeInTheDocument();
    expect(within(mini).queryByTestId("card-skeleton")).not.toBeInTheDocument();
  });

  it("no connected contexts renders an empty state and zero cards", async () => {
    stubFetch(
      [{ id: "1", context: "prod", status: "DISCONNECTED", protection: "OPEN" }],
      {},
    );
    renderBoard();

    expect(
      await screen.findByText(/no connected clusters/i),
    ).toBeInTheDocument();
    expect(screen.queryByTestId(/^board-card-/)).not.toBeInTheDocument();
  });
});
