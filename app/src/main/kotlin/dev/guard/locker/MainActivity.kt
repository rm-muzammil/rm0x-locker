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
import android.widget.TextView
import android.widget.Toast

object LockState {
    private const val PREFS = "rm0x_guard_prefs"
    private const val KEY_UNLOCK_UNTIL = "unlock_until_ms"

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
            .apply()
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
        if (pkg == "com.android.vending") {
            return "Google Play Store is locked.\nConnect laptop ADB to unlock."
        }

        if (pkg == "com.google.android.googlequicksearchbox") {
            val cls = clsRaw.lowercase()
            val isGemini = cls.contains("assistant") ||
                cls.contains("robin") ||
                cls.contains("bard") ||
                cls.contains("opa") ||
                cls.contains("voice") ||
                cls.contains("gemini")
            if (cls.isNotEmpty() && !isGemini) {
                return "Google Search UI is locked.\nUse RM0x Browser or Gemini."
            }
        }

        val blockedSystemPackages = setOf(
            "com.oplus.appmanager",
            "com.coloros.appmanager",
            "com.oplus.securitypermission",
            "com.coloros.securitypermission",
            "com.oplus.safecenter",
            "com.coloros.safecenter",
            "com.android.packageinstaller",
            "com.google.android.packageinstaller"
        )
        if (pkg in blockedSystemPackages) {
            return "App & Permission manager locked.\nConnect laptop ADB to unlock."
        }

        if (pkg == "com.android.settings" || pkg == "com.oplus.settings" || pkg == "com.coloros.settings") {
            val cls = clsRaw.lowercase()
            val isAllowedSettingsScreen =
                cls.endsWith(".settings") ||
                cls.contains("settingshomepage") ||
                cls.contains("developmentsettings") ||
                cls.contains("wifi") ||
                cls.contains("bluetooth") ||
                cls.contains("sound") ||
                cls.contains("display") ||
                cls.contains("battery") ||
                cls.contains("power") ||
                cls.contains("search")

            if (!isAllowedSettingsScreen) {
                return "Protected Settings page.\nConnect laptop ADB to unlock."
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

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.parseColor("#090D16"))
            setPadding(48, 48, 48, 48)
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

        root.addView(title)
        root.addView(statusView)
        root.addView(adminBtn)
        root.addView(usageBtn)
        root.addView(overlayBtn)
        setContentView(root)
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