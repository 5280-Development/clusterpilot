import { useTabs } from "./tabs";

describe("tab store", () => {
  beforeEach(() => {
    useTabs.setState({ tabs: [], activeId: null });
  });

  it("opens a tab per kind+namespace, deduplicating", () => {
    const { openTab } = useTabs.getState();
    const a = openTab({ kind: "pods", namespace: "default" });
    openTab({ kind: "pods", namespace: "kube-system" });
    const a2 = openTab({ kind: "pods", namespace: "default" });

    expect(useTabs.getState().tabs).toHaveLength(2);
    expect(a2).toBe(a);
    expect(useTabs.getState().activeId).toBe(a);
  });

  it("retains per-tab namespace scope", () => {
    const { openTab } = useTabs.getState();
    openTab({ kind: "pods", namespace: "default" });
    openTab({ kind: "pods", namespace: "kube-system" });

    const [t1, t2] = useTabs.getState().tabs;
    expect(t1?.namespace).toBe("default");
    expect(t2?.namespace).toBe("kube-system");
  });

  it("pin survives close-others", () => {
    const { openTab, pinTab, closeOthers } = useTabs.getState();
    const keep = openTab({ kind: "pods", namespace: "default" });
    openTab({ kind: "nodes" });
    openTab({ kind: "services" });
    pinTab(keep);

    closeOthers(keep);

    expect(useTabs.getState().tabs.map((t) => t.id)).toEqual([keep]);
  });

  it("closing the active tab activates a neighbor", () => {
    const { openTab, closeTab } = useTabs.getState();
    const a = openTab({ kind: "pods" });
    const b = openTab({ kind: "nodes" });
    useTabs.getState().setActive(b);

    closeTab(b);

    expect(useTabs.getState().activeId).toBe(a);
    expect(useTabs.getState().tabs).toHaveLength(1);
  });
});
