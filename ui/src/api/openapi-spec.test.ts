import { readFileSync } from "node:fs";
import { resolve } from "node:path";

const spec = JSON.parse(
  readFileSync(resolve(__dirname, "../../openapi.json"), "utf-8"),
) as {
  openapi: string;
  paths: Record<string, Record<string, { responses?: unknown }>>;
};

describe("committed openapi.json", () => {
  it("is an OpenAPI 3.1 document", () => {
    expect(spec.openapi).toMatch(/^3\.1/);
  });

  it("contains the full API surface (>= 60 paths)", () => {
    expect(Object.keys(spec.paths).length).toBeGreaterThanOrEqual(60);
  });

  it("documents responses for every operation", () => {
    for (const [path, ops] of Object.entries(spec.paths)) {
      for (const [method, op] of Object.entries(ops)) {
        expect(
          op.responses,
          `${method.toUpperCase()} ${path} missing responses`,
        ).toBeDefined();
      }
    }
  });
});
