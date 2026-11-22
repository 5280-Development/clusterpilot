import { verbsFor, isMutatingVerb } from "./verbs";

describe("verb registry", () => {
  it("pods get attach/debug/copy/delete menu items", () => {
    const ids = verbsFor("pods").map((v) => v.id);
    expect(ids).toContain("attach");
    expect(ids).toContain("debug");
    expect(ids).toContain("copy");
    expect(ids).toContain("delete");
  });

  it("nodes get lifecycle verbs", () => {
    const ids = verbsFor("nodes").map((v) => v.id);
    expect(ids).toContain("cordon");
    expect(ids).toContain("uncordon");
    expect(ids).toContain("drain");
    expect(ids).toContain("taints");
  });

  it("workloads get rollout + mutation verbs", () => {
    const ids = verbsFor("deployments").map((v) => v.id);
    for (const v of [
      "scale",
      "restart",
      "set-image",
      "autoscale",
      "expose",
      "rollout-pause",
      "rollout-resume",
      "rollout-undo",
      "rollout-status",
      "rollout-history",
    ]) {
      expect(ids, v).toContain(v);
    }
  });

  it("csrs get certificate verbs", () => {
    const ids = verbsFor("certificatesigningrequests").map((v) => v.id);
    expect(ids).toContain("csr-approve");
    expect(ids).toContain("csr-deny");
  });

  it("every kind gets metadata editors", () => {
    for (const kind of ["pods", "nodes", "deployments", "configmaps"]) {
      const ids = verbsFor(kind).map((v) => v.id);
      expect(ids).toContain("edit-labels");
      expect(ids).toContain("edit-annotations");
    }
  });

  it("read verbs are not mutating; write verbs are", () => {
    expect(isMutatingVerb("rollout-status")).toBe(false);
    expect(isMutatingVerb("rollout-history")).toBe(false);
    expect(isMutatingVerb("scale")).toBe(true);
    expect(isMutatingVerb("drain")).toBe(true);
  });
});
