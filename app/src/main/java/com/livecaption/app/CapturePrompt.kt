package com.livecaption.app

import android.app.AppOpsManager
import android.content.Context
import android.os.Process

/**
 * Android only lets an app hear other apps' sound through screen capture
 * (MediaProjection + AudioPlaybackCapture), so "Device audio" makes it ask "share your
 * screen?" every time. There is no sound-only permission. Live Caption uses only the
 * sound: it never creates a virtual display, so nothing on the screen is recorded.
 *
 * Android skips the question for an app whose "project media" app op is allowed. An app
 * cannot allow it for itself; the owner can, once, from a computer with [allowCommand].
 */
object CapturePrompt {
    private const val OP = "android:project_media"

    /** True when Android will start device-audio capture without asking. */
    fun isSkipped(context: Context): Boolean =
        try {
            val appOps = context.getSystemService(AppOpsManager::class.java)
            appOps.unsafeCheckOpNoThrow(OP, Process.myUid(), context.packageName) == AppOpsManager.MODE_ALLOWED
        } catch (e: RuntimeException) {
            false // Unknown op on this device: Android will ask as usual.
        }

    /** Run once from a computer (USB or wireless debugging) to stop Android asking. */
    fun allowCommand(packageName: String) = "adb shell appops set $packageName PROJECT_MEDIA allow"

    /** Undoes [allowCommand]: Android asks again every time. */
    fun resetCommand(packageName: String) = "adb shell appops set $packageName PROJECT_MEDIA default"
}
