package com.example.cleaner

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
import android.view.inputmethod.InputMethodManager
import android.widget.*
import java.io.File
import java.security.MessageDigest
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
    private lateinit var autoSwitch: Switch
    private lateinit var limitSwitch: Switch
    private lateinit var spinner: ProgressBar

    private lateinit var tabOverview: ScrollView
    private lateinit var tabCleanup: ScrollView
    private lateinit var tabApps: ScrollView
    private val navButtons = mutableListOf<TextView>()

    private val prefs by lazy { getSharedPreferences("cleaner", MODE_PRIVATE) }
    private val day = 86_400_000L
    private val financeWords = listOf(
        "bank", "pay", "upi", "wallet", "finance", "money", "loan", "credit",
        "insur", "invest", "trade", "trading", "demat", "mutual", "stock", "sbi", "yono", "hdfc", "icici",
        "axis", "kotak", "bhim", "cred", "zerodha", "groww", "upstox", "tax", "epf", "umang", "digilocker",
        "aadhaar", "authenticator", "otp"
    )

    private val interactiveViews = mutableListOf<View>()

    private val bgPage = Color.rgb(242, 244, 247)
    private val darkHeader = Color.rgb(15, 23, 42)
    private val accent = Color.rgb(37, 99, 235)
    private val green = Color.rgb(22, 163, 74)
    private val amber = Color.rgb(217, 119, 6)
    private val red = Color.rgb(220, 38, 38)
    private val ink = Color.rgb(15, 23, 42)
    private val muted = Color.rgb(100, 116, 139)
    private val dividerColor = Color.rgb(235, 238, 242)

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun round(color: Int, radius: Int = 20, strokeColor: Int? = null) = GradientDrawable().apply {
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

    private fun sectionLabel(title: String) = text(title, 13f, muted, true).apply {
        setPadding(dp(8), dp(14), dp(8), dp(6))
    }

    private fun groupCard(bg: Int = Color.WHITE) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = round(bg, 20)
        layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) }
    }

    private fun addDivider(parent: LinearLayout) {
        parent.addView(View(this).apply {
            setBackgroundColor(dividerColor)
            layoutParams = LinearLayout.LayoutParams(-1, dp(1)).apply {
                leftMargin = dp(18)
                rightMargin = dp(18)
            }
        })
    }

    private fun LinearLayout.settingRow(
        title: String,
        subtitle: String,
        subtitleColor: Int = accent,
        danger: Boolean = false,
        showDivider: Boolean = true,
        action: () -> Unit
    ) {
        val row = LinearLayout(this@MainActivity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(18), dp(14), dp(18), dp(14))
            isClickable = true
            isFocusable = true
            setOnClickListener { action() }
        }
        val col = LinearLayout(this@MainActivity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        }
        col.addView(text(title, 16f, if (danger) red else ink, false))
        if (subtitle.isNotEmpty()) {
            col.addView(text(subtitle, 13f, if (danger) red else subtitleColor).apply {
                layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(2) }
            })
        }
        row.addView(col)
        row.addView(text("›", 22f, muted))
        interactiveViews.add(row)
        addView(row)
        if (showDivider) addDivider(this)
    }

    private fun LinearLayout.switchRow(
        title: String,
        subtitle: String,
        showDivider: Boolean = true,
        onToggle: (Boolean) -> Unit
    ): Switch {
        val row = LinearLayout(this@MainActivity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(18), dp(14), dp(18), dp(14))
        }
        val col = LinearLayout(this@MainActivity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = dp(12) }
        }
        col.addView(text(title, 16f, ink))
        col.addView(text(subtitle, 13f, muted).apply {
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(2) }
        })
        val sw = Switch(this@MainActivity).apply {
            setOnClickListener { onToggle(isChecked) }
        }
        row.addView(col)
        row.addView(sw)
        interactiveViews.add(sw)
        addView(row)
        if (showDivider) addDivider(this)
        return sw
    }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        window.statusBarColor = bgPage
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bgPage)
            fitsSystemWindows = true
        }

        // Content area holding 3 tabs
        val contentFrame = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(-1, 0, 1f)
        }

        tabOverview = buildOverviewTab()
        tabCleanup = buildCleanupTab()
        tabApps = buildAppsTab()

        contentFrame.addView(tabOverview)
        contentFrame.addView(tabCleanup)
        contentFrame.addView(tabApps)
        root.addView(contentFrame)

        // Live status bar above bottom nav
        val statusCard = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.WHITE)
            setPadding(dp(16), dp(10), dp(16), dp(10))
            elevation = dp(4).toFloat()
        }
        spinner = ProgressBar(this).apply {
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(dp(20), dp(20)).apply { rightMargin = dp(10) }
        }
        out = text("Ready to optimize your phone.", 13f, ink).apply {
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
            maxLines = 3
        }
        statusCard.addView(spinner)
        statusCard.addView(out)
        root.addView(statusCard)

        // Bottom Navigation Bar (One UI style)
        val navBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Color.WHITE)
            setPadding(dp(8), dp(8), dp(8), dp(12))
            elevation = dp(8).toFloat()
        }
        val tabs = listOf("Overview", "Cleanup", "Apps")
        tabs.forEachIndexed { idx, label ->
            val btn = text(label, 14f, muted, true).apply {
                gravity = Gravity.CENTER
                setPadding(dp(8), dp(10), dp(8), dp(10))
                layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
                setOnClickListener { selectTab(idx) }
            }
            navButtons.add(btn)
            navBar.addView(btn)
        }
        root.addView(navBar)

        setContentView(root)
        selectTab(0)
    }

    private fun selectTab(index: Int) {
        tabOverview.visibility = if (index == 0) View.VISIBLE else View.GONE
        tabCleanup.visibility = if (index == 1) View.VISIBLE else View.GONE
        tabApps.visibility = if (index == 2) View.VISIBLE else View.GONE
        navButtons.forEachIndexed { i, tv ->
            tv.setTextColor(if (i == index) accent else muted)
            tv.background = if (i == index) round(Color.rgb(239, 246, 255), 14) else null
        }
    }

    private fun buildOverviewTab(): ScrollView {
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(20))
        }

        // Hero Health Card
        page.addView(groupCard(darkHeader).apply {
            setPadding(dp(18), dp(18), dp(18), dp(18))
            val topRow = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val titleCol = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
            }
            titleCol.addView(text("Safe Cleaner Pro", 22f, Color.WHITE, true))
            scoreSub = text("Checking phone health...", 13f, Color.rgb(148, 163, 184))
            titleCol.addView(scoreSub)

            scoreText = text("--", 26f, Color.WHITE, true).apply {
                gravity = Gravity.CENTER
                background = round(green, 14)
                setPadding(dp(14), dp(8), dp(14), dp(8))
            }
            topRow.addView(titleCol)
            topRow.addView(scoreText)
            addView(topRow)

            batteryPill = text("Battery: --", 13f, Color.rgb(226, 232, 240)).apply {
                background = round(Color.rgb(30, 41, 59), 12)
                setPadding(dp(12), dp(9), dp(12), dp(9))
                layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) }
                setOnClickListener { showBatteryDetails() }
            }
            addView(batteryPill)

            val boostBtn = Button(this@MainActivity).apply {
                text = "One-Tap Deep Boost"
                isAllCaps = false
                textSize = 15f
                typeface = Typeface.DEFAULT_BOLD
                stateListAnimator = null
                setTextColor(Color.WHITE)
                background = round(accent, 14)
                layoutParams = LinearLayout.LayoutParams(-1, dp(48)).apply { topMargin = dp(12) }
                setOnClickListener { if (storageOk()) deepBoost() }
            }
            interactiveViews.add(boostBtn)
            addView(boostBtn)
        })

        // Storage & RAM Side by Side
        val metricsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) }
        }
        val storageCard = groupCard().apply {
            setPadding(dp(16), dp(14), dp(16), dp(14))
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = dp(6) }
            addView(text("STORAGE", 11f, muted, true))
            storageVal = text("--", 15f, ink, true).apply {
                layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) }
            }
            storageBar = ProgressBar(this@MainActivity, null, android.R.attr.progressBarStyleHorizontal).apply {
                progressTintList = ColorStateList.valueOf(accent)
                layoutParams = LinearLayout.LayoutParams(-1, dp(10)).apply { topMargin = dp(8) }
            }
            addView(storageVal)
            addView(storageBar)
        }
        val ramCard = groupCard().apply {
            setPadding(dp(16), dp(14), dp(16), dp(14))
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = dp(6) }
            addView(text("MEMORY (RAM)", 11f, muted, true))
            ramVal = text("--", 15f, ink, true).apply {
                layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) }
            }
            ramBar = ProgressBar(this@MainActivity, null, android.R.attr.progressBarStyleHorizontal).apply {
                progressTintList = ColorStateList.valueOf(green)
                layoutParams = LinearLayout.LayoutParams(-1, dp(10)).apply { topMargin = dp(8) }
            }
            addView(ramVal)
            addView(ramBar)
        }
        metricsRow.addView(storageCard)
        metricsRow.addView(ramCard)
        page.addView(metricsRow)

        page.addView(sectionLabel("Quick Actions"))
        page.addView(groupCard().apply {
            settingRow("Trim Background RAM", "Close idle apps to stop lag") { trimRam() }
            settingRow("Heaviest Apps & Cache", "Inspect top 15 apps with icons") { showHeavyApps() }
            settingRow("Clear System App Caches", "Open Android cache cleaner", showDivider = false) {
                if (storageOk()) startActivity(Intent(StorageManager.ACTION_CLEAR_APP_CACHE))
            }
        })

        return ScrollView(this).apply { addView(page) }
    }

    private fun buildCleanupTab(): ScrollView {
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(20))
        }

        page.addView(sectionLabel("Storage Analysis"))
        page.addView(groupCard().apply {
            settingRow("Storage Breakdown", "See space used by videos, photos, and docs") {
                if (storageOk()) storageBreakdown()
            }
            settingRow("Find Duplicate Files", "Keep oldest copy, remove extras", showDivider = false) {
                if (storageOk()) findDuplicates()
            }
        })

        page.addView(sectionLabel("Clutter & Large Files"))
        page.addView(groupCard().apply {
            settingRow("Large Files (50 MB+)", "Review and delete big files safely") {
                if (storageOk()) pickFiles("Large files (50 MB+)") { it.length() > 50_000_000 }
            }
            settingRow("Old Downloads (30+ days)", "Clean forgotten files in Downloads") {
                if (storageOk()) pickDownloads()
            }
            settingRow("Old APK Installers (30+ days)", "Remove old installation files", showDivider = false) {
                if (storageOk()) pickFiles("Old APK files") {
                    it.extension.lowercase() == "apk" && System.currentTimeMillis() - it.lastModified() > 30 * day
                }
            }
        })

        return ScrollView(this).apply { addView(page) }
    }

    private fun buildAppsTab(): ScrollView {
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(20))
        }

        page.addView(sectionLabel("Automation & Battery Saver"))
        page.addView(groupCard().apply {
            autoSwitch = switchRow(
                "Weekly Auto Clean",
                "Deletes temp files automatically while charging"
            ) { toggleAuto(it) }
            settingRow("Choose Apps to Limit", "Pick apps to stop after 10 min in background") {
                chooseLimited()
            }
            limitSwitch = switchRow(
                "10 Min Background Limit",
                "Requires device owner mode",
                showDivider = false
            ) { toggleLimit(it) }
        })

        page.addView(sectionLabel("Unused Apps (90+ Days)"))
        page.addView(groupCard().apply {
            settingRow("Always Keep List", "Banking, UPI, and system apps stay safe") {
                chooseProtected()
            }
            settingRow("Remove Unused Apps", "Find apps unused for 90+ days") {
                removeUnused()
            }
            settingRow("Removal Log", "View history of removed apps") {
                val f = File(filesDir, "removed.log")
                out.text = if (f.exists()) f.readText() else "Nothing removed yet."
            }
            settingRow(
                "Turn Off Silent Removal",
                "Clear device owner mode",
                danger = true,
                showDivider = false
            ) { silentOff() }
        })

        return ScrollView(this).apply { addView(page) }
    }

    override fun onResume() {
        super.onResume()
        refreshDashboard()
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

        autoSwitch.isChecked = getSystemService(JobScheduler::class.java).getPendingJob(1) != null
        limitSwitch.isChecked = Limiter.running
    }

    private fun showBatteryDetails() {
        val battery = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = battery?.getIntExtra(BatteryManager.EXTRA_LEVEL, 0) ?: 0
        val temp = (battery?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0) / 10.0
        val volt = (battery?.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0) ?: 0) / 1000.0
        val mem = ActivityManager.MemoryInfo()
        getSystemService(ActivityManager::class.java).getMemoryInfo(mem)
        out.text = "Battery: $level% at $temp °C (${"%.2f".format(volt)} V)  |  RAM: ${mem.availMem / 1_000_000}/${mem.totalMem / 1_000_000} MB"
    }

    private fun busy(on: Boolean, message: String? = null) {
        spinner.visibility = if (on) View.VISIBLE else View.GONE
        interactiveViews.forEach { it.isEnabled = !on; it.alpha = if (on) 0.5f else 1f }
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
                    "Boost done: $tempCount temp (${bytes / 1024} KB), $emptyRemoved empty folders, $trimmed apps trimmed."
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
            }.sortedByDescending { it.second }.take(15)

            runOnUiThread {
                busy(false, if (list.isEmpty()) "Could not read app sizes." else "Showing top ${list.size} heaviest apps.")
                if (list.isEmpty()) return@runOnUiThread

                val container = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(12), dp(8), dp(12), dp(8))
                }
                val dialog = AlertDialog.Builder(this)
                    .setTitle("Heaviest Apps")
                    .setView(ScrollView(this).apply { addView(container) })
                    .setNegativeButton("Close", null)
                    .create()

                list.forEachIndexed { idx, (app, total, cache) ->
                    val row = LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(dp(10), dp(10), dp(10), dp(10))
                        setOnClickListener {
                            dialog.dismiss()
                            startActivity(
                                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${app.packageName}"))
                            )
                        }
                    }
                    val icon = ImageView(this).apply {
                        setImageDrawable(app.loadIcon(packageManager))
                        layoutParams = LinearLayout.LayoutParams(dp(40), dp(40)).apply { rightMargin = dp(12) }
                    }
                    val info = LinearLayout(this).apply {
                        orientation = LinearLayout.VERTICAL
                        layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
                    }
                    info.addView(text(label(app), 15f, ink, true))
                    val cacheMb = cache / 1_000_000
                    val subColor = if (cacheMb >= 50) amber else muted
                    info.addView(text("${total / 1_000_000} MB total  •  Cache $cacheMb MB", 12f, subColor))
                    row.addView(icon)
                    row.addView(info)
                    row.addView(text("›", 20f, muted))
                    container.addView(row)
                    if (idx < list.lastIndex) addDivider(container)
                }
                dialog.show()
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
                busy(false, "Storage breakdown ready.")
                AlertDialog.Builder(this)
                    .setTitle("Storage Breakdown")
                    .setMessage(
                        "Videos: ${videos / mb} MB\n" +
                            "Images: ${images / mb} MB\n" +
                            "Audio: ${audio / mb} MB\n" +
                            "Docs & Zips: ${docs / mb} MB\n" +
                            "APKs: ${apks / mb} MB\n" +
                            "Other: ${other / mb} MB"
                    )
                    .setPositiveButton("OK", null)
                    .show()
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

    private fun toggleAuto(enable: Boolean) {
        val jobs = getSystemService(JobScheduler::class.java)
        if (!enable) {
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

    private fun toggleLimit(enable: Boolean) {
        if (!enable) {
            stopService(Intent(this, Limiter::class.java))
            out.text = "Background limit is off."
            refreshDashboard()
            return
        }
        if (!getSystemService(DevicePolicyManager::class.java).isDeviceOwnerApp(packageName)) {
            out.text = "This needs device owner mode (the adb command)."
            limitSwitch.isChecked = false
            return
        }
        if (!usageOk()) {
            limitSwitch.isChecked = false
            return
        }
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
        val mb = extra.sumOf { it.length() } / 1_000_000
        AlertDialog.Builder(this)
            .setTitle("Delete ${extra.size} duplicates ($mb MB)?")
            .setMessage("The oldest copy of each file stays.\n\n" + extra.take(15).joinToString("\n") { it.name })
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
