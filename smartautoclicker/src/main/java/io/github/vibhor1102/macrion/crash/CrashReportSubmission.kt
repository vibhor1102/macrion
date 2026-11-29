/*
 * Copyright (C) 2026 Vibhor Goel
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package io.github.vibhor1102.macrion.crash

import android.content.Context
import androidx.annotation.StringRes
import io.github.vibhor1102.macrion.R
import io.github.vibhor1102.macrion.crash.CrashReportUploader.Result

/** Submit a report that still exists locally and discard it once the server accepts it. Call on an I/O thread. */
internal fun Context.submitCrashReport(
    reportId: String,
    uploader: CrashReportUploader = CrashReportUploader(),
): Result? = runCatching {
    val store = crashReportStore()
    val report = store.pending().firstOrNull { it.id == reportId } ?: return@runCatching null
    val result = uploader.send(report.body)
    if (result == Result.SENT || result == Result.ALREADY_SENT) store.delete(reportId)
    result
}.getOrNull()

@StringRes
internal fun Result?.messageResource(): Int = when (this) {
    Result.SENT, Result.ALREADY_SENT -> R.string.crash_report_sent
    Result.REJECTED -> R.string.crash_report_rejected
    Result.RETRY_LATER, null -> R.string.crash_report_send_failed
}
