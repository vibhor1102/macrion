# Maintenance findings with prerequisites

| Finding | Prerequisite |
| --- | --- |
| Legacy image conversion leaves raw source files on disk. | Before removing the original files, account for existing readers and ensure interrupted conversions can retry. The forward conversion still uses the original bytes. |
| The historical backup fixture directory contains a README. Current automated tests use generated archives and independent Klick’r readers. | Capture small, permission-cleared fixtures from original released APKs in a scratch emulator. The fixture set needs an original Klick’r archive and a stable Macrion archive with representative Smart and Simple scenarios. |
| Gradle 9.8 reports deprecated `Configuration.setVisible` calls from Android Gradle Plugin 9.4.1. | Before upgrading to a Gradle version that removes the API, verify an Android Gradle Plugin version that has stopped calling it. The Gradle problems report attributes the calls to `com.android.internal.application`. |
| Optional OCR packages, prebuilt debug libraries, and diagrams are candidates for separate asset ownership. | Review the proposed consumers and migration conditions before changing build or release inputs. See the [asset proposals](../../macrion-assets-suggestions.md). |
