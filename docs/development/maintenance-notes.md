# Maintenance findings with prerequisites

| Finding | Prerequisite |
| --- | --- |
| Earlier versions can leave raw image files after converting their conditions to PNG. | Cleanup of already-detached files needs historical fixtures and evidence that the candidate files belong to completed conversions. Current conversions reclaim the original once saved references and live readers release it. |
| A failed tutorial launch or abrupt process termination can leave a saved scenario named Tutorial. | Establish a reliable way to identify generated tutorial rows before removing any. The name is also valid for user-created scenarios. Current startup failures and accessibility disconnects clean up the ID created by their own session. |
| The historical backup fixture directory contains a README. Current automated tests use generated archives and independent Klick’r readers. | Obtain an original Klick’r `4.0.1-1-gd466f162` archive and a stable Macrion archive with representative Smart image and Simple scenarios. Use permission-cleared exports supplied directly or obtain approval to install those released APKs in a scratch emulator. |
| Gradle 9.8 reports deprecated `Configuration.setVisible` calls from Android Gradle Plugin 9.4.1. | Before upgrading to a Gradle version that removes the API, verify an Android Gradle Plugin version that has stopped calling it. The Gradle problems report attributes the calls to `com.android.internal.application`. |
| Optional OCR packages, prebuilt debug libraries, and diagrams are candidates for separate asset ownership. | Review the proposed consumers and migration conditions before changing build or release inputs. See the [asset proposals](../../macrion-assets-suggestions.md). |

## Device verification

The `3a3834f26` smoke pass confirmed that a copied Smart image event retained its thumbnail. It also exported the selected scenario after Android picker rotation and restored the archive with visible image pixels. The next pass needs to verify toggle repair in a new event, detection across rotation and report completion, and playback on the current build. The rolling five-hour window limits when that pass can start. [Smoke queue and run history](smoke-tests.md)
