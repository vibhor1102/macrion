# Test-runner compatibility rules applied ONLY to the non-distributable qaMinified buildType.
# Keeps shared androidx.test / kotlin-stdlib helpers that AGP excludes from the test APK.
-keep class androidx.tracing.** { *; }
-keep class androidx.concurrent.futures.** { *; }
-keep class com.google.common.util.concurrent.ListenableFuture { *; }
-keep class kotlin.LazyKt { *; }
-keep class kotlin.Result** { *; }
-keep class kotlin.coroutines.** { *; }
-keep class kotlin.io.CloseableKt { *; }
-keep class kotlin.jvm.internal.StringCompanionObject { *; }
-keep class kotlin.time.Duration** { *; }
-keep class kotlinx.coroutines.BuildersKt { *; }
-keep class kotlinx.coroutines.CancellableContinuation** { *; }
-keep class kotlinx.coroutines.ExecutorsKt { *; }
-keep class kotlinx.coroutines.Job** { *; }
-keep class kotlinx.coroutines.MainCoroutineDispatcher { *; }
-keep class kotlinx.coroutines.TimeoutKt { *; }
