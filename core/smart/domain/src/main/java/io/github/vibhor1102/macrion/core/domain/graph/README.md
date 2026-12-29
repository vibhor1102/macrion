# Compiled Scenario Graph Store (`CSG-v1`) — Experimental Architecture

Opt-in, zero-production-default storage and in-memory graph prototype exploring a clean break from Klick'r's inherited 9-table sparse relational schema.

## How This Differs From Prior Drafts (#115–118, #123/#124)

- **#115 / #117**: Batch/multi-row SQL writes over the existing 9 sparse tables.
- **#116 / #124**: Streaming JSON/ZIP backup import/export and CAS backup containers.
- **#118**: SQL projection query over the existing normalized tables for home overviews.
- **#123**: Bitmap decode deduplication cache.
- **This PR (`CSG-v1`)**: Replaces the persistence and in-memory representation itself with a compact versioned binary compiled graph, Structure-of-Arrays (SoA) dense primitive columns, CSR adjacency lists, interned string pool, immutable structural-sharing snapshots, lazy materialization, append-only CRC32-protected delta logs, and a 3-table sidecar SQLite store (`csg_scenario`, `csg_delta`, `csg_asset_ref`).

## Key Components

| File | Responsibility |
|---|---|
| `BinaryCodec.kt` | Zero-reflection little-endian binary reader/writer, varint/zigzag, CRC32, bounds-checked error reporting (`CsgCorruptException`). |
| `CompiledScenarioGraph.kt` | `StringPool`, `ScenarioSummaryHeader`, SoA + CSR compiled tables (`CompiledEvents`, `CompiledConditions`, `CompiledActions`, extras/toggles/split items/counters/folders), `RuntimeGraphIndex`, `CompiledScenarioSnapshot`, `LazyScenarioHandle`. |
| `ClickDatabaseBridge.kt` | 100% lossless bidirectional compiler/materializer between Room's `ClickDatabase` (`CompleteScenario`) and `CompiledScenarioSnapshot`, plus lazy per-event/condition/action materialization. |
| `ScenarioDelta.kt` | Compact binary delta frames (`CSD1`) with CRC32, structural-sharing patch application, cascade delete (`RemoveEvent` -> toggles + `SET NULL` condition refs), safe reorder, and usage tracking. |
| `CompiledScenarioStore.kt` | Opt-in 3-table WAL SQLite sidecar store with single-row delta commits, automatic compaction, batched content-addressed asset ref counting, `reconcileAssetRefs`, `healthCheck`, `synchronousMode` (`NORMAL`/`FULL`), `ReentrantReadWriteLock`, schema downgrade guard, and transparent SQL/byte metrics. |
| `CompiledRuntimePlan.kt` | Direct compiled runtime execution view built straight from SoA + CSR arrays with zero full `Event`/`Condition`/`Action` object-tree reconstruction; exposes `ReactiveGraphDescriptor` matching #120/#130's dense slot, inverted index, and reachability bitset contract. |
| `CompiledScenarioBackend.kt` | Opt-in alternative backend gateway (`ROOM_DEFAULT` vs `CSG_OPT_IN`) wiring overview, lazy `EditorGraphSession` delta commits, and direct `CompiledRuntimePlan` start-scenario paths with an explicit isolated import/export/rollback boundary and **zero dual-writes**. |

## Extended Benchmarks: Portfolio, Compaction, WAL Sync & #117 Comparison

Measured via `CompiledScenarioPortfolioBenchmarkTest`:

| Benchmark | Baseline (ms) | CSG-v1 (ms) | Speedup | Notes |
|---|---:|---:|---:|---|
| Portfolio 200 scenarios overview (cold) | 178.92 | 10.59 | **16.9×** | Room: 736 KiB vs CSG: 432 KiB |
| Portfolio 200 scenarios overview (warm) | 49.82 | 1.47 | **34.0×** | 1 SQL, `summary_blob` only |
| 100 edits + 3 compactions (NORMAL sync, 120 ev) | 16,140.1 (est) | 46.69 | **345.7×** | 3 full compactions included |
| 100 edits + 3 compactions (FULL fsync, 120 ev) | 16,140.1 (est) | 38.69 | **417.1×** | 3 full compactions included |
| Start-run runtime plan (120 ev, zero obj tree) | 12.94 | 2.27 | **5.7×** | Direct `ReactiveGraphDescriptor` for #120/#130 |
| Import 250 ev: Room std vs CSG putSnapshot | 140.90 | 7.61 | **18.5×** | Single BLOB write |
| Import 250 ev: #117 multi-row vs CSG putSnapshot | 20.18 | 7.61 | **2.7×** | 1 BLOB vs multi-row SQL |

## Matched Real Room/SQLite (WAL) vs CSG-v1 Benchmark

Measured via `CompiledScenarioBenchmarkTest` on identical synthetic scenarios (Small: 5 ev / 10 cond / 15 act; Large: 120 ev / 360 cond / 480 act; Pathological: 250 ev / 1,000 cond / 1,000 act) using real on-disk WAL SQLite databases (`ClickDatabase` vs `CompiledScenarioStore`).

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

## Safety, Compatibility & Phased Migration Strategy

No existing `ClickDatabase` (v35) schema, DAO, backup format, or production default is modified.

1. **Phase 1 — Shadow Read/Write Verification (opt-in)**: Dual-write compiled snapshots into `CompiledScenarioStore` alongside Room behind a debug/settings flag; run periodic CRC and `CompleteScenario` equality audits.
2. **Phase 2 — Read Acceleration**: Serve home-screen overviews from `summary_blob` and run startup from `CompiledScenarioSnapshot` + `RuntimeGraphIndex` with automatic fallback to Room on any `CsgCorruptException`.
3. **Phase 3 — Incremental Delta Editing**: Wire editor field edits directly to `ScenarioDelta` frames; compact automatically when delta count or size crosses threshold.
4. **Phase 4 — Export & Backup Convergence**: Use `CSG1` blobs inside future backup formats while preserving lossless `exportToClickDatabase` and legacy Klick'r v1 import compatibility.
