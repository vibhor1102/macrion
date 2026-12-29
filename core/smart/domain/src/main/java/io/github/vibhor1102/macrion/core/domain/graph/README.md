# Compiled Scenario Graph experiment

Room remains authoritative. No app entry point instantiates this backend. The CSG database, runtime plan and editor session are experimental. The existing Room schema, bitmap repository and backup formats are unchanged.

## Sidecar invariants

- Schema 3 checksums the head, including the scenario ID, incarnation, revision, base identity, journal bounds, Room anchor and pending export. A damaged head stops the operation. The derived summary has an independent checksum. Readers use a transaction across base chunks, the journal and overview cursor windows.
- Every save rereads the persisted base and ordered journal under its writer transaction. One checksummed row represents a complete batch. The writer uses the encoded submission for validation and index maintenance. Structural edits validate the final domain objects, so removing a condition can require removing dependent actions in the same batch. A stale revision conflicts even if the requested value already matches. A valid no-op advances neither revision nor journal.
- A usage callback carries the incarnation captured with its runtime plan. A later edit in that incarnation can coexist with usage. Reusing the numeric ID after deletion cannot transfer a run to another scenario.
- Recovery can lose acknowledged edits after corruption. It folds only an intact prefix and repairs summaries and asset ownership transactionally. Rewriting a damaged graph revokes in-place Room export. Preserve damaged databases for inspection. Schema 1 lacks batch boundaries. Schema 2 lacks protected anchors. Upgrade folds readable old graphs and retires old authorization.
- File-backed databases default to FULL synchronization. API 28 and later request WAL and install the preservation handler in the open parameters. Older APIs use a rollback journal. NORMAL has weaker power-loss guarantees. SQLite integrity checks and checksums do not protect against malicious rewriting or rollback of an entire database.

## Room interoperability

Call the gateway outside a Room transaction and supply the application's shared ConditionImageWrites and bitmap deletion function. The publication lock never waits for another publisher. It serializes imports, exports, maintenance and scoped runtime reads. This deliberately limits concurrency while the experiment has no app lifecycle integration. Consume image paths inside the protected read scope.

An export first commits a unique reservation for one CSG revision. Competing writers, deletion and recovery fail while it is pending. Room verifies graph, usage and original image bytes inside its transaction. In-place updates retain child identity and check external references before removal. A new Room scenario gets independent files and remapped child IDs. The two databases commit separately. After a process death, inspect Room before calling abandonInterruptedExport. Abandonment revokes overwrite permission. Reimport to establish a new origin. A new-scenario export may already have committed, so blind retries can duplicate it.

Image publication takes the shared image lock before Room transactions. Cleanup rechecks Room ownership and defers active readers. Call reclaimImages to retry pending cleanup and collect private originals. The private sweep scans verified bases and live graphs, including images that recovery could restore. It visits only folders registered by this store. Old, unregistered private directories and files left before registration or by an interrupted legacy migration can remain. Sidecar reference counts alone never authorize deletion.

## Performance experiment

CompiledScenarioBenchmarkTest normalizes a 120-event seed through the existing editor. It measures distinct renames in rotating order, then independently checks the complete canonical entities, child IDs and nonzero usage after every save. The baseline uses ScenarioDataSource.updateScenario. The targeted Room prototype uses a guarded UPDATE and persistent revision triggers covering all nine tables in a single-scenario test database. CSG uses an editor session with full journal verification and a 12-batch compaction threshold.

The warm sample follows four warm-ups. The reopen sample recreates database handles and configures and checks writers for each save while retaining the draft and expected revision. It does not flush OS caches or measure cold app launch. The legacy editor lacks optimistic conflict detection. The prototype revision covers the entire test database. Neither test creates image files or measures backup, import, export or detector execution. CompiledScenarioPortfolioBenchmarkTest times a separate graph insertion with open databases.

For a product trial, start with incremental Room edits. Scope the revision and incarnation to each scenario, advance revisions on every relevant writer including cascades and usage, and compare the expected token inside the transaction that applies the change. Keep the existing writer for structural edits until they have equivalent validation and cleanup. Measure multi-scenario contention and trigger overhead on that writer before adoption. The prototype lives only in tests.

Robolectric exercises transactions, damaged rows, interrupted publication states and interleavings. Physical power loss, device filesystem behavior and Android process death have not been tested.
