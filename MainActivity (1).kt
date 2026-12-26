package com.example.cleaner

import android.app.*
import android.app.admin.DeviceAdminReceiver
import android.app.admin.DevicePolicyManager
import android.app.usage.UsageStatsManager
import android.content.*
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInstaller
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

class MainActivity : Activity() {
    private lateinit var out: TextView
    private val prefs by lazy { getSharedPreferences("cleaner", MODE_PRIVATE) }
    private val day = 86_400_000L
    private val financeWords = listOf("bank", "pay", "upi", "wallet", "finance", "money", "loan", "credit",
        "insur", "invest", "trade", "trading", "demat", "mutual", "stock", "sbi", "yono", "hdfc", "icici",
        "axis", "kotak", "bhim", "cred", "zerodha", "groww", "upstox", "tax", "epf", "umang", "digilocker",
        "aadhaar", "authenticator", "otp")

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 96, 32, 32)
        }
        fun button(label: String, action: () -> Unit) =
            box.addView(Button(this).apply { text = label; setOnClickListener { action() } })
        button("1. Clean temp files") { if (storageOk()) cleanTemp() }
        button("Clear app caches") {
            if (storageOk()) startActivity(Intent(StorageManager.ACTION_CLEAR_APP_CACHE))
        }
        button("2. Remove duplicate files") { if (storageOk()) findDuplicates() }
        button("Choose apps to always keep") { chooseProtected() }
        button("3. Remove apps unused for 90 days") { removeUnused() }
        button("Show removal log") {
            val f = File(filesDir, "removed.log")
            out.text = if (f.exists()) f.readText() else "Nothing removed yet."
        }
        button("Turn off silent removal") {
            val dpm = getSystemService(DevicePolicyManager::class.java)
            out.text = if (dpm.isDeviceOwnerApp(packageName)) {
                @Suppress("DEPRECATION") dpm.clearDeviceOwnerApp(packageName)
                "Silent removal is off. You can now uninstall this app normally."
            } else "Silent removal is not turned on."
        }
        out = TextView(this).apply { textSize = 15f }
        box.addView(out)
        setContentView(ScrollView(this).apply { addView(box) })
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

    private fun cleanTemp() {
        out.text = "Scanning..."
        thread {
            var count = 0
            var bytes = 0L
            val types = setOf("tmp", "temp", "log", "crdownload", "part")
            files().filter { it.extension.lowercase() in types && System.currentTimeMillis() - it.lastModified() > day }
                .forEach { val size = it.length(); if (it.delete()) { count++; bytes += size } }
            runOnUiThread { out.text = "Deleted $count temp files (${bytes / 1024} KB)." }
        }
    }

    private fun hash(f: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        f.inputStream().use { input ->
            val buf = ByteArray(65536)
            while (true) { val n = input.read(buf); if (n < 0) break; md.update(buf, 0, n) }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private fun findDuplicates() {
        out.text = "Comparing files, this can take a while..."
        thread {
            val extra = files().filter { it.length() > 0 }.groupBy { it.length() }.values
                .filter { it.size > 1 }
                .flatMap { sameSize ->
                    sameSize.groupBy { runCatching { hash(it) }.getOrDefault(it.path) }.values
                        .flatMap { same -> same.sortedBy { it.lastModified() }.drop(1) }
                }
            runOnUiThread {
                if (extra.isEmpty()) { out.text = "No duplicates found."; return@runOnUiThread }
                out.text = extra.joinToString("\n") { it.path }
                AlertDialog.Builder(this)
                    .setTitle("Delete ${extra.size} duplicate copies?")
                    .setMessage("The oldest copy of each file stays. The full list is on the main screen.")
                    .setPositiveButton("Delete") { _, _ ->
                        out.text = "Deleted ${extra.count { it.delete() }} duplicates."
                    }
                    .setNegativeButton("Cancel", null).show()
            }
        }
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
