# Maintenance findings with prerequisites

| Finding | Prerequisite |
| --- | --- |
| Deleting a whole Smart event can leave its condition images on disk. The write path looks for those images in the edited event list, which already excludes deleted events. Legacy conversion retains raw source files for existing references and retries. | Restore, scenario writes, and draft cleanup share an image write lock. Prepared exports and running Smart scenarios retain their image paths. Before expanding deletion, use the same retention mechanism for open editors, including images copied from another saved event into a draft. |
| The historical backup fixture directory contains a README. Current automated tests use generated archives and independent Klick’r readers. | Capture small, permission-cleared fixtures from original released APKs in a scratch emulator. The fixture set needs an original Klick’r archive and a stable Macrion archive with representative Smart and Simple scenarios. |
| Gradle 9.8 reports deprecated `Configuration.setVisible` calls from Android Gradle Plugin 9.4.1. | Before upgrading to a Gradle version that removes the API, verify an Android Gradle Plugin version that has stopped calling it. The Gradle problems report attributes the calls to `com.android.internal.application`. |
| Optional OCR packages, prebuilt debug libraries, and diagrams are candidates for separate asset ownership. | Review the proposed consumers and migration conditions before changing build or release inputs. See the [asset proposals](../../macrion-assets-suggestions.md). |
