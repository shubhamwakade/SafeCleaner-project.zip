package com.example.cleaner

import android.app.*
import android.app.usage.UsageEvents
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.app.admin.DeviceAdminReceiver
import android.app.admin.DevicePolicyManager
import android.app.usage.UsageStatsManager
import android.content.*
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInstaller
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.View
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import android.net.Uri
import android.os.*
import android.os.storage.StorageManager
import android.provider.Settings
import android.view.inputmethod.InputMethodManager
import android.widget.*
import java.io.File
import java.security.MessageDigest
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
            val types = setOf("tmp", "temp", "log", "crdownload", "part")
            Environment.getExternalStorageDirectory().walkTopDown()
                .onEnter { it.name != "Android" && !it.name.startsWith(".") }
                .filter { it.isFile && it.extension.lowercase() in types &&
                    System.currentTimeMillis() - it.lastModified() > 86_400_000L }
                .forEach { it.delete() }
            jobFinished(params, false)
        }
        return true
    }
    override fun onStopJob(params: JobParameters) = true
}

// Stops ticked apps after 10 minutes in the background (device owner only)
class Limiter : Service() {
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

    // Hiding an app stops it; it is shown again straight away
    private fun restart(pkg: String) {
        val dpm = getSystemService(DevicePolicyManager::class.java)
        val admin = ComponentName(this, Admin::class.java)
        val prefs = getSharedPreferences("cleaner", MODE_PRIVATE)
        prefs.edit().putString("hidden", pkg).commit()
        try { dpm.setApplicationHidden(admin, pkg, true) }
        finally {
            dpm.setApplicationHidden(admin, pkg, false)
            prefs.edit().remove("hidden").apply()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel("limit", "Background limit", NotificationManager.IMPORTANCE_LOW))
        startForeground(2, Notification.Builder(this, "limit")
            .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
            .setContentTitle("10 minute background limit is on").build())
        if (!getSystemService(DevicePolicyManager::class.java).isDeviceOwnerApp(packageName)) {
            stopSelf()
            return START_NOT_STICKY
        }
        // Recover an app left hidden if the service was killed mid-way
        getSharedPreferences("cleaner", MODE_PRIVATE).getString("hidden", null)?.let { restart(it) }
        checked = System.currentTimeMillis() - 600_000L
        handler.removeCallbacks(tick)
        handler.post(tick)
        return START_STICKY
    }

    override fun onDestroy() = handler.removeCallbacks(tick)
    override fun onBind(intent: Intent?): IBinder? = null
}

class MainActivity : Activity() {
    private lateinit var out: TextView
    private val prefs by lazy { getSharedPreferences("cleaner", MODE_PRIVATE) }
    private val day = 86_400_000L
    private val financeWords = listOf("bank", "pay", "upi", "wallet", "finance", "money", "loan", "credit",
        "insur", "invest", "trade", "trading", "demat", "mutual", "stock", "sbi", "yono", "hdfc", "icici",
        "axis", "kotak", "bhim", "cred", "zerodha", "groww", "upstox", "tax", "epf", "umang", "digilocker",
        "aadhaar", "authenticator", "otp")

    private val buttons = mutableListOf<Button>()
    private lateinit var spinner: ProgressBar
    private lateinit var storageText: TextView
    private lateinit var storageBar: ProgressBar
    private val blue = Color.rgb(37, 99, 235)
    private val ink = Color.rgb(17, 24, 39)

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun round(color: Int) = GradientDrawable().apply { setColor(color); cornerRadius = dp(16).toFloat() }

    private fun text(value: String, size: Float, color: Int = ink) =
        TextView(this).apply { text = value; textSize = size; setTextColor(color) }

    private fun card() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = round(Color.WHITE)
        setPadding(dp(16), dp(16), dp(16), dp(16))
        layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) }
    }

    private fun LinearLayout.button(label: String, main: Boolean = false, action: () -> Unit) {
        val b = Button(this@MainActivity).apply {
            text = label
            isAllCaps = false
            textSize = 16f
            stateListAnimator = null
            setTextColor(if (main) Color.WHITE else blue)
            background = round(if (main) blue else Color.rgb(232, 240, 254))
            layoutParams = LinearLayout.LayoutParams(-1, dp(52)).apply { topMargin = dp(8) }
            setOnClickListener { action() }
        }
        buttons.add(b)
        addView(b)
    }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        window.statusBarColor = Color.rgb(243, 244, 246)
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(24), dp(16), dp(24))
        }
        page.addView(text("Safe Cleaner", 28f).apply { typeface = Typeface.DEFAULT_BOLD })
        page.addView(card().apply {
            storageText = text("", 16f)
            storageBar = ProgressBar(this@MainActivity, null, android.R.attr.progressBarStyleHorizontal)
            storageBar.progressTintList = ColorStateList.valueOf(blue)
            addView(storageText)
            addView(storageBar, LinearLayout.LayoutParams(-1, dp(20)))
            button("Quick clean (temp + duplicates)", true) { if (storageOk()) scan(true) }
        })
        page.addView(card().apply {
            addView(text("Clean up", 18f))
            button("Temp files only") { if (storageOk()) scan(false) }
            button("App caches") {
                if (storageOk()) startActivity(Intent(StorageManager.ACTION_CLEAR_APP_CACHE))
            }
        })
        page.addView(card().apply {
            addView(text("Smart tools", 18f))
            button("Find large files (100 MB+)") {
                if (storageOk()) pickFiles("Large files") { it.length() > 100_000_000 }
            }
            button("Old installers (30+ days)") {
                if (storageOk()) pickFiles("Old APK files") {
                    it.extension.lowercase() == "apk" && System.currentTimeMillis() - it.lastModified() > 30 * day
                }
            }
            button("Weekly auto clean: on / off") { toggleAuto() }
            button("Phone health") { health() }
            button("Choose apps to limit (10 min)") { chooseLimited() }
            button("10 min limit: turn on") { startLimit() }
            button("10 min limit: turn off") {
                stopService(Intent(this@MainActivity, Limiter::class.java))
                out.text = "Background limit is off."
            }
        })
        page.addView(card().apply {
            addView(text("Unused apps (90 days)", 18f))
            button("Always keep list") { chooseProtected() }
            button("Remove unused apps") { removeUnused() }
            button("Turn off silent removal") { silentOff() }
        })
        page.addView(card().apply {
            spinner = ProgressBar(this@MainActivity).apply { visibility = View.GONE }
            out = text("Ready.", 14f, Color.rgb(75, 85, 99))
            addView(spinner)
            addView(out)
            button("Show removal log") {
                val f = File(filesDir, "removed.log")
                out.text = if (f.exists()) f.readText() else "Nothing removed yet."
            }
        })
        setContentView(ScrollView(this).apply {
            setBackgroundColor(Color.rgb(243, 244, 246))
            fitsSystemWindows = true
            addView(page)
        })
    }

    override fun onResume() { super.onResume(); showStorage() }

    private fun showStorage() {
        val s = StatFs(Environment.getDataDirectory().path)
        val gb = 1_000_000_000.0
        storageText.text = "%.1f GB free of %.1f GB".format(s.availableBytes / gb, s.totalBytes / gb)
        storageBar.progress = (100 - s.availableBytes * 100 / s.totalBytes).toInt()
    }

    private fun busy(on: Boolean, message: String? = null) {
        spinner.visibility = if (on) View.VISIBLE else View.GONE
        buttons.forEach { it.isEnabled = !on; it.alpha = if (on) 0.5f else 1f }
        if (message != null) out.text = message
        if (!on) showStorage()
    }

    // Nothing is ticked at first, so only files you choose are deleted
    private fun pickFiles(title: String, match: (File) -> Boolean) {
        busy(true, "Searching...")
        thread {
            val found = files().filter(match).sortedByDescending { it.length() }.take(100).toList()
            runOnUiThread {
                busy(false, if (found.isEmpty()) "Nothing found." else "Found ${found.size} files.")
                if (found.isEmpty()) return@runOnUiThread
                val ticked = BooleanArray(found.size)
                AlertDialog.Builder(this).setTitle(title)
                    .setMultiChoiceItems(found.map { "${it.name} (${it.length() / 1_000_000} MB)" }.toTypedArray(), ticked) {
                        _, i, v -> ticked[i] = v
                    }
                    .setPositiveButton("Delete ticked") { _, _ ->
                        val n = found.filterIndexed { i, f -> ticked[i] && f.delete() }.size
                        out.text = "Deleted $n files."
                        showStorage()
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
            jobs.schedule(JobInfo.Builder(1, ComponentName(this, AutoClean::class.java))
                .setPeriodic(7 * day).setRequiresCharging(true).setPersisted(true).build())
            out.text = "Weekly auto clean is on. It removes temp files while charging."
        }
    }

    private fun health() {
        val battery = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = battery?.getIntExtra(BatteryManager.EXTRA_LEVEL, 0)
        val temp = (battery?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0) / 10.0
        val memory = ActivityManager.MemoryInfo()
        getSystemService(ActivityManager::class.java).getMemoryInfo(memory)
        out.text = "Battery: $level% at $temp °C" + (if (temp >= 40) " (hot, let it cool)" else "") +
            "\nFree RAM: ${memory.availMem / 1_000_000} MB of ${memory.totalMem / 1_000_000} MB"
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
            }
            .setNegativeButton("Cancel", null).show()
    }

    private fun startLimit() {
        if (!getSystemService(DevicePolicyManager::class.java).isDeviceOwnerApp(packageName)) {
            out.text = "This needs device owner mode (the adb command)."
            return
        }
        if (!usageOk()) return
        if (Build.VERSION.SDK_INT >= 33) requestPermissions(arrayOf("android.permission.POST_NOTIFICATIONS"), 1)
        startForegroundService(Intent(this, Limiter::class.java))
        out.text = "Background limit is on."
    }

    private fun silentOff() {
        stopService(Intent(this, Limiter::class.java))
        val dpm = getSystemService(DevicePolicyManager::class.java)
        out.text = if (dpm.isDeviceOwnerApp(packageName)) {
            @Suppress("DEPRECATION") dpm.clearDeviceOwnerApp(packageName)
            "Silent removal is off."
        } else "Silent removal is not turned on."
    }

    private fun storageOk(): Boolean {
        if (Environment.isExternalStorageManager()) return true
        startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
            Uri.parse("package:$packageName")))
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
    }.getOrDefault(f.path) // unreadable files never match

    // One pass over storage: delete temp files, then optionally find duplicates
    private fun scan(duplicates: Boolean) {
        busy(true, "Scanning...")
        thread {
            val types = setOf("tmp", "temp", "log", "crdownload", "part")
            var count = 0
            var bytes = 0L
            val rest = mutableListOf<File>()
            files().forEach {
                if (it.extension.lowercase() in types) {
                    val size = it.length()
                    if (System.currentTimeMillis() - it.lastModified() > day && it.delete()) { count++; bytes += size }
                } else if (duplicates && it.length() > 0) rest.add(it)
            }
            val pool = Executors.newFixedThreadPool(4)
            val done = AtomicInteger()
            // Split each group by hash, keeping only groups that still have 2 or more files
            fun narrow(groups: List<List<File>>, limit: Long) = groups.flatMap { group ->
                group.map { f ->
                    pool.submit<Pair<String, File>> {
                        val n = done.incrementAndGet()
                        if (n % 50 == 0) runOnUiThread { out.text = "Checked $n files..." }
                        hash(f, limit) to f
                    }
                }.map { it.get() }.groupBy({ it.first }, { it.second }).values.filter { it.size > 1 }
            }
            val sameSize = rest.groupBy { it.length() }.values.filter { it.size > 1 }
            // Quick check of the first 64 KB, then a full check only for the matches
            val extra = narrow(narrow(sameSize, 65536), Long.MAX_VALUE)
                .flatMap { it.sortedBy { f -> f.lastModified() }.drop(1) }
            pool.shutdown()
            val temp = "Deleted $count temp files (${bytes / 1024} KB)."
            runOnUiThread {
                busy(false, temp)
                if (duplicates) confirmDuplicates(extra, temp)
            }
        }
    }

    private fun confirmDuplicates(extra: List<File>, temp: String) {
        if (extra.isEmpty()) { out.text = "$temp\nNo duplicates found."; return }
        out.text = "$temp\n\n" + extra.joinToString("\n") { it.path }
        val mb = extra.sumOf { it.length() } / 1_000_000
        AlertDialog.Builder(this)
            .setTitle("Delete ${extra.size} duplicates ($mb MB)?")
            .setMessage("The oldest copy of each file stays. The full list is on the main screen.")
            .setPositiveButton("Delete") { _, _ ->
                busy(true, "Deleting...")
                thread {
                    val n = extra.count { it.delete() }
                    runOnUiThread { busy(false, "$temp\nDeleted $n duplicates.") }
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
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), 0)?.activityInfo?.packageName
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
        if (!prefs.getBoolean("reviewed", false)) { chooseProtected(); return }
        val now = System.currentTimeMillis()
        val cutoff = now - 90 * day
        val usage = getSystemService(UsageStatsManager::class.java)
        val stats = listOf(UsageStatsManager.INTERVAL_MONTHLY, UsageStatsManager.INTERVAL_YEARLY)
            .flatMap { usage.queryUsageStats(it, now - 730 * day, now) }
        // Without 90 days of history, "unused" cannot be proven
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
        if (targets.isEmpty()) { out.text = "No unused apps found."; return }
        out.text = targets.joinToString("\n") { label(it) }
        AlertDialog.Builder(this)
            .setTitle("Remove ${targets.size} unused apps?")
            .setMessage((if (owner) "They will be removed silently, along with their data.\n\n"
                else "Android will ask you to confirm each one.\n\n") + targets.joinToString("\n") { label(it) })
            .setPositiveButton("Remove") { _, _ -> uninstall(targets) }
            .setNegativeButton("Cancel", null).show()
    }

    private fun uninstall(targets: List<ApplicationInfo>) {
        targets.forEach {
            val intent = Intent(this, UninstallReceiver::class.java).putExtra("pkg", it.packageName)
            val pending = PendingIntent.getBroadcast(this, it.packageName.hashCode(), intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE)
            packageManager.packageInstaller.uninstall(it.packageName, pending.intentSender)
        }
    }
}
