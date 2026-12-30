#ifndef MACRION_TILE_WAVE_RUNTIME_HPP
#define MACRION_TILE_WAVE_RUNTIME_HPP

#include <algorithm>
#include <array>
#include <cstdint>
#include <functional>
#include <vector>

#include "tile_wave_arena.hpp"

namespace smartautoclicker {

    enum class WaveQueryType : int {
        Color = 0,
        Image = 1,
        Text = 2,
        Number = 3,
    };

    enum class WaveEventOperator : int {
        And = 0,
        Or = 1,
    };

    struct WaveQueryDescriptor {
        WaveQueryType type = WaveQueryType::Color;
        uint64_t targetDigest = 0;
        std::string targetKey;
        std::array<double, 3> targetRgb = {0.0, 0.0, 0.0};
        RoiRect roi{};
        int threshold = 0;
        int targetWidth = 0;
        int targetHeight = 0;
        bool decisionOnly = false;
        int marginPx = 0; // 0 for Color/Image, 2 for OCR
    };

    struct WaveConditionRef {
        int queryIndex = -1;
        bool negated = false;
    };

    struct WaveEventDescriptor {
        WaveEventOperator op = WaveEventOperator::And;
        std::vector<WaveConditionRef> conditions;
        bool requireAllConditions = false; // true when caller needs full per-condition metadata
    };

    enum class WaveEventState : int {
        Undecided = 0,
        Matched = 1,
        Rejected = 2,
    };

    struct TileWaveMetrics {
        size_t totalQueries = 0;
        size_t uniqueSlots = 0;
        size_t cseDeduplicated = 0;
        size_t wave0CacheHits = 0;
        size_t wave1ColorEval = 0;
        size_t wave1ColorSkipped = 0;
        size_t wave2ImageEval = 0;
        size_t wave2ImageSkipped = 0;
        size_t wave3OcrEval = 0;
        size_t wave3OcrSkipped = 0;
        size_t dirtyTilesChecked = 0;
        size_t dirtyTilesModified = 0;
        size_t bytesCompared = 0;
        size_t shortCircuitedEvents = 0;
        bool cancelled = false;
        bool usedIncrementalDirty = false;
    };

    /**
     * Demand-driven, cross-event wave scheduler with canonical CSE slot sharing
     * and immediate AND/OR short-circuit propagation.
     *
     * Execution order:
     *   Wave 0: Zero-cost byte-exact clean-ROI outcome cache resolution
     *   Wave 1: Demanded COLOR slots (shared ExactRgbTileSumCache; early-exit if decisionOnly)
     *   Wave 2: Demanded IMAGE slots (template matcher / adaptive HSV verifier)
     *   Wave 3: Demanded TEXT/NUMBER slots (only if owning event is STILL undecided)
     *
     * Cancellation aborts cleanly between slots; it never commits the cancelled slot
     * or returns a partial batch as valid (earlier completed slots in the same wave
     * are already valid for the current frame epoch).
     */
    class TileWaveScheduler {
    public:
        using QueryEvaluator = std::function<WaveOutcomeRecord(int queryIndex, const WaveQueryDescriptor& q, TileWaveMode mode)>;

        static bool execute(
                TileWaveArena& arena,
                TileWaveMode mode,
                const std::vector<WaveQueryDescriptor>& queries,
                const std::vector<WaveEventDescriptor>& events,
                const CancelToken* cancelToken,
                const QueryEvaluator& evaluator,
                std::vector<WaveOutcomeRecord>& outResults,
                std::vector<WaveEventState>& outEventStates,
                TileWaveMetrics& outMetrics
        ) {
            outMetrics = TileWaveMetrics{};
            outMetrics.totalQueries = queries.size();
            outResults.assign(queries.size(), WaveOutcomeRecord{});
            outEventStates.assign(events.size(), WaveEventState::Undecided);

            if (queries.empty() || events.empty()) {
                return true;
            }
            if (cancelToken && cancelToken->isCancelled()) {
                outMetrics.cancelled = true;
                return false;
            }

            // Build canonical CSE keys and map identical queries to a single slot.
            std::vector<WaveOutcomeKey> keys(queries.size());
            std::vector<int> queryToSlot(queries.size(), -1);
            std::vector<int> slotRepresentative;
            std::unordered_map<WaveOutcomeKey, int, WaveOutcomeKeyHasher> keyToSlot;
            const uint64_t queryRev = arena.currentStamp().queryRevision;

            for (size_t i = 0; i < queries.size(); ++i) {
                const WaveQueryDescriptor& q = queries[i];
                WaveOutcomeKey key{};
                key.queryType = static_cast<int>(q.type);
                key.targetDigest = q.targetDigest;
                key.targetKey = q.targetKey;
                key.targetRgb = q.targetRgb;
                key.roi = q.roi;
                key.threshold = q.threshold;
                key.targetWidth = q.targetWidth;
                key.targetHeight = q.targetHeight;
                // In ExactFull mode, never downgrade a query to decisionOnly semantics.
                key.decisionOnly = (mode == TileWaveMode::ExactFull) ? false : q.decisionOnly;
                key.modeTag = static_cast<int>(mode);
                key.marginPx = q.marginPx;
                key.queryRevision = queryRev;
                keys[i] = key;

                auto it = keyToSlot.find(key);
                if (it == keyToSlot.end()) {
                    const int slotId = static_cast<int>(slotRepresentative.size());
                    keyToSlot.emplace(key, slotId);
                    slotRepresentative.push_back(static_cast<int>(i));
                    queryToSlot[i] = slotId;
                } else {
                    queryToSlot[i] = it->second;
                    ++outMetrics.cseDeduplicated;
                }
            }

            const size_t numSlots = slotRepresentative.size();
            outMetrics.uniqueSlots = numSlots;

            // Build event -> slot adjacency and slot -> events reverse index.
            std::vector<int> slotDemand(numSlots, 0);
            std::vector<bool> slotResolved(numSlots, false);
            std::vector<bool> slotDetected(numSlots, false);
            std::vector<WaveOutcomeRecord> slotResults(numSlots);
            std::vector<std::vector<int>> slotToEvents(numSlots);
            std::vector<int> eventRemaining(events.size(), 0);
            std::vector<bool> eventDecided(events.size(), false);

            for (size_t evIdx = 0; evIdx < events.size(); ++evIdx) {
                const WaveEventDescriptor& ev = events[evIdx];
                if (ev.conditions.empty()) {
                    outEventStates[evIdx] = (ev.op == WaveEventOperator::And)
                            ? WaveEventState::Matched
                            : WaveEventState::Rejected;
                    eventDecided[evIdx] = true;
                    continue;
                }
                eventRemaining[evIdx] = static_cast<int>(ev.conditions.size());
                for (const WaveConditionRef& ref : ev.conditions) {
                    if (ref.queryIndex < 0 || static_cast<size_t>(ref.queryIndex) >= queries.size()) {
                        // Fail closed on invalid condition references.
                        return false;
                    }
                    const int slotId = queryToSlot[static_cast<size_t>(ref.queryIndex)];
                    slotDemand[slotId]++;
                    slotToEvents[slotId].push_back(static_cast<int>(evIdx));
                }
            }

            auto propagateSlot = [&](int slotId, bool rawDetected) {
                slotResolved[slotId] = true;
                slotDetected[slotId] = rawDetected;

                for (int evIdx : slotToEvents[slotId]) {
                    if (eventDecided[evIdx]) continue;
                    const WaveEventDescriptor& ev = events[evIdx];

                    // Recompute event progress accurately when a slot finishes (handles duplicate refs in same event).
                    int remaining = 0;
                    bool shortCircuitMatch = false;
                    bool shortCircuitReject = false;

                    for (const WaveConditionRef& ref : ev.conditions) {
                        if (ref.queryIndex < 0 || static_cast<size_t>(ref.queryIndex) >= queries.size()) continue;
                        const int s = queryToSlot[static_cast<size_t>(ref.queryIndex)];
                        if (!slotResolved[s]) {
                            ++remaining;
                            continue;
                        }
                        const bool condOk = ref.negated ? !slotDetected[s] : slotDetected[s];
                        if (ev.op == WaveEventOperator::And && !condOk) {
                            shortCircuitReject = true;
                        } else if (ev.op == WaveEventOperator::Or && condOk) {
                            shortCircuitMatch = true;
                        }
                    }

                    eventRemaining[evIdx] = remaining;
                    if (shortCircuitReject) {
                        outEventStates[evIdx] = WaveEventState::Rejected;
                        if (!ev.requireAllConditions) {
                            eventDecided[evIdx] = true;
                            if (remaining > 0) ++outMetrics.shortCircuitedEvents;
                            for (const WaveConditionRef& ref : ev.conditions) {
                                if (ref.queryIndex < 0 || static_cast<size_t>(ref.queryIndex) >= queries.size()) continue;
                                const int s = queryToSlot[static_cast<size_t>(ref.queryIndex)];
                                if (!slotResolved[s] && slotDemand[s] > 0) {
                                    --slotDemand[s];
                                }
                            }
                        } else if (remaining == 0) {
                            eventDecided[evIdx] = true;
                        }
                    } else if (shortCircuitMatch) {
                        outEventStates[evIdx] = WaveEventState::Matched;
                        if (!ev.requireAllConditions) {
                            eventDecided[evIdx] = true;
                            if (remaining > 0) ++outMetrics.shortCircuitedEvents;
                            for (const WaveConditionRef& ref : ev.conditions) {
                                if (ref.queryIndex < 0 || static_cast<size_t>(ref.queryIndex) >= queries.size()) continue;
                                const int s = queryToSlot[static_cast<size_t>(ref.queryIndex)];
                                if (!slotResolved[s] && slotDemand[s] > 0) {
                                    --slotDemand[s];
                                }
                            }
                        } else if (remaining == 0) {
                            eventDecided[evIdx] = true;
                        }
                    } else if (remaining == 0) {
                        outEventStates[evIdx] = (ev.op == WaveEventOperator::And)
                                ? WaveEventState::Matched
                                : WaveEventState::Rejected;
                        eventDecided[evIdx] = true;
                    }
                }
            };

            // Wave 0 uses monotonic arena.currentEpoch() to skip per-tile reset scans.

            // --- WAVE 0: Byte-Exact Clean-ROI Cache Resolution ---
            std::vector<TileCheckSummary> slotTileCheck(numSlots);
            for (size_t s = 0; s < numSlots; ++s) {
                if (cancelToken && cancelToken->isCancelled()) {
                    outMetrics.cancelled = true;
                    return false;
                }
                if (slotDemand[s] <= 0) continue;

                const int qIdx = slotRepresentative[s];
                const WaveQueryDescriptor& q = queries[static_cast<size_t>(qIdx)];
                const int effectiveMargin = (q.type == WaveQueryType::Text || q.type == WaveQueryType::Number)
                        ? std::max(q.marginPx, 2)
                        : q.marginPx;
                const TileCheckSummary check = arena.checkAndUpdateRoi(q.roi, effectiveMargin);
                slotTileCheck[s] = check;
                outMetrics.dirtyTilesChecked += check.tilesChecked;
                outMetrics.dirtyTilesModified += check.tilesDirty;
                outMetrics.bytesCompared += check.bytesCompared;

                if (check.valid) {
                    const WaveOutcomeRecord* cached = arena.lookupOutcome(keys[qIdx], check.maxModifiedFrameId);
                    if (cached != nullptr) {
                        slotResults[s] = *cached;
                        ++outMetrics.wave0CacheHits;
                        propagateSlot(static_cast<int>(s), cached->detected);
                    }
                }
            }

            // Helper to execute a single wave by query type.
            auto runWave = [&](WaveQueryType targetType, size_t& evalCounter, size_t& skipCounter) -> bool {
                for (size_t s = 0; s < numSlots; ++s) {
                    if (cancelToken && cancelToken->isCancelled()) {
                        outMetrics.cancelled = true;
                        return false;
                    }
                    if (slotResolved[s]) continue;

                    const int qIdx = slotRepresentative[s];
                    const WaveQueryDescriptor& q = queries[static_cast<size_t>(qIdx)];
                    if (q.type != targetType) continue;

                    if (slotDemand[s] <= 0) {
                        ++skipCounter;
                        continue;
                    }

                    WaveOutcomeRecord rec{};
                    if (q.type == WaveQueryType::Color && mode != TileWaveMode::Baseline) {
                        const bool useEarlyExit = (mode == TileWaveMode::DecisionOnly ||
                                                   mode == TileWaveMode::ApproxFastVision) &&
                                                  keys[qIdx].decisionOnly;
                        const ColorMatchEvalResult c = arena.evaluateColor(
                                q.roi, q.targetRgb, q.threshold, useEarlyExit);
                        if (c.valid) {
                            rec.valid = true;
                            rec.detected = c.detected;
                            rec.diff = c.diff;
                            rec.centerX = q.roi.x + q.roi.width / 2;
                            rec.centerY = q.roi.y + q.roi.height / 2;
                            rec.width = q.roi.width;
                            rec.height = q.roi.height;
                            rec.confidence = c.detected ? 1.0 : 0.0;
                        } else if (evaluator) {
                            rec = evaluator(qIdx, q, mode);
                        }
                    } else if (evaluator) {
                        rec = evaluator(qIdx, q, mode);
                    }

                    if (cancelToken && cancelToken->isCancelled()) {
                        outMetrics.cancelled = true;
                        return false;
                    }

                    ++evalCounter;
                    slotResults[s] = rec;
                    if (rec.valid && slotTileCheck[s].valid && !slotTileCheck[s].budgetExhausted) {
                        arena.storeOutcome(keys[qIdx], rec);
                    }
                    propagateSlot(static_cast<int>(s), rec.detected);
                }
                return true;
            };

            // --- WAVE 1: Color ---
            if (!runWave(WaveQueryType::Color, outMetrics.wave1ColorEval, outMetrics.wave1ColorSkipped)) {
                return false;
            }
            // --- WAVE 2: Image / Template ---
            if (!runWave(WaveQueryType::Image, outMetrics.wave2ImageEval, outMetrics.wave2ImageSkipped)) {
                return false;
            }
            // --- WAVE 3: Demand-Only OCR (Text & Number) ---
            if (!runWave(WaveQueryType::Text, outMetrics.wave3OcrEval, outMetrics.wave3OcrSkipped)) {
                return false;
            }
            if (!runWave(WaveQueryType::Number, outMetrics.wave3OcrEval, outMetrics.wave3OcrSkipped)) {
                return false;
            }

            // Scatter canonical slot results back to every query index.
            for (size_t i = 0; i < queries.size(); ++i) {
                const int s = queryToSlot[i];
                if (s >= 0 && slotResolved[s]) {
                    outResults[i] = slotResults[s];
                }
            }

            return true;
        }
    };

} // namespace smartautoclicker

#endif // MACRION_TILE_WAVE_RUNTIME_HPP
