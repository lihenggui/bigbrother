/*
 * Copyright (C) 2026 Mercury Li
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License version 3 as
 * published by the Free Software Foundation.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program. If not, see <https://www.gnu.org/licenses/>.
 */

package li.mercury.bigbrother.canary

import android.app.Activity
import android.app.AppOpsManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.IBinder
import android.os.Process
import android.view.Surface
import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/**
 * What the canary does with the screen: a display of its own kept for
 * [OWN_DISPLAY_MS] and a screen capture kept for [CAPTURE_MS], known and
 * different lengths for the periods `scripts/check-canary.sh` expects.
 */
internal class ScreenProbes(private val activity: Activity) {
    private val consent = CompletableFuture<Intent>()

    /** A display only the canary draws on, which needs no permission. */
    fun showOwnDisplay(): Int = shown(OWN_DISPLAY_MS) { surface ->
        activity.getSystemService(DisplayManager::class.java)
            .createVirtualDisplay("canary", SIZE, SIZE, DPI, surface, 0)
    }

    /**
     * Captures the screen if Android lets the canary do so without asking,
     * as nobody is there to answer: the check allows it first.
     */
    fun capture(): String {
        if (!capturesWithoutAsking()) return "skipped: Android would ask"
        val projections = activity.getSystemService(MediaProjectionManager::class.java)
        activity.runOnUiThread {
            activity.startActivityForResult(projections.createScreenCaptureIntent(), REQUEST)
        }
        val data = consent.get(WAIT_S, TimeUnit.SECONDS)
        val service = Intent(activity, CaptureService::class.java)
        activity.startForegroundService(service)
        try {
            CaptureService.inForeground.get(WAIT_S, TimeUnit.SECONDS)
            val projection = checkNotNull(projections.getMediaProjection(Activity.RESULT_OK, data))
            try {
                // Required before the display, from Android 14.
                projection.registerCallback(object : MediaProjection.Callback() {}, Handler(activity.mainLooper))
                shown(CAPTURE_MS) { surface ->
                    checkNotNull(
                        projection.createVirtualDisplay(
                            "canary capture",
                            SIZE,
                            SIZE,
                            DPI,
                            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                            surface,
                            null,
                            null,
                        ),
                    )
                }
            } finally {
                projection.stop()
            }
        } finally {
            activity.stopService(service)
        }
        return "captured"
    }

    /** The answer to the request [capture] made, from the activity. */
    fun onConsent(resultCode: Int, data: Intent?) {
        if (resultCode == Activity.RESULT_OK && data != null) {
            consent.complete(data)
        } else {
            consent.completeExceptionally(IOException("screen capture not allowed"))
        }
    }

    private fun capturesWithoutAsking(): Boolean = activity.getSystemService(AppOpsManager::class.java)
        .unsafeCheckOpNoThrow(PROJECT_MEDIA, Process.myUid(), activity.packageName) == AppOpsManager.MODE_ALLOWED

    private fun shown(ms: Long, create: (Surface) -> VirtualDisplay): Int {
        val reader = ImageReader.newInstance(SIZE, SIZE, PixelFormat.RGBA_8888, 2)
        try {
            val display = create(reader.surface)
            try {
                Thread.sleep(ms)
                return display.display.displayId
            } finally {
                display.release()
            }
        } finally {
            reader.close()
        }
    }

    companion object {
        const val REQUEST = 2

        /** How long the canary's own display stays. */
        const val OWN_DISPLAY_MS = 2_000L

        /** How long the screen capture, and its display, run. */
        const val CAPTURE_MS = 5_000L

        // Hidden in AppOpsManager.
        private const val PROJECT_MEDIA = "android:project_media"
        private const val WAIT_S = 10L
        private const val SIZE = 64
        private const val DPI = 160
    }
}

/** Android lets an app capture the screen only while a service of this type is in the foreground. */
class CaptureService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val notifications = getSystemService(NotificationManager::class.java)
        notifications.createNotificationChannel(
            NotificationChannel(CHANNEL, "Screen capture", NotificationManager.IMPORTANCE_LOW),
        )
        val notification = Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.presence_video_online)
            .build()
        startForeground(1, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        inForeground.complete(Unit)
        return START_NOT_STICKY
    }

    companion object {
        private const val CHANNEL = "capture"

        // The canary runs its probes once a process.
        val inForeground = CompletableFuture<Unit>()
    }
}
