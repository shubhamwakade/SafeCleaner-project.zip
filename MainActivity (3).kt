package com.example.cleaner

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.*
import android.app.admin.DeviceAdminReceiver
import android.app.admin.DevicePolicyManager
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.app.usage.StorageStatsManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.*
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInstaller
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.*
import android.os.storage.StorageManager
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.InputMethodManager
import android.widget.*
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

class Admin : DeviceAdminReceiver()

class UninstallReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        val status = i.getIntExtra(PackageInstaller.EXTRA_STATUS, -1)
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            @Suppress("DEPRECATION")
            val confirm = i.getParcelableExtra<Intent>(Intent.EXTRA_INTENT) ?: return
            c.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } else {
            val result = if (status == PackageInstaller.STATUS_SUCCESS) "Removed" else "Failed to remove"
            val line = "$result: ${i.getStringExtra("pkg")}"
            File(c.filesDir, "removed.log").appendText("${java.util.Date()}  $line\n")
            Toast.makeText(c, line, Toast.LENGTH_SHORT).show()
        }
    }
}

class AutoClean : JobService() {
    override fun onStartJob(params: JobParameters): Boolean {
        if (!Environment.isExternalStorageManager()) return false
        thread {
            val types = setOf("tmp", "temp", "log", "crdownload", "part", "bak")
            Environment.getExternalStorageDirectory().walkTopDown()
                .onEnter { it.name != "Android" && !it.name.startsWith(".") }
                .filter {
                    it.isFile && it.extension.lowercase() in types &&
                        System.currentTimeMillis() - it.lastModified() > 86_400_000L
                }
                .forEach { it.delete() }
            jobFinished(params, false)
        }
        return true
    }

    override fun onStopJob(params: JobParameters) = true
}

class CacheCleanerService : AccessibilityService() {
    companion object {
        @Volatile
        var connected = false
        @Volatile
        var active = false
        val queue = ConcurrentLinkedQueue<String>()
        @Volatile
        var cleanedCount = 0
    }

    private val handler = Handler(Looper.getMainLooper())
    private var lastStepTime = 0L

    override fun onServiceConnected() {
        connected = true
        serviceInfo = AccessibilityServiceInfo().apply {
            eventTypes = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
            feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC
            flags = AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
            notificationTimeout = 150
            packageNames = arrayOf("com.android.settings")
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (!active) return
        val now = System.currentTimeMillis()
        if (now - lastStepTime < 350L) return
        val root = rootInActiveWindow ?: return

        // Step 1: If we are on the Storage screen, look for "Clear cache"
        val clearCacheNode = findNodeByText(root, listOf("Clear cache"))
        if (clearCacheNode != null) {
            lastStepTime = now
            if (clearCacheNode.isEnabled) {
                clickNode(clearCacheNode)
                cleanedCount++
            }
            handler.postDelayed({ moveNext() }, 450L)
            return
        }

        // Step 2: On App info screen, look for "Storage" or "Storage & cache"
        val storageNode = findNodeByText(root, listOf("Storage & cache", "Storage and cache", "Storage"))
        if (storageNode != null) {
            lastStepTime = now
            clickNode(storageNode)
            return
        }

        // Step 3: If Storage is off-screen (common on Samsung One UI), scroll down
        val scrollable = findScrollable(root)
        if (scrollable != null) {
            lastStepTime = now
            scrollable.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
        }
    }

    private fun moveNext() {
        val nextPkg = queue.poll()
        if (nextPkg != null) {
            val i = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$nextPkg"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            startActivity(i)
        } else {
            active = false
            val back = Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            startActivity(back)
            Toast.makeText(this, "Auto cache clean finished ($cleanedCount cleared)", Toast.LENGTH_SHORT).show()
        }
    }

    private fun findNodeByText(root: AccessibilityNodeInfo, labels: List<String>): AccessibilityNodeInfo? {
        for (label in labels) {
            val nodes = root.findAccessibilityNodeInfosByText(label)
            if (!nodes.isNullOrEmpty()) {
                val exact = nodes.firstOrNull { it.text?.toString()?.equals(label, ignoreCase = true) == true }
                return exact ?: nodes.first()
            }
        }
        return null
    }

    private fun clickNode(node: AccessibilityNodeInfo) {
        var current: AccessibilityNodeInfo? = node
        while (current != null) {
            if (current.isClickable) {
                current.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                return
            }
            current = current.parent
        }
    }

    private fun findScrollable(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (node.isScrollable) return node
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = findScrollable(child)
            if (found != null) return found
        }
        return null
    }

    override fun onInterrupt() {
        active = false
    }

    override fun onDestroy() {
        connected = false
        active = false
        super.onDestroy()
    }
}

class Limiter : Service() {
    companion object {
        @Volatile
        var running = false
    }

    private val handler = Handler(Looper.getMainLooper())
    private val left = mutableMapOf<String, Long>()
    private var checked = 0L

    private val tick = object : Runnable {
        override fun run() {
            val now = System.currentTimeMillis()
            val events = getSystemService(UsageStatsManager::class.java).queryEvents(checked, now)
            val e = UsageEvents.Event()
            while (events.getNextEvent(e)) {
                if (e.eventType == UsageEvents.Event.ACTIVITY_RESUMED) left.remove(e.packageName)
                if (e.eventType == UsageEvents.Event.ACTIVITY_PAUSED) left[e.packageName] = e.timeStamp
            }
            checked = now
            val prefs = getSharedPreferences("cleaner", MODE_PRIVATE)
            val chosen = prefs.getStringSet("limit", emptySet())!! - prefs.getStringSet("keep", emptySet())!!
            left.filter { it.key in chosen && now - it.value >= 600_000L }.keys.toList().forEach {
                restart(it)
                left.remove(it)
            }
            handler.postDelayed(this, 60_000L)
        }
    }

    private fun restart(pkg: String) {
        val dpm = getSystemService(DevicePolicyManager::class.java)
        val admin = ComponentName(this, Admin::class.java)
        val prefs = getSharedPreferences("cleaner", MODE_PRIVATE)
        prefs.edit().putString("hidden", pkg).commit()
        try {
            dpm.setApplicationHidden(admin, pkg, true)
        } finally {
            dpm.setApplicationHidden(admin, pkg, false)
            prefs.edit().remove("hidden").apply()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel("limit", "Background limit", NotificationManager.IMPORTANCE_LOW)
        )
        startForeground(
            2,
            Notification.Builder(this, "limit")
                .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
                .setContentTitle("10 minute background limit is active")
                .build()
        )
        if (!getSystemService(DevicePolicyManager::class.java).isDeviceOwnerApp(packageName)) {
            running = false
            stopSelf()
            return START_NOT_STICKY
        }
        running = true
        getSharedPreferences("cleaner", MODE_PRIVATE).getString("hidden", null)?.let { restart(it) }
        checked = System.currentTimeMillis() - 600_000L
        handler.removeCallbacks(tick)
        handler.post(tick)
        return START_STICKY
    }

    override fun onDestroy() {
        running = false
        handler.removeCallbacks(tick)
    }

    override fun onBind(intent: Intent?): IBinder? = null
}

class MainActivity : Activity() {
    private lateinit var out: TextView
    private lateinit var scoreText: TextView
    private lateinit var scoreSub: TextView
    private lateinit var storageVal: TextView
    private lateinit var storageBar: ProgressBar
    private lateinit var ramVal: TextView
    private lateinit var ramBar: ProgressBar
    private lateinit var batteryPill: TextView
    private lateinit var autoBtn: Button
    private lateinit var limitBtn: Button
    private lateinit var spinner: ProgressBar

    private val prefs by lazy { getSharedPreferences("cleaner", MODE_PRIVATE) }
    private val day = 86_400_000L
    private val financeWords = listOf(
        "bank", "pay", "upi", "wallet", "finance", "money", "loan", "credit",
        "insur", "invest", "trade", "trading", "demat", "mutual", "stock", "sbi", "yono", "hdfc", "icici",
        "axis", "kotak", "bhim", "cred", "zerodha", "groww", "upstox", "tax", "epf", "umang", "digilocker",
        "aadhaar", "authenticator", "otp"
    )

    private val buttons = mutableListOf<Button>()

    private val bgPage = Color.rgb(241, 245, 249)
    private val darkHeader = Color.rgb(15, 23, 42)
    private val accent = Color.rgb(37, 99, 235)
    private val accentSoft = Color.rgb(239, 246, 255)
    private val green = Color.rgb(22, 163, 74)
    private val amber = Color.rgb(217, 119, 6)
    private val red = Color.rgb(220, 38, 38)
    private val ink = Color.rgb(15, 23, 42)
    private val muted = Color.rgb(100, 116, 139)
    private val border = Color.rgb(226, 232, 240)

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun round(color: Int, radius: Int = 16, strokeColor: Int? = null) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
        if (strokeColor != null) setStroke(dp(1), strokeColor)
    }

    private fun text(value: String, size: Float, color: Int = ink, bold: Boolean = false) =
        TextView(this).apply {
            text = value
            textSize = size
            setTextColor(color)
            if (bold) typeface = Typeface.DEFAULT_BOLD
        }

    private fun card(bg: Int = Color.WHITE, stroke: Int? = border) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = round(bg, 18, stroke)
        setPadding(dp(16), dp(16), dp(16), dp(16))
        layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) }
    }

    private fun LinearLayout.actionButton(
        label: String,
        primary: Boolean = false,
        danger: Boolean = false,
        action: () -> Unit
    ): Button {
        val bg = when {
            primary -> accent
            danger -> Color.rgb(254, 242, 242)
            else -> accentSoft
        }
        val fg = when {
            primary -> Color.WHITE
            danger -> red
            else -> accent
        }
        val b = Button(this@MainActivity).apply {
            text = label
            isAllCaps = false
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            stateListAnimator = null
            setTextColor(fg)
            background = round(bg, 14)
            layoutParams = LinearLayout.LayoutParams(-1, dp(48)).apply { topMargin = dp(8) }
            setOnClickListener { action() }
        }
        buttons.add(b)
        addView(b)
        return b
    }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        window.statusBarColor = bgPage
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR

        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(20), dp(16), dp(28))
        }

        // Top Dashboard Card
        page.addView(card(darkHeader, null).apply {
            layoutParams = LinearLayout.LayoutParams(-1, -2)
            val topRow = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val titleCol = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
            }
            titleCol.addView(text("Safe Cleaner Pro", 24f, Color.WHITE, true))
            scoreSub = text("Checking phone health...", 13f, Color.rgb(148, 163, 184))
            titleCol.addView(scoreSub)

            scoreText = text("--", 28f, Color.WHITE, true).apply {
                gravity = Gravity.CENTER
                background = round(green, 14)
                setPadding(dp(14), dp(8), dp(14), dp(8))
            }
            topRow.addView(titleCol)
            topRow.addView(scoreText)
            addView(topRow)

            batteryPill = text("Battery: --", 13f, Color.rgb(226, 232, 240)).apply {
                background = round(Color.rgb(30, 41, 59), 10)
                setPadding(dp(12), dp(8), dp(12), dp(8))
                layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) }
                setOnClickListener { showBatteryDetails() }
            }
            addView(batteryPill)

            actionButton("One-Tap Deep Boost", primary = true) {
                if (storageOk()) deepBoost()
            }
        })

        // Storage & RAM Meters
        val metricsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) }
        }
        val storageCard = card().apply {
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = dp(6) }
            addView(text("STORAGE", 11f, muted, true))
            storageVal = text("--", 14f, ink, true).apply {
                layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) }
            }
            storageBar = ProgressBar(this@MainActivity, null, android.R.attr.progressBarStyleHorizontal).apply {
                progressTintList = ColorStateList.valueOf(accent)
                layoutParams = LinearLayout.LayoutParams(-1, dp(12)).apply { topMargin = dp(6) }
            }
            addView(storageVal)
            addView(storageBar)
        }
        val ramCard = card().apply {
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = dp(6) }
            addView(text("MEMORY (RAM)", 11f, muted, true))
            ramVal = text("--", 14f, ink, true).apply {
                layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) }
            }
            ramBar = ProgressBar(this@MainActivity, null, android.R.attr.progressBarStyleHorizontal).apply {
                progressTintList = ColorStateList.valueOf(green)
                layoutParams = LinearLayout.LayoutParams(-1, dp(12)).apply { topMargin = dp(6) }
            }
            addView(ramVal)
            addView(ramBar)
        }
        metricsRow.addView(storageCard)
        metricsRow.addView(ramCard)
        page.addView(metricsRow)

        // Status Console
        page.addView(card().apply {
            addView(text("LIVE STATUS", 11f, muted, true))
            spinner = ProgressBar(this@MainActivity).apply {
                visibility = View.GONE
                layoutParams = LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(6) }
            }
            out = text("Tap the battery bar for voltage info, or run Deep Boost.", 14f, ink).apply {
                layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) }
            }
            addView(spinner)
            addView(out)
        })

        // Speed & Cache Cleaner
        page.addView(card().apply {
            addView(text("Speed & Auto Cache Cleaner", 17f, ink, true))
            addView(text("Clear app caches automatically and free up RAM.", 13f, muted))
            actionButton("Auto Clear All App Caches") { autoCleanAllCaches() }
            actionButton("Heaviest Apps (Tap to Auto-Clear Cache)") { showHeavyApps() }
            actionButton("Trim Background RAM") { trimRam() }
        })

        // Storage Cleanup
        page.addView(card().apply {
            addView(text("Storage Cleanup", 17f, ink, true))
            addView(text("See what uses space and remove clutter safely.", 13f, muted))
            actionButton("Storage Breakdown") { if (storageOk()) storageBreakdown() }
            actionButton("Find Duplicate Files") { if (storageOk()) findDuplicates() }
            actionButton("Large Files (50 MB+)") {
                if (storageOk()) pickFiles("Large files (50 MB+)") { it.length() > 50_000_000 }
            }
            actionButton("Old Downloads (30+ days)") {
                if (storageOk()) pickDownloads()
            }
            actionButton("Old APK Installers (30+ days)") {
                if (storageOk()) pickFiles("Old APK files") {
                    it.extension.lowercase() == "apk" && System.currentTimeMillis() - it.lastModified() > 30 * day
                }
            }
        })

        // Automation & Battery Saver
        page.addView(card().apply {
            addView(text("Automation & Battery Saver", 17f, ink, true))
            addView(text("Auto clean while charging and limit background apps.", 13f, muted))
            autoBtn = actionButton("Weekly Auto Clean") { toggleAuto() }
            actionButton("Choose Apps to Limit (10 min)") { chooseLimited() }
            limitBtn = actionButton("10 Min Background Limit: OFF") { toggleLimit() }
        })

        // Unused Apps & Safety
        page.addView(card().apply {
            addView(text("Unused Apps (90+ Days)", 17f, ink, true))
            addView(text("Banking, UPI, and system apps stay protected.", 13f, muted))
            actionButton("Always Keep List") { chooseProtected() }
            actionButton("Remove Unused Apps") { removeUnused() }
            actionButton("Show Removal Log") {
                val f = File(filesDir, "removed.log")
                out.text = if (f.exists()) f.readText() else "Nothing removed yet."
            }
            actionButton("Turn Off Silent Removal", danger = true) { silentOff() }
        })

        setContentView(ScrollView(this).apply {
            setBackgroundColor(bgPage)
            fitsSystemWindows = true
            addView(page)
        })
    }

    override fun onResume() {
        super.onResume()
        refreshDashboard()
    }

    private fun ensureAccessibility(): Boolean {
        if (CacheCleanerService.connected) return true
        AlertDialog.Builder(this)
            .setTitle("Enable Auto Cache Cleaner")
            .setMessage("To clear caches automatically when you tap an app, turn on 'Safe Cleaner Pro' in Installed Apps under Accessibility settings.")
            .setPositiveButton("Open Settings") { _, _ ->
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
            .setNegativeButton("Cancel", null)
            .show()
        return false
    }

    private fun startAutoCacheClean(packages: List<String>) {
        if (packages.isEmpty()) {
            out.text = "No apps with cache found."
            return
        }
        if (!ensureAccessibility()) return
        CacheCleanerService.queue.clear()
        CacheCleanerService.queue.addAll(packages)
        CacheCleanerService.cleanedCount = 0
        CacheCleanerService.active = true
        val first = CacheCleanerService.queue.poll() ?: return
        out.text = "Auto-cleaning cache for ${packages.size} app(s)..."
        startActivity(
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$first"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }

    private fun autoCleanAllCaches() {
        if (!usageOk()) return
        if (!ensureAccessibility()) return
        busy(true, "Finding apps with cache...")
        thread {
            val ssm = getSystemService(StorageStatsManager::class.java)
            val user = Process.myUserHandle()
            val pkgs = userApps().mapNotNull { app ->
                runCatching {
                    val stats = ssm.queryStatsForPackage(StorageManager.UUID_DEFAULT, app.packageName, user)
                    if (stats.cacheBytes > 1_000_000L) app.packageName to stats.cacheBytes else null
                }.getOrNull()
            }.sortedByDescending { it.second }.map { it.first }

            runOnUiThread {
                busy(false)
                if (pkgs.isEmpty()) {
                    out.text = "All app caches are already under 1 MB."
                } else {
                    startAutoCacheClean(pkgs)
                }
            }
        }
    }

    private fun refreshDashboard() {
        val s = StatFs(Environment.getDataDirectory().path)
        val gb = 1_000_000_000.0
        val usedStoragePct = (100 - s.availableBytes * 100 / s.totalBytes).toInt().coerceIn(0, 100)
        storageVal.text = "%.1f GB free".format(s.availableBytes / gb)
        storageBar.progress = usedStoragePct

        val mem = ActivityManager.MemoryInfo()
        getSystemService(ActivityManager::class.java).getMemoryInfo(mem)
        val usedRamPct = (100 - mem.availMem * 100 / mem.totalMem).toInt().coerceIn(0, 100)
        ramVal.text = "${mem.availMem / 1_000_000} MB free"
        ramBar.progress = usedRamPct
        ramBar.progressTintList = ColorStateList.valueOf(if (usedRamPct > 85) red else if (usedRamPct > 70) amber else green)

        val battery = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = battery?.getIntExtra(BatteryManager.EXTRA_LEVEL, 0) ?: 0
        val temp = (battery?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0) / 10.0
        val status = battery?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
        val tempNote = when {
            temp >= 41.0 -> "Hot"
            temp >= 37.5 -> "Warm"
            else -> "Cool"
        }
        batteryPill.text = "Battery: $level%  |  $temp °C ($tempNote)" + if (charging) "  |  Charging" else ""

        var score = 100
        if (usedStoragePct > 90) score -= 25 else if (usedStoragePct > 80) score -= 12
        if (usedRamPct > 85) score -= 25 else if (usedRamPct > 75) score -= 12
        if (temp >= 41.0) score -= 20 else if (temp >= 38.0) score -= 10
        score = score.coerceIn(10, 100)
        scoreText.text = "$score"
        scoreText.background = round(if (score >= 80) green else if (score >= 60) amber else red, 14)
        scoreSub.text = when {
            score >= 80 -> "Phone is running smoothly"
            score >= 60 -> "Light cleanup recommended"
            else -> "High load detected, run Deep Boost"
        }

        val autoOn = getSystemService(JobScheduler::class.java).getPendingJob(1) != null
        autoBtn.text = if (autoOn) "Weekly Auto Clean: ON" else "Weekly Auto Clean: OFF"
        limitBtn.text = if (Limiter.running) "10 Min Background Limit: ON" else "10 Min Background Limit: OFF"
    }

    private fun showBatteryDetails() {
        val battery = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = battery?.getIntExtra(BatteryManager.EXTRA_LEVEL, 0) ?: 0
        val temp = (battery?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0) / 10.0
        val volt = (battery?.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0) ?: 0) / 1000.0
        val mem = ActivityManager.MemoryInfo()
        getSystemService(ActivityManager::class.java).getMemoryInfo(mem)
        out.text = "Battery: $level% at $temp °C (${"%.2f".format(volt)} V)\n" +
            "Free RAM: ${mem.availMem / 1_000_000} MB of ${mem.totalMem / 1_000_000} MB"
    }

    private fun busy(on: Boolean, message: String? = null) {
        spinner.visibility = if (on) View.VISIBLE else View.GONE
        buttons.forEach { it.isEnabled = !on; it.alpha = if (on) 0.5f else 1f }
        if (message != null) out.text = message
        if (!on) refreshDashboard()
    }

    private fun deepBoost() {
        busy(true, "Running Deep Boost...")
        thread {
            val types = setOf("tmp", "temp", "log", "crdownload", "part", "bak")
            var tempCount = 0
            var bytes = 0L
            files().forEach {
                if (it.extension.lowercase() in types && System.currentTimeMillis() - it.lastModified() > day) {
                    val sz = it.length()
                    if (it.delete()) {
                        tempCount++
                        bytes += sz
                    }
                }
            }
            val emptyRemoved = deleteEmptyDirs()
            val trimmed = killBackgroundApps()
            runOnUiThread {
                busy(
                    false,
                    "Deep Boost complete.\n" +
                        "Temp files removed: $tempCount (${bytes / 1024} KB)\n" +
                        "Empty folders removed: $emptyRemoved\n" +
                        "Background apps trimmed: $trimmed"
                )
            }
        }
    }

    private fun trimRam() {
        busy(true, "Trimming background processes...")
        thread {
            val memBefore = ActivityManager.MemoryInfo()
            getSystemService(ActivityManager::class.java).getMemoryInfo(memBefore)
            val trimmed = killBackgroundApps()
            Thread.sleep(400)
            val memAfter = ActivityManager.MemoryInfo()
            getSystemService(ActivityManager::class.java).getMemoryInfo(memAfter)
            val gained = ((memAfter.availMem - memBefore.availMem) / 1_000_000).coerceAtLeast(0)
            runOnUiThread {
                busy(false, "Trimmed $trimmed background apps. Freed ~$gained MB of RAM.")
            }
        }
    }

    private fun killBackgroundApps(): Int {
        val am = getSystemService(ActivityManager::class.java)
        var count = 0
        userApps().filter { !isProtected(it) }.forEach { app ->
            runCatching {
                am.killBackgroundProcesses(app.packageName)
                count++
            }
        }
        return count
    }

    private fun showHeavyApps() {
        if (!usageOk()) return
        busy(true, "Calculating app sizes...")
        thread {
            val ssm = getSystemService(StorageStatsManager::class.java)
            val user = Process.myUserHandle()
            val list = userApps().mapNotNull { app ->
                runCatching {
                    val stats = ssm.queryStatsForPackage(StorageManager.UUID_DEFAULT, app.packageName, user)
                    val total = stats.appBytes + stats.dataBytes
                    Triple(app, total, stats.cacheBytes)
                }.getOrNull()
            }.sortedByDescending { it.third }.take(20)

            runOnUiThread {
                busy(false, if (list.isEmpty()) "Could not read app sizes." else "Top ${list.size} apps sorted by cache.")
                if (list.isEmpty()) return@runOnUiThread
                val labels = list.map { (app, total, cache) ->
                    "${label(app)}  (cache ${cache / 1_000_000} MB, total ${total / 1_000_000} MB)"
                }.toTypedArray()
                AlertDialog.Builder(this)
                    .setTitle("Tap an app to auto-clear its cache")
                    .setItems(labels) { _, i ->
                        startAutoCacheClean(listOf(list[i].first.packageName))
                    }
                    .setNegativeButton("Close", null).show()
            }
        }
    }

    private fun storageBreakdown() {
        busy(true, "Analyzing storage categories...")
        thread {
            var videos = 0L
            var images = 0L
            var audio = 0L
            var docs = 0L
            var apks = 0L
            var other = 0L
            val vExt = setOf("mp4", "mkv", "mov", "avi", "webm")
            val iExt = setOf("jpg", "jpeg", "png", "webp", "heic", "gif")
            val aExt = setOf("mp3", "wav", "m4a", "aac", "ogg", "flac")
            val dExt = setOf("pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "txt", "zip", "rar")

            files().forEach { f ->
                val len = f.length()
                when (f.extension.lowercase()) {
                    in vExt -> videos += len
                    in iExt -> images += len
                    in aExt -> audio += len
                    in dExt -> docs += len
                    "apk" -> apks += len
                    else -> other += len
                }
            }
            val mb = 1_000_000L
            runOnUiThread {
                busy(
                    false,
                    "Storage Breakdown:\n" +
                        "Videos: ${videos / mb} MB\n" +
                        "Images: ${images / mb} MB\n" +
                        "Audio: ${audio / mb} MB\n" +
                        "Docs & Zips: ${docs / mb} MB\n" +
                        "APKs: ${apks / mb} MB\n" +
                        "Other: ${other / mb} MB"
                )
            }
        }
    }

    private fun pickDownloads() {
        val dlDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        busy(true, "Scanning Downloads folder...")
        thread {
            val cutoff = System.currentTimeMillis() - 30 * day
            val found = dlDir.walkTopDown()
                .filter { it.isFile && it.lastModified() < cutoff }
                .sortedByDescending { it.length() }
                .take(100)
                .toList()
            runOnUiThread {
                busy(false, if (found.isEmpty()) "No old downloads found." else "Found ${found.size} old downloads.")
                if (found.isEmpty()) return@runOnUiThread
                val ticked = BooleanArray(found.size)
                AlertDialog.Builder(this)
                    .setTitle("Old Downloads (30+ days)")
                    .setMultiChoiceItems(
                        found.map { "${it.name} (${it.length() / 1_000_000} MB)" }.toTypedArray(),
                        ticked
                    ) { _, i, v -> ticked[i] = v }
                    .setPositiveButton("Delete ticked") { _, _ ->
                        val n = found.filterIndexed { i, f -> ticked[i] && f.delete() }.size
                        out.text = "Deleted $n old downloads."
                        refreshDashboard()
                    }
                    .setNegativeButton("Cancel", null).show()
            }
        }
    }

    private fun deleteEmptyDirs(): Int {
        var count = 0
        val root = Environment.getExternalStorageDirectory()
        root.walkBottomUp()
            .onEnter { it.name != "Android" && !it.name.startsWith(".") }
            .filter { it.isDirectory && it != root }
            .forEach { dir ->
                val list = dir.listFiles()
                if (list != null && list.isEmpty() && dir.delete()) count++
            }
        return count
    }

    private fun pickFiles(title: String, match: (File) -> Boolean) {
        busy(true, "Searching...")
        thread {
            val found = files().filter(match).sortedByDescending { it.length() }.take(100).toList()
            runOnUiThread {
                busy(false, if (found.isEmpty()) "Nothing found." else "Found ${found.size} files.")
                if (found.isEmpty()) return@runOnUiThread
                val ticked = BooleanArray(found.size)
                AlertDialog.Builder(this).setTitle(title)
                    .setMultiChoiceItems(
                        found.map { "${it.name} (${it.length() / 1_000_000} MB)" }.toTypedArray(),
                        ticked
                    ) { _, i, v -> ticked[i] = v }
                    .setPositiveButton("Delete ticked") { _, _ ->
                        val n = found.filterIndexed { i, f -> ticked[i] && f.delete() }.size
                        out.text = "Deleted $n files."
                        refreshDashboard()
                    }
                    .setNegativeButton("Cancel", null).show()
            }
        }
    }

    private fun toggleAuto() {
        val jobs = getSystemService(JobScheduler::class.java)
        if (jobs.getPendingJob(1) != null) {
            jobs.cancel(1)
            out.text = "Weekly auto clean is off."
        } else if (storageOk()) {
            jobs.schedule(
                JobInfo.Builder(1, ComponentName(this, AutoClean::class.java))
                    .setPeriodic(7 * day).setRequiresCharging(true).setPersisted(true).build()
            )
            out.text = "Weekly auto clean is on. Runs while charging."
        }
        refreshDashboard()
    }

    private fun toggleLimit() {
        if (Limiter.running) {
            stopService(Intent(this, Limiter::class.java))
            out.text = "Background limit is off."
            refreshDashboard()
            return
        }
        if (!getSystemService(DevicePolicyManager::class.java).isDeviceOwnerApp(packageName)) {
            out.text = "This needs device owner mode (the adb command)."
            return
        }
        if (!usageOk()) return
        if (Build.VERSION.SDK_INT >= 33) requestPermissions(arrayOf("android.permission.POST_NOTIFICATIONS"), 1)
        startForegroundService(Intent(this, Limiter::class.java))
        out.text = "Background limit is on."
        Handler(Looper.getMainLooper()).postDelayed({ refreshDashboard() }, 300)
    }

    private fun chooseLimited() {
        val apps = userApps().filter { !isProtected(it) }.sortedBy { label(it).lowercase() }
        val saved = prefs.getStringSet("limit", emptySet())!!
        val ticked = apps.map { it.packageName in saved }.toBooleanArray()
        AlertDialog.Builder(this)
            .setTitle("Tick apps to stop after 10 minutes")
            .setMultiChoiceItems(apps.map { label(it) }.toTypedArray(), ticked) { _, i, v -> ticked[i] = v }
            .setPositiveButton("Save") { _, _ ->
                val chosen = apps.filterIndexed { i, _ -> ticked[i] }.map { it.packageName }.toSet()
                prefs.edit().putStringSet("limit", chosen).apply()
                out.text = "Saved ${chosen.size} apps to the 10 minute limit list."
            }
            .setNegativeButton("Cancel", null).show()
    }

    private fun silentOff() {
        stopService(Intent(this, Limiter::class.java))
        val dpm = getSystemService(DevicePolicyManager::class.java)
        out.text = if (dpm.isDeviceOwnerApp(packageName)) {
            @Suppress("DEPRECATION") dpm.clearDeviceOwnerApp(packageName)
            "Silent removal is off."
        } else "Silent removal is not turned on."
        refreshDashboard()
    }

    private fun storageOk(): Boolean {
        if (Environment.isExternalStorageManager()) return true
        startActivity(
            Intent(
                Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                Uri.parse("package:$packageName")
            )
        )
        return false
    }

    private fun files() = Environment.getExternalStorageDirectory().walkTopDown()
        .onEnter { it.name != "Android" && !it.name.startsWith(".") }
        .filter { it.isFile }

    private fun hash(f: File, limit: Long): String = runCatching {
        val md = MessageDigest.getInstance("SHA-256")
        f.inputStream().use { input ->
            val buf = ByteArray(65536)
            var left = limit
            while (left > 0) {
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
                left -= n
            }
        }
        md.digest().joinToString("") { "%02x".format(it) }
    }.getOrDefault(f.path)

    private fun findDuplicates() {
        busy(true, "Scanning for duplicate files...")
        thread {
            val all = files().filter { it.length() > 0 }.toList()
            val pool = Executors.newFixedThreadPool(4)
            val done = AtomicInteger()
            fun narrow(groups: List<List<File>>, limit: Long) = groups.flatMap { group ->
                group.map { f ->
                    pool.submit<Pair<String, File>> {
                        val n = done.incrementAndGet()
                        if (n % 50 == 0) runOnUiThread { out.text = "Checked $n files..." }
                        hash(f, limit) to f
                    }
                }.map { it.get() }.groupBy({ it.first }, { it.second }).values.filter { it.size > 1 }
            }
            val sameSize = all.groupBy { it.length() }.values.filter { it.size > 1 }
            val extra = narrow(narrow(sameSize, 65536), Long.MAX_VALUE)
                .flatMap { it.sortedBy { f -> f.lastModified() }.drop(1) }
            pool.shutdown()
            runOnUiThread {
                busy(false)
                confirmDuplicates(extra)
            }
        }
    }

    private fun confirmDuplicates(extra: List<File>) {
        if (extra.isEmpty()) {
            out.text = "No duplicate files found."
            return
        }
        out.text = extra.joinToString("\n") { it.path }
        val mb = extra.sumOf { it.length() } / 1_000_000
        AlertDialog.Builder(this)
            .setTitle("Delete ${extra.size} duplicates ($mb MB)?")
            .setMessage("The oldest copy of each file stays. The full list is on the main screen.")
            .setPositiveButton("Delete") { _, _ ->
                busy(true, "Deleting...")
                thread {
                    val n = extra.count { it.delete() }
                    runOnUiThread { busy(false, "Deleted $n duplicate files.") }
                }
            }
            .setNegativeButton("Cancel", null).show()
    }

    private fun userApps() = packageManager.getInstalledApplications(0).filter {
        it.flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) == 0 &&
            it.packageName != packageName
    }

    private fun label(a: ApplicationInfo) = a.loadLabel(packageManager).toString()

    private fun isProtected(a: ApplicationInfo): Boolean {
        val id = "${a.packageName} ${label(a)}".lowercase()
        val keyboards = getSystemService(InputMethodManager::class.java).enabledInputMethodList.map { it.packageName }
        val admins = getSystemService(DevicePolicyManager::class.java).activeAdmins?.map { it.packageName }.orEmpty()
        val services = listOf("enabled_accessibility_services", "enabled_notification_listeners")
            .joinToString { Settings.Secure.getString(contentResolver, it) ?: "" }
        val home = packageManager.resolveActivity(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), 0
        )?.activityInfo?.packageName
        return financeWords.any { it in id } ||
            a.packageName in prefs.getStringSet("keep", emptySet())!! ||
            a.packageName in keyboards || a.packageName in admins ||
            a.packageName in services || a.packageName == home
    }

    private fun chooseProtected() {
        val apps = userApps().sortedBy { label(it).lowercase() }
        val keep = prefs.getStringSet("keep", emptySet())!!
        val checked = apps.map { it.packageName in keep || isProtected(it) }.toBooleanArray()
        AlertDialog.Builder(this)
            .setTitle("Tick apps to always keep")
            .setMultiChoiceItems(apps.map { label(it) }.toTypedArray(), checked) { _, i, v -> checked[i] = v }
            .setPositiveButton("Save") { _, _ ->
                val chosen = apps.filterIndexed { i, _ -> checked[i] }.map { it.packageName }.toSet()
                prefs.edit().putStringSet("keep", chosen).putBoolean("reviewed", true).apply()
            }.show()
    }

    private fun usageOk(): Boolean {
        val mode = getSystemService(AppOpsManager::class.java)
            .unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), packageName)
        if (mode == AppOpsManager.MODE_ALLOWED) return true
        startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
        return false
    }

    private fun removeUnused() {
        if (!usageOk()) return
        if (!prefs.getBoolean("reviewed", false)) {
            chooseProtected()
            return
        }
        val now = System.currentTimeMillis()
        val cutoff = now - 90 * day
        val usage = getSystemService(UsageStatsManager::class.java)
        val stats = listOf(UsageStatsManager.INTERVAL_MONTHLY, UsageStatsManager.INTERVAL_YEARLY)
            .flatMap { usage.queryUsageStats(it, now - 730 * day, now) }
        if (stats.none { it.firstTimeStamp <= cutoff }) {
            out.text = "Less than 90 days of usage history. Nothing removed."
            return
        }
        val lastUsed = stats.groupBy { it.packageName }.mapValues { e -> e.value.maxOf { it.lastTimeUsed } }
        val targets = userApps().filter {
            val info = packageManager.getPackageInfo(it.packageName, 0)
            info.firstInstallTime < cutoff && info.lastUpdateTime < cutoff &&
                (lastUsed[it.packageName] ?: 0L) < cutoff && !isProtected(it)
        }
        val owner = getSystemService(DevicePolicyManager::class.java).isDeviceOwnerApp(packageName)
        if (targets.isEmpty()) {
            out.text = "No unused apps found."
            return
        }
        out.text = targets.joinToString("\n") { label(it) }
        AlertDialog.Builder(this)
            .setTitle("Remove ${targets.size} unused apps?")
            .setMessage(
                (if (owner) "They will be removed silently, along with their data.\n\n"
                else "Android will ask you to confirm each one.\n\n") + targets.joinToString("\n") { label(it) }
            )
            .setPositiveButton("Remove") { _, _ -> uninstall(targets) }
            .setNegativeButton("Cancel", null).show()
    }

    private fun uninstall(targets: List<ApplicationInfo>) {
        targets.forEach {
            val intent = Intent(this, UninstallReceiver::class.java).putExtra("pkg", it.packageName)
            val pending = PendingIntent.getBroadcast(
                this, it.packageName.hashCode(), intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
            )
            packageManager.packageInstaller.uninstall(it.packageName, pending.intentSender)
        }
    }
}
