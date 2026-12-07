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

import android.app.Activity
import android.app.AlertDialog
import android.app.PendingIntent
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.text.format.DateFormat
import android.widget.Toast
import com.android.systemui.res.R
import java.util.Date

/** Private entry point for screenshots that have completed export. */
class ScreenshotExpiryActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val uri = intent.data
        if (uri == null || !ScreenshotExpiry.supports(uri)) {
            finish()
            return
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.screenshot_expiry_title)
            .setItems(arrayOf(
                getString(R.string.screenshot_expiry_delete_later),
                getString(R.string.screenshot_expiry_share_later),
            )) { _, action -> chooseDelay(uri, share = action == 1) }
            .setOnCancelListener { finish() }
            .show()
    }

    private fun chooseDelay(uri: Uri, share: Boolean) {
        AlertDialog.Builder(this)
            .setTitle(R.string.screenshot_expiry_delay_title)
            .setItems(arrayOf(
                getString(R.string.screenshot_expiry_10_minutes),
                getString(R.string.screenshot_expiry_one_hour),
                getString(R.string.screenshot_expiry_one_day),
            )) { _, index ->
                val delay = ScreenshotExpiry.delays[index]
                val captureTime = intent.getLongExtra(ScreenshotExpiry.CAPTURE_TIME, -1)
                val fileName = intent.getStringExtra(ScreenshotExpiry.FILE_NAME)
                if (share) {
                    shareWithExpiry(uri, captureTime, fileName, delay)
                } else {
                    ScreenshotExpiry.executor.execute {
                        val scheduled = ScreenshotExpiry.schedule(
                            this, uri, captureTime, fileName, delay,
                        )
                        runOnUiThread {
                            if (scheduled) {
                                Toast.makeText(
                                    this, R.string.screenshot_expiry_scheduled, Toast.LENGTH_SHORT,
                                ).show()
                            } else {
                                screenshotExpiryError(this)
                            }
                            finish()
                        }
                    }
                }
            }
            .setOnCancelListener { finish() }
            .show()
    }

    private fun shareWithExpiry(uri: Uri, captureTime: Long, fileName: String?, delay: Long) {
        val callbackIntent = Intent(this, ScreenshotExpiryReceiver::class.java)
            .setAction(ScreenshotExpiry.SHARE_SELECTED)
            .setData(uri)
            .putExtra(ScreenshotExpiry.CAPTURE_TIME, captureTime)
            .putExtra(ScreenshotExpiry.FILE_NAME, fileName)
            .putExtra(ScreenshotExpiry.DELAY, delay)
        val callback = PendingIntent.getBroadcast(
            this, 0, callbackIntent,
            PendingIntent.FLAG_CANCEL_CURRENT or PendingIntent.FLAG_ONE_SHOT or
                PendingIntent.FLAG_MUTABLE,
        )
        val send = Intent(Intent.ACTION_SEND)
            .setType("image/png")
            .putExtra(Intent.EXTRA_STREAM, uri)
            .apply { clipData = ClipData.newRawUri("Screenshot", uri) }
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        startActivity(Intent.createChooser(send, null, callback.intentSender))
        finish()
    }
}

/** Settings entry point. The caller cannot supply a screenshot or schedule a deletion. */
class TemporaryScreenshotsActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        showQueue()
    }

    private fun showQueue() {
        ScreenshotExpiry.executor.execute {
            val entries = ScreenshotExpiry.entries(this)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                val dialog = AlertDialog.Builder(this)
                    .setTitle(R.string.screenshot_expiry_list_title)
                    .setNegativeButton(android.R.string.cancel) { _, _ -> finish() }
                    .setOnCancelListener { finish() }
                if (entries.isEmpty()) {
                    dialog.setMessage(R.string.screenshot_expiry_empty)
                } else {
                    val dates = DateFormat.getMediumDateFormat(this)
                    val times = DateFormat.getTimeFormat(this)
                    fun format(timestamp: Long): String =
                        Date(timestamp).let { "${dates.format(it)} ${times.format(it)}" }
                    val labels = entries.map {
                        getString(
                            R.string.screenshot_expiry_entry,
                            format(it.captureTime),
                            format(it.deadline),
                        )
                    }.toTypedArray()
                    dialog.setItems(labels) { _, index -> confirmKeep(entries[index]) }
                }
                dialog.show()
            }
        }
    }

    private fun confirmKeep(entry: ScreenshotExpiry.Entry) {
        AlertDialog.Builder(this)
            .setMessage(R.string.screenshot_expiry_keep_message)
            .setPositiveButton(R.string.screenshot_expiry_keep) { _, _ ->
                ScreenshotExpiry.executor.execute {
                    val kept = ScreenshotExpiry.keep(this, entry)
                    runOnUiThread {
                        if (!kept) screenshotExpiryError(this)
                        showQueue()
                    }
                }
            }
            .setNegativeButton(android.R.string.cancel) { _, _ -> showQueue() }
            .setOnCancelListener { showQueue() }
            .show()
    }
}

internal fun screenshotExpiryError(context: Context) {
    Toast.makeText(context, R.string.screenshot_expiry_error, Toast.LENGTH_SHORT).show()
}
