## Summary

<!-- What changed and why -->

## Test plan

- [ ] `./gradlew :server:verify` green
- [ ] `cd ui && npm run test && npm run typecheck && npm run lint` green (UI changes)
- [ ] `ui/dist` rebuilt and committed (UI changes)
- [ ] `ui/openapi.json` + `src/api/schema.d.ts` regenerated (API changes)
