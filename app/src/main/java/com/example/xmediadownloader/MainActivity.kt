package com.example.xmediadownloader

import android.annotation.SuppressLint
import android.app.DownloadManager
import android.content.ClipboardManager
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.StatFs
import android.provider.MediaStore
import android.util.LruCache
import android.util.Size
import android.view.Gravity
import android.view.View
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import com.google.android.material.bottomnavigation.BottomNavigationView
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.card.MaterialCardView
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.textfield.TextInputEditText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

class MainActivity : AppCompatActivity() {

    // Tabs
    private lateinit var tabDownload: LinearLayout
    private lateinit var tabQueue: LinearLayout
    private lateinit var tabSettings: ScrollView

    // Download Tab Views
    private lateinit var panelLinks: MaterialCardView
    private lateinit var panelFullPage: MaterialCardView
    private lateinit var panelBrowse: MaterialCardView
    private lateinit var etMultiLinks: TextInputEditText
    private lateinit var etProfileUrl: TextInputEditText
    private lateinit var etCustomDelay: TextInputEditText
    private lateinit var scrollModeGroup: MaterialButtonToggleGroup
    private lateinit var btnPauseResumeScroll: MaterialButton
    private lateinit var tvBrowsePageInfo: TextView
    private lateinit var tvStatus: TextView
    private lateinit var tvFolderTarget: TextView
    private lateinit var webView: WebView

    // Queue Tab Views
    private lateinit var tvQueueSummary: TextView
    private lateinit var queueItemsContainer: LinearLayout
    private var currentQueueFilter = "ALL" // ALL, SAVED, FAILED, SKIPPED

    // Settings Tab Views
    private lateinit var switchAutoRetry: MaterialSwitch
    private lateinit var switchDownloadVideos: MaterialSwitch
    private lateinit var switchDownloadPictures: MaterialSwitch
    private lateinit var duplicatePolicyGroup: MaterialButtonToggleGroup
    private lateinit var settingsScrollModeGroup: MaterialButtonToggleGroup
    private lateinit var etSettingsCustomDelay: TextInputEditText
    private lateinit var tvCrashStatus: TextView
    private lateinit var tvLogPreview: TextView

    // Runtime & Persistent State
    private val inFlightKeys = ConcurrentHashMap.newKeySet<String>()
    private val batchDiscoveredKeys = ConcurrentHashMap.newKeySet<String>()
    private val queueEntries = mutableListOf<QueueEntry>()
    private val downloadedHistoryMap = linkedMapOf<String, HistoryRecord>()

    // Thumbnail Memory Cache & Generation Token (incremented on Clear View to discard stale loads)
    private val thumbnailCache = object : LruCache<String, Bitmap>(24 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }
    private var queueViewGeneration = 0

    private var activeFolder = "Link"
    private var isFullPageMode = false
    private var isScrollPaused = false
    private var isBrowseCaptureMode = false
    private var isCapturingActive = false
    private var currentPageFinished = false
    private var isSyncingDelayInputs = false

    // Download-Tab Batch/Operation Counters (reset automatically on each new batch/operation)
    private var currentBatchId = 0
    private var batchVerifiedCount = 0
    private var batchFailedCount = 0
    private var batchSkippedCount = 0

    // Duplicate Handling State (batch flags reset automatically on each new operation/start)
    private var allowDuplicatesForCurrentBatch = false
    private var skipDuplicatesForCurrentBatch = false
    private var allowNextSingleDuplicateOnce = false
    private val pendingDuplicatePrompts = ArrayDeque<PendingDuplicateItem>()
    private var isDuplicateDialogShowing = false

    // Storage Capacity Monitor State
    private var storageMonitorJob: Job? = null
    private var storageDialog: AlertDialog? = null
    private var isStorageDialogDismissedByUser = false

    private val prefs by lazy { getSharedPreferences("xdown_prefs", Context.MODE_PRIVATE) }
    private val historyFile by lazy { File(filesDir, "download_history_db.json") }
    private val logFile by lazy { File(filesDir, "xdown_debug_crash.log") }

    private val chromeUserAgent =
        "Mozilla/5.0 (Linux; Android 14; SM-S918B) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

    private val reservedPaths = setOf(
        "home", "explore", "notifications", "messages", "i", "settings", "search", "compose"
    )

    data class HistoryRecord(
        val mediaKey: String,
        val url: String,
        val folder: String,
        val type: String,
        val fileName: String,
        val fileSizeBytes: Long,
        val timestamp: Long,
        val redownloadCount: Int = 0
    )

    data class QueueEntry(
        val batchId: Int,
        val mediaKey: String,
        val url: String,
        val thumbnailUrl: String?,
        val fileName: String,
        val folder: String,
        val type: String,
        var status: String, // "VERIFYING", "SAVED", "FAILED", "SKIPPED"
        var detailMessage: String,
        var retryCount: Int = 0,
        var isStorageError: Boolean = false,
        var isApprovedDuplicate: Boolean = false,
        var timestamp: Long = System.currentTimeMillis()
    )

    data class PendingDuplicateItem(
        val mediaKey: String,
        val mediaUrl: String,
        val thumbnailUrl: String?,
        val folder: String,
        val type: String,
        val existingRecord: HistoryRecord
    )

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        installCrashHandler()
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        loadLongTermHistory()
        bindViews()
        setupBottomNavigation()
        setupModeSwitcher()
        setupQueueControls()
        setupSettingsControls()
        setupWebView()
        setupDownloadButtons()

        resetBatchCounters()
        renderQueueUI()
        logEvent("INFO", "App started. Permanent duplicate DB items: ${downloadedHistoryMap.size}")
        refreshLogsUI()
    }

    override fun onDestroy() {
        storageMonitorJob?.cancel()
        storageDialog?.dismiss()
        super.onDestroy()
    }

    // =========================================================================
    // 1. AUTOMATIC CRASH & DEBUG LOGGER
    // =========================================================================
    private fun installCrashHandler() {
        val defaultHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                val sw = StringWriter()
                throwable.printStackTrace(PrintWriter(sw))
                val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
                val crashEntry = buildString {
                    appendLine("==================================================")
                    appendLine("FATAL CRASH AT: $ts")
                    appendLine("Thread: ${thread.name}")
                    appendLine("Active Folder: $activeFolder | FullPageMode: $isFullPageMode")
                    appendLine("Android SDK: ${Build.VERSION.SDK_INT} (${Build.MODEL})")
                    appendLine(sw.toString())
                    appendLine("==================================================")
                }
                logFile.appendText(crashEntry)
                prefs.edit().putString("last_crash_time", ts).apply()
            } catch (_: Exception) {
            }
            defaultHandler?.uncaughtException(thread, throwable)
        }
    }

    private fun logEvent(level: String, message: String) {
        try {
            val ts = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
            logFile.appendText("[$ts][$level] $message\n")
            if (logFile.exists() && logFile.length() > 250_000L) {
                val tail = logFile.readText().takeLast(120_000)
                logFile.writeText(tail)
            }
        } catch (_: Exception) {
        }
    }

    private fun exportLogsToDownloads() {
        try {
            val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val exportName = "XDown_Debug_Log_$ts.txt"
            val header = buildString {
                appendLine("XDown Debug & Crash Report - Generated $ts")
                appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL} (Android ${Build.VERSION.RELEASE})")
                appendLine("Verified Downloads in Long-Term DB: ${downloadedHistoryMap.size}")
                appendLine("Duplicate Policy: ${prefs.getString("duplicate_policy", "NO")}")
                appendLine("Scroll Mode: ${prefs.getString("scroll_mode", "SLOW")} | Delay: ${getScrollDelayMs()}ms")
                appendLine("--------------------------------------------------")
            }
            val body = if (logFile.exists()) logFile.readText() else "No log events recorded yet."
            val fullContent = header + body

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, exportName)
                    put(MediaStore.Downloads.MIME_TYPE, "text/plain")
                    put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/XMedia/Logs")
                }
                val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                if (uri != null) {
                    contentResolver.openOutputStream(uri)?.use { out ->
                        out.write(fullContent.toByteArray())
                    }
                    Toast.makeText(this, "Saved to Downloads/XMedia/Logs/$exportName", Toast.LENGTH_LONG).show()
                    shareLogText(fullContent)
                }
            } else {
                val logsDir = File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                    "XMedia/Logs"
                )
                if (!logsDir.exists()) logsDir.mkdirs()
                val outFile = File(logsDir, exportName)
                outFile.writeText(fullContent)
                Toast.makeText(this, "Saved to ${outFile.absolutePath}", Toast.LENGTH_LONG).show()
                shareLogText(fullContent)
            }
        } catch (e: Exception) {
            logEvent("ERROR", "Log export failed: ${e.message}")
            Toast.makeText(this, "Export failed: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun shareLogText(content: String) {
        val sendIntent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "XDown Debug & Crash Log")
            putExtra(Intent.EXTRA_TEXT, content.takeLast(15_000))
        }
        startActivity(Intent.createChooser(sendIntent, "Export / Share Debug Log"))
    }

    // =========================================================================
    // 2. BATCH COUNTERS vs QUEUE VIEW CLEAR & DETERMINISTIC NAMING
    // =========================================================================
    /**
     * Resets ONLY the Download tab's batch/operation counters without clearing the Queue tab.
     */
    private fun resetBatchCounters() {
        currentBatchId++
        batchVerifiedCount = 0
        batchFailedCount = 0
        batchSkippedCount = 0
        updateLiveStatusBanner()
    }

    /**
     * Clears the Queue tab list, removes all item views, evicts all cached thumbnails,
     * and resets the Queue tab's counters to 0 (preserving permanent anti-duplication history).
     */
    private fun clearQueueViewAndThumbnails() {
        queueViewGeneration++
        queueEntries.clear()
        thumbnailCache.evictAll()
        if (::queueItemsContainer.isInitialized) {
            queueItemsContainer.removeAllViews()
        }
        if (::tvQueueSummary.isInitialized) {
            tvQueueSummary.text = "Verified: 0 | Failed: 0 | Duplicates Skipped: 0"
        }
        if (::tabQueue.isInitialized && tabQueue.visibility == View.VISIBLE) {
            renderQueueUI()
        }
    }

    private fun extractCanonicalMediaKey(url: String, type: String): String {
        if (type == "video") {
            val vidId = Regex("/(?:ext_tw_video|amplify_video|tweet_video|med)/(\\d+)/").find(url)?.groupValues?.get(1)
            if (!vidId.isNullOrBlank()) return "vid:$vidId"
        } else {
            val imgId = Regex("/media/([A-Za-z0-9_-]+)").find(url)?.groupValues?.get(1)
            if (!imgId.isNullOrBlank()) return "img:$imgId"
        }
        return "$type:${shortSha256(url.substringBefore("?"))}"
    }

    private fun shortSha256(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray())
        return digest.take(8).joinToString("") { "%02x".format(it) }
    }

    private fun buildDeterministicFileName(
        folder: String,
        canonicalKey: String,
        mediaUrl: String,
        type: String,
        duplicateCopyNumber: Int = 0
    ): String {
        val cleanFolder = folder.replace(Regex("[^A-Za-z0-9_-]"), "_").ifBlank { "Link" }
        val ext = if (type == "video") {
            "mp4"
        } else {
            Regex("format=(jpg|png|webp)").find(mediaUrl)?.groupValues?.get(1)
                ?: Regex("\\.(jpg|png|webp)(?:\\?|$)", RegexOption.IGNORE_CASE).find(mediaUrl)?.groupValues?.get(1)?.lowercase()
                ?: "jpg"
        }

        val idPart = when {
            canonicalKey.startsWith("vid:") -> "vid_${canonicalKey.removePrefix("vid:")}"
            canonicalKey.startsWith("img:") -> canonicalKey.removePrefix("img:")
            else -> canonicalKey.substringAfter(":")
        }.replace(Regex("[^A-Za-z0-9_-]"), "_")

        val dupSuffix = if (duplicateCopyNumber > 0) "_dup$duplicateCopyNumber" else ""
        return "${cleanFolder}_${idPart}${dupSuffix}.$ext"
    }

    private fun findExistingFileSizeOnDisk(folder: String, type: String, expectedFileName: String): Long {
        val subFolder = if (type == "video") "Videos" else "Pictures"
        val minValidBytes = if (type == "video") 4096L else 512L

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val relativePath = "${Environment.DIRECTORY_DOWNLOADS}/XMedia/$folder/$subFolder/"
            val projection = arrayOf(
                MediaStore.Downloads._ID,
                MediaStore.Downloads.DISPLAY_NAME,
                MediaStore.Downloads.SIZE
            )
            val selection = "${MediaStore.Downloads.RELATIVE_PATH} = ? AND ${MediaStore.Downloads.DISPLAY_NAME} = ?"
            val selectionArgs = arrayOf(relativePath, expectedFileName)

            try {
                contentResolver.query(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    projection,
                    selection,
                    selectionArgs,
                    null
                )?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val sizeIdx = cursor.getColumnIndex(MediaStore.Downloads.SIZE)
                        val size = if (sizeIdx >= 0) cursor.getLong(sizeIdx) else 0L
                        if (size >= minValidBytes) return size
                    }
                }
            } catch (_: Exception) {
            }
        } else {
            val targetFile = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                "XMedia/$folder/$subFolder/$expectedFileName"
            )
            if (targetFile.exists() && targetFile.length() >= minValidBytes) {
                return targetFile.length()
            }
        }
        return -1L
    }

    private fun loadLongTermHistory() {
        downloadedHistoryMap.clear()
        if (!historyFile.exists()) return
        try {
            val arr = JSONArray(historyFile.readText())
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                val key = obj.getString("mediaKey")
                downloadedHistoryMap[key] = HistoryRecord(
                    mediaKey = key,
                    url = obj.optString("url"),
                    folder = obj.optString("folder", "Link"),
                    type = obj.optString("type", "image"),
                    fileName = obj.optString("fileName"),
                    fileSizeBytes = obj.optLong("fileSizeBytes", 0L),
                    timestamp = obj.optLong("timestamp", 0L),
                    redownloadCount = obj.optInt("redownloadCount", 0)
                )
            }
        } catch (e: Exception) {
            logEvent("ERROR", "Failed to load history DB: ${e.message}")
        }
    }

    private fun saveHistoryRecord(record: HistoryRecord) {
        downloadedHistoryMap[record.mediaKey] = record
        try {
            val arr = JSONArray()
            downloadedHistoryMap.values.forEach { rec ->
                val obj = JSONObject().apply {
                    put("mediaKey", rec.mediaKey)
                    put("url", rec.url)
                    put("folder", rec.folder)
                    put("type", rec.type)
                    put("fileName", rec.fileName)
                    put("fileSizeBytes", rec.fileSizeBytes)
                    put("timestamp", rec.timestamp)
                    put("redownloadCount", rec.redownloadCount)
                }
                arr.put(obj)
            }
            historyFile.writeText(arr.toString())
        } catch (e: Exception) {
            logEvent("ERROR", "Failed to persist history DB: ${e.message}")
        }
    }

    // =========================================================================
    // 3. 5-OPTION DUPLICATE FILE POP-UP
    // =========================================================================
    private fun enqueueDuplicatePrompt(item: PendingDuplicateItem) {
        pendingDuplicatePrompts.addLast(item)
        showNextDuplicateDialogIfNeeded()
    }

    private fun buildOptionButton(label: String, isPrimary: Boolean = false, onClick: () -> Unit): MaterialButton {
        val btn = if (isPrimary) {
            MaterialButton(this)
        } else {
            MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle)
        }
        return btn.apply {
            text = label
            textSize = 13f
            isAllCaps = false
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            lp.setMargins(0, 8, 0, 0)
            layoutParams = lp
            setOnClickListener { onClick() }
        }
    }

    private fun showNextDuplicateDialogIfNeeded() {
        if (isDuplicateDialogShowing) return
        val nextItem = pendingDuplicatePrompts.firstOrNull() ?: return

        val policy = prefs.getString("duplicate_policy", "NO") ?: "NO"
        if (policy == "ALWAYS" || allowDuplicatesForCurrentBatch) {
            pendingDuplicatePrompts.removeFirst()
            startApprovedDuplicateDownload(nextItem)
            showNextDuplicateDialogIfNeeded()
            return
        }
        if (skipDuplicatesForCurrentBatch) {
            pendingDuplicatePrompts.removeFirst()
            recordSkippedDuplicate(nextItem, "Skipped (Don't ask again for this batch/page)")
            showNextDuplicateDialogIfNeeded()
            return
        }

        isDuplicateDialogShowing = true
        val subFolder = if (nextItem.type == "video") "Videos" else "Pictures"
        val remainingCount = pendingDuplicatePrompts.size - 1
        val queueNote = if (remainingCount > 0) "\n($remainingCount more duplicate(s) waiting)" else ""

        val pad = (18 * resources.displayMetrics.density).toInt()
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, pad)
        }

        val infoText = TextView(this).apply {
            text = "Already saved in memory:\n" +
                "• File: ${nextItem.existingRecord.fileName}\n" +
                "• Folder: XMedia/${nextItem.folder}/$subFolder\n" +
                "• Size: ${formatBytes(nextItem.existingRecord.fileSizeBytes)}$queueNote\n\n" +
                "Do you want to download this duplicate file?"
            textSize = 14f
            setPadding(0, 0, 0, 12)
        }
        container.addView(infoText)

        var dialogRef: AlertDialog? = null

        fun handleSelection(choice: Int) {
            dialogRef?.dismiss()
            isDuplicateDialogShowing = false
            pendingDuplicatePrompts.removeFirstOrNull()

            when (choice) {
                0 -> {
                    recordSkippedDuplicate(nextItem, "Skipped (User chose No)")
                }
                1 -> {
                    skipDuplicatesForCurrentBatch = true
                    allowDuplicatesForCurrentBatch = false
                    logEvent("DUPLICATES", "User selected NO FOR BATCH (Don't ask again for current operation)")
                    Toast.makeText(this, "Skipping duplicates for this page/batch without asking", Toast.LENGTH_SHORT).show()
                    recordSkippedDuplicate(nextItem, "Skipped (Don't ask again for this batch/page)")
                    while (pendingDuplicatePrompts.isNotEmpty()) {
                        recordSkippedDuplicate(
                            pendingDuplicatePrompts.removeFirst(),
                            "Skipped (Don't ask again for this batch/page)"
                        )
                    }
                }
                2 -> {
                    startApprovedDuplicateDownload(nextItem)
                }
                3 -> {
                    allowDuplicatesForCurrentBatch = true
                    skipDuplicatesForCurrentBatch = false
                    logEvent("DUPLICATES", "User selected YES FOR BATCH")
                    Toast.makeText(this, "Downloading duplicates for this page/batch only", Toast.LENGTH_SHORT).show()
                    startApprovedDuplicateDownload(nextItem)
                    while (pendingDuplicatePrompts.isNotEmpty()) {
                        startApprovedDuplicateDownload(pendingDuplicatePrompts.removeFirst())
                    }
                }
                4 -> {
                    allowDuplicatesForCurrentBatch = false
                    skipDuplicatesForCurrentBatch = false
                    prefs.edit().putString("duplicate_policy", "ALWAYS").apply()
                    duplicatePolicyGroup.check(R.id.btnDupAlways)
                    logEvent("DUPLICATES", "User selected YES ALWAYS")
                    Toast.makeText(this, "Always redownloading duplicates saved in Settings", Toast.LENGTH_SHORT).show()
                    startApprovedDuplicateDownload(nextItem)
                    while (pendingDuplicatePrompts.isNotEmpty()) {
                        startApprovedDuplicateDownload(pendingDuplicatePrompts.removeFirst())
                    }
                }
            }
            showNextDuplicateDialogIfNeeded()
        }

        container.addView(buildOptionButton("No — Do not download this 1 file", isPrimary = false) { handleSelection(0) })
        container.addView(buildOptionButton("No for batch — Skip & don't ask again for this page/batch", isPrimary = false) { handleSelection(1) })
        container.addView(buildOptionButton("Yes — Download this 1 file (one time)", isPrimary = true) { handleSelection(2) })
        container.addView(buildOptionButton("Yes for batch — Download duplicates in this page/batch", isPrimary = false) { handleSelection(3) })
        container.addView(buildOptionButton("Yes always — Always download duplicates", isPrimary = false) { handleSelection(4) })

        val scrollWrapper = ScrollView(this).apply {
            addView(container)
        }

        dialogRef = AlertDialog.Builder(this)
            .setTitle("Duplicate File Detected")
            .setView(scrollWrapper)
            .setCancelable(false)
            .create()
        dialogRef?.show()
    }

    private fun showManualDuplicatePolicyDialog() {
        val pad = (18 * resources.displayMetrics.density).toInt()
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, pad)
        }

        val infoText = TextView(this).apply {
            text = "Choose how duplicate files should be handled:"
            textSize = 14f
            setPadding(0, 0, 0, 12)
        }
        container.addView(infoText)

        var dialogRef: AlertDialog? = null

        fun handlePolicy(choice: Int) {
            dialogRef?.dismiss()
            when (choice) {
                0 -> {
                    allowDuplicatesForCurrentBatch = false
                    skipDuplicatesForCurrentBatch = false
                    allowNextSingleDuplicateOnce = false
                    prefs.edit().putString("duplicate_policy", "NO").apply()
                    duplicatePolicyGroup.check(R.id.btnDupNo)
                    Toast.makeText(this, "Ask on each duplicate (Default)", Toast.LENGTH_SHORT).show()
                }
                1 -> {
                    skipDuplicatesForCurrentBatch = true
                    allowDuplicatesForCurrentBatch = false
                    allowNextSingleDuplicateOnce = false
                    Toast.makeText(this, "Skipping duplicates without asking for this page/batch", Toast.LENGTH_SHORT).show()
                }
                2 -> {
                    allowNextSingleDuplicateOnce = true
                    skipDuplicatesForCurrentBatch = false
                    Toast.makeText(this, "Next duplicate file will download once", Toast.LENGTH_SHORT).show()
                }
                3 -> {
                    allowDuplicatesForCurrentBatch = true
                    skipDuplicatesForCurrentBatch = false
                    Toast.makeText(this, "Duplicates enabled for this page/batch only", Toast.LENGTH_SHORT).show()
                }
                4 -> {
                    allowDuplicatesForCurrentBatch = false
                    skipDuplicatesForCurrentBatch = false
                    prefs.edit().putString("duplicate_policy", "ALWAYS").apply()
                    duplicatePolicyGroup.check(R.id.btnDupAlways)
                    Toast.makeText(this, "Always redownloading duplicates enabled", Toast.LENGTH_SHORT).show()
                }
            }
        }

        container.addView(buildOptionButton("No — Ask on each duplicate (Default)") { handlePolicy(0) })
        container.addView(buildOptionButton("No for batch — Skip & don't ask again for this page/batch") { handlePolicy(1) })
        container.addView(buildOptionButton("Yes — Allow next duplicate file once", isPrimary = true) { handlePolicy(2) })
        container.addView(buildOptionButton("Yes for batch — Allow duplicates in this page/batch") { handlePolicy(3) })
        container.addView(buildOptionButton("Yes always — Always redownload duplicates") { handlePolicy(4) })

        val scrollWrapper = ScrollView(this).apply {
            addView(container)
        }

        dialogRef = AlertDialog.Builder(this)
            .setTitle("Duplicate File Policy")
            .setView(scrollWrapper)
            .setNegativeButton("Cancel", null)
            .create()
        dialogRef?.show()
    }

    private fun recordSkippedDuplicate(item: PendingDuplicateItem, reason: String) {
        batchSkippedCount++
        queueEntries.add(
            0,
            QueueEntry(
                batchId = currentBatchId,
                mediaKey = item.mediaKey,
                url = item.mediaUrl,
                thumbnailUrl = item.thumbnailUrl,
                fileName = item.existingRecord.fileName,
                folder = item.folder,
                type = item.type,
                status = "SKIPPED",
                detailMessage = reason,
                timestamp = System.currentTimeMillis()
            )
        )
        logEvent("DUPLICATE", "Skipped ${item.existingRecord.fileName}: $reason")
        updateLiveStatusBanner()
        if (tabQueue.visibility == View.VISIBLE) renderQueueUI()
    }

    private fun startApprovedDuplicateDownload(item: PendingDuplicateItem) {
        val nextCopyNumber = item.existingRecord.redownloadCount + 1
        val copyFileName = buildDeterministicFileName(
            folder = item.folder,
            canonicalKey = item.mediaKey,
            mediaUrl = item.mediaUrl,
            type = item.type,
            duplicateCopyNumber = nextCopyNumber
        )
        startVerifiedDownloadTask(
            canonicalKey = item.mediaKey,
            mediaUrl = item.mediaUrl,
            thumbnailUrl = item.thumbnailUrl,
            folder = item.folder,
            type = item.type,
            fileName = copyFileName,
            isApprovedDuplicate = true,
            duplicateCopyNumber = nextCopyNumber
        )
    }

    // =========================================================================
    // 4. DELETE ALL DATA (SETTINGS, DUPLICATES DB, LOGS, CACHE & DEVICE STORAGE)
    // =========================================================================
    private fun promptDeleteAllData() {
        val message = "Are you sure you want to delete all the:\n\n" +
            "• Saved App Settings & Preferences (xdown_prefs)\n" +
            "• Duplicate & Download Memory Database (download_history_db.json)\n" +
            "• Debug & Crash Logs (xdown_debug_crash.log)\n" +
            "• WebView Cache, Storage & X Login Cookies\n" +
            "• Downloaded Media Files in Device Storage (Downloads/XMedia)"

        val dialog = AlertDialog.Builder(this)
            .setTitle("Delete All Data?")
            .setMessage(message)
            .setPositiveButton("Yes, Delete All") { d, _ ->
                d.dismiss()
                executeDeleteAllData()
            }
            .setNegativeButton("Cancel", null)
            .create()
        dialog.show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.setTextColor(Color.parseColor("#D32F2F"))
    }

    private fun executeDeleteAllData() {
        // 1. Stop any running batch, browse capture, or scrolling
        isFullPageMode = false
        isScrollPaused = false
        isBrowseCaptureMode = false
        isCapturingActive = false
        allowDuplicatesForCurrentBatch = false
        skipDuplicatesForCurrentBatch = false
        allowNextSingleDuplicateOnce = false
        btnPauseResumeScroll.isEnabled = false
        btnPauseResumeScroll.text = "Pause"
        webView.evaluateJavascript("window.stopAutoScroll = true; window.pauseAutoScroll = false;", null)

        // 2. Clear in-memory maps, queues, thumbnail cache & counters
        downloadedHistoryMap.clear()
        batchDiscoveredKeys.clear()
        inFlightKeys.clear()
        pendingDuplicatePrompts.clear()
        resetBatchCounters()
        clearQueueViewAndThumbnails()

        // 3. Clear SharedPreferences & JSON / Log files
        prefs.edit().clear().commit()
        if (historyFile.exists()) historyFile.delete()
        if (logFile.exists()) logFile.delete()

        // 4. Clear WebView cache, storage & cookies
        webView.clearCache(true)
        webView.clearHistory()
        webView.clearFormData()
        WebStorage.getInstance().deleteAllData()
        CookieManager.getInstance().removeAllCookies(null)
        CookieManager.getInstance().flush()
        cacheDir.deleteRecursively()
        codeCacheDir.deleteRecursively()

        // 5. Delete Downloads/XMedia from device storage in background
        lifecycleScope.launch(Dispatchers.IO) {
            val deletedCount = deleteXMediaFromDeviceStorage()
            withContext(Dispatchers.Main) {
                isSyncingDelayInputs = true
                switchAutoRetry.isChecked = true
                switchDownloadVideos.isChecked = true
                switchDownloadPictures.isChecked = true
                duplicatePolicyGroup.check(R.id.btnDupNo)
                scrollModeGroup.check(R.id.btnScrollSlow)
                settingsScrollModeGroup.check(R.id.btnSettingsScrollSlow)
                etCustomDelay.setText("2.5")
                etSettingsCustomDelay.setText("2.5")
                isSyncingDelayInputs = false

                refreshLogsUI()
                Toast.makeText(
                    this@MainActivity,
                    "All data deleted ($deletedCount file(s) removed from Downloads/XMedia)",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun deleteXMediaFromDeviceStorage(): Int {
        var deletedCount = 0
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val projection = arrayOf(MediaStore.Downloads._ID)
            val selection = "${MediaStore.Downloads.RELATIVE_PATH} LIKE ?"
            val selectionArgs = arrayOf("${Environment.DIRECTORY_DOWNLOADS}/XMedia%")
            try {
                contentResolver.query(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    projection,
                    selection,
                    selectionArgs,
                    null
                )?.use { cursor ->
                    val idIdx = cursor.getColumnIndex(MediaStore.Downloads._ID)
                    while (cursor.moveToNext()) {
                        if (idIdx >= 0) {
                            val id = cursor.getLong(idIdx)
                            val uri = ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, id)
                            deletedCount += contentResolver.delete(uri, null, null)
                        }
                    }
                }
            } catch (_: Exception) {
            }
        }
        try {
            val xmediaDir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                "XMedia"
            )
            if (xmediaDir.exists()) {
                val fileCount = xmediaDir.walkTopDown().count { it.isFile }
                xmediaDir.deleteRecursively()
                if (deletedCount == 0) deletedCount = fileCount
            }
        } catch (_: Exception) {
        }
        return deletedCount
    }

    // =========================================================================
    // 5. DEVICE STORAGE CAPACITY CHECK & 10-SECOND AUTO-MONITOR
    // =========================================================================
    private fun getAvailableDeviceBytes(): Long {
        return try {
            val downloadsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            if (!downloadsDir.exists()) downloadsDir.mkdirs()
            val stat = StatFs(downloadsDir.path)
            stat.availableBlocksLong * stat.blockSizeLong
        } catch (_: Exception) {
            Long.MAX_VALUE
        }
    }

    private fun isDeviceStorageCriticallyLow(requiredBytes: Long = 50L * 1024 * 1024): Boolean {
        val free = getAvailableDeviceBytes()
        val threshold = maxOf(requiredBytes, 50L * 1024 * 1024)
        return free < threshold
    }

    private fun handleStorageCapacityFailure(entry: QueueEntry) {
        entry.isStorageError = true
        isStorageDialogDismissedByUser = false
        showOrUpdateStorageCapacityDialog()
        startStorageAutoCheckLoop()
    }

    private fun showOrUpdateStorageCapacityDialog() {
        val freeLabel = formatBytes(getAvailableDeviceBytes())
        val storageFailedCount = queueEntries.count { it.status == "FAILED" && it.isStorageError }
        val message = "Download failed due to low device storage capacity.\n\n" +
            "Available Space: $freeLabel\n" +
            "Paused/Failed Items: $storageFailedCount\n\n" +
            "Auto-checking storage every 10 seconds..."

        if (storageDialog?.isShowing == true) {
            storageDialog?.setMessage(message)
            return
        }

        storageDialog = AlertDialog.Builder(this)
            .setTitle("Insufficient Device Storage")
            .setMessage(message)
            .setCancelable(false)
            .setPositiveButton("Retry Now") { dialog, _ ->
                dialog.dismiss()
                retryAllFailedDownloads()
            }
            .setNegativeButton("Close") { dialog, _ ->
                isStorageDialogDismissedByUser = true
                dialog.dismiss()
            }
            .create()
        storageDialog?.show()
    }

    private fun startStorageAutoCheckLoop() {
        if (storageMonitorJob?.isActive == true) return
        storageMonitorJob = lifecycleScope.launch {
            while (isActive) {
                delay(10_000L)
                val storageFailed = queueEntries.filter { it.status == "FAILED" && it.isStorageError }
                if (storageFailed.isEmpty()) {
                    storageDialog?.dismiss()
                    break
                }

                val lowNow = isDeviceStorageCriticallyLow()
                val freeLabel = formatBytes(getAvailableDeviceBytes())
                logEvent("STORAGE_CHECK", "10s storage check: free=$freeLabel, low=$lowNow")

                if (!lowNow) {
                    if (prefs.getBoolean("auto_retry_failed", true)) {
                        storageDialog?.dismiss()
                        Toast.makeText(
                            this@MainActivity,
                            "Storage space freed ($freeLabel). Retrying failed downloads...",
                            Toast.LENGTH_LONG
                        ).show()
                        retryAllFailedDownloads()
                        break
                    } else {
                        isStorageDialogDismissedByUser = false
                        showOrUpdateStorageCapacityDialog()
                        storageDialog?.setMessage(
                            "Device storage space is now available ($freeLabel)!\n\nTap 'Retry Now' to resume ${storageFailed.size} failed download(s)."
                        )
                    }
                } else if (!isStorageDialogDismissedByUser) {
                    showOrUpdateStorageCapacityDialog()
                }
            }
        }
    }

    private fun formatBytes(bytes: Long): String {
        if (bytes <= 0L) return "0 B"
        val kb = bytes / 1024.0
        val mb = kb / 1024.0
        val gb = mb / 1024.0
        return when {
            gb >= 1.0 -> String.format(Locale.US, "%.2f GB", gb)
            mb >= 1.0 -> String.format(Locale.US, "%.2f MB", mb)
            else -> String.format(Locale.US, "%.1f KB", kb)
        }
    }

    // =========================================================================
    // 6. UI BINDING, SCROLL CONTROLS & NAVIGATION
    // =========================================================================
    private fun bindViews() {
        tabDownload = findViewById(R.id.tabDownload)
        tabQueue = findViewById(R.id.tabQueue)
        tabSettings = findViewById(R.id.tabSettings)

        panelLinks = findViewById(R.id.panelLinks)
        panelFullPage = findViewById(R.id.panelFullPage)
        panelBrowse = findViewById(R.id.panelBrowse)
        etMultiLinks = findViewById(R.id.etMultiLinks)
        etProfileUrl = findViewById(R.id.etProfileUrl)
        etCustomDelay = findViewById(R.id.etCustomDelay)
        scrollModeGroup = findViewById(R.id.scrollModeGroup)
        btnPauseResumeScroll = findViewById(R.id.btnPauseResumeScroll)
        tvBrowsePageInfo = findViewById(R.id.tvBrowsePageInfo)
        tvStatus = findViewById(R.id.tvStatus)
        tvFolderTarget = findViewById(R.id.tvFolderTarget)
        webView = findViewById(R.id.xWebView)

        tvQueueSummary = findViewById(R.id.tvQueueSummary)
        queueItemsContainer = findViewById(R.id.queueItemsContainer)

        switchAutoRetry = findViewById(R.id.switchAutoRetry)
        switchDownloadVideos = findViewById(R.id.switchDownloadVideos)
        switchDownloadPictures = findViewById(R.id.switchDownloadPictures)
        duplicatePolicyGroup = findViewById(R.id.duplicatePolicyGroup)
        settingsScrollModeGroup = findViewById(R.id.settingsScrollModeGroup)
        etSettingsCustomDelay = findViewById(R.id.etSettingsCustomDelay)
        tvCrashStatus = findViewById(R.id.tvCrashStatus)
        tvLogPreview = findViewById(R.id.tvLogPreview)
    }

    private fun getScrollDelayMs(): Long {
        val sec = prefs.getFloat("scroll_delay_sec", 2.5f).coerceIn(0.3f, 60.0f)
        return (sec * 1000f).toLong()
    }

    private fun applyLiveScrollConfigToWebView() {
        val mode = prefs.getString("scroll_mode", "SLOW") ?: "SLOW"
        val delayMs = getScrollDelayMs()
        val paused = if (isScrollPaused) "true" else "false"
        val js = """
            if (window.updateScrollConfig) {
                window.pauseAutoScroll = $paused;
                window.updateScrollConfig('$mode', $delayMs);
            }
        """.trimIndent()
        webView.evaluateJavascript(js, null)
    }

    private fun setupBottomNavigation() {
        val bottomNav = findViewById<BottomNavigationView>(R.id.bottomNav)
        bottomNav.setOnItemSelectedListener { item ->
            when (item.itemId) {
                R.id.nav_download -> {
                    tabDownload.visibility = View.VISIBLE
                    tabQueue.visibility = View.GONE
                    tabSettings.visibility = View.GONE
                    true
                }
                R.id.nav_queue -> {
                    tabDownload.visibility = View.GONE
                    tabQueue.visibility = View.VISIBLE
                    tabSettings.visibility = View.GONE
                    renderQueueUI()
                    true
                }
                R.id.nav_settings -> {
                    tabDownload.visibility = View.GONE
                    tabQueue.visibility = View.GONE
                    tabSettings.visibility = View.VISIBLE
                    refreshLogsUI()
                    true
                }
                else -> false
            }
        }
    }

    private fun setupModeSwitcher() {
        val toggleGroup = findViewById<MaterialButtonToggleGroup>(R.id.modeToggleGroup)
        toggleGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            when (checkedId) {
                R.id.btnTabLinks -> {
                    panelLinks.visibility = View.VISIBLE
                    panelFullPage.visibility = View.GONE
                    panelBrowse.visibility = View.GONE
                }
                R.id.btnTabFullPage -> {
                    panelLinks.visibility = View.GONE
                    panelFullPage.visibility = View.VISIBLE
                    panelBrowse.visibility = View.GONE
                }
                R.id.btnTabBrowse -> {
                    panelLinks.visibility = View.GONE
                    panelFullPage.visibility = View.GONE
                    panelBrowse.visibility = View.VISIBLE
                    updateBrowseContextFromWebView(webView.url)
                }
            }
        }
    }

    private fun setupQueueControls() {
        val filterGroup = findViewById<MaterialButtonToggleGroup>(R.id.queueFilterGroup)
        filterGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            currentQueueFilter = when (checkedId) {
                R.id.btnFilterSaved -> "SAVED"
                R.id.btnFilterFailed -> "FAILED"
                R.id.btnFilterSkipped -> "SKIPPED"
                else -> "ALL"
            }
            renderQueueUI()
        }

        findViewById<MaterialButton>(R.id.btnRetryAllFailed).setOnClickListener {
            retryAllFailedDownloads()
        }

        // Manual reset of Queue items, Queue counters, rendered views, and cached thumbnails
        findViewById<MaterialButton>(R.id.btnClearQueueList).setOnClickListener {
            clearQueueViewAndThumbnails()
            Toast.makeText(this, "Queue view, thumbnails, and queue counters cleared", Toast.LENGTH_SHORT).show()
        }
    }

    // =========================================================================
    // 7. QUEUE UI WITH PHOTO & VIDEO THUMBNAILS (OWN QUEUE ITEM COUNTS)
    // =========================================================================
    private fun renderQueueUI() {
        val queueVerified = queueEntries.count { it.status == "SAVED" }
        val queueFailed = queueEntries.count { it.status == "FAILED" }
        val queueSkipped = queueEntries.count { it.status == "SKIPPED" }
        tvQueueSummary.text =
            "Verified: $queueVerified | Failed: $queueFailed | Duplicates Skipped: $queueSkipped"

        queueItemsContainer.removeAllViews()
        val filtered = queueEntries.filter {
            currentQueueFilter == "ALL" || it.status == currentQueueFilter
        }

        if (filtered.isEmpty()) {
            val emptyTv = TextView(this).apply {
                text = "No items in this queue view."
                textSize = 13f
                setPadding(8, 24, 8, 8)
            }
            queueItemsContainer.addView(emptyTv)
            return
        }

        val density = resources.displayMetrics.density
        val thumbSizePx = (56 * density).toInt()
        val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.US)

        filtered.take(120).forEach { entry ->
            val card = MaterialCardView(this).apply {
                radius = 16f
                cardElevation = 2f
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                lp.setMargins(0, 0, 0, 12)
                layoutParams = lp
            }

            val outerRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(16, 14, 16, 14)
            }

            // Rounded Thumbnail Container (56dp x 56dp)
            val thumbCard = MaterialCardView(this).apply {
                radius = 10 * density
                cardElevation = 0f
                setCardBackgroundColor(Color.parseColor("#1E242B"))
                val lp = LinearLayout.LayoutParams(thumbSizePx, thumbSizePx)
                lp.marginEnd = (12 * density).toInt()
                layoutParams = lp
            }

            val thumbFrame = FrameLayout(this).apply {
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            }

            val thumbImage = ImageView(this).apply {
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
                scaleType = ImageView.ScaleType.CENTER_CROP
                setImageResource(
                    if (entry.type == "video") android.R.drawable.ic_media_play
                    else android.R.drawable.ic_menu_gallery
                )
            }
            thumbFrame.addView(thumbImage)

            if (entry.type == "video") {
                val badge = TextView(this).apply {
                    text = "▶ VID"
                    textSize = 8f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(Color.WHITE)
                    setBackgroundColor(Color.parseColor("#AA000000"))
                    setPadding(6, 2, 6, 2)
                    val blp = FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.WRAP_CONTENT,
                        FrameLayout.LayoutParams.WRAP_CONTENT,
                        Gravity.BOTTOM or Gravity.END
                    )
                    layoutParams = blp
                }
                thumbFrame.addView(badge)
            }

            thumbCard.addView(thumbFrame)
            outerRow.addView(thumbCard)
            loadThumbnailAsync(entry, thumbImage)

            // File Details Column
            val textCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }

            val title = TextView(this).apply {
                text = "[${entry.type.uppercase()}] ${entry.fileName}"
                textSize = 12f
                setTypeface(null, Typeface.BOLD)
            }
            val sub = TextView(this).apply {
                text = "XMedia/${entry.folder} • ${entry.status}: ${entry.detailMessage} (${timeFmt.format(Date(entry.timestamp))})"
                textSize = 11f
            }

            textCol.addView(title)
            textCol.addView(sub)
            outerRow.addView(textCol)

            if (entry.status == "FAILED") {
                val retryBtn = MaterialButton(this).apply {
                    text = "Retry"
                    textSize = 11f
                    setOnClickListener {
                        retrySingleEntry(entry)
                    }
                }
                outerRow.addView(retryBtn)
            }

            card.addView(outerRow)
            queueItemsContainer.addView(card)
        }
    }

    private fun loadThumbnailAsync(entry: QueueEntry, targetView: ImageView) {
        val generationAtStart = queueViewGeneration
        targetView.tag = entry.mediaKey
        val cached = thumbnailCache.get(entry.mediaKey)
        if (cached != null && !cached.isRecycled) {
            targetView.setImageBitmap(cached)
            return
        }

        lifecycleScope.launch(Dispatchers.IO) {
            val bmp = decodeEntryThumbnail(entry)
            if (bmp != null) {
                withContext(Dispatchers.Main) {
                    if (generationAtStart == queueViewGeneration) {
                        thumbnailCache.put(entry.mediaKey, bmp)
                        if (targetView.tag == entry.mediaKey) {
                            targetView.setImageBitmap(bmp)
                        }
                    } else {
                        if (!bmp.isRecycled) bmp.recycle()
                    }
                }
            }
        }
    }

    private fun decodeEntryThumbnail(entry: QueueEntry): Bitmap? {
        // 1. Try decoding from saved local file in Downloads/XMedia/<folder>/<Videos|Pictures>/
        val localBmp = decodeLocalSavedThumbnail(entry)
        if (localBmp != null) return localBmp

        // 2. Fallback: fetch lightweight preview thumbnail from X CDN URL
        val previewUrl = when {
            !entry.thumbnailUrl.isNullOrBlank() -> entry.thumbnailUrl
            entry.type == "image" -> entry.url.replace("name=orig", "name=small")
            else -> null
        }
        if (!previewUrl.isNullOrBlank()) {
            return fetchRemoteThumbnailBitmap(previewUrl)
        }
        return null
    }

    private fun decodeLocalSavedThumbnail(entry: QueueEntry): Bitmap? {
        val subFolder = if (entry.type == "video") "Videos" else "Pictures"
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val relativePath = "${Environment.DIRECTORY_DOWNLOADS}/XMedia/${entry.folder}/$subFolder/"
                val projection = arrayOf(MediaStore.Downloads._ID)
                val selection = "${MediaStore.Downloads.RELATIVE_PATH} = ? AND ${MediaStore.Downloads.DISPLAY_NAME} = ?"
                val selectionArgs = arrayOf(relativePath, entry.fileName)

                contentResolver.query(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    projection,
                    selection,
                    selectionArgs,
                    null
                )?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val idIdx = cursor.getColumnIndex(MediaStore.Downloads._ID)
                        if (idIdx >= 0) {
                            val uri = ContentUris.withAppendedId(
                                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                                cursor.getLong(idIdx)
                            )
                            return if (entry.type == "video") {
                                try {
                                    contentResolver.loadThumbnail(uri, Size(160, 160), null)
                                } catch (_: Exception) {
                                    extractVideoFrameFromUri(uri)
                                }
                            } else {
                                contentResolver.openInputStream(uri)?.use { stream ->
                                    val opts = BitmapFactory.Options().apply { inSampleSize = 4 }
                                    BitmapFactory.decodeStream(stream, null, opts)
                                }
                            }
                        }
                    }
                }
            } else {
                val file = File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                    "XMedia/${entry.folder}/$subFolder/${entry.fileName}"
                )
                if (file.exists()) {
                    return if (entry.type == "video") {
                        extractVideoFrameFromUri(Uri.fromFile(file))
                    } else {
                        val opts = BitmapFactory.Options().apply { inSampleSize = 4 }
                        BitmapFactory.decodeFile(file.absolutePath, opts)
                    }
                }
            }
        } catch (_: Exception) {
        }
        return null
    }

    private fun extractVideoFrameFromUri(uri: Uri): Bitmap? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(this, uri)
            retriever.getFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
        } catch (_: Exception) {
            null
        } finally {
            try { retriever.release() } catch (_: Exception) {}
        }
    }

    private fun fetchRemoteThumbnailBitmap(imageUrl: String): Bitmap? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(imageUrl).openConnection() as HttpURLConnection).apply {
                connectTimeout = 5000
                readTimeout = 5000
                setRequestProperty("User-Agent", chromeUserAgent)
                setRequestProperty("Referer", "https://x.com/")
            }
            if (conn.responseCode == HttpURLConnection.HTTP_OK) {
                conn.inputStream.use { stream ->
                    val opts = BitmapFactory.Options().apply { inSampleSize = 2 }
                    BitmapFactory.decodeStream(stream, null, opts)
                }
            } else null
        } catch (_: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    // =========================================================================
    // 8. SETTINGS CONTROLS
    // =========================================================================
    private fun setupSettingsControls() {
        switchAutoRetry.isChecked = prefs.getBoolean("auto_retry_failed", true)
        switchDownloadVideos.isChecked = prefs.getBoolean("download_videos", true)
        switchDownloadPictures.isChecked = prefs.getBoolean("download_pictures", true)

        switchAutoRetry.setOnCheckedChangeListener { _, checked ->
            prefs.edit().putBoolean("auto_retry_failed", checked).apply()
            logEvent("SETTINGS", "Auto-retry failed downloads set to $checked")
        }
        switchDownloadVideos.setOnCheckedChangeListener { _, checked ->
            prefs.edit().putBoolean("download_videos", checked).apply()
            logEvent("SETTINGS", "Download videos set to $checked")
        }
        switchDownloadPictures.setOnCheckedChangeListener { _, checked ->
            prefs.edit().putBoolean("download_pictures", checked).apply()
            logEvent("SETTINGS", "Download pictures set to $checked")
        }

        val savedDupPolicy = prefs.getString("duplicate_policy", "NO") ?: "NO"
        duplicatePolicyGroup.check(if (savedDupPolicy == "ALWAYS") R.id.btnDupAlways else R.id.btnDupNo)
        duplicatePolicyGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            allowDuplicatesForCurrentBatch = false
            skipDuplicatesForCurrentBatch = false
            val newPolicy = if (checkedId == R.id.btnDupAlways) "ALWAYS" else "NO"
            prefs.edit().putString("duplicate_policy", newPolicy).apply()
            logEvent("SETTINGS", "Duplicate policy updated to $newPolicy")
        }

        val savedScrollMode = prefs.getString("scroll_mode", "SLOW") ?: "SLOW"
        scrollModeGroup.check(if (savedScrollMode == "END") R.id.btnScrollEnd else R.id.btnScrollSlow)
        settingsScrollModeGroup.check(if (savedScrollMode == "END") R.id.btnSettingsScrollEnd else R.id.btnSettingsScrollSlow)

        scrollModeGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            val mode = if (checkedId == R.id.btnScrollEnd) "END" else "SLOW"
            prefs.edit().putString("scroll_mode", mode).apply()
            settingsScrollModeGroup.check(if (mode == "END") R.id.btnSettingsScrollEnd else R.id.btnSettingsScrollSlow)
            applyLiveScrollConfigToWebView()
            logEvent("SCROLL", "Scroll mode set to $mode")
        }

        settingsScrollModeGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            val mode = if (checkedId == R.id.btnScrollEnd) "END" else "SLOW"
            prefs.edit().putString("scroll_mode", mode).apply()
            scrollModeGroup.check(if (mode == "END") R.id.btnScrollEnd else R.id.btnScrollSlow)
            applyLiveScrollConfigToWebView()
            logEvent("SCROLL", "Scroll mode set to $mode")
        }

        val savedDelay = prefs.getFloat("scroll_delay_sec", 2.5f)
        etCustomDelay.setText(savedDelay.toString())
        etSettingsCustomDelay.setText(savedDelay.toString())

        etCustomDelay.doAfterTextChanged { editable ->
            if (isSyncingDelayInputs) return@doAfterTextChanged
            val value = editable?.toString()?.toFloatOrNull()
            if (value != null && value >= 0.3f) {
                prefs.edit().putFloat("scroll_delay_sec", value).apply()
                isSyncingDelayInputs = true
                etSettingsCustomDelay.setText(value.toString())
                isSyncingDelayInputs = false
                applyLiveScrollConfigToWebView()
            }
        }

        findViewById<MaterialButton>(R.id.btnSaveCustomDelay).setOnClickListener {
            val value = etSettingsCustomDelay.text?.toString()?.toFloatOrNull()
            if (value == null || value < 0.3f) {
                Toast.makeText(this, "Enter a delay of at least 0.3 seconds", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            prefs.edit().putFloat("scroll_delay_sec", value).apply()
            isSyncingDelayInputs = true
            etCustomDelay.setText(value.toString())
            isSyncingDelayInputs = false
            applyLiveScrollConfigToWebView()
            Toast.makeText(this, "Scroll delay set to ${value}s", Toast.LENGTH_SHORT).show()
        }

        findViewById<MaterialButton>(R.id.btnExportLogs).setOnClickListener {
            exportLogsToDownloads()
        }

        findViewById<MaterialButton>(R.id.btnClearLogs).setOnClickListener {
            if (logFile.exists()) logFile.delete()
            prefs.edit().remove("last_crash_time").apply()
            refreshLogsUI()
            Toast.makeText(this, "Logs cleared", Toast.LENGTH_SHORT).show()
        }

        findViewById<MaterialButton>(R.id.btnDeleteAllData).setOnClickListener {
            promptDeleteAllData()
        }
    }

    private fun refreshLogsUI() {
        val lastCrash = prefs.getString("last_crash_time", null)
        tvCrashStatus.text = if (lastCrash != null) {
            "Last crash auto-saved at: $lastCrash (Tap Export Log File to save/share)"
        } else {
            "Auto-crash capture active. No crashes recorded."
        }

        tvLogPreview.text = if (logFile.exists()) {
            logFile.readText().takeLast(2500).ifBlank { "No log entries yet." }
        } else {
            "No log entries yet."
        }
    }

    // =========================================================================
    // 9. DOWNLOAD, PAUSE/RESUME SCROLL, FREE-BROWSE & VERIFICATION ENGINE
    // =========================================================================
    private fun setupDownloadButtons() {
        findViewById<MaterialButton>(R.id.btnLoginX).setOnClickListener {
            isCapturingActive = false
            isFullPageMode = false
            isScrollPaused = false
            isBrowseCaptureMode = false
            btnPauseResumeScroll.isEnabled = false
            btnPauseResumeScroll.text = "Pause"
            webView.evaluateJavascript("window.stopAutoScroll = true; window.pauseAutoScroll = false;", null)
            tvStatus.text = "Sign in to your X account below, then run your download."
            logEvent("AUTH", "User opened X sign-in page")
            webView.loadUrl("https://x.com/i/flow/login")
        }

        findViewById<MaterialButton>(R.id.btnPasteLinks).setOnClickListener {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clipText = clipboard.primaryClip?.getItemAt(0)?.text?.toString() ?: ""
            if (clipText.isNotBlank()) {
                val current = etMultiLinks.text?.toString().orEmpty()
                etMultiLinks.setText(if (current.isBlank()) clipText else "$current\n$clipText")
            }
        }

        findViewById<MaterialButton>(R.id.btnClearLinks).setOnClickListener {
            etMultiLinks.setText("")
        }

        findViewById<MaterialButton>(R.id.btnDownloadLinks).setOnClickListener {
            val rawText = etMultiLinks.text?.toString().orEmpty()
            val links = extractLinks(rawText)

            if (links.isEmpty()) {
                tvStatus.text = "No valid X links found. Paste at least one https://x.com/... link."
                return@setOnClickListener
            }
            processBatchLinks(links)
        }

        findViewById<MaterialButton>(R.id.btnStartFullPage).setOnClickListener {
            var targetUrl = etProfileUrl.text?.toString()?.trim().orEmpty()
            if (targetUrl.isBlank()) {
                tvStatus.text = "Enter a valid X profile URL or @username first."
                return@setOnClickListener
            }
            if (!targetUrl.startsWith("http")) {
                targetUrl = "https://x.com/${targetUrl.removePrefix("@")}/media"
            }

            etCustomDelay.text?.toString()?.toFloatOrNull()?.let { d ->
                if (d >= 0.3f) prefs.edit().putFloat("scroll_delay_sec", d).apply()
            }

            // Reset ONLY the Download tab's batch counters; keep Queue items untouched
            resetBatchCounters()
            isFullPageMode = true
            isScrollPaused = false
            isBrowseCaptureMode = false
            isCapturingActive = true
            allowDuplicatesForCurrentBatch = false
            skipDuplicatesForCurrentBatch = false
            allowNextSingleDuplicateOnce = false
            batchDiscoveredKeys.clear()
            activeFolder = extractFolderName(targetUrl)

            btnPauseResumeScroll.isEnabled = true
            btnPauseResumeScroll.text = "Pause"

            val modeLabel = if (prefs.getString("scroll_mode", "SLOW") == "END") "Jump-to-End" else "Slow Scroll"
            logEvent("FULL_PAGE", "Started $modeLabel (${getScrollDelayMs()}ms) for @$activeFolder")
            tvFolderTarget.text = "Saving to: Downloads/XMedia/$activeFolder/Videos & Pictures"
            tvStatus.text = "Loading @$activeFolder ($modeLabel, ${prefs.getFloat("scroll_delay_sec", 2.5f)}s)..."
            webView.loadUrl(targetUrl)
        }

        // Pause / Resume scrolling without stopping the active batch/operation
        btnPauseResumeScroll.setOnClickListener {
            if (!isFullPageMode) return@setOnClickListener
            isScrollPaused = !isScrollPaused
            if (isScrollPaused) {
                btnPauseResumeScroll.text = "Resume"
                webView.evaluateJavascript("window.pauseAutoScroll = true;", null)
                logEvent("SCROLL", "Auto-scroll paused by user (capture still active)")
                tvStatus.text = "Scroll Paused — Verified: $batchVerifiedCount | Failed: $batchFailedCount | Duplicates Skipped: $batchSkippedCount (@$activeFolder)"
            } else {
                btnPauseResumeScroll.text = "Pause"
                val mode = prefs.getString("scroll_mode", "SLOW") ?: "SLOW"
                val delayMs = getScrollDelayMs()
                webView.evaluateJavascript(
                    "window.pauseAutoScroll = false; if (window.updateScrollConfig) window.updateScrollConfig('$mode', $delayMs);",
                    null
                )
                logEvent("SCROLL", "Auto-scroll resumed by user")
                updateLiveStatusBanner()
            }
        }

        findViewById<MaterialButton>(R.id.btnStopFullPage).setOnClickListener {
            isFullPageMode = false
            isScrollPaused = false
            isCapturingActive = false
            allowDuplicatesForCurrentBatch = false
            skipDuplicatesForCurrentBatch = false
            allowNextSingleDuplicateOnce = false
            btnPauseResumeScroll.isEnabled = false
            btnPauseResumeScroll.text = "Pause"
            webView.evaluateJavascript("window.stopAutoScroll = true; window.pauseAutoScroll = false;", null)
            logEvent("FULL_PAGE", "Stopped full page capture for @$activeFolder")
            tvStatus.text = "Stopped full-page capture. Verified: $batchVerifiedCount | Failed: $batchFailedCount | Duplicates Skipped: $batchSkippedCount"
        }

        // Free-Browse / Current Page Capture Controls (DMs, Reposts, Bookmarks, Any Page)
        findViewById<MaterialButton>(R.id.btnStartBrowseCapture).setOnClickListener {
            resetBatchCounters()
            isFullPageMode = false
            isScrollPaused = false
            isBrowseCaptureMode = true
            isCapturingActive = true
            allowDuplicatesForCurrentBatch = false
            skipDuplicatesForCurrentBatch = false
            allowNextSingleDuplicateOnce = false
            batchDiscoveredKeys.clear()
            btnPauseResumeScroll.isEnabled = false
            btnPauseResumeScroll.text = "Pause"

            updateBrowseContextFromWebView(webView.url)
            logEvent("BROWSE_CAPTURE", "Started Current Page capture in folder '$activeFolder' (${webView.url})")
            webView.evaluateJavascript(
                "window.stopAutoScroll = true; if (window.scanCurrentPageMedia) window.scanCurrentPageMedia();",
                null
            )
            updateLiveStatusBanner()
        }

        findViewById<MaterialButton>(R.id.btnScanCurrentDom).setOnClickListener {
            if (!isCapturingActive) {
                resetBatchCounters()
                isFullPageMode = false
                isScrollPaused = false
                isBrowseCaptureMode = true
                isCapturingActive = true
                allowDuplicatesForCurrentBatch = false
                skipDuplicatesForCurrentBatch = false
                allowNextSingleDuplicateOnce = false
                batchDiscoveredKeys.clear()
            }
            updateBrowseContextFromWebView(webView.url)
            webView.evaluateJavascript(
                "if (window.scanCurrentPageMedia) window.scanCurrentPageMedia();",
                null
            )
            Toast.makeText(this, "Scanning current page media...", Toast.LENGTH_SHORT).show()
        }

        findViewById<MaterialButton>(R.id.btnStopBrowseCapture).setOnClickListener {
            isBrowseCaptureMode = false
            isCapturingActive = false
            allowDuplicatesForCurrentBatch = false
            skipDuplicatesForCurrentBatch = false
            allowNextSingleDuplicateOnce = false
            logEvent("BROWSE_CAPTURE", "Stopped Current Page capture")
            tvStatus.text = "Stopped page capture. Verified: $batchVerifiedCount | Failed: $batchFailedCount | Duplicates Skipped: $batchSkippedCount"
        }

        findViewById<MaterialButton>(R.id.btnDuplicatePrompt).setOnClickListener {
            showManualDuplicatePolicyDialog()
        }
    }

    private fun updateBrowseContextFromWebView(currentUrl: String?) {
        val url = currentUrl.orEmpty()
        activeFolder = extractFolderName(url)
        tvFolderTarget.text = "Saving to: Downloads/XMedia/$activeFolder/Videos & Pictures"
        if (::tvBrowsePageInfo.isInitialized) {
            val shortUrl = url.removePrefix("https://").take(46)
            tvBrowsePageInfo.text = if (shortUrl.isNotBlank()) {
                "Page: $shortUrl -> Folder: XMedia/$activeFolder"
            } else {
                "Navigate freely below (Reposts, DMs, Bookmarks, Profiles), then tap Capture Page."
            }
        }
    }

    private fun extractLinks(raw: String): List<String> {
        val separated = raw.replace(Regex("(?i)(https?://)"), "\n$1")
        return Regex("https?://[^\\s\"'<>]+")
            .findAll(separated)
            .map { it.value.trim().trimEnd(',', '.', ';', ')') }
            .filter { it.contains("x.com/") || it.contains("twitter.com/") }
            .distinct()
            .toList()
    }

    private fun normalizePostUrl(url: String): String {
        val match = Regex("(https?://(?:www\\.)?(?:x|twitter)\\.com/[A-Za-z0-9_]+/status/\\d+)").find(url)
        return match?.groupValues?.get(1) ?: url
    }

    private fun extractFolderName(url: String): String {
        return try {
            val uri = Uri.parse(url)
            val segments = uri.pathSegments
            val firstSegment = segments.firstOrNull()?.trim()?.removePrefix("@") ?: return "Link"
            val lower = firstSegment.lowercase()

            when {
                lower == "messages" -> "DMs"
                lower == "i" && segments.getOrNull(1)?.equals("bookmarks", ignoreCase = true) == true -> "Bookmarks"
                lower == "explore" || lower == "search" -> "Explore"
                lower == "home" -> "Home"
                !reservedPaths.contains(lower) && firstSegment.matches(Regex("^[A-Za-z0-9_]{1,30}$")) -> firstSegment
                else -> "Link"
            }
        } catch (_: Exception) {
            "Link"
        }
    }

    private fun processBatchLinks(links: List<String>) {
        // Reset ONLY the Download tab's batch counters; keep Queue items untouched
        resetBatchCounters()
        isFullPageMode = false
        isScrollPaused = false
        isBrowseCaptureMode = false
        isCapturingActive = true
        allowDuplicatesForCurrentBatch = false
        skipDuplicatesForCurrentBatch = false
        allowNextSingleDuplicateOnce = false
        batchDiscoveredKeys.clear()
        btnPauseResumeScroll.isEnabled = false
        btnPauseResumeScroll.text = "Pause"

        logEvent("BATCH", "Starting batch of ${links.size} links")

        lifecycleScope.launch {
            links.forEachIndexed { index, rawUrl ->
                val cleanUrl = normalizePostUrl(rawUrl)
                activeFolder = extractFolderName(cleanUrl)
                currentPageFinished = false

                tvFolderTarget.text = "Saving to: Downloads/XMedia/$activeFolder/Videos & Pictures"
                tvStatus.text = "Loading link ${index + 1} of ${links.size} (@$activeFolder)..."

                webView.loadUrl(cleanUrl)

                var waited = 0
                while (!currentPageFinished && waited < 8000) {
                    delay(300)
                    waited += 300
                }
                delay(2500)
            }
            isCapturingActive = false
            allowDuplicatesForCurrentBatch = false
            skipDuplicatesForCurrentBatch = false
            allowNextSingleDuplicateOnce = false
            updateLiveStatusBanner()
        }
    }

    private fun startVerifiedDownloadTask(
        canonicalKey: String,
        mediaUrl: String,
        thumbnailUrl: String?,
        folder: String,
        type: String,
        fileName: String,
        isApprovedDuplicate: Boolean,
        duplicateCopyNumber: Int
    ) {
        val now = System.currentTimeMillis()
        val entryBatchId = currentBatchId

        if (isDeviceStorageCriticallyLow()) {
            inFlightKeys.remove(canonicalKey)
            batchFailedCount++
            val failedEntry = QueueEntry(
                batchId = entryBatchId,
                mediaKey = canonicalKey,
                url = mediaUrl,
                thumbnailUrl = thumbnailUrl,
                fileName = fileName,
                folder = folder,
                type = type,
                status = "FAILED",
                detailMessage = "Insufficient device storage",
                isStorageError = true,
                isApprovedDuplicate = isApprovedDuplicate,
                timestamp = now
            )
            queueEntries.add(0, failedEntry)
            handleStorageCapacityFailure(failedEntry)
            updateLiveStatusBanner()
            if (tabQueue.visibility == View.VISIBLE) renderQueueUI()
            return
        }

        inFlightKeys.add(canonicalKey)
        val queueEntry = QueueEntry(
            batchId = entryBatchId,
            mediaKey = canonicalKey,
            url = mediaUrl,
            thumbnailUrl = thumbnailUrl,
            fileName = fileName,
            folder = folder,
            type = type,
            status = "VERIFYING",
            detailMessage = if (isApprovedDuplicate) "Downloading duplicate copy #$duplicateCopyNumber..." else "Downloading & verifying...",
            isApprovedDuplicate = isApprovedDuplicate,
            timestamp = now
        )
        queueEntries.add(0, queueEntry)

        val downloadId = enqueueSortedDownload(mediaUrl, type, folder, fileName)
        verifyDownloadInBackground(downloadId, queueEntry, duplicateCopyNumber)

        logEvent("DOWNLOAD", "Enqueued $fileName -> XMedia/$folder/")
        updateLiveStatusBanner()
        if (tabQueue.visibility == View.VISIBLE) renderQueueUI()
    }

    private fun retrySingleEntry(entry: QueueEntry) {
        if (entry.status == "FAILED" && entry.batchId == currentBatchId && batchFailedCount > 0) {
            batchFailedCount--
        }
        inFlightKeys.add(entry.mediaKey)
        entry.status = "VERIFYING"
        entry.detailMessage = "Retrying download..."
        entry.isStorageError = false
        entry.timestamp = System.currentTimeMillis()
        updateLiveStatusBanner()
        if (tabQueue.visibility == View.VISIBLE) renderQueueUI()

        val downloadId = enqueueSortedDownload(entry.url, entry.type, entry.folder, entry.fileName)
        verifyDownloadInBackground(downloadId, entry, duplicateCopyNumber = 0)
    }

    private fun retryAllFailedDownloads() {
        val failedItems = queueEntries.filter { it.status == "FAILED" }
        if (failedItems.isEmpty()) {
            Toast.makeText(this, "No failed downloads to retry", Toast.LENGTH_SHORT).show()
            return
        }
        Toast.makeText(this, "Retrying ${failedItems.size} failed download(s)...", Toast.LENGTH_SHORT).show()
        failedItems.forEach { retrySingleEntry(it) }
    }

    private fun verifyDownloadInBackground(
        downloadId: Long,
        entry: QueueEntry,
        duplicateCopyNumber: Int
    ) {
        lifecycleScope.launch(Dispatchers.IO) {
            val manager = getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
            val query = DownloadManager.Query().setFilterById(downloadId)
            var isDone = false
            var stalledTicks = 0
            var lastBytes = -1L

            while (!isDone && stalledTicks < 90) {
                delay(700)

                var cursor: Cursor? = null
                try {
                    cursor = manager.query(query)
                    if (cursor != null && cursor.moveToFirst()) {
                        val statusIdx = cursor.getColumnIndex(DownloadManager.COLUMN_STATUS)
                        val reasonIdx = cursor.getColumnIndex(DownloadManager.COLUMN_REASON)
                        val totalIdx = cursor.getColumnIndex(DownloadManager.COLUMN_TOTAL_SIZE_BYTES)
                        val bytesIdx = cursor.getColumnIndex(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR)
                        val uriIdx = cursor.getColumnIndex(DownloadManager.COLUMN_LOCAL_URI)
                        val titleIdx = cursor.getColumnIndex(DownloadManager.COLUMN_TITLE)

                        val status = if (statusIdx >= 0) cursor.getInt(statusIdx) else -1
                        val reason = if (reasonIdx >= 0) cursor.getInt(reasonIdx) else 0
                        val totalBytes = if (totalIdx >= 0) cursor.getLong(totalIdx) else -1L
                        val downloadedBytes = if (bytesIdx >= 0) cursor.getLong(bytesIdx) else 0L
                        val localUriStr = if (uriIdx >= 0) cursor.getString(uriIdx) else null
                        val actualTitle = if (titleIdx >= 0) cursor.getString(titleIdx) else ""

                        if (downloadedBytes > lastBytes) {
                            lastBytes = downloadedBytes
                            stalledTicks = 0
                        } else {
                            stalledTicks++
                        }

                        if (status == DownloadManager.STATUS_SUCCESSFUL) {
                            isDone = true
                            val verifiedSize = verifyCompletedFile(
                                manager = manager,
                                downloadId = downloadId,
                                localUriStr = localUriStr,
                                expectedTotalBytes = totalBytes,
                                downloadedBytes = downloadedBytes,
                                type = entry.type
                            )
                            val expectedBase = entry.fileName.substringBeforeLast(".")
                            val nameMatches = actualTitle.isNullOrBlank() ||
                                actualTitle == entry.fileName ||
                                actualTitle.startsWith(expectedBase)

                            withContext(Dispatchers.Main) {
                                if (verifiedSize > 0L && nameMatches) {
                                    inFlightKeys.remove(entry.mediaKey)
                                    if (entry.batchId == currentBatchId) {
                                        batchVerifiedCount++
                                    }
                                    entry.status = "SAVED"
                                    entry.isStorageError = false
                                    entry.detailMessage = "Verified (${formatBytes(verifiedSize)})"

                                    val prevRecord = downloadedHistoryMap[entry.mediaKey]
                                    val updatedCopyCount = maxOf(
                                        prevRecord?.redownloadCount ?: 0,
                                        duplicateCopyNumber
                                    )
                                    saveHistoryRecord(
                                        HistoryRecord(
                                            mediaKey = entry.mediaKey,
                                            url = entry.url,
                                            folder = prevRecord?.folder ?: entry.folder,
                                            type = entry.type,
                                            fileName = prevRecord?.fileName ?: entry.fileName,
                                            fileSizeBytes = verifiedSize,
                                            timestamp = System.currentTimeMillis(),
                                            redownloadCount = updatedCopyCount
                                        )
                                    )
                                    logEvent("VERIFIED", "${entry.fileName} (${formatBytes(verifiedSize)})")
                                    updateLiveStatusBanner()
                                    if (tabQueue.visibility == View.VISIBLE) renderQueueUI()
                                } else {
                                    try { manager.remove(downloadId) } catch (_: Exception) {}
                                    onDownloadVerificationFailed(
                                        entry,
                                        "File integrity check failed (size=$verifiedSize, nameOk=$nameMatches)",
                                        isStorageFull = false
                                    )
                                }
                            }
                        } else if (status == DownloadManager.STATUS_FAILED) {
                            isDone = true
                            try { manager.remove(downloadId) } catch (_: Exception) {}
                            val storageFull = (reason == DownloadManager.ERROR_INSUFFICIENT_SPACE) ||
                                isDeviceStorageCriticallyLow(maxOf(totalBytes, 50L * 1024 * 1024))
                            val failMsg = if (storageFull) {
                                "Insufficient device storage"
                            } else {
                                "Download error code $reason"
                            }
                            withContext(Dispatchers.Main) {
                                onDownloadVerificationFailed(entry, failMsg, storageFull)
                            }
                        }
                    } else {
                        stalledTicks++
                    }
                } catch (e: Exception) {
                    stalledTicks++
                    logEvent("VERIFY_ERR", "Verification query error: ${e.message}")
                } finally {
                    cursor?.close()
                }
            }

            if (!isDone) {
                try { manager.remove(downloadId) } catch (_: Exception) {}
                withContext(Dispatchers.Main) {
                    onDownloadVerificationFailed(entry, "Download stalled / timed out", isStorageFull = false)
                }
            }
        }
    }

    private fun verifyCompletedFile(
        manager: DownloadManager,
        downloadId: Long,
        localUriStr: String?,
        expectedTotalBytes: Long,
        downloadedBytes: Long,
        type: String
    ): Long {
        val minValidBytes = if (type == "video") 4096L else 512L
        if (downloadedBytes < minValidBytes) return -1L
        if (expectedTotalBytes > 0L && downloadedBytes != expectedTotalBytes) return -1L

        try {
            manager.openDownloadedFile(downloadId)?.use { pfd ->
                val actualStatSize = pfd.statSize
                if (actualStatSize >= minValidBytes) {
                    if (expectedTotalBytes > 0L && actualStatSize != expectedTotalBytes) return -1L
                    return actualStatSize
                }
            }
        } catch (_: Exception) {
        }

        if (!localUriStr.isNullOrBlank()) {
            try {
                contentResolver.openFileDescriptor(Uri.parse(localUriStr), "r")?.use { pfd ->
                    val actualStatSize = pfd.statSize
                    if (actualStatSize >= minValidBytes) {
                        if (expectedTotalBytes > 0L && actualStatSize != expectedTotalBytes) return -1L
                        return actualStatSize
                    }
                }
            } catch (_: Exception) {
            }
        }
        return -1L
    }

    private fun onDownloadVerificationFailed(entry: QueueEntry, reasonMsg: String, isStorageFull: Boolean) {
        entry.status = "FAILED"
        entry.detailMessage = reasonMsg
        entry.isStorageError = isStorageFull
        logEvent("FAILED", "${entry.fileName}: $reasonMsg (attempt ${entry.retryCount + 1})")

        if (isStorageFull) {
            inFlightKeys.remove(entry.mediaKey)
            if (entry.batchId == currentBatchId) {
                batchFailedCount++
            }
            handleStorageCapacityFailure(entry)
            updateLiveStatusBanner()
            if (tabQueue.visibility == View.VISIBLE) renderQueueUI()
            return
        }

        val autoRetryEnabled = prefs.getBoolean("auto_retry_failed", true)
        if (autoRetryEnabled && entry.retryCount < 2) {
            entry.retryCount++
            entry.status = "VERIFYING"
            entry.detailMessage = "Auto-retrying (${entry.retryCount}/2)..."
            if (tabQueue.visibility == View.VISIBLE) renderQueueUI()
            lifecycleScope.launch {
                delay(2000)
                val newId = enqueueSortedDownload(entry.url, entry.type, entry.folder, entry.fileName)
                verifyDownloadInBackground(newId, entry, duplicateCopyNumber = 0)
            }
        } else {
            inFlightKeys.remove(entry.mediaKey)
            if (entry.batchId == currentBatchId) {
                batchFailedCount++
            }
            updateLiveStatusBanner()
            if (tabQueue.visibility == View.VISIBLE) renderQueueUI()
        }
    }

    private fun updateLiveStatusBanner() {
        val pausedTag = if (isFullPageMode && isScrollPaused) " [PAUSED]" else ""
        tvStatus.text =
            "Verified: $batchVerifiedCount | Failed: $batchFailedCount | Duplicates Skipped: $batchSkippedCount (@$activeFolder)$pausedTag"
    }

    // =========================================================================
    // 10. WEBVIEW & 4K / ORIGINAL MEDIA INTERCEPTOR (XHR + FETCH + DOM/DMs)
    // =========================================================================
    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView() {
        val cookieManager = CookieManager.getInstance()
        cookieManager.setAcceptCookie(true)
        cookieManager.setAcceptThirdPartyCookies(webView, true)

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            cacheMode = WebSettings.LOAD_DEFAULT
            userAgentString = chromeUserAgent
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            useWideViewPort = true
            loadWithOverviewMode = true
        }

        webView.addJavascriptInterface(MediaBridge(), "AndroidBridge")

        webView.webViewClient = object : WebViewClient() {
            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?
            ) {
                if (request?.isForMainFrame == true) {
                    val desc = error?.description?.toString() ?: "Unknown error"
                    logEvent("WEB_ERROR", "Main frame load error: $desc")
                    tvStatus.text = "Load error ($desc). Check connection or Sign In."
                }
            }

            override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
                super.doUpdateVisitedHistory(view, url, isReload)
                if (isBrowseCaptureMode) {
                    updateBrowseContextFromWebView(url)
                    view?.evaluateJavascript(
                        "if (window.scanCurrentPageMedia) window.scanCurrentPageMedia();",
                        null
                    )
                } else if (panelBrowse.visibility == View.VISIBLE) {
                    updateBrowseContextFromWebView(url)
                }
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                CookieManager.getInstance().flush()
                currentPageFinished = true

                if (isBrowseCaptureMode || panelBrowse.visibility == View.VISIBLE) {
                    updateBrowseContextFromWebView(url)
                }

                val shouldStop = if (isFullPageMode) "false" else "true"
                val shouldPause = if (isScrollPaused) "true" else "false"
                val scrollMode = prefs.getString("scroll_mode", "SLOW") ?: "SLOW"
                val scrollMs = getScrollDelayMs()

                val injectorScript = """
                    (function() {
                        window.stopAutoScroll = $shouldStop;
                        window.pauseAutoScroll = $shouldPause;
                        window.scrollMode = '$scrollMode';
                        window.scrollDelayMs = $scrollMs;
                        if (!window.dispatchedMediaKeys) {
                            window.dispatchedMediaKeys = new Set();
                        }

                        function startOrRestartScrollTimer() {
                            if (window.scrollTimer) clearInterval(window.scrollTimer);
                            if (window.stopAutoScroll) return;

                            window.scrollTimer = setInterval(() => {
                                if (window.stopAutoScroll) {
                                    clearInterval(window.scrollTimer);
                                    return;
                                }
                                if (window.pauseAutoScroll) {
                                    return;
                                }
                                if (window.scrollMode === 'END') {
                                    window.scrollTo(0, Math.max(document.body.scrollHeight, document.documentElement.scrollHeight));
                                } else {
                                    window.scrollBy(0, window.innerHeight * 1.5);
                                }
                            }, window.scrollDelayMs);
                        }

                        window.updateScrollConfig = function(newMode, newDelayMs) {
                            window.scrollMode = newMode;
                            window.scrollDelayMs = newDelayMs;
                            startOrRestartScrollTimer();
                        };

                        function extractFromPayload(text) {
                            if (!text || typeof text !== 'string') return;

                            // Collect video poster thumbnails if present in JSON
                            const thumbMap = {};
                            const thumbRegex = /https:\/\/pbs\.twimg\.com\/(?:ext_tw_video_thumb|amplify_video_thumb|tweet_video_thumb)\/(\d+)\/[^"\\\s]+\.(?:jpg|png|webp)/g;
                            let tm;
                            while ((tm = thumbRegex.exec(text)) !== null) {
                                thumbMap[tm[1]] = tm[0].replace(/\\\//g, '/');
                            }

                            // 1. Original / 4K Photos
                            const imgRegex = /https:\/\/pbs\.twimg\.com\/media\/([A-Za-z0-9_-]+)(?:\.(jpg|png|webp)|\?format=(jpg|png|webp))/g;
                            let m;
                            while ((m = imgRegex.exec(text)) !== null) {
                                const mediaId = m[1];
                                const ext = m[2] || m[3] || 'jpg';
                                const key = 'img:' + mediaId;
                                if (!window.dispatchedMediaKeys.has(key)) {
                                    window.dispatchedMediaKeys.add(key);
                                    const orig4kUrl = "https://pbs.twimg.com/media/" + mediaId + "?format=" + ext + "&name=orig";
                                    const thumbUrl = "https://pbs.twimg.com/media/" + mediaId + "?format=" + ext + "&name=small";
                                    AndroidBridge.onMediaFound(orig4kUrl, "image", thumbUrl);
                                }
                            }

                            // 2. Highest-bitrate MP4 videos
                            const vidMatches = text.match(/https:\/\/video\.twimg\.com\/[^"\\\s]+\.mp4[^"\\\s]*/g) || [];
                            const bestById = {};
                            vidMatches.forEach(raw => {
                                const clean = raw.replace(/\\\//g, '/').replace(/\\u0026/g, '&');
                                const idMatch = clean.match(/\/(?:ext_tw_video|amplify_video|tweet_video|med)\/(\d+)\//);
                                const key = idMatch ? idMatch[1] : clean;
                                const resMatch = clean.match(/\/(\d+)x(\d+)\//);
                                const score = resMatch ? (parseInt(resMatch[1]) * parseInt(resMatch[2])) : 1;
                                if (!bestById[key] || score > bestById[key].score) {
                                    bestById[key] = { id: key, url: clean, score: score, thumb: thumbMap[key] || "" };
                                }
                            });
                            Object.values(bestById).forEach(item => {
                                const vKey = 'vid:' + item.id;
                                if (!window.dispatchedMediaKeys.has(vKey)) {
                                    window.dispatchedMediaKeys.add(vKey);
                                    AndroidBridge.onMediaFound(item.url, "video", item.thumb);
                                }
                            });
                        }

                        // Scan current DOM & already-loaded network resources (ideal for DMs, Reposts & Current Page)
                        window.scanCurrentPageMedia = function() {
                            try {
                                document.querySelectorAll('img[src*="pbs.twimg.com/media/"]').forEach(img => {
                                    extractFromPayload(img.src);
                                });
                                document.querySelectorAll('video').forEach(v => {
                                    if (v.src) extractFromPayload(v.src);
                                    v.querySelectorAll('source').forEach(s => {
                                        if (s.src) extractFromPayload(s.src);
                                    });
                                });
                                if (window.performance && performance.getEntriesByType) {
                                    const urls = performance.getEntriesByType('resource').map(r => r.name).join('\n');
                                    extractFromPayload(urls);
                                }
                            } catch (e) {}
                        };

                        if (!window.xHookInstalled) {
                            window.xHookInstalled = true;

                            const origFetch = window.fetch;
                            window.fetch = async function() {
                                const response = await origFetch.apply(this, arguments);
                                try {
                                    const cloned = response.clone();
                                    cloned.text().then(t => extractFromPayload(t)).catch(() => {});
                                } catch (e) {}
                                return response;
                            };

                            const origOpen = XMLHttpRequest.prototype.open;
                            XMLHttpRequest.prototype.open = function() {
                                this.addEventListener('load', function() {
                                    try { extractFromPayload(this.responseText); } catch (e) {}
                                });
                                origOpen.apply(this, arguments);
                            };
                        }

                        if ($isBrowseCaptureMode) {
                            window.scanCurrentPageMedia();
                        }
                        startOrRestartScrollTimer();
                    })();
                """.trimIndent()
                webView.evaluateJavascript(injectorScript, null)
            }
        }

        webView.loadUrl("https://x.com/home")
    }

    inner class MediaBridge {
        @JavascriptInterface
        fun onMediaFound(mediaUrl: String, type: String, thumbnailUrl: String?) {
            if (!isCapturingActive) return

            if (type == "video" && !prefs.getBoolean("download_videos", true)) return
            if (type == "image" && !prefs.getBoolean("download_pictures", true)) return

            val canonicalKey = extractCanonicalMediaKey(mediaUrl, type)

            if (!batchDiscoveredKeys.add(canonicalKey)) return
            if (inFlightKeys.contains(canonicalKey)) return

            val targetFolder = activeFolder
            val deterministicName = buildDeterministicFileName(
                folder = targetFolder,
                canonicalKey = canonicalKey,
                mediaUrl = mediaUrl,
                type = type,
                duplicateCopyNumber = 0
            )
            val cleanThumb = thumbnailUrl?.takeIf { it.isNotBlank() }

            runOnUiThread {
                if (inFlightKeys.contains(canonicalKey)) return@runOnUiThread

                var existingRecord = downloadedHistoryMap[canonicalKey]
                if (existingRecord == null) {
                    val existingDiskSize = findExistingFileSizeOnDisk(targetFolder, type, deterministicName)
                    if (existingDiskSize > 0L) {
                        existingRecord = HistoryRecord(
                            mediaKey = canonicalKey,
                            url = mediaUrl,
                            folder = targetFolder,
                            type = type,
                            fileName = deterministicName,
                            fileSizeBytes = existingDiskSize,
                            timestamp = System.currentTimeMillis()
                        )
                        saveHistoryRecord(existingRecord)
                        logEvent("DISK_MATCH", "Found existing file on disk: $deterministicName (${formatBytes(existingDiskSize)})")
                    }
                }

                if (existingRecord != null) {
                    val policy = prefs.getString("duplicate_policy", "NO") ?: "NO"
                    val pendingItem = PendingDuplicateItem(
                        mediaKey = canonicalKey,
                        mediaUrl = mediaUrl,
                        thumbnailUrl = cleanThumb,
                        folder = targetFolder,
                        type = type,
                        existingRecord = existingRecord
                    )

                    when {
                        policy == "ALWAYS" || allowDuplicatesForCurrentBatch -> {
                            startApprovedDuplicateDownload(pendingItem)
                        }
                        skipDuplicatesForCurrentBatch -> {
                            recordSkippedDuplicate(pendingItem, "Skipped (Don't ask again for this batch/page)")
                        }
                        allowNextSingleDuplicateOnce -> {
                            allowNextSingleDuplicateOnce = false
                            startApprovedDuplicateDownload(pendingItem)
                        }
                        else -> {
                            enqueueDuplicatePrompt(pendingItem)
                        }
                    }
                    return@runOnUiThread
                }

                startVerifiedDownloadTask(
                    canonicalKey = canonicalKey,
                    mediaUrl = mediaUrl,
                    thumbnailUrl = cleanThumb,
                    folder = targetFolder,
                    type = type,
                    fileName = deterministicName,
                    isApprovedDuplicate = false,
                    duplicateCopyNumber = 0
                )
            }
        }
    }

    private fun enqueueSortedDownload(url: String, type: String, folderName: String, fileName: String): Long {
        val subFolder = if (type == "video") "Videos" else "Pictures"
        val request = DownloadManager.Request(Uri.parse(url))
            .setTitle(fileName)
            .setDescription("Saving to XMedia/$folderName/$subFolder")
            .addRequestHeader("User-Agent", chromeUserAgent)
            .addRequestHeader("Referer", "https://x.com/")
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE)
            .setDestinationInExternalPublicDir(
                Environment.DIRECTORY_DOWNLOADS,
                "XMedia/$folderName/$subFolder/$fileName"
            )

        val manager = getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        return manager.enqueue(request)
    }
}
