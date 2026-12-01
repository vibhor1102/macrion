# Maintenance findings with prerequisites

| Finding | Prerequisite |
| --- | --- |
| Earlier versions can leave raw image files after converting their conditions to PNG. | Cleanup of already-detached files needs historical fixtures and evidence that the candidate files belong to completed conversions. Current conversions reclaim the original once saved references and live readers release it. |
| A failed tutorial launch or abrupt process termination can leave a saved scenario named Tutorial. | Establish a reliable way to identify generated tutorial rows before removing any. The name is also valid for user-created scenarios. Current startup failures and accessibility disconnects clean up the ID created by their own session. |
| The historical backup fixture directory contains a README. Current automated tests use generated archives and independent Klick’r readers. | Obtain an original Klick’r `4.0.1-1-gd466f162` archive and a stable Macrion archive with representative Smart image and Simple scenarios. Use permission-cleared exports supplied directly or obtain approval to install those released APKs in a scratch emulator. |
| Gradle 9.8 reports deprecated `Configuration.setVisible` calls from Android Gradle Plugin 9.4.1. | Before upgrading to a Gradle version that removes the API, verify an Android Gradle Plugin version that has stopped calling it. The Gradle problems report attributes the calls to `com.android.internal.application`. |
| The native source-download plugin has local ZIP tests and a Gradle fixture that exercises task wiring and incremental extraction. | The actual OpenCV and ncnn release build still needs verification. The deployment helper assembles debug APKs, and `AGENTS.md` requires explicit permission for manual builds. |
| The native image matcher has an Android instrumentation regression for the case where resizing one condition could write into the previous bitmap. | Run the existing `TemplateMatcherTests` instrumentation suite on Android. The approved deployment helper can build the debug library but has no instrumentation-test mode. |
| Optional OCR packages, prebuilt debug libraries, and diagrams are candidates for separate asset ownership. | Review the proposed consumers and migration conditions before changing build or release inputs. See the [asset proposals](../../macrion-assets-suggestions.md). |

## Device verification

The `e62698ec7` pass verified a fresh Smart image match in portrait and a debug report with 39 matches in 88 frames. The live count was identical in the two portrait screenshots. The follow-up fix preserves the session count across rotation while clearing stale results. Verify the count advances after returning to portrait on the next build.

Hydrogen repaired a copied Toggle Event action to point to Destination target. The named trigger and action card persisted after reopening. Taps on the reopened action card did not open its detail dialog, so the saved target name still needs direct verification. The `bccdb1e72` pass verified Simple Wait editing, persistence, and playback. The `24219dc6e` pass verified native ZIP export and restore.

The `b22e46664` smoke pass began at 2026-12-01 15:34:30.427 UTC. The following pass is eligible after 20:34:30.427 UTC. [Smoke queue and run history](smoke-tests.md)
