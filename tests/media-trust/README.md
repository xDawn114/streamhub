# Media identity regression checks

From `<workspace>`, run `pwsh -File dev_feature/streamhub/tests/media-trust/Run.ps1`.
The runner snapshots dependencies only from the unified product source into `<build-root>/stage38-tests/media-trust`. Missing dependencies fail the run instead of falling back to a candidate.

The assertions use generated public certificates, temporary profile state and an in-memory HTTP transport. They cover exact duplicate repair, unrelated identities, disabled authorization, profile isolation, state/API disagreement, deletion readback, partial deletion and retry, CSRF, invalid formats and size, cancellation, the real three-second cooperative budget, and the bound-device HTTP handler's authentication/error contract. The HTTP listener is never started. No installed state, real network, Windows certificate store, ACL, desktop or service is accessed.

These checks establish local behavior only. Actual media mutual TLS, first frame, active sessions and device recovery still require installation testing. The separate local-optimization media-gate checks exercise command admission from the compiled product service using an unconstructed test object, without starting its runtime.
