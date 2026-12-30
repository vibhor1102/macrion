# Local debug deployment

Run from any directory:

```sh
/home/vibhor/Scripts/Macrion/scripts/deploy-debug.py
```

The helper builds the x86_64 F-Droid debug APK and installs it on the windowed
`Macrion_Issue73_Android16` emulator. It starts or reuses the AVD and leaves it
running. Use `--avd NAME` for another installed profile or
`--device 192.168.1.170:5555` for the ARM64 phone build.
Performance mode also runs `cmd package compile -m speed -f` for the package
recorded in APK metadata and verifies the result. Installation preserves app
data. Builds require Python 3 and JDK 25. The phone alert uses `paplay` or
`pw-play`. `ccache` is enabled when installed.

Use `--build-only` to assemble without starting or connecting to a device,
or `--install-only` to deploy an existing output without running Gradle.

## Modes

```sh
scripts/deploy-debug.py                     # Mode 1: performance, the default (profileable, non-debuggable, ART speed)
scripts/deploy-debug.py --mode debug        # Mode 2: debug (preserves debugger attachment and adb run-as)
```

Both use the same debug package, signing key and application data. Switching
modes replaces the installed APK without clearing data. Both are unminified,
retain readable names/line numbers and native debug build settings, and include
the app's local diagnostic controls. The helper verifies the installed debugging
flag. Set `MACRION_DEBUG_MODE=performance` or `debug` in your shell to change the
local default; an explicit `--mode` wins. Direct Gradle builds default to debug;
`-PmacrionDebugMode=performance` selects the other mode.

| Capability over ADB | Performance (default) | Debug |
| --- | --- | --- |
| Logcat, dumpsys, gfxinfo, meminfo | Yes | Yes |
| Perfetto system/UI/Compose tracing | Yes | Yes |
| Shell CPU profiling and native heap sampling | Yes, with device/tool support | Yes |
| In-app diagnostic reports and crash-testing controls | Yes | Yes |
| Debugger/JVMTI attachment, breakpoints, `run-as` | No | Yes |
| Debugger-based Java/Kotlin allocation recording and heap dumps | No | Yes |
| Verified ART `speed` compilation on Android 14 | Yes | No |

The debug-only manifest declares `<profileable android:shell="true"/>`, and a
debug-only Compose runtime-tracing dependency enables composable slices. No
profiling declaration or tracing dependency is added to release builds. Profiling
has overhead while recording; compare performance with tracing disabled. Shell
profiling does not grant private-data access. See Android's
[profileable documentation](https://developer.android.com/guide/topics/manifest/profileable-element)
and [profiling limitations](https://developer.android.com/studio/profile).

## Phone connection

Select the phone explicitly with `--device HOST:PORT`.
The first connection check runs alongside the build. The helper tries a silent
reconnect and checks the connection again before playing the first alert. If the
phone remains unreachable, another alert plays about 10 seconds into recovery,
which ends after 35 seconds. The phone is checked again before installation
and ART compilation. An explicit ADB transport error retries the affected operation
once, even if ADB has already reconnected. Package-manager errors fail immediately.
A timeout during the initial check cancels the active build client. The helper
leaves shared Gradle daemons running.

## Output and failures

Normal output contains stage messages and a final APK/log path. Complete build
output is retained under `.gradle/deploy-debug/`; failures print raw failing
command output and exit non-zero. `--verbose` streams Gradle output. Transient
ADB failures and audio-player output are never streamed. Installation and device
compilation each have a 180-second command timeout. Ctrl-C cancels the operation.
An unavailable audio server can prevent the alert from being heard; it does not
prevent connection retries or turn a successful deployment into a failure.

## Focused tests

No test suite runs by default. For logic changes, pass the relevant test task
and a class or method filter, repeating `--test` as needed:

```sh
scripts/deploy-debug.py \
  --test :core:smart:processing:testFDroidDebugUnitTest '*ExecutionLimiterTimingTests'
```

To run unit tests without assembling an APK or contacting a device, use `--test-only` (or `--mode test-only`):

```sh
scripts/deploy-debug.py --test-only \
  --test :core:common:settings:testFDroidDebugUnitTest '*ScenarioSortItemTest'
```

To check the Gradle plugin that prepares the native dependency sources:

```sh
scripts/deploy-debug.py --test-only \
  --test :build-logic:source-download:test '*SourceArchiveTest'
```

These tests use local ZIP fixtures and leave the emulator off.

Tests and assembly share one Gradle invocation unless `--test-only` is passed. Deployment requires the whole
invocation to succeed. Focused filters are applied via `.gradle/deploy-debug-filters/` at execution time so Gradle
reuses its configuration cache across different filter patterns while still executing the requested tests. A test task
uses one worker JVM; empty test discovery or unmatched filters fail. Different selected modules can still run in
parallel within the Gradle worker limit. Do not substitute broad suites for selecting relevant tests. Cosmetic changes
normally need the build and a focused UI check. Backend tests remain separate because that backend uses Node.js.

## Daemons and performance

The wrapper version, canonical JDK 25 path, existing Gradle user home, and stable
JVM arguments allow compatible daemons to stay warm. A lock in the Gradle user
home serializes helper runs across worktrees. A busy Gradle daemon for the same
wrapper version causes an early failure rather than spawning another one.
Manual Gradle commands do not acquire this lock: do not launch them during a
deployment. The helper does not delete caches, retry failed builds, stop all
daemons, or kill other projects' processes.

An operating-system JDK update can replace the Java executable while Gradle is
still running. On Linux the helper checks whether an idle daemon still uses a
replaced executable from the selected JDK. If it does, run `./gradlew --stop` once Gradle work is idle
and rerun the helper. This also resolves the `Failed to exec spawn helper`
error when the updated JDK and daemon are out of sync.

One compatible Gradle daemon is the target, not a guaranteed global process
count. Gradle legitimately replaces expired/crashed daemons or starts another
for incompatible JVM settings. Kotlin daemon fallback is disabled in both the
root and included build, so compiler-daemon failures fail the build. Both use
the same 2 GiB heap setting. Distinct compiler versions still need separate
Kotlin daemons: currently build logic uses Gradle's embedded Kotlin 2.4.0 while
the Android project uses 2.4.10. The Node.js backend has no Kotlin daemon.

The default worker limit remains six; `--workers 4` is available for reduced
concurrency. Build and configuration caches remain enabled.
Java bytecode still targets 21. Native debug settings, Kotlin line information,
and Compose trace markers remain available in both modes.

Compose source information defaults to off for all Compose modules (the compiler
extension is module-wide, including release compilations). Use `--source-info`
or `-PmacrionIncludeComposeSourceInfo=true` for diagnostic builds. Device ART
compilation is enabled only in performance mode; `--skip-precompile` is a
diagnostic escape hatch.
The helper verifies the compiler filter for the installed APK's architecture. A
`Success` response that leaves the filter at `verify` fails rather than claiming
optimization. Android 14 forces debuggable apps to the safe filter, so standard
debuggable APKs cannot satisfy this check. Debug mode therefore skips AOT.
See Android's
[Dexopter implementation](https://android.googlesource.com/platform/art/+/refs/heads/android14-release/libartservice/service/java/com/android/server/art/Dexopter.java).
ART compilation trades device compilation time and disk space for reduced
interpreter/JIT warm-up work; it is not native C++ compilation or release-mode
optimization. Android may later change compiled artifacts through its own
maintenance. No global Android compilation settings are modified.
