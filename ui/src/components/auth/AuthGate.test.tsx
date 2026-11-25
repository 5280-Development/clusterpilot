import { render, screen } from "@testing-library/react";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { AuthGate } from "./AuthGate";
import { useShell } from "@/stores/shell";

function qc() {
  return new QueryClient({ defaultOptions: { queries: { retry: false } } });
}

function stubMe(status: number, body: unknown = {}) {
  vi.stubGlobal(
    "fetch",
    vi.fn((input: RequestInfo | URL) => {
      const url = input instanceof Request ? input.url : String(input);
      if (url.endsWith("/api/me"))
        return Promise.resolve(
          new Response(JSON.stringify(body), { status }),
        );
      return Promise.resolve(new Response("{}", { status: 200 }));
    }),
  );
}

afterEach(() => {
  vi.unstubAllGlobals();
  useShell.setState({ mode: null });
});

describe("AuthGate", () => {
  it("renders children and marks local mode when unauthenticated is allowed", async () => {
    stubMe(200, { name: null, authenticated: false, authorities: [] });
    render(
      <QueryClientProvider client={qc()}>
        <AuthGate>
          <p>shell</p>
        </AuthGate>
      </QueryClientProvider>,
    );
    expect(await screen.findByText("shell")).toBeInTheDocument();
    expect(useShell.getState().mode).toBe("local");
  });

  it("marks hosted mode when authenticated", async () => {
    stubMe(200, { name: "paul@x.io", authenticated: true, authorities: ["USER"] });
    render(
      <QueryClientProvider client={qc()}>
        <AuthGate>
          <p>shell</p>
        </AuthGate>
      </QueryClientProvider>,
    );
    expect(await screen.findByText("shell")).toBeInTheDocument();
    expect(useShell.getState().mode).toBe("hosted");
  });

  it("shows an SSO sign-in link when /api/me is 401", async () => {
    stubMe(401);
    render(
      <QueryClientProvider client={qc()}>
        <AuthGate>
          <p>shell</p>
        </AuthGate>
      </QueryClientProvider>,
    );
    const link = await screen.findByRole("link", { name: /sign in/i });
    expect(link).toHaveAttribute("href", "/oauth2/authorization/clusterpilot");
    expect(screen.queryByText("shell")).not.toBeInTheDocument();
  });
});
