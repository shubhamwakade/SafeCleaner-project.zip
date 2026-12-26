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
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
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
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

class Admin : DeviceAdminReceiver()

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        if (i.action != Intent.ACTION_BOOT_COMPLETED) return
        val prefs = c.getSharedPreferences("cleaner", Context.MODE_PRIVATE)
        if (prefs.getBoolean("limit_on", false)) {
            val dpm = c.getSystemService(DevicePolicyManager::class.java)
            if (dpm.isDeviceOwnerApp(c.packageName)) {
                c.startForegroundService(Intent(c, Limiter::class.java))
            }
        }
    }
}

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
            thread {
                File(c.filesDir, "removed.log").appendText("${java.util.Date()}  $line\n")
            }
            Toast.makeText(c, line, Toast.LENGTH_SHORT).show()
        }
    }
}

object RecycleBin {
    private const val SEVEN_DAYS = 7 * 86_400_000L

    data class Entry(val id: String, val originalPath: String, val deletedAt: Long, val size: Long)

    private fun binDir(c: Context): File =
        File(c.getExternalFilesDir(null) ?: c.filesDir, "recycle_bin").apply { mkdirs() }

    private fun indexFile(c: Context): File = File(binDir(c), "index.tsv")

    @Synchronized
    fun moveToBin(c: Context, file: File): Boolean {
        if (!file.exists() || !file.isFile) return false
        val id = "${System.currentTimeMillis()}_${file.name.replace("\t", "_").replace("\n", "_")}"
        val dest = File(binDir(c), id)
        val size = file.length()
        val moved = runCatching {
            if (file.renameTo(dest)) true
            else {
                file.copyTo(dest, overwrite = true)
                file.delete()
            }
        }.getOrDefault(false)
        if (moved) {
            indexFile(c).appendText("$id\t${file.absolutePath}\t${System.currentTimeMillis()}\t$size\n")
        }
        return moved
    }

    @Synchronized
    fun list(c: Context): List<Entry> {
        val idx = indexFile(c)
        if (!idx.exists()) return emptyList()
        return idx.readLines().mapNotNull { line ->
            val p = line.split("\t")
            if (p.size < 4) return@mapNotNull null
            val f = File(binDir(c), p[0])
            if (!f.exists()) return@mapNotNull null
            Entry(p[0], p[1], p[2].toLongOrNull() ?: 0L, p[3].toLongOrNull() ?: f.length())
        }
    }

    @Synchronized
    fun restore(c: Context, entry: Entry): Boolean {
        val src = File(binDir(c), entry.id)
        if (!src.exists()) return false
        val target = File(entry.originalPath)
        target.parentFile?.mkdirs()
        val ok = runCatching {
            if (src.renameTo(target)) true
            else {
                src.copyTo(target, overwrite = true)
                src.delete()
            }
        }.getOrDefault(false)
        if (ok) removeFromIndex(c, entry.id)
        return ok
    }

    @Synchronized
    fun deletePermanently(c: Context, entry: Entry): Boolean {
        val ok = File(binDir(c), entry.id).delete()
        removeFromIndex(c, entry.id)
        return ok
    }

    @Synchronized
    fun purgeExpired(c: Context): Int {
        val now = System.currentTimeMillis()
        val entries = list(c)
        var removed = 0
        val kept = mutableListOf<String>()
        entries.forEach { e ->
            if (now - e.deletedAt >= SEVEN_DAYS) {
                if (File(binDir(c), e.id).delete()) removed++
            } else {
                kept.add("${e.id}\t${e.originalPath}\t${e.deletedAt}\t${e.size}")
            }
        }
        indexFile(c).writeText(if (kept.isEmpty()) "" else kept.joinToString("\n") + "\n")
        return removed
    }

    private fun removeFromIndex(c: Context, id: String) {
        val idx = indexFile(c)
        if (!idx.exists()) return
        val kept = idx.readLines().filterNot { it.startsWith("$id\t") }
        idx.writeText(if (kept.isEmpty()) "" else kept.joinToString("\n") + "\n")
    }
}

class AutoClean : JobService() {
    override fun onStartJob(params: JobParameters): Boolean {
        if (!Environment.isExternalStorageManager()) return false
        thread {
            RecycleBin.purgeExpired(this)
            val safeTypes = setOf("tmp", "temp")
            Environment.getExternalStorageDirectory().walkTopDown()
                .onEnter { it.name != "Android" && !it.name.startsWith(".") }
                .filter {
                    it.isFile && it.extension.lowercase() in safeTypes &&
                        System.currentTimeMillis() - it.lastModified() > 86_400_000L
                }
                .forEach { RecycleBin.moveToBin(this, it) }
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

    private val bg = Executors.newSingleThreadExecutor()
    private val handler = Handler(Looper.getMainLooper())
    private val left = mutableMapOf<String, Long>()
    private val activeForeground = mutableSetOf<String>()
    private var checked = 0L

    private val tick = object : Runnable {
        override fun run() {
            bg.execute {
                val now = System.currentTimeMillis()
                val events = getSystemService(UsageStatsManager::class.java).queryEvents(checked, now)
                val e = UsageEvents.Event()
                while (events.getNextEvent(e)) {
                    when (e.eventType) {
                        UsageEvents.Event.ACTIVITY_RESUMED -> left.remove(e.packageName)
                        UsageEvents.Event.ACTIVITY_PAUSED -> left[e.packageName] = e.timeStamp
                        UsageEvents.Event.FOREGROUND_SERVICE_START -> activeForeground.add(e.packageName)
                        UsageEvents.Event.FOREGROUND_SERVICE_STOP -> activeForeground.remove(e.packageName)
                    }
                }
                checked = now
                val audioActive = getSystemService(AudioManager::class.java).isMusicActive
                val prefs = getSharedPreferences("cleaner", MODE_PRIVATE)
                val chosen = prefs.getStringSet("limit", emptySet())!! - prefs.getStringSet("keep", emptySet())!!
                left.filter { it.key in chosen && now - it.value >= 600_000L }.keys.toList().forEach { pkg ->
                    if (pkg in activeForeground || audioActive) return@forEach
                    restart(pkg)
                    left.remove(pkg)
                }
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
        bg.execute {
            getSharedPreferences("cleaner", MODE_PRIVATE).getString("hidden", null)?.let { restart(it) }
        }
        checked = System.currentTimeMillis() - 600_000L
        handler.removeCallbacks(tick)
        handler.post(tick)
        return START_STICKY
    }

    override fun onDestroy() {
        running = false
        handler.removeCallbacks(tick)
        bg.shutdown()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}

class MainActivity : Activity() {
    private lateinit var out: TextView
    private lateinit var scoreText: TextView
    private lateinit var scoreSub: TextView
    private lateinit var reclaimText: TextView
    private lateinit var storageVal: TextView
    private lateinit var storageBar: ProgressBar
    private lateinit var tempVal: TextView
    private lateinit var tempBar: ProgressBar
    private lateinit var batteryPill: TextView
    private lateinit var autoSwitch: Switch
    private lateinit var limitSwitch: Switch
    private lateinit var spinner: ProgressBar

    private lateinit var tabOverview: ScrollView
    private lateinit var tabCleanup: ScrollView
    private lateinit var tabApps: ScrollView
    private val navButtons = mutableListOf<TextView>()

    private val io = Executors.newFixedThreadPool(2)
    private val estimating = AtomicBoolean(false)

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
        out = text("Deleted files stay in the Recycle Bin for 7 days.", 13f, ink).apply {
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
            maxLines = 3
        }
        statusCard.addView(spinner)
        statusCard.addView(out)
        root.addView(statusCard)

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
        io.execute { RecycleBin.purgeExpired(this) }
    }

    override fun onDestroy() {
        super.onDestroy()
        io.shutdown()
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

            reclaimText = text("Checking reclaimable space...", 14f, Color.rgb(147, 197, 253), true).apply {
                layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) }
            }
            addView(reclaimText)

            batteryPill = text("Battery: --", 13f, Color.rgb(226, 232, 240)).apply {
                background = round(Color.rgb(30, 41, 59), 12)
                setPadding(dp(12), dp(9), dp(12), dp(9))
                layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) }
                setOnClickListener { showBatteryDetails() }
            }
            addView(batteryPill)

            val cleanBtn = Button(this@MainActivity).apply {
                text = "Review & Clean Temp Files"
                isAllCaps = false
                textSize = 15f
                typeface = Typeface.DEFAULT_BOLD
                stateListAnimator = null
                setTextColor(Color.WHITE)
                background = round(accent, 14)
                layoutParams = LinearLayout.LayoutParams(-1, dp(48)).apply { topMargin = dp(12) }
                setOnClickListener { if (storageOk()) reviewTempFiles() }
            }
            interactiveViews.add(cleanBtn)
            addView(cleanBtn)
        })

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
        val tempCard = groupCard().apply {
            setPadding(dp(16), dp(14), dp(16), dp(14))
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = dp(6) }
            addView(text("TEMPERATURE", 11f, muted, true))
            tempVal = text("--", 15f, ink, true).apply {
                layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) }
            }
            tempBar = ProgressBar(this@MainActivity, null, android.R.attr.progressBarStyleHorizontal).apply {
                progressTintList = ColorStateList.valueOf(green)
                layoutParams = LinearLayout.LayoutParams(-1, dp(10)).apply { topMargin = dp(8) }
            }
            addView(tempVal)
            addView(tempBar)
        }
        metricsRow.addView(storageCard)
        metricsRow.addView(tempCard)
        page.addView(metricsRow)

        page.addView(sectionLabel("Quick Actions"))
        page.addView(groupCard().apply {
            settingRow("Recycle Bin (7 Days)", "Restore or permanently delete cleaned files") { openRecycleBin() }
            settingRow("Heaviest Apps & Cache", "Open system settings to clear cache or stop apps") { showHeavyApps() }
            settingRow("Clear System App Caches", "Open Android storage cache cleaner", showDivider = false) {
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
            settingRow("Find Duplicate Files", "Preview full folder paths and pick copies to remove", showDivider = false) {
                if (storageOk()) findDuplicates()
            }
        })

        page.addView(sectionLabel("Safe Clutter Cleanup"))
        page.addView(groupCard().apply {
            settingRow("Old Screenshots (60+ days)", "Clean old screenshots from Pictures and DCIM") {
                if (storageOk()) pickOldScreenshots()
            }
            settingRow("Large Files (50 MB+)", "Review and move big files to Recycle Bin") {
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
                "Moves .tmp and .temp files to Recycle Bin while charging"
            ) { toggleAuto(it) }
            settingRow("Choose Apps to Limit", "Pick apps to stop after 10 min in background") {
                chooseLimited()
            }
            limitSwitch = switchRow(
                "10 Min Background Limit",
                "Restarts after reboot; skips active media & navigation",
                showDivider = false
            ) { toggleLimit(it) }
        })

        page.addView(sectionLabel("Unused Apps (90+ Days)"))
        page.addView(groupCard().apply {
            settingRow("Always Keep List", "Banking, UPI, and system apps are locked automatically") {
                chooseProtected()
            }
            settingRow("Remove Unused Apps", "Find apps unused for 90+ days") {
                removeUnused()
            }
            settingRow("Removal Log", "View history of removed apps") {
                io.execute {
                    val f = File(filesDir, "removed.log")
                    val txt = if (f.exists()) f.readText() else "Nothing removed yet."
                    runOnUiThread { out.text = txt }
                }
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
        estimateReclaimable()
    }

    private fun refreshDashboard() {
        val s = StatFs(Environment.getDataDirectory().path)
        val gb = 1_000_000_000.0
        val usedStoragePct = (100 - s.availableBytes * 100 / s.totalBytes).toInt().coerceIn(0, 100)
        storageVal.text = "%.1f GB free".format(s.availableBytes / gb)
        storageBar.progress = usedStoragePct
        storageBar.progressTintList = ColorStateList.valueOf(
            if (usedStoragePct > 90) red else if (usedStoragePct > 80) amber else accent
        )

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
        tempVal.text = "$temp °C ($tempNote)"
        tempBar.progress = ((temp / 50.0) * 100).toInt().coerceIn(0, 100)
        tempBar.progressTintList = ColorStateList.valueOf(if (temp >= 41.0) red else if (temp >= 37.5) amber else green)
        batteryPill.text = "Battery: $level%  |  $temp °C ($tempNote)" + if (charging) "  |  Charging" else ""

        var score = 100
        if (usedStoragePct > 92) score -= 35
        else if (usedStoragePct > 85) score -= 20
        else if (usedStoragePct > 75) score -= 10
        if (temp >= 42.0) score -= 30
        else if (temp >= 39.0) score -= 15
        else if (temp >= 37.5) score -= 5
        score = score.coerceIn(10, 100)
        scoreText.text = "$score"
        scoreText.background = round(if (score >= 80) green else if (score >= 60) amber else red, 14)
        scoreSub.text = when {
            score >= 80 -> "Storage and thermals look healthy"
            score >= 60 -> "Storage cleanup recommended"
            else -> "Low storage or high heat detected"
        }

        autoSwitch.isChecked = getSystemService(JobScheduler::class.java).getPendingJob(1) != null
        limitSwitch.isChecked = Limiter.running
    }

    private fun estimateReclaimable() {
        if (!Environment.isExternalStorageManager()) {
            reclaimText.text = "Grant storage access to see reclaimable space"
            return
        }
        if (!estimating.compareAndSet(false, true)) return
        io.execute {
            try {
                val now = System.currentTimeMillis()
                val safeTemp = setOf("tmp", "temp")
                var bytes = RecycleBin.list(this).sumOf { it.size }
                files().forEach { f ->
                    val ext = f.extension.lowercase()
                    val age = now - f.lastModified()
                    if (ext in safeTemp && age > day) bytes += f.length()
                    else if (ext == "apk" && age > 30 * day) bytes += f.length()
                }
                screenshotFiles(60).forEach { bytes += it.length() }
                val label = formatSize(bytes)
                runOnUiThread {
                    reclaimText.text = if (bytes > 1_000_000) "You can free ~$label" else "Storage is clean (~$label reclaimable)"
                }
            } finally {
                estimating.set(false)
            }
        }
    }

    private fun formatSize(bytes: Long): String {
        val gb = bytes / 1_000_000_000.0
        val mb = bytes / 1_000_000.0
        return when {
            gb >= 1.0 -> "%.2f GB".format(gb)
            mb >= 1.0 -> "%.0f MB".format(mb)
            else -> "${bytes / 1024} KB"
        }
    }

    private fun showBatteryDetails() {
        val battery = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = battery?.getIntExtra(BatteryManager.EXTRA_LEVEL, 0) ?: 0
        val temp = (battery?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0) / 10.0
        val volt = (battery?.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0) ?: 0) / 1000.0
        out.text = "Battery: $level% at $temp °C (${"%.2f".format(volt)} V)"
    }

    private fun busy(on: Boolean, message: String? = null) {
        spinner.visibility = if (on) View.VISIBLE else View.GONE
        interactiveViews.forEach { it.isEnabled = !on; it.alpha = if (on) 0.5f else 1f }
        if (message != null) out.text = message
        if (!on) {
            refreshDashboard()
            estimateReclaimable()
        }
    }

    private fun moveBatchToBin(filesToMove: List<File>, labelWord: String) {
        busy(true, "Moving to Recycle Bin...")
        io.execute {
            val n = filesToMove.count { RecycleBin.moveToBin(this, it) }
            runOnUiThread { busy(false, "Moved $n $labelWord to Recycle Bin.") }
        }
    }

    private fun reviewTempFiles() {
        busy(true, "Scanning .tmp and .temp files...")
        io.execute {
            val safeTypes = setOf("tmp", "temp")
            val found = files()
                .filter { it.extension.lowercase() in safeTypes && System.currentTimeMillis() - it.lastModified() > day }
                .sortedByDescending { it.length() }
                .take(100)
                .toList()
            runOnUiThread {
                busy(false, if (found.isEmpty()) "No temp files found." else "Found ${found.size} temp files.")
                if (found.isEmpty()) return@runOnUiThread
                val ticked = BooleanArray(found.size) { true }
                AlertDialog.Builder(this)
                    .setTitle("Move temp files to Recycle Bin?")
                    .setMultiChoiceItems(
                        found.map { "${shortPath(it)} (${formatSize(it.length())})" }.toTypedArray(),
                        ticked
                    ) { _, i, v -> ticked[i] = v }
                    .setPositiveButton("Move to Bin") { _, _ ->
                        val selected = found.filterIndexed { i, _ -> ticked[i] }
                        moveBatchToBin(selected, "temp files")
                    }
                    .setNegativeButton("Cancel", null).show()
            }
        }
    }

    private fun openRecycleBin() {
        busy(true, "Opening Recycle Bin...")
        io.execute {
            val entries = RecycleBin.list(this)
            runOnUiThread {
                busy(false)
                if (entries.isEmpty()) {
                    out.text = "Recycle Bin is empty."
                    return@runOnUiThread
                }
                val ticked = BooleanArray(entries.size)
                val items = entries.map { e ->
                    val name = File(e.originalPath).name
                    val daysLeft = (7 - (System.currentTimeMillis() - e.deletedAt) / day).coerceIn(1, 7)
                    "$name (${formatSize(e.size)}, ${daysLeft}d left)"
                }.toTypedArray()

                AlertDialog.Builder(this)
                    .setTitle("Recycle Bin (${entries.size} files)")
                    .setMultiChoiceItems(items, ticked) { _, i, v -> ticked[i] = v }
                    .setPositiveButton("Restore ticked") { _, _ ->
                        val selected = entries.filterIndexed { i, _ -> ticked[i] }
                        busy(true, "Restoring files...")
                        io.execute {
                            val n = selected.count { RecycleBin.restore(this, it) }
                            runOnUiThread { busy(false, "Restored $n files.") }
                        }
                    }
                    .setNeutralButton("Delete forever") { _, _ ->
                        val selected = entries.filterIndexed { i, _ -> ticked[i] }
                        busy(true, "Deleting permanently...")
                        io.execute {
                            val n = selected.count { RecycleBin.deletePermanently(this, it) }
                            runOnUiThread { busy(false, "Permanently deleted $n files.") }
                        }
                    }
                    .setNegativeButton("Close", null).show()
            }
        }
    }

    private fun screenshotFiles(olderThanDays: Int): List<File> {
        val cutoff = System.currentTimeMillis() - olderThanDays * day
        val imgExt = setOf("png", "jpg", "jpeg", "webp")
        val dirs = listOf(
            File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "Screenshots"),
            File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM), "Screenshots")
        )
        return dirs.filter { it.exists() && it.isDirectory }.flatMap { dir ->
            dir.walkTopDown().filter { it.isFile && it.extension.lowercase() in imgExt && it.lastModified() < cutoff }.toList()
        }.sortedByDescending { it.length() }.take(100)
    }

    private fun pickOldScreenshots() {
        busy(true, "Scanning screenshots older than 60 days...")
        io.execute {
            val found = screenshotFiles(60)
            runOnUiThread {
                busy(false, if (found.isEmpty()) "No old screenshots found." else "Found ${found.size} old screenshots.")
                if (found.isEmpty()) return@runOnUiThread
                val ticked = BooleanArray(found.size)
                AlertDialog.Builder(this)
                    .setTitle("Old Screenshots (60+ days)")
                    .setMultiChoiceItems(
                        found.map { "${it.name} (${formatSize(it.length())})" }.toTypedArray(),
                        ticked
                    ) { _, i, v -> ticked[i] = v }
                    .setPositiveButton("Move to Bin") { _, _ ->
                        moveBatchToBin(found.filterIndexed { i, _ -> ticked[i] }, "screenshots")
                    }
                    .setNegativeButton("Cancel", null).show()
            }
        }
    }

    private data class HeavyAppItem(
        val pkg: String,
        val name: String,
        val icon: Drawable,
        val total: Long,
        val cache: Long
    )

    private fun showHeavyApps() {
        if (!usageOk()) return
        busy(true, "Calculating app sizes...")
        io.execute {
            val ssm = getSystemService(StorageStatsManager::class.java)
            val user = Process.myUserHandle()
            val list = userApps().mapNotNull { app ->
                runCatching {
                    val stats = ssm.queryStatsForPackage(StorageManager.UUID_DEFAULT, app.packageName, user)
                    Triple(app, stats.appBytes + stats.dataBytes, stats.cacheBytes)
                }.getOrNull()
            }.sortedByDescending { it.second }.take(15).map { (app, total, cache) ->
                HeavyAppItem(app.packageName, label(app), app.loadIcon(packageManager), total, cache)
            }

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

                list.forEachIndexed { idx, item ->
                    val row = LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(dp(10), dp(10), dp(10), dp(10))
                        setOnClickListener {
                            dialog.dismiss()
                            startActivity(
                                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${item.pkg}"))
                            )
                        }
                    }
                    val icon = ImageView(this).apply {
                        setImageDrawable(item.icon)
                        layoutParams = LinearLayout.LayoutParams(dp(40), dp(40)).apply { rightMargin = dp(12) }
                    }
                    val info = LinearLayout(this).apply {
                        orientation = LinearLayout.VERTICAL
                        layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
                    }
                    info.addView(text(item.name, 15f, ink, true))
                    val cacheMb = item.cache / 1_000_000
                    val subColor = if (cacheMb >= 50) amber else muted
                    info.addView(text("${item.total / 1_000_000} MB total  •  Cache $cacheMb MB", 12f, subColor))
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
        io.execute {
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
            runOnUiThread {
                busy(false, "Storage breakdown ready.")
                AlertDialog.Builder(this)
                    .setTitle("Storage Breakdown")
                    .setMessage(
                        "Videos: ${formatSize(videos)}\n" +
                            "Images: ${formatSize(images)}\n" +
                            "Audio: ${formatSize(audio)}\n" +
                            "Docs & Zips: ${formatSize(docs)}\n" +
                            "APKs: ${formatSize(apks)}\n" +
                            "Other: ${formatSize(other)}"
                    )
                    .setPositiveButton("OK", null)
                    .show()
            }
        }
    }

    private fun pickDownloads() {
        val dlDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        busy(true, "Scanning Downloads folder...")
        io.execute {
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
                        found.map { "${it.name} (${formatSize(it.length())})" }.toTypedArray(),
                        ticked
                    ) { _, i, v -> ticked[i] = v }
                    .setPositiveButton("Move to Bin") { _, _ ->
                        moveBatchToBin(found.filterIndexed { i, _ -> ticked[i] }, "downloads")
                    }
                    .setNegativeButton("Cancel", null).show()
            }
        }
    }

    private fun pickFiles(title: String, match: (File) -> Boolean) {
        busy(true, "Searching...")
        io.execute {
            val found = files().filter(match).sortedByDescending { it.length() }.take(100).toList()
            runOnUiThread {
                busy(false, if (found.isEmpty()) "Nothing found." else "Found ${found.size} files.")
                if (found.isEmpty()) return@runOnUiThread
                val ticked = BooleanArray(found.size)
                AlertDialog.Builder(this).setTitle(title)
                    .setMultiChoiceItems(
                        found.map { "${shortPath(it)} (${formatSize(it.length())})" }.toTypedArray(),
                        ticked
                    ) { _, i, v -> ticked[i] = v }
                    .setPositiveButton("Move to Bin") { _, _ ->
                        moveBatchToBin(found.filterIndexed { i, _ -> ticked[i] }, "files")
                    }
                    .setNegativeButton("Cancel", null).show()
            }
        }
    }

    private fun shortPath(f: File): String {
        val root = Environment.getExternalStorageDirectory().absolutePath
        return f.absolutePath.removePrefix(root).trimStart('/')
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
            out.text = "Weekly auto clean is on. Moves .tmp/.temp to Recycle Bin while charging."
        }
        refreshDashboard()
    }

    private fun toggleLimit(enable: Boolean) {
        if (!enable) {
            prefs.edit().putBoolean("limit_on", false).apply()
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
        prefs.edit().putBoolean("limit_on", true).apply()
        startForegroundService(Intent(this, Limiter::class.java))
        out.text = "Background limit is on."
        Handler(Looper.getMainLooper()).postDelayed({ refreshDashboard() }, 300)
    }

    private fun chooseLimited() {
        busy(true, "Loading apps...")
        io.execute {
            val protectedSet = autoProtectedPackages() + prefs.getStringSet("keep", emptySet())!!
            val apps = userApps()
                .filter { it.packageName !in protectedSet }
                .map { it.packageName to label(it) }
                .sortedBy { it.second.lowercase() }
            val saved = prefs.getStringSet("limit", emptySet())!!
            val ticked = apps.map { it.first in saved }.toBooleanArray()
            val names = apps.map { it.second }.toTypedArray()

            runOnUiThread {
                busy(false)
                AlertDialog.Builder(this)
                    .setTitle("Tick apps to stop after 10 minutes")
                    .setMultiChoiceItems(names, ticked) { _, i, v -> ticked[i] = v }
                    .setPositiveButton("Save") { _, _ ->
                        val chosen = apps.filterIndexed { i, _ -> ticked[i] }.map { it.first }.toSet()
                        prefs.edit().putStringSet("limit", chosen).apply()
                        out.text = "Saved ${chosen.size} apps to the 10 minute limit list."
                    }
                    .setNegativeButton("Cancel", null).show()
            }
        }
    }

    private fun silentOff() {
        prefs.edit().putBoolean("limit_on", false).apply()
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
        io.execute {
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
            val groups = narrow(narrow(sameSize, 65536), Long.MAX_VALUE)
            pool.shutdown()
            runOnUiThread {
                busy(false)
                confirmDuplicates(groups)
            }
        }
    }

    private fun confirmDuplicates(groups: List<List<File>>) {
        if (groups.isEmpty()) {
            out.text = "No duplicate files found."
            return
        }
        val items = mutableListOf<Pair<File, Boolean>>()
        for (group in groups) {
            val sorted = group.sortedBy { it.lastModified() }
            sorted.forEachIndexed { idx, file ->
                if (items.size < 150) items.add(file to (idx > 0))
            }
        }
        val labels = items.map { (f, isDup) ->
            val tag = if (isDup) "[Duplicate]" else "[Keep oldest]"
            "$tag ${shortPath(f)} (${formatSize(f.length())})"
        }.toTypedArray()
        val ticked = items.map { it.second }.toBooleanArray()

        AlertDialog.Builder(this)
            .setTitle("Select duplicates to move to Bin")
            .setMultiChoiceItems(labels, ticked) { _, i, v -> ticked[i] = v }
            .setPositiveButton("Move ticked to Bin") { _, _ ->
                moveBatchToBin(items.filterIndexed { i, _ -> ticked[i] }.map { it.first }, "duplicate files")
            }
            .setNegativeButton("Cancel", null).show()
    }

    private fun userApps() = packageManager.getInstalledApplications(0).filter {
        it.flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) == 0 &&
            it.packageName != packageName
    }

    private fun label(a: ApplicationInfo) = a.loadLabel(packageManager).toString()

    // Cached system lookups so we never query Binder inside a loop
    private fun autoProtectedPackages(): Set<String> {
        val result = mutableSetOf<String>()
        getSystemService(InputMethodManager::class.java).enabledInputMethodList.forEach { result.add(it.packageName) }
        getSystemService(DevicePolicyManager::class.java).activeAdmins?.forEach { result.add(it.packageName) }
        val services = listOf("enabled_accessibility_services", "enabled_notification_listeners")
            .joinToString { Settings.Secure.getString(contentResolver, it) ?: "" }
        packageManager.resolveActivity(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), 0
        )?.activityInfo?.packageName?.let { result.add(it) }

        userApps().forEach { app ->
            val id = "${app.packageName} ${label(app)}".lowercase()
            if (financeWords.any { it in id } || app.packageName in services) {
                result.add(app.packageName)
            }
        }
        return result
    }

    private fun chooseProtected() {
        busy(true, "Loading Always Keep list...")
        io.execute {
            val autoSet = autoProtectedPackages()
            val manualKeep = prefs.getStringSet("keep", emptySet())!!
            val apps = userApps()
                .map { Triple(it.packageName, label(it), it.packageName in autoSet) }
                .sortedBy { it.second.lowercase() }
            val checked = apps.map { it.third || it.first in manualKeep }.toBooleanArray()
            val labels = apps.map { if (it.third) "${it.second}  [Locked]" else it.second }.toTypedArray()

            runOnUiThread {
                busy(false)
                val dialog = AlertDialog.Builder(this)
                    .setTitle("Always Keep (Locked apps cannot be removed)")
                    .setMultiChoiceItems(labels, checked) { d, i, v ->
                        if (apps[i].third && !v) {
                            checked[i] = true
                            (d as AlertDialog).listView.setItemChecked(i, true)
                            Toast.makeText(this, "Banking and system apps are locked for safety.", Toast.LENGTH_SHORT).show()
                        } else {
                            checked[i] = v
                        }
                    }
                    .setPositiveButton("Save") { _, _ ->
                        val chosen = apps.filterIndexed { i, _ -> !apps[i].third && checked[i] }.map { it.first }.toSet()
                        prefs.edit().putStringSet("keep", chosen).putBoolean("reviewed", true).apply()
                        out.text = "Saved ${chosen.size} manual apps to Always Keep."
                    }
                    .setNegativeButton("Cancel", null)
                    .create()
                dialog.show()
            }
        }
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
        busy(true, "Checking 90-day app usage...")
        io.execute {
            val now = System.currentTimeMillis()
            val cutoff = now - 90 * day
            val usage = getSystemService(UsageStatsManager::class.java)
            val stats = listOf(UsageStatsManager.INTERVAL_MONTHLY, UsageStatsManager.INTERVAL_YEARLY)
                .flatMap { usage.queryUsageStats(it, now - 730 * day, now) }

            if (stats.none { it.firstTimeStamp <= cutoff }) {
                runOnUiThread { busy(false, "Less than 90 days of usage history. Nothing removed.") }
                return@execute
            }

            val lastUsed = stats.groupBy { it.packageName }.mapValues { e -> e.value.maxOf { it.lastTimeUsed } }
            val protectedSet = autoProtectedPackages() + prefs.getStringSet("keep", emptySet())!!
            val targets = userApps().filter {
                val info = packageManager.getPackageInfo(it.packageName, 0)
                info.firstInstallTime < cutoff && info.lastUpdateTime < cutoff &&
                    (lastUsed[it.packageName] ?: 0L) < cutoff && it.packageName !in protectedSet
            }.map { it to label(it) }

            val owner = getSystemService(DevicePolicyManager::class.java).isDeviceOwnerApp(packageName)

            runOnUiThread {
                busy(false)
                if (targets.isEmpty()) {
                    out.text = "No unused apps found."
                    return@runOnUiThread
                }
                AlertDialog.Builder(this)
                    .setTitle("Remove ${targets.size} unused apps?")
                    .setMessage(
                        (if (owner) "They will be removed silently, along with their data.\n\n"
                        else "Android will ask you to confirm each one.\n\n") + targets.joinToString("\n") { it.second }
                    )
                    .setPositiveButton("Remove") { _, _ -> uninstall(targets.map { it.first }) }
                    .setNegativeButton("Cancel", null).show()
            }
        }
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
