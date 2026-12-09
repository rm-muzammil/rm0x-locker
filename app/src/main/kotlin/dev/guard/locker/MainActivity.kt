package dev.guard.locker

import android.app.Activity
import android.app.AppOpsManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.app.admin.DeviceAdminReceiver
import android.app.admin.DevicePolicyManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

object LockState {
    private const val PREFS = "rm0x_guard_prefs"
    private const val KEY_UNLOCK_UNTIL = "unlock_until_ms"
    private const val KEY_SETTINGS_UNTIL = "settings_until_ms"

    fun isLocked(context: Context): Boolean {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return System.currentTimeMillis() >= prefs.getLong(KEY_UNLOCK_UNTIL, 0L)
    }

    fun unlockForMinutes(context: Context, minutes: Int) {
        val durationMs = minutes.coerceIn(1, 120) * 60_000L
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putLong(KEY_UNLOCK_UNTIL, System.currentTimeMillis() + durationMs)
            .apply()
    }

    fun lockNow(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putLong(KEY_UNLOCK_UNTIL, 0L)
            .putLong(KEY_SETTINGS_UNTIL, 0L)
            .apply()
    }

    fun allowSettingsWindowForSeconds(context: Context, seconds: Int) {
        val durationMs = seconds.coerceIn(5, 30) * 1_000L
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putLong(KEY_SETTINGS_UNTIL, System.currentTimeMillis() + durationMs)
            .apply()
    }

    fun isSettingsWindowActive(context: Context): Boolean {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return System.currentTimeMillis() < prefs.getLong(KEY_SETTINGS_UNTIL, 0L)
    }

    fun remainingSeconds(context: Context): Long {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val diff = prefs.getLong(KEY_UNLOCK_UNTIL, 0L) - System.currentTimeMillis()
        return if (diff > 0) diff / 1000L else 0L
    }
}

class AdminReceiver : DeviceAdminReceiver()

class AdbControlReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            "dev.guard.locker.UNLOCK" -> {
                val mins = intent.getIntExtra("minutes", 10)
                LockState.unlockForMinutes(context, mins)
                context.startForegroundService(Intent(context, AppGuardService::class.java))
                Toast.makeText(context, "RM0x Guard UNLOCKED for $mins min via ADB", Toast.LENGTH_LONG).show()
            }
            "dev.guard.locker.LOCK" -> {
                LockState.lockNow(context)
                context.startForegroundService(Intent(context, AppGuardService::class.java))
                Toast.makeText(context, "RM0x Guard LOCKED", Toast.LENGTH_SHORT).show()
            }
        }
    }
}

class AppGuardService : Service() {

    private val handler = Handler(Looper.getMainLooper())
    private var currentPkg: String = ""
    private var currentCls: String = ""
    private var lastHomeAttemptMs: Long = 0L
    private var overlayView: View? = null
    private var overlayDetailView: TextView? = null

    private val pollRunnable = object : Runnable {
        override fun run() {
            checkForegroundApp()
            handler.postDelayed(this, 150L)
        }
    }

    override fun onCreate() {
        super.onCreate()
        startSilentForeground()
        seedInitialForegroundApp()
        handler.post(pollRunnable)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        return START_STICKY
    }

    override fun onDestroy() {
        handler.removeCallbacks(pollRunnable)
        removeLockOverlay()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startSilentForeground() {
        val channelId = "rm0x_guard_channel"
        val nm = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            channelId,
            "RM0x Guard",
            NotificationManager.IMPORTANCE_MIN
        ).apply {
            setShowBadge(false)
        }
        nm.createNotificationChannel(channel)

        val notification = Notification.Builder(this, channelId)
            .setContentTitle("RM0x Guard Active")
            .setContentText("Play Store, Search & App Controls locked")
            .setSmallIcon(android.R.drawable.ic_lock_lock)
            .setOngoing(true)
            .build()

        startForeground(101, notification)
    }

    private fun seedInitialForegroundApp() {
        val usm = getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager
        val now = System.currentTimeMillis()
        val stats = usm.queryUsageStats(UsageStatsManager.INTERVAL_DAILY, now - 60_000L, now)
        val recent = stats?.maxByOrNull { it.lastTimeUsed }
        if (recent != null) {
            currentPkg = recent.packageName.orEmpty()
        }
    }

    private fun checkForegroundApp() {
        val usm = getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager
        val now = System.currentTimeMillis()
        val events = usm.queryEvents(now - 5_000L, now)
        val event = UsageEvents.Event()

        while (events.hasNextEvent()) {
            events.getNextEvent(event)
            if (event.eventType == UsageEvents.Event.ACTIVITY_RESUMED) {
                currentPkg = event.packageName.orEmpty()
                currentCls = event.className.orEmpty()
            }
        }

        if (!LockState.isLocked(this) || currentPkg.isEmpty()) {
            removeLockOverlay()
            return
        }

        val blockReason = getBlockReason(currentPkg, currentCls)
        if (blockReason != null) {
            showLockOverlay(blockReason)
            sendToHome()
        } else {
            removeLockOverlay()
        }
    }

    private fun getBlockReason(pkg: String, clsRaw: String): String? {
        // 1. Block Google Play Store UI while keeping Play Integrity active
        if (pkg == "com.android.vending") {
            return "Google Play Store is locked.\nConnect laptop ADB to unlock."
        }

        // 2. Allow Gemini inside Google App, block Search/Discover feed UI
        val currentHour = java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY)
        val isNightCurfew = currentHour >= 19 || currentHour < 5
        if (isNightCurfew && (pkg == "com.android.chrome" || pkg == "com.google.android.youtube")) {
            return "Blocked after 7:00 PM (Unlocks at 5:00 AM)"
        }
        if (pkg == YoutubeQuotaTracker.YT_PKG && YoutubeQuotaTracker.isLimitReached(this)) {
            return "YouTube 1-hour daily limit (60/60 min) reached.\nUnlocks tomorrow at 5:00 AM."
        }

        if (isNightCurfew && pkg == "com.google.android.googlequicksearchbox") {
            val cls = clsRaw.lowercase()
            val isGemini = cls.contains("assistant") ||
                cls.contains("robin") ||
                cls.contains("bard") ||
                cls.contains("opa") ||
                cls.contains("voice") ||
                cls.contains("gemini") || cls.contains("lens")
            if (cls.isNotEmpty() && !isGemini) {
                return "Google Search UI is locked.\nUse RM0x Browser or Gemini."
            }
        }

        // 3. Direct block on browsers and YouTube even if re-enabled
        val blockedMediaAndBrowsers = setOf(
            "com.heytap.browser",
            "com.coloros.browser",
            "com.google.android.apps.youtube.music",
            "org.mozilla.firefox",
            "com.brave.browser",
            "com.opera.browser",
            "com.opera.mini.native",
            "com.microsoft.emmx",
            "com.duckduckgo.mobile.android",
            "com.UCMobile.intl"
        )
        if (pkg in blockedMediaAndBrowsers) {
            return "App blocked by RM0x policy.\nUse RM0x Browser instead."
        }

        // 4. Always block APK sideloading installers
        if (pkg == "com.android.packageinstaller" || pkg == "com.google.android.packageinstaller") {
            return "Package installer locked.\nConnect laptop ADB to unlock."
        }

        // 5. Block ColorOS App & Permission managers unless 20s Settings helper window is active
        val blockedSystemPackages = setOf(
            "com.oplus.appmanager",
            "com.coloros.appmanager"
        )
        if (pkg in blockedSystemPackages && !LockState.isSettingsWindowActive(this)) {
            return "App & Permission manager locked.\nConnect laptop ADB to unlock."
        }

        // 6. Inside Settings: always block Device Admin; block SubSettings unless 20s helper window is active
        if (pkg == "com.android.settings" || pkg == "com.oplus.settings" || pkg == "com.coloros.settings") {
            val cls = clsRaw.lowercase()
            if (cls.contains("deviceadmin")) {
                return "Device Admin screen locked.\nConnect laptop ADB to unlock."
            }
            if (cls.contains("subsettings") && !LockState.isSettingsWindowActive(this)) {
                return "Protected Settings sub-page.\nUse RM0x Guard buttons 4/5 or ADB."
            }
        }

        return null
    }

    private fun showLockOverlay(reason: String) {
        if (!Settings.canDrawOverlays(this)) return

        if (overlayView != null) {
            overlayDetailView?.text = reason
            return
        }

        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.parseColor("#090D16"))
            setPadding(64, 64, 64, 64)
        }

        val header = TextView(this).apply {
            text = "RM0x // ACCESS LOCKED"
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            textSize = 20f
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#EF4444"))
        }

        val detail = TextView(this).apply {
            text = reason
            typeface = Typeface.MONOSPACE
            textSize = 14f
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#E2E8F0"))
            setPadding(0, 32, 0, 48)
        }
        overlayDetailView = detail

        val homeBtn = Button(this).apply {
            text = "RETURN TO HOME"
            setOnClickListener {
                sendToHome(force = true)
                removeLockOverlay()
            }
        }

        container.addView(header)
        container.addView(detail)
        container.addView(homeBtn)

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.CENTER
        }

        try {
            wm.addView(container, params)
            overlayView = container
        } catch (_: Exception) {
            overlayView = null
            overlayDetailView = null
        }
    }

    private fun removeLockOverlay() {
        val view = overlayView ?: return
        try {
            val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
            wm.removeView(view)
        } catch (_: Exception) {
        } finally {
            overlayView = null
            overlayDetailView = null
        }
    }

    private fun sendToHome(force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && now - lastHomeAttemptMs < 700L) return
        lastHomeAttemptMs = now
        val homeIntent = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_HOME)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        }
        try {
            startActivity(homeIntent)
        } catch (_: Exception) {
        }
    }
}

class MainActivity : Activity() {
    private lateinit var statusView: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.parseColor("#090D16")

        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#090D16"))
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setBackgroundColor(Color.parseColor("#090D16"))
            setPadding(48, 64, 48, 64)
        }

        val title = TextView(this).apply {
            text = "RM0x // GUARD"
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            textSize = 20f
            setTextColor(Color.parseColor("#10B981"))
        }

        statusView = TextView(this).apply {
            typeface = Typeface.MONOSPACE
            textSize = 12.5f
            setTextColor(Color.parseColor("#E2E8F0"))
            setPadding(0, 32, 0, 36)
        }

        val adminBtn = Button(this).apply {
            text = "1. Enable Device Admin (Anti-Uninstall)"
            setOnClickListener {
                val comp = ComponentName(this@MainActivity, AdminReceiver::class.java)
                val intent = Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN).apply {
                    putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, comp)
                    putExtra(DevicePolicyManager.EXTRA_ADD_EXPLANATION, "Prevents uninstall without ADB.")
                }
                startActivity(intent)
            }
        }

        val usageBtn = Button(this).apply {
            text = "2. Grant Usage Access (No Accessibility Needed)"
            setOnClickListener {
                startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
            }
        }

        val overlayBtn = Button(this).apply {
            text = "3. Allow Display Over Other Apps"
            setOnClickListener {
                startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:$packageName")
                    )
                )
            }
        }

        val aboutBtn = Button(this).apply {
            text = "4. Open About Device (20s Window)"
            setOnClickListener {
                LockState.allowSettingsWindowForSeconds(this@MainActivity, 20)
                Toast.makeText(this@MainActivity, "Settings window open for 20s", Toast.LENGTH_SHORT).show()
                startActivity(Intent(Settings.ACTION_DEVICE_INFO_SETTINGS))
            }
        }

        val devBtn = Button(this).apply {
            text = "5. Open Developer Options (20s Window)"
            setOnClickListener {
                LockState.allowSettingsWindowForSeconds(this@MainActivity, 20)
                try {
                    startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS))
                } catch (_: Exception) {
                    startActivity(Intent(Settings.ACTION_SETTINGS))
                }
            }
        }

        root.addView(title)
        root.addView(statusView)
        root.addView(adminBtn)
        root.addView(usageBtn)
        root.addView(overlayBtn)
        root.addView(aboutBtn)
        root.addView(devBtn)
        scroll.addView(root)
        setContentView(scroll)
    }

    override fun onResume() {
        super.onResume()
        val dpm = getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
        val adminActive = dpm.isAdminActive(ComponentName(this, AdminReceiver::class.java))

        val appOps = getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
        @Suppress("DEPRECATION")
        val usageMode = appOps.checkOpNoThrow(
            AppOpsManager.OPSTR_GET_USAGE_STATS,
            Process.myUid(),
            packageName
        )
        val usageGranted = usageMode == AppOpsManager.MODE_ALLOWED
        val overlayGranted = Settings.canDrawOverlays(this)

        if (usageGranted) {
            startForegroundService(Intent(this, AppGuardService::class.java))
        }

        val locked = LockState.isLocked(this)
        val stateLine = if (locked) "STATE: LOCKED (ADB required)" else "STATE: UNLOCKED (${LockState.remainingSeconds(this)}s left)"

        statusView.text = """
            $stateLine
            DEVICE ADMIN: ${if (adminActive) "ACTIVE" else "INACTIVE"}
            USAGE ACCESS: ${if (usageGranted) "GRANTED" else "MISSING"}
            OVERLAY PERM: ${if (overlayGranted) "GRANTED" else "MISSING"}
            ACCESSIBILITY: NONE (Banking-Safe)
        """.trimIndent()
    }
}
object YoutubeQuotaTracker {
    const val YT_PKG = "com.google.android.youtube"
    const val DAILY_LIMIT_MS = 60L * 60L * 1000L

    private fun todayKey(): String {
        return java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US)
            .format(java.util.Date())
    }

    fun recordTick(context: android.content.Context, deltaMs: Long) {
        val key = "used_${todayKey()}"
        val prefs = context.getSharedPreferences("rm0x_yt_quota", android.content.Context.MODE_PRIVATE)
        val updated = prefs.getLong(key, 0L) + deltaMs
        prefs.edit().putLong(key, updated).apply()
    }

    fun getUsedTodayMs(context: android.content.Context): Long {
        val key = "used_${todayKey()}"
        val prefs = context.getSharedPreferences("rm0x_yt_quota", android.content.Context.MODE_PRIVATE)
        val localMs = prefs.getLong(key, 0L)
        val systemMs = querySystemYoutubeTodayMs(context)
        val best = maxOf(localMs, systemMs)
        if (best > localMs) {
            prefs.edit().putLong(key, best).apply()
        }
        return best
    }

    fun isLimitReached(context: android.content.Context): Boolean {
        return getUsedTodayMs(context) >= DAILY_LIMIT_MS
    }

    private fun querySystemYoutubeTodayMs(context: android.content.Context): Long {
        return try {
            val usm = context.getSystemService(android.content.Context.USAGE_STATS_SERVICE)
                as? android.app.usage.UsageStatsManager ?: return 0L
            val cal = java.util.Calendar.getInstance().apply {
                set(java.util.Calendar.HOUR_OF_DAY, 0)
                set(java.util.Calendar.MINUTE, 0)
                set(java.util.Calendar.SECOND, 0)
                set(java.util.Calendar.MILLISECOND, 0)
            }
            val startMs = cal.timeInMillis
            val endMs = System.currentTimeMillis()
            val events = usm.queryEvents(startMs, endMs) ?: return 0L
            val event = android.app.usage.UsageEvents.Event()
            var total = 0L
            var lastResume = 0L
            while (events.hasNextEvent()) {
                events.getNextEvent(event)
                if (event.packageName == YT_PKG) {
                    when (event.eventType) {
                        android.app.usage.UsageEvents.Event.ACTIVITY_RESUMED -> {
                            if (lastResume == 0L) lastResume = event.timeStamp
                        }
                        android.app.usage.UsageEvents.Event.ACTIVITY_PAUSED,
                        android.app.usage.UsageEvents.Event.ACTIVITY_STOPPED -> {
                            if (lastResume > 0L) {
                                total += (event.timeStamp - lastResume).coerceAtLeast(0L)
                                lastResume = 0L
                            }
                        }
                    }
                }
            }
            if (lastResume > 0L) {
                total += (endMs - lastResume).coerceAtLeast(0L)
            }
            total
        } catch (_: Exception) {
            0L
        }
    }
}