/*
 * Copyright (C) 2025-2026 The AviumUI Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.avium.systemuitools

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.WindowManagerGlobal
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.avium.systemuitools.compose.FloatingWindowManager
import kotlin.random.Random

class AviumPickerService : LifecycleService() {

    private lateinit var floatingManager: FloatingWindowManager
    private val handler = Handler(Looper.getMainLooper())
    private var captureJob: Job? = null
    private var foregroundStarted = false

    override fun onCreate() {
        super.onCreate()
        floatingManager = FloatingWindowManager(this) { stopSelf() }
        ensureForeground()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        ensureForeground()
        if (!foregroundStarted) {
            return START_NOT_STICKY
        }
        if (floatingManager.isShown) {
            floatingManager.resetForNewCapture()
        } else {
            floatingManager.show()
        }
        startCaptureAsync()
        return START_NOT_STICKY
    }

    private fun ensureForeground() {
        if (foregroundStarted) return
        val nm = getSystemService(NotificationManager::class.java)
        if (nm != null && nm.getNotificationChannel(NOTIFICATION_CHANNEL_ID) == null) {
            val channel = NotificationChannel(
                NOTIFICATION_CHANNEL_ID,
                getString(R.string.app_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                setShowBadge(false)
            }
            nm.createNotificationChannel(channel)
        }
        val notification = Notification.Builder(this, NOTIFICATION_CHANNEL_ID)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(getString(R.string.select_images))
            .setSmallIcon(R.mipmap.ic_launcher)
            .setOngoing(true)
            .build()
        try {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
            foregroundStarted = true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to enter foreground state", e)
            stopSelf()
        }
    }

    private fun startCaptureAsync() {
        captureJob?.cancel()
        handler.removeCallbacksAndMessages(null)
        captureJob = lifecycleScope.launch {
            delay(CAPTURE_START_DELAY_MS)
            val result = withContext(Dispatchers.IO) {
                runCaptureAndPoll()
            }
            if (isActive) {
                floatingManager.updateImages(result)
            }
        }
    }

    private suspend fun runCaptureAndPoll(): List<Bitmap> {
        return try {
            val wms = WindowManagerGlobal.getWindowManagerService() ?: return emptyList()
            val wmsClass = wms.javaClass
            val captureMethod =
                wmsClass.getMethod("captureFocusedWindowDrawables", Int::class.javaPrimitiveType)
            val checkMethod =
                wmsClass.getMethod("checkCaptureResult", Int::class.javaPrimitiveType)
            val requestId = Random.nextInt(1, Int.MAX_VALUE)
            captureMethod.invoke(wms, requestId)

            repeat(MAX_POLL_ATTEMPTS) {
                @Suppress("UNCHECKED_CAST")
                val result = checkMethod.invoke(wms, requestId) as? List<Bitmap>
                if (result != null) {
                    return result
                }
                delay(POLL_INTERVAL_MS)
            }
            Log.w(TAG, "Capture polling timed out after ${MAX_POLL_ATTEMPTS * POLL_INTERVAL_MS}ms")
            emptyList()
        } catch (e: CancellationException) {
            throw e
        } catch (e: NoSuchMethodException) {
            Log.w(TAG, "WindowManager capture API unavailable on this platform", e)
            emptyList()
        } catch (e: Exception) {
            Log.e(TAG, "Failure during capture process", e)
            emptyList()
        }
    }

    override fun onDestroy() {
        captureJob?.cancel()
        captureJob = null
        handler.removeCallbacksAndMessages(null)
        floatingManager.remove()
        if (foregroundStarted) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            foregroundStarted = false
        }
        super.onDestroy()
    }

    companion object {
        private const val TAG = "AviumPickerService"
        private const val NOTIFICATION_CHANNEL_ID = "avium_picker_overlay"
        private const val NOTIFICATION_ID = 1001
        private const val CAPTURE_START_DELAY_MS = 250L
        private const val POLL_INTERVAL_MS = 150L
        private const val MAX_POLL_ATTEMPTS = 25
    }
}
