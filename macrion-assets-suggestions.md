# Candidates for macrion-assets

## Optional OCR language packs (migrated)

Downloadable OCR recognition model generation and release publication now live in [vibhor1102/macrion-assets](https://github.com/vibhor1102/macrion-assets), starting with `recognition-models-1.1.0`.

Keep `recognition-models-1.0.0` available on `vibhor1102/Macrion` so older installed Macrion versions continue downloading cleanly, while keeping the bundled Latin and detection models available offline inside Macrion.

## Prebuilt native libraries for debug builds

`core/smart/detection/src/debug/` contains OpenCV and ncnn headers and binaries for four Android architectures. A versioned archive for each dependency could make provenance, licenses, and upgrades easier to track and shrink new source checkouts.

This depends on a pinned fetch and cache path with verified hashes, matching headers and binaries, and coverage for every supported debug ABI. Verify cold and cached builds before relocating these inputs.

## Standalone diagrams

`documentation/diagrams/` and `docs/public/diagrams/` contain byte-identical copies of the scenario structure and processing diagrams. If the diagrams will be shared across projects, keep one canonical source in the assets repository and have the docs build copy a pinned revision. If the documentation site is their only consumer, keeping one copy under `docs/public/diagrams/` is simpler.

## T3 project icon

`t3.json` uses `smartautoclicker/src/main/ic_smart_auto_clicker-playstore.png` as the T3 project icon. Keep a checkout-local copy available at the configured path. If its editable source is shared through the assets repository, verify that fresh checkouts still provide the PNG T3 expects. The Fastlane icon and screenshots serve storefront metadata.
