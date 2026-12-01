# Candidates for macrion-assets

## Optional OCR language packs

The release workflow builds downloadable recognition models from `scripts/ocr-models/`. These archives have their own version and are fetched on demand, so they fit a separate release repository. Move the generator and publication workflow with the archives if one repository will own that release process.

Installed Macrion versions use a fixed GitHub release URL. Keep those releases available at their current URLs and verify downloads and checksums in a new app build before changing the host. Keep the bundled models and recognition fixtures available to ordinary builds and tests offline.

## Prebuilt native libraries for debug builds

`core/smart/detection/src/debug/` contains OpenCV and ncnn headers and binaries for four Android architectures. A versioned archive for each dependency could make provenance, licenses, and upgrades easier to track and shrink new source checkouts.

This depends on a pinned fetch and cache path with verified hashes, matching headers and binaries, and coverage for every supported debug ABI. Verify cold and cached builds before relocating these inputs.

## Standalone diagrams

`documentation/diagrams/` and `docs/public/diagrams/` contain byte-identical copies of the scenario structure and processing diagrams. If the diagrams will be shared across projects, keep one canonical source in the assets repository and have the docs build copy a pinned revision. If the documentation site is their only consumer, keeping one copy under `docs/public/diagrams/` is simpler.

## T3 project icon

`t3.json` uses `smartautoclicker/src/main/ic_smart_auto_clicker-playstore.png` as the T3 project icon. Keep a checkout-local copy available at the configured path. If its editable source is shared through the assets repository, verify that fresh checkouts still provide the PNG T3 expects. The Fastlane icon and screenshots serve storefront metadata.
