import { render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { MemoryRouter } from "react-router";
import { RowActionsMenu } from "./RowActionsMenu";

function qc() {
  return new QueryClient({ defaultOptions: { queries: { retry: false } } });
}

function stub(verdict: unknown = { allowed: true }) {
  vi.stubGlobal(
    "fetch",
    vi.fn((input: RequestInfo | URL) => {
      const url = input instanceof Request ? input.url : String(input);
      if (url.includes("/can-i"))
        return Promise.resolve(
          new Response(JSON.stringify(verdict), { status: 200 }),
        );
      return Promise.resolve(new Response("{}", { status: 200 }));
    }),
  );
}

function renderMenu(protection = "OPEN") {
  return render(
    <QueryClientProvider client={qc()}>
      <MemoryRouter>
        <RowActionsMenu
          context="minikube"
          target={{ kind: "deployments", namespace: "default", name: "web" }}
          protection={protection}
        />
      </MemoryRouter>
    </QueryClientProvider>,
  );
}

describe("RowActionsMenu", () => {
  afterEach(() => vi.unstubAllGlobals());

  it("lists kind verbs and mounts a dialog on select", async () => {
    stub();
    renderMenu();
    await userEvent.click(screen.getByRole("button", { name: /actions/i }));

    const item = await screen.findByText("Scale…");
    await userEvent.click(item);

    expect(await screen.findByRole("dialog")).toBeInTheDocument();
    expect(screen.getByLabelText(/replicas/i)).toBeInTheDocument();
  });

  it("read-only protection disables mutating verbs", async () => {
    stub();
    renderMenu("READ_ONLY");
    await userEvent.click(screen.getByRole("button", { name: /actions/i }));

    const scale = await screen.findByText("Scale…");
    expect(scale.closest("[data-disabled]")).toBeTruthy();
    // read-only viewer stays enabled
    const status = await screen.findByText("Rollout status…");
    expect(status.closest("[data-disabled]")).toBeFalsy();
  });

  it("can-i=false disables the verb with a reason", async () => {
    stub({ allowed: false, reason: "RBAC: no update on deployments" });
    renderMenu();
    await userEvent.click(screen.getByRole("button", { name: /actions/i }));

    const scale = await screen.findByText("Scale…");
    await waitFor(() =>
      expect(scale.closest("[data-disabled]")).toBeTruthy(),
    );
    expect(scale).toHaveAttribute(
      "title",
      expect.stringContaining("RBAC"),
    );
  });
});
