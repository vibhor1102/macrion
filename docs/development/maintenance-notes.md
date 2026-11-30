# Maintenance findings with prerequisites

| Finding | Prerequisite |
| --- | --- |
| Earlier versions can leave raw image files after converting their conditions to PNG. | Cleanup of already-detached files needs historical fixtures and evidence that the candidate files belong to completed conversions. Current conversions reclaim the original once saved references and live readers release it. |
| The historical backup fixture directory contains a README. Current automated tests use generated archives and independent Klick’r readers. | Capture small, permission-cleared fixtures from original released APKs in a scratch emulator. The fixture set needs an original Klick’r archive and a stable Macrion archive with representative Smart and Simple scenarios. |
| Gradle 9.8 reports deprecated `Configuration.setVisible` calls from Android Gradle Plugin 9.4.1. | Before upgrading to a Gradle version that removes the API, verify an Android Gradle Plugin version that has stopped calling it. The Gradle problems report attributes the calls to `com.android.internal.application`. |
| Optional OCR packages, prebuilt debug libraries, and diagrams are candidates for separate asset ownership. | Review the proposed consumers and migration conditions before changing build or release inputs. See the [asset proposals](../../macrion-assets-suggestions.md). |
