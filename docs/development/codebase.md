# Finding your way around Macrion

The Android app lives in [`smartautoclicker/`](../../smartautoclicker), its inherited Gradle module name. Android entry points and app-level wiring live there. Feature modules own user workflows. Core modules own the models, engines, and infrastructure those workflows share.

| To change | Start with | Follow it into |
| --- | --- | --- |
| Scenario list, launch, or the active scenario | [`ScenarioActivity`, `ScenarioViewModel`, and `LocalService`](../../smartautoclicker/src/main/java/io/github/vibhor1102/macrion) | [`core:scenario-session`](../../core/scenario-session) for the connection between the accessibility service and callers |
| Simple scenario actions or playback | [`feature:dumb-config`](../../feature/dumb-config) for editing | [`core:dumb`](../../core/dumb) for models, persistence, and playback. “Dumb” is the inherited name for Simple scenarios. |
| Smart scenario events, conditions, or actions | [`feature:smart-config`](../../feature/smart-config) for editing | [`core:smart:domain`](../../core/smart/domain) for scenario models and repository operations |
| What happens when a Smart scenario runs | [`core:smart:processing`](../../core/smart/processing) for screen capture, frame processing, and action dispatch | [`core:smart:detection`](../../core/smart/detection) for native recognition and [`core:common:actions`](../../core/common/actions) for dispatching Android actions |
| Floating toolbars, navigation, or shared controls | [`core:common:overlays`](../../core/common/overlays) for overlay windows and lifecycle | [`core:common:ui`](../../core/common/ui) for shared UI components |
| Action and condition previews | [`ItemBriefCanvas`](../../core/common/ui/src/main/java/io/github/vibhor1102/macrion/core/ui/compose/overlay/ItemBriefCanvas.kt) for animation and draw order | [Action indicators](../../core/common/ui/src/main/java/io/github/vibhor1102/macrion/core/ui/compose/overlay/ActionPreviewIndicators.kt) and [condition indicators](../../core/common/ui/src/main/java/io/github/vibhor1102/macrion/core/ui/compose/overlay/ConditionPreviewIndicators.kt) for the drawing code |
| Backup export, import, or compatibility review | [`feature:backup`](../../feature/backup) for ZIP I/O, review, and scenario codecs | [Backup tests](../../feature/backup/src/test/java/io/github/vibhor1102/macrion/feature/backup/data) and [Smart scenario deserializers](../../core/smart/database/src/main/java/io/github/vibhor1102/macrion/core/database/serialization) for saved representations |
| App preferences | [`SettingsViewModel`](../../smartautoclicker/src/main/java/io/github/vibhor1102/macrion/settings/SettingsViewModel.kt) | [`core:common:settings`](../../core/common/settings) for DataStore keys, defaults, and reads and writes |

## Follow a scenario through the code

1. The scenario list uses [`ScenarioOverviewRow`](../../core/smart/database/src/main/java/io/github/vibhor1102/macrion/core/database/entity/ScenarioOverviewRow.kt) for Smart event counts and previews. On launch, the screen requests permissions and asks the active service to load the scenario. Android starts `SmartAutoClickerService` when the accessibility service connects. It exposes `LocalService` through `core:scenario-session`.
2. `LocalService` opens the overlay and starts the appropriate engine. Simple scenarios use `DumbEngine`. Smart scenarios use `SmartProcessingRepository` and `DetectorEngine`, then `ScenarioProcessor` evaluates conditions and dispatches actions. The Smart editor and detection engine both get settings, events, and counters from one [scenario read](../../core/smart/domain/src/main/java/io/github/vibhor1102/macrion/core/domain/data/ScenarioDataSource.kt).
3. Editors save through their feature repository and the matching scenario data source. [`ScenarioContentWriter`](../../core/smart/domain/src/main/java/io/github/vibhor1102/macrion/core/domain/data/ScenarioContentWriter.kt) writes Smart events, conditions, actions, and counters inside one Room transaction. Smart Room entities and migrations live in [`core:smart:database`](../../core/smart/database). Simple Room code lives in [`core:dumb/data/database`](../../core/dumb/src/main/java/io/github/vibhor1102/macrion/core/dumb/data/database).

Copying a saved Smart scenario reads the source and writes the copy in the same Room transaction. Both scenarios can reference the same condition image. The transaction ensures a concurrent source deletion sees the copy's reference, or the copy sees that the source is already gone. [Scenario data source](../../core/smart/domain/src/main/java/io/github/vibhor1102/macrion/core/domain/data/ScenarioDataSource.kt)

## Verify a change

Host-side tests live beside the code they exercise in `src/test`. Start with the module in the table, then check its direct callers when a contract changes. Use the [deployment helper](../../scripts/DEPLOY_DEBUG.md) for local focused tests and the Android emulator.

The Room schemas, preference keys, and ZIP entry names and versions describe data users already have. Treat changes to any of them as compatibility work. The backup tests generate Macrion and Klick’r archives and check them against independent readers. [Historical fixture coverage](maintenance-notes.md) lists the released-app archives still needed.

Backup import first copies the selected document into an app-private cache directory. Archive inspection validates the format and checks whether the user needs to review compatibility warnings. Restore reads from the same snapshot and extracts its working files into that directory. Only verified condition images are copied into permanent storage. [Archive inspection](../../feature/backup/src/main/java/io/github/vibhor1102/macrion/feature/backup/data/BackupArchiveReader.kt)

The archive folder identifies each scenario’s condition images. During restore, Macrion reuses identical local files and assigns a new filename when an imported image would otherwise replace different local bytes. The restored scenario records the resulting filename. [Image staging and promotion](../../feature/backup/src/main/java/io/github/vibhor1102/macrion/feature/backup/data/base/StagedImportFiles.kt)

Restore holds the shared condition image write lock from file publication through Room commit. Saved-scenario deletion, legacy image conversion, and draft cleanup use the same lock. Draft cleanup rechecks Room references before deleting, since a restored scenario may have reused the capture's file. Acquire the lock before opening a Room write transaction. [Condition image writes](../../core/smart/domain/src/main/java/io/github/vibhor1102/macrion/core/domain/ConditionImageWrites.kt)

An export holds the condition images from its scenario snapshot through review and ZIP writing. When the last reader releases an image whose deletion was deferred, cleanup checks saved references and live readers again. A backup can finish with the image bytes it selected even if the source scenario is deleted during review. [Backup repository](../../feature/backup/src/main/java/io/github/vibhor1102/macrion/feature/backup/domain/BackupRepository.kt)
