# Compiled Scenario Graph Store

This is a standalone experiment for a versioned binary graph, compact edits, and runtime projections. Macrion continues to open, edit, run, and back up scenarios through its existing Room and bitmap paths. The gateway and runtime descriptor have no app wiring at this commit.

## Storage and recovery

- CSG1 is the serialized graph format. Sidecar schema 2 stores small scenario heads separately from graph blobs. A transaction reads the head, base, and journal together. Opening an editor initially reads only its summary. The first graph read decodes the whole compiled snapshot, then materializes the requested event.
- A save checks the scenario incarnation and logical revision, validates the serialized batch, and commits it as one row. The batch checksum covers its scenario, incarnation, base version, and sequence as well as all operations. Compaction folds only complete batches. Recovery restores the intact prefix, repairs summaries and image counts in the same transaction, and invalidates old editor revisions. Recovery of damaged storage can discard whole acknowledged batches.
- Sidecar schema 1 did not record batch boundaries or Room origin. The migration folds readable, contiguous old journals into bases. A damaged journal aborts migration and leaves the old database available. The migration cannot infer the origin or repair semantic damage already accepted by schema 1.
- File-backed SQLite uses FULL synchronization by default. API 28 and later configure WAL and sync at open. Older APIs use the rollback journal with one writable connection. Reads use a read-only transaction where supported and a non-exclusive transaction on older APIs. The NORMAL option can lose an acknowledged transaction after a system or power failure.
- Image counts are scoped to CSG references. Room imports copy image originals into the sidecar namespace before publishing the graph. Export as new publishes independent Room-compatible filenames and allocates fresh Room IDs for every child. CSG copy and rollback never unlink originals. This experiment has no file sweeper. Interrupted publication can leave unreferenced image copies.
- In-place exports check a fingerprint of the full Room graph and usage inside the Room transaction. They retain existing child IDs, protect cross-scenario references, and verify the persisted result. Room and CSG commit separately. If the process dies before the sidecar records a successful in-place export, retrying the same snapshot recognizes the existing Room result. A later conflicting edit requires resolving the divergence or exporting as a new scenario.
- The native and Klick’r backup readers and writers are unchanged. This experiment does not add a CSG backup container. New Room exports use the baseline image filenames so resulting Room scenarios can follow the existing backup workflow.

## Matched verification benchmarks

`CompiledScenarioBenchmarkTest` times the same distinct renames through the baseline Room editor save, a targeted Room compare-and-update transaction, and the CSG editor session. It verifies matching persisted graphs and effective writer sync settings, rotates execution order, and includes CSG compactions. The targeted Room measurement is the practical comparison for a targeted storage edit. The baseline editor measurement includes the work its actual save path performs.

`CompiledScenarioPortfolioBenchmarkTest` stores the same complete entities in Room and CSG with open databases and verifies the persisted graphs. Whole-app startup, user-visible preview timelines, filesystem backup, and power-loss durability are outside these timings.

One focused local Robolectric run on a 120-event fixture measured 36 saves at 8,539.89 ms through the baseline Room editor, 29.37 ms through targeted Room updates, and 57.10 ms through CSG including three compactions. The graph insertion comparison measured 135.86 ms for Room and 5.25 ms for CSG. These are host measurements of the specified operations.

## Historical portfolio microbenchmarks (original draft)

These numbers predate the durability and parity fixes. The 100-edit Room times extrapolated 20 saves. The #117 row used a local partial bulk-insert helper. The runtime and overview rows timed different outputs, and the FULL label did not verify the writer connection.

| Benchmark | Baseline (ms) | CSG-v1 (ms) | Speedup | Notes |
|---|---:|---:|---:|---|
| Portfolio 200 scenarios overview (cold) | 178.92 | 10.59 | **16.9×** | Room: 736 KiB vs CSG: 432 KiB |
| Portfolio 200 scenarios overview (warm) | 49.82 | 1.47 | **34.0×** | 1 SQL, `summary_blob` only |
| 100 edits + 3 compactions (NORMAL sync, 120 ev) | 16,140.1 (est) | 46.69 | **345.7×** | 3 full compactions included |
| 100 edits + 3 compactions (FULL fsync, 120 ev) | 16,140.1 (est) | 38.69 | **417.1×** | 3 full compactions included |
| Start-run runtime plan (120 ev, zero obj tree) | 12.94 | 2.27 | **5.7×** | Direct `ReactiveGraphDescriptor` for #120/#130 |
| Import 250 ev: Room std vs CSG putSnapshot | 140.90 | 7.61 | **18.5×** | Single BLOB write |
| Import 250 ev: #117 multi-row vs CSG putSnapshot | 20.18 | 7.61 | **2.7×** | 1 BLOB vs multi-row SQL |

## Historical operation microbenchmarks (original draft)

The original tests used on-disk SQLite and synthetic scenarios. Several rows timed different work. The edit row repeated the same final name, and CSG could defer replay and validation. The lazy row compared one materialized event with a full Room load. Statement and byte counts were recorded at the application layer. Use these rows for historical context only.

| Profile | Operation | Room (ms) | CSG-v1 (ms) | Speedup | Notes |
|---|---|---:|---:|---:|---|
| Small | Overview (cold) | 88.22 | 7.51 | **11.8×** | 1 SQL, 87 B read |
| Small | Overview (warm) | 8.00 | 0.32 | **25.2×** | summary_blob only |
| Small | Full load + domain/index | 13.71 | 0.88 | **15.6×** | SoA + CSR, zero NULL cols |
| Small | Lazy open + event[0] | 13.71 | 1.33 | **10.3×** | vs Room full load |
| Small | Single edit + save | 52.99 | 0.95 | **55.8×** | 3 SQL/edit, 28 B/edit |
| Small | Copy scenario | 51.62 | 4.00 | **12.9×** | 7 SQL vs 9-table clone |
| Small | Delete + orphan check | 10.02 | 2.13 | **4.7×** | 9 SQL, O(1) ref counts |
| Small | On-disk DB size | 112 KiB | 32 KiB | **3.5× smaller** | raw CSG1 blob: 1 KiB |
| Large | Overview (cold) | 23.40 | 4.77 | **4.9×** | 1 SQL, 89 B read |
| Large | Overview (warm) | 15.41 | 0.23 | **68.1×** | summary_blob only |
| Large | Full load + domain/index | 28.19 | 2.29 | **12.3×** | SoA + CSR, zero NULL cols |
| Large | Lazy open + event[0] | 28.19 | 2.15 | **13.1×** | vs Room full load |
| Large | Single edit + save | 295.58 | 0.28 | **1,048.5×** | 3 SQL/edit, 28 B/edit |
| Large | Copy scenario | 264.35 | 5.91 | **44.8×** | 27 SQL vs 9-table clone |
| Large | Delete + orphan check | 8.83 | 2.56 | **3.4×** | 29 SQL, O(1) ref counts |
| Large | On-disk DB size | 236 KiB | 84 KiB | **2.8× smaller** | raw CSG1 blob: 55 KiB |
| Pathological | Overview (cold) | 16.98 | 4.97 | **3.4×** | 1 SQL, 98 B read |
| Pathological | Overview (warm) | 12.53 | 0.06 | **215.4×** | summary_blob only |
| Pathological | Full load + domain/index | 37.16 | 2.22 | **16.7×** | SoA + CSR, zero NULL cols |
| Pathological | Lazy open + event[0] | 37.16 | 1.46 | **25.5×** | vs Room full load |
| Pathological | Single edit + save | 221.24 | 0.23 | **964.2×** | 3 SQL/edit, 28 B/edit |
| Pathological | Copy scenario | 249.32 | 6.30 | **39.6×** | 35 SQL vs 9-table clone |
| Pathological | Delete + orphan check | 20.13 | 2.32 | **8.7×** | 37 SQL, O(1) ref counts |
| Pathological | On-disk DB size | 408 KiB | 164 KiB | **2.5× smaller** | raw CSG1 blob: 133 KiB |
