# Maintenance findings with prerequisites

| Finding | Prerequisite |
| --- | --- |
| Earlier versions can leave raw image files after converting their conditions to PNG. | Cleanup of already-detached files needs historical fixtures and evidence that the candidate files belong to completed conversions. Current conversions reclaim the original once saved references and live readers release it. |
| Abrupt process termination can leave a saved scenario named Tutorial. | Establish a reliable way to identify generated tutorial rows before removing any. The name is also valid for user-created scenarios. Current startup failures, normal closes, replacements, and accessibility disconnects clean up the ID created by their own session. |
| The historical backup fixture directory contains a README. Current automated tests use generated archives and independent Klick’r readers. | Obtain an original Klick’r `4.0.1-1-gd466f162` archive and a stable Macrion archive with representative Smart image and Simple scenarios. Use permission-cleared exports supplied directly or obtain approval to install those released APKs in a scratch emulator. |
| Gradle 9.8 reports deprecated `Configuration.setVisible` calls from Android Gradle Plugin 9.4.1. | Before upgrading to a Gradle version that removes the API, verify an Android Gradle Plugin version that has stopped calling it. The Gradle problems report attributes the calls to `com.android.internal.application`. |
| The native source-download plugin has local ZIP tests and a Gradle fixture that exercises task wiring and incremental extraction. | The actual OpenCV and ncnn release build still needs verification. The deployment helper assembles debug APKs, and `AGENTS.md` requires explicit permission for manual builds. |
| The native image matcher has an Android instrumentation regression for the case where resizing one condition could write into the previous bitmap. | Run the existing `TemplateMatcherTests` instrumentation suite on Android. The approved deployment helper can build the debug library but has no instrumentation-test mode. |
| The local crash-report worker accepts the Play Sound, Capture Screenshot, and Multi-touch event names emitted by Android and applies server redaction before preparing optional Discord alerts. | The worker's Miniflare ingestion suite runs independently of the Android deployment helper. Direct execution and any production rollout require separate authorization. |
| Real Tasker launch and stop ordering and recovery still need a device pass. The receiver and service ordering have unit coverage. | Use a test AVD with a configured Tasker-compatible host and disposable scenarios. The smoke queue keeps this check conditional on host availability. |
| Optional OCR packages, prebuilt debug libraries, and diagrams are candidates for separate asset ownership. | Review the proposed consumers and migration conditions before changing build or release inputs. See the [asset proposals](../../macrion-assets-suggestions.md). |

## Device verification

The `b22e46664` pass verified Destination target with Enable selected in the reopened Toggle Event action. Smart detection produced fresh matches after returning to portrait, with the live count increasing from 2 to 13. The debug report showed 23 matches in 85 frames and displayed the matched events and Wait actions in its Timeline.

The `d486a6384` pass exported only the visible Smart scenario after a selected Simple scenario was filtered out. It restored the ZIP with visible thumbnail pixels, saved the expected crop after panning, and verified Simple Wait pause and immediate replay. [Report](../../.gradle/emulator-qa/tech-debt-d486a6384/REPORT.md)

The `a3122c62e` pass confirmed Simple recording cancellation with toolbar Back and a positive Smart match on Android Settings. The Simple reopen attempt used an empty duplicate, and the notification tap landed just outside the visible Pause button. [Report](../../.gradle/emulator-qa/tech-debt-a3122c62e/REPORT.md) · [Smoke queue](smoke-tests.md)

The `35831b319` pass confirmed fresh Smart matches on Android Settings. The Simple toolbar and notification Pause taps missed their visible targets in the captured native screenshots. The following pass resolved both checks with corrected coordinates. Hydrogen shut down the emulator. [Report](../../.gradle/emulator-qa/tech-debt-35831b319/REPORT.md) · [Smoke queue](smoke-tests.md)

The `b89a9afcb` pass confirmed Smart matching and notification Pause through the toolbar and engine logs. Reopening the uniquely named Simple scenario showed the saved Wait above the Swipe. The native ZIP import reported one scenario restored. The thumbnail screenshot showed the existing Smart card, so the next pass should remove its uniquely named disposable source before restoring it. The main thread confirmed the emulator had disconnected. [Report](../../.gradle/emulator-qa/tech-debt-b89a9afcb/REPORT.md) · [Smoke queue](smoke-tests.md)
