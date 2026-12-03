# Historical backup fixtures

This directory is reserved for small backup artifacts produced independently by released applications.

Do not regenerate historical fixtures with Macrion's current serializer. The first required artifact is a real
Klick'r `4.0.1-1-gd466f162` export containing a smart image scenario and a dumb scenario. Add the first stable
Macrion-native archive once its portable contract is finalized, then retain it unchanged.

## Local archive checks

`HistoricalBackupRestoreTests` reads three opt-in archives from the directory identified by
`MACRION_HISTORICAL_BACKUP_DIR`. The tests check how many scenarios restore and compare checksums
of the restored images against the archive entries.

| Test filename | Original local evidence |
| --- | --- |
| `schema-18.zip` | `1-source.zip` in the historical screen-size warning evidence at `963f33cb8` |
| `schema-21.zip` | `backup-to-klickr-source.zip` in the historical detection-area evidence at `963f33cb8` |
| `macrion-debug.zip` | `Macrion-Backup.macrion.zip` from the `d486a6384` emulator smoke pass |

Keep these original archives in local scratch storage. Run the focused tests from the repository root with
`MACRION_HISTORICAL_BACKUP_DIR=/path/to/fixtures scripts/deploy-debug.py --test-only --test :feature:backup:testFDroidDebugUnitTest '*HistoricalBackupRestoreTests'`.
