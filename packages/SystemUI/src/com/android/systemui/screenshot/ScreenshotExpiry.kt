/*
 * Copyright (C) 2026 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.android.systemui.screenshot

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.provider.MediaStore
import android.service.chooser.ChooserResult
import android.util.Log
import java.util.concurrent.Executors
import org.json.JSONObject

/** Stores the queue in the screenshot owner's SystemUI process and storage. */
internal object ScreenshotExpiry {
    const val CAPTURE_TIME = "capture_time"
    const val FILE_NAME = "file_name"
    const val DELAY = "delay"
    const val MINUTE = 60_000L
    val delays = longArrayOf(10 * MINUTE, 60 * MINUTE, 24 * 60 * MINUTE)
    val executor = Executors.newSingleThreadExecutor()

    data class Entry(
        val uri: Uri,
        val captureTime: Long,
        val deadline: Long,
        val fileName: String,
        val generation: Long,
        val version: String,
    )

    private const val TAG = "ScreenshotExpiry"
    private const val RETRY_DELAY = 15 * MINUTE
    private const val NAME_COLUMN = MediaStore.MediaColumns.DISPLAY_NAME
    private val generationColumn = MediaStore.MediaColumns.GENERATION_ADDED

    private fun prefs(context: Context) =
        context.createDeviceProtectedStorageContext()
            .getSharedPreferences("screenshot_expiry", Context.MODE_PRIVATE)

    fun supports(uri: Uri): Boolean =
        uri.scheme == "content" && uri.authority == MediaStore.AUTHORITY &&
            uri.pathSegments.size == 4 && uri.pathSegments[1] == "images" &&
            uri.pathSegments[2] == "media" && uri.lastPathSegment?.toLongOrNull() != null

    fun entries(context: Context): List<Entry> =
        prefs(context).all.mapNotNull { (key, value) ->
            runCatching {
                val json = JSONObject(value as String)
                Entry(
                    Uri.parse(key),
                    json.getLong("captureTime"),
                    json.getLong("deadline"),
                    json.getString("fileName"),
                    json.getLong("generation"),
                    json.getString("version"),
                )
            }.getOrNull()
        }.sortedBy { it.deadline }

    private data class MediaIdentity(val fileName: String, val generation: Long)

    private fun identity(context: Context, uri: Uri): MediaIdentity? =
        checkNotNull(context.contentResolver.query(
            uri, arrayOf(NAME_COLUMN, generationColumn, MediaStore.MediaColumns.RELATIVE_PATH),
            null, null, null,
        )).use { cursor ->
            if (!cursor.moveToFirst()) return@use null
            val storedName = cursor.getString(0)
            val path = cursor.getString(2)
            if (storedName != null && path?.trimEnd('/') == "Pictures/Screenshots") {
                MediaIdentity(storedName, cursor.getLong(1))
            } else {
                null
            }
        }

    fun schedule(
        context: Context, uri: Uri, captureTime: Long, fileName: String?, delay: Long,
    ): Boolean {
        if (!supports(uri) || fileName.isNullOrEmpty() || delay !in delays) return false
        return try {
            val version = MediaStore.getVersion(context)
            val image = identity(context, uri) ?: return false
            // MediaStore appends a numbered suffix when two captures have the same name.
            val collisionName = Regex(
                Regex.escape(fileName.substringBeforeLast('.')) + " \\([0-9]+\\)\\." +
                    Regex.escape(fileName.substringAfterLast('.')),
            )
            if (fileName != image.fileName && !collisionName.matches(image.fileName)) return false
            val deadline = System.currentTimeMillis() + delay
            val data = JSONObject().apply {
                put("captureTime", captureTime)
                put("deadline", deadline)
                put("fileName", image.fileName)
                put("generation", image.generation)
                put("version", version)
            }
            if (!prefs(context).edit().putString(uri.toString(), data.toString()).commit()) {
                return false
            }
            arm(context)
            true
        } catch (e: RuntimeException) {
            Log.w(TAG, "Could not schedule screenshot cleanup", e)
            false
        }
    }

    fun keep(context: Context, entry: Entry): Boolean {
        if (entry !in entries(context)) return false
        val saved = prefs(context).edit().remove(entry.uri.toString()).commit()
        if (saved) arm(context)
        return saved
    }

    fun cleanUp(context: Context) {
        val now = System.currentTimeMillis()
        val editor = prefs(context).edit()
        var retry = false
        entries(context).takeWhile { it.deadline <= now }.forEach { entry ->
            try {
                if (supports(entry.uri) &&
                    MediaStore.getVersion(context) ==
                        entry.version &&
                    identity(context, entry.uri) == MediaIdentity(entry.fileName, entry.generation)
                ) {
                    context.contentResolver.delete(
                        entry.uri,
                        "$NAME_COLUMN=? AND $generationColumn=?",
                        arrayOf(entry.fileName, entry.generation.toString()),
                    )
                }
                editor.remove(entry.uri.toString())
            } catch (e: RuntimeException) {
                Log.w(TAG, "Screenshot cleanup will retry", e)
                retry = true
            }
        }
        if (!editor.commit()) retry = true
        arm(context, if (retry) now + RETRY_DELAY else now)
    }

    private fun arm(context: Context, earliest: Long = System.currentTimeMillis()) {
        val alarms = context.getSystemService(AlarmManager::class.java)
        val pending = PendingIntent.getBroadcast(
            context, 0, Intent(context, ScreenshotExpiryReceiver::class.java).setAction(EXPIRE),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val next = entries(context).firstOrNull()
        if (next == null) {
            alarms.cancel(pending)
        } else {
            // Inexact cleanup avoids waking the device solely to delete a screenshot.
            alarms.set(AlarmManager.RTC, maxOf(earliest, next.deadline), pending)
        }
    }

    const val EXPIRE = "com.android.systemui.screenshot.EXPIRE"
    const val SHARE_SELECTED = "com.android.systemui.screenshot.SHARE_EXPIRY_SELECTED"
}

class ScreenshotExpiryReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val pending = goAsync()
        ScreenshotExpiry.executor.execute {
            try {
                when (intent.action) {
                    ScreenshotExpiry.SHARE_SELECTED -> {
                        val uri = intent.data
                        val chooserResult = intent.getParcelableExtra(
                            Intent.EXTRA_CHOOSER_RESULT, ChooserResult::class.java,
                        )
                        // The chooser redacts the target when sharing across profiles.
                        val selected = intent.hasExtra(Intent.EXTRA_CHOSEN_COMPONENT) ||
                            chooserResult?.type == ChooserResult.CHOOSER_RESULT_SELECTED_COMPONENT ||
                            chooserResult?.type == ChooserResult.CHOOSER_RESULT_UNKNOWN
                        if (uri != null && selected) {
                            val scheduled = ScreenshotExpiry.schedule(
                                context, uri, intent.getLongExtra(ScreenshotExpiry.CAPTURE_TIME, -1),
                                intent.getStringExtra(ScreenshotExpiry.FILE_NAME),
                                intent.getLongExtra(ScreenshotExpiry.DELAY, -1),
                            )
                            if (!scheduled) {
                                Handler(context.mainLooper).post {
                                    screenshotExpiryError(context)
                                }
                            }
                        }
                    }
                    ScreenshotExpiry.EXPIRE, Intent.ACTION_BOOT_COMPLETED ->
                        ScreenshotExpiry.cleanUp(context)
                }
            } finally {
                pending.finish()
            }
        }
    }
}
