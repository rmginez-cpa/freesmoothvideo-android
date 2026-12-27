package com.freesmoothvideo.app

import android.app.Activity
import android.content.Intent
import android.os.Build

/** What a report says about the phone. Nothing that identifies its owner. */
fun Activity.describePhone(): List<String> {
    val chip = if (Build.VERSION.SDK_INT >= 31) ", chip ${Build.SOC_MANUFACTURER} ${Build.SOC_MODEL}" else ""
    val modes = window.decorView.display.supportedModes.joinToString { "${it.physicalWidth}x${it.physicalHeight}@${"%.0f".format(it.refreshRate)}" }
    return listOf(
        "${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})$chip",
        "Screen modes $modes",
    )
}

fun Activity.shareReport(subject: String, text: String) {
    val send = Intent(Intent.ACTION_SEND).setType("text/plain")
        .putExtra(Intent.EXTRA_SUBJECT, subject)
        .putExtra(Intent.EXTRA_TEXT, text)
    startActivity(Intent.createChooser(send, null))
}
