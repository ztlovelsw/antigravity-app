package com.antigravity.remote.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.antigravity.remote.MainActivity
import com.antigravity.remote.R
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class IslandRenderMode {
    SYSTEM_NATIVE,
    SOFTWARE_FALLBACK,
}

data class SystemIslandDiagnostics(
    val romLabel: String = "",
    val isColorOs: Boolean = false,
    val supportsNativeLiveUpdates: Boolean = false,
    val notificationsEnabled: Boolean = false,
    val islandChannelEnabled: Boolean = true,
    val canPostPromoted: Boolean = false,
    val lastHasPromotableCharacteristics: Boolean? = null,
    val isIgnoringBatteryOpt: Boolean = false,
) {
    /**
     * System Dynamic Island (Android 16+ Live Updates / ColorOS 16 流体云 / HyperOS 3 / OriginOS 6 / One UI 8)
     * is considered supported and ready only when the OS supports native Live Updates AND the user has
     * notifications + promoted ongoing permission + island channel enabled.
     */
    val isSystemIslandReady: Boolean
        get() = supportsNativeLiveUpdates &&
            notificationsEnabled &&
            canPostPromoted &&
            islandChannelEnabled &&
            lastHasPromotableCharacteristics != false

    val activeRenderMode: IslandRenderMode
        get() = if (isSystemIslandReady) IslandRenderMode.SYSTEM_NATIVE else IslandRenderMode.SOFTWARE_FALLBACK
}

/**
 * System-level Live Updates / ColorOS Fluid Cloud (流体云) & Background Keep-Alive Foreground Service.
 *
 * - On Android 16+ (API 36+, including ColorOS 16 流体云) when system island is supported & permitted:
 *   Uses official Live Updates APIs (`Notification.ProgressStyle`, `setRequestPromotedOngoing(true)`,
 *   `setShortCriticalText(...)`, silent `IMPORTANCE_DEFAULT` channel, monochrome status icon) so the system
 *   renders active runs and transient events directly in the native Dynamic Island / Fluid Cloud capsule.
 * - On devices that do NOT support system Dynamic Island (or when permission is not granted):
 *   The app falls back to the in-app software Dynamic Island overlay, while this service only maintains a
 *   quiet low-priority keep-alive notification when needed for background connection / active stream survival.
 */
class ActiveSessionIslandService : Service() {

    private data class PersistentState(
        val useSystemIsland: Boolean = false,
        val hasActiveSession: Boolean = false,
        val sessionTitle: String = "",
        val sessionStatus: String = "",
        val sessionChip: String = "",
        val sessionCount: Int = 0,
        val sessionStartedAtMs: Long = 0L,
        val sessionProgress: Int = 30,
        val keepAliveEnabled: Boolean = false,
        val keepAliveHost: String = "",
        val keepAliveStatus: String = "",
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    private var persistent = PersistentState()
    private var lastPostedPersistent: PersistentState? = null
    private var clearTransientRunnable: Runnable? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        ensureChannels(this)
    }

    override fun onDestroy() {
        clearTransientRunnable?.let { mainHandler.removeCallbacks(it) }
        clearTransientRunnable = null
        hasActiveTransient = false
        isRunning = false
        lastPostedPersistent = null
        super.onDestroy()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ensureChannels(this)

        when (intent?.action) {
            ACTION_STOP -> {
                clearTransientRunnable?.let { mainHandler.removeCallbacks(it) }
                clearTransientRunnable = null
                hasActiveTransient = false
                persistent = PersistentState()
                lastPostedPersistent = null
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }

            ACTION_SYNC_STATE -> {
                val next = PersistentState(
                    useSystemIsland = intent.getBooleanExtra(EXTRA_USE_SYSTEM_ISLAND, false),
                    hasActiveSession = intent.getBooleanExtra(EXTRA_HAS_SESSION, false),
                    sessionTitle = intent.getStringExtra(EXTRA_TITLE).orEmpty(),
                    sessionStatus = intent.getStringExtra(EXTRA_STATUS).orEmpty(),
                    sessionChip = intent.getStringExtra(EXTRA_CHIP).orEmpty(),
                    sessionCount = intent.getIntExtra(EXTRA_COUNT, 0),
                    sessionStartedAtMs = intent.getLongExtra(EXTRA_STARTED_AT, System.currentTimeMillis()),
                    sessionProgress = intent.getIntExtra(EXTRA_PROGRESS, 35).coerceIn(5, 100),
                    keepAliveEnabled = intent.getBooleanExtra(EXTRA_KEEP_ALIVE, false),
                    keepAliveHost = intent.getStringExtra(EXTRA_KEEP_ALIVE_HOST).orEmpty(),
                    keepAliveStatus = intent.getStringExtra(EXTRA_KEEP_ALIVE_STATUS).orEmpty(),
                )
                persistent = next
                // Only update immediately if no transient event is actively displayed
                if (clearTransientRunnable == null) {
                    applyPersistentOrStop()
                }
            }

            ACTION_TRANSIENT_EVENT -> {
                val title = intent.getStringExtra(EXTRA_TITLE).orEmpty().ifBlank { "Antigravity" }
                val subtitle = intent.getStringExtra(EXTRA_STATUS).orEmpty()
                val chip = intent.getStringExtra(EXTRA_CHIP).orEmpty().ifBlank { "已更新" }
                val accentColor = intent.getIntExtra(EXTRA_ACCENT_COLOR, COLOR_BLUE)
                val durationMs = intent.getLongExtra(EXTRA_DURATION_MS, 3600L).coerceIn(1800L, 8000L)

                clearTransientRunnable?.let { mainHandler.removeCallbacks(it) }
                hasActiveTransient = true
                lastPostedPersistent = null
                val notification = buildPromotedNotification(
                    context = this,
                    channelId = CHANNEL_ISLAND_ID,
                    title = title,
                    status = subtitle,
                    chipText = chip,
                    promote = true,
                    showChronometer = false,
                    startedAtMs = System.currentTimeMillis(),
                    progress = 100,
                    accentColor = accentColor,
                    isMultiSegment = false,
                )
                postForeground(notification, isPromotedIsland = true)

                val runnable = Runnable {
                    clearTransientRunnable = null
                    hasActiveTransient = false
                    applyPersistentOrStop()
                }
                clearTransientRunnable = runnable
                mainHandler.postDelayed(runnable, durationMs)
            }
        }

        return if (persistent.keepAliveEnabled || persistent.hasActiveSession) {
            START_STICKY
        } else {
            START_NOT_STICKY
        }
    }

    private fun applyPersistentOrStop() {
        val st = persistent
        when {
            st.useSystemIsland && st.hasActiveSession && st.sessionCount > 0 && st.sessionTitle.isNotBlank() -> {
                // Skip redundant notification updates that could flicker the system capsule
                val comparable = st.copy(keepAliveStatus = "")
                if (lastPostedPersistent == comparable) return
                lastPostedPersistent = comparable

                val displayTitle = if (st.sessionCount > 1) {
                    "${st.sessionTitle} (+${st.sessionCount - 1})"
                } else {
                    st.sessionTitle
                }
                val notification = buildPromotedNotification(
                    context = this,
                    channelId = CHANNEL_ISLAND_ID,
                    title = displayTitle,
                    status = st.sessionStatus.ifBlank { "正在运行" },
                    chipText = st.sessionChip.ifBlank { "运行中" },
                    promote = true,
                    showChronometer = true,
                    startedAtMs = st.sessionStartedAtMs,
                    progress = st.sessionProgress,
                    accentColor = COLOR_BLUE,
                    isMultiSegment = true,
                )
                postForeground(notification, isPromotedIsland = true)
            }

            st.keepAliveEnabled || (!st.useSystemIsland && st.hasActiveSession && st.sessionCount > 0) -> {
                if (lastPostedPersistent == st) return
                lastPostedPersistent = st

                val title = when {
                    st.hasActiveSession && st.sessionTitle.isNotBlank() -> st.sessionTitle
                    st.keepAliveHost.isNotBlank() -> "Antigravity · ${st.keepAliveHost}"
                    else -> "Antigravity 后台实时连接"
                }
                val status = when {
                    st.hasActiveSession && st.sessionStatus.isNotBlank() -> st.sessionStatus
                    st.keepAliveStatus.isNotBlank() -> st.keepAliveStatus
                    else -> "已保持后台连接，实时同步电脑端会话"
                }
                val notification = buildKeepAliveNotification(
                    title = title,
                    status = status,
                )
                postForeground(notification, isPromotedIsland = false)
            }

            else -> {
                lastPostedPersistent = null
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
    }

    private fun postForeground(notification: Notification, isPromotedIsland: Boolean) {
        if (isPromotedIsland && Build.VERSION.SDK_INT >= 36) {
            val promotable = runCatching { notification.hasPromotableCharacteristics() }.getOrNull()
            updateLastPromotable(this, promotable)
        }
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        }
    }

    private fun buildKeepAliveNotification(
        title: String,
        status: String,
    ): Notification {
        return NotificationCompat.Builder(this, CHANNEL_KEEPALIVE_ID)
            .setSmallIcon(R.drawable.ic_stat_antigravity)
            .setContentTitle(title)
            .setContentText(status)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(contentPendingIntent(this))
            .build()
    }

    companion object {
        private const val LEGACY_CHANNEL_ID = "antigravity_live_island"
        private const val CHANNEL_ISLAND_ID = "antigravity_fluid_cloud_v2"
        private const val CHANNEL_KEEPALIVE_ID = "antigravity_bg_keepalive"
        private const val NOTIFICATION_ID = 18765

        private const val ACTION_SYNC_STATE = "com.antigravity.remote.action.ISLAND_SYNC_STATE"
        private const val ACTION_TRANSIENT_EVENT = "com.antigravity.remote.action.ISLAND_TRANSIENT_EVENT"
        private const val ACTION_STOP = "com.antigravity.remote.action.ISLAND_STOP"

        private const val EXTRA_USE_SYSTEM_ISLAND = "use_system_island"
        private const val EXTRA_HAS_SESSION = "has_session"
        private const val EXTRA_TITLE = "title"
        private const val EXTRA_STATUS = "status"
        private const val EXTRA_CHIP = "chip"
        private const val EXTRA_COUNT = "count"
        private const val EXTRA_STARTED_AT = "started_at"
        private const val EXTRA_PROGRESS = "progress"
        private const val EXTRA_KEEP_ALIVE = "keep_alive"
        private const val EXTRA_KEEP_ALIVE_HOST = "keep_alive_host"
        private const val EXTRA_KEEP_ALIVE_STATUS = "keep_alive_status"
        private const val EXTRA_ACCENT_COLOR = "accent_color"
        private const val EXTRA_DURATION_MS = "duration_ms"

        const val COLOR_BLUE = 0xFF1A73E8.toInt()
        const val COLOR_INDIGO = 0xFF5E60CE.toInt()
        const val COLOR_TEAL = 0xFF00ACC1.toInt()
        const val COLOR_GREEN = 0xFF1EA362.toInt()
        const val COLOR_AMBER = 0xFFEF6C00.toInt()
        const val COLOR_RED = 0xFFD93025.toInt()

        @Volatile
        private var isRunning: Boolean = false

        @Volatile
        private var hasActiveTransient: Boolean = false

        private val _diagnostics = MutableStateFlow(SystemIslandDiagnostics())
        val diagnostics: StateFlow<SystemIslandDiagnostics> = _diagnostics.asStateFlow()

        private fun contentPendingIntent(context: Context): PendingIntent {
            val openIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            return PendingIntent.getActivity(
                context,
                0,
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }

        fun ensureChannels(context: Context) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return

                // Clean up legacy IMPORTANCE_LOW channel that prevented ColorOS Fluid Cloud promotion
                runCatching { nm.deleteNotificationChannel(LEGACY_CHANNEL_ID) }

                if (nm.getNotificationChannel(CHANNEL_ISLAND_ID) == null) {
                    // Silent IMPORTANCE_DEFAULT channel: satisfies Android 16 Live Updates & ColorOS 16 流体云
                    val islandCh = NotificationChannel(
                        CHANNEL_ISLAND_ID,
                        "灵动岛与实时活动",
                        NotificationManager.IMPORTANCE_DEFAULT,
                    ).apply {
                        description = "在系统灵动岛、ColorOS 流体云与状态栏实时胶囊中显示 Antigravity 任务及状态更新"
                        setShowBadge(false)
                        enableVibration(false)
                        enableLights(false)
                        setSound(null, null)
                        lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                    }
                    nm.createNotificationChannel(islandCh)
                }

                if (nm.getNotificationChannel(CHANNEL_KEEPALIVE_ID) == null) {
                    val keepAliveCh = NotificationChannel(
                        CHANNEL_KEEPALIVE_ID,
                        "后台实时保活连接",
                        NotificationManager.IMPORTANCE_LOW,
                    ).apply {
                        description = "在应用退到后台时维持与电脑端 Bridge 的 WebSocket 实时连接"
                        setShowBadge(false)
                        enableVibration(false)
                        setSound(null, null)
                    }
                    nm.createNotificationChannel(keepAliveCh)
                }
            }
        }

        private fun buildPromotedNotification(
            context: Context,
            channelId: String,
            title: String,
            status: String,
            chipText: String,
            promote: Boolean,
            showChronometer: Boolean,
            startedAtMs: Long,
            progress: Int,
            accentColor: Int,
            isMultiSegment: Boolean,
        ): Notification {
            val pending = contentPendingIntent(context)
            val safeChip = chipText.trim().take(7).ifBlank { "运行中" }

            // Android 16+ (API 36+) native Live Updates -> ColorOS 16 流体云 / HyperOS 3 / OriginOS 6 / One UI 8
            if (Build.VERSION.SDK_INT >= 36) {
                val style = Notification.ProgressStyle()
                    .setStyledByProgress(true)
                    .setProgress(progress.coerceIn(0, 100))

                if (isMultiSegment) {
                    style
                        .addProgressSegment(Notification.ProgressStyle.Segment(25).setColor(COLOR_BLUE))
                        .addProgressSegment(Notification.ProgressStyle.Segment(25).setColor(COLOR_INDIGO))
                        .addProgressSegment(Notification.ProgressStyle.Segment(25).setColor(COLOR_TEAL))
                        .addProgressSegment(Notification.ProgressStyle.Segment(25).setColor(COLOR_GREEN))
                } else {
                    style.addProgressSegment(Notification.ProgressStyle.Segment(100).setColor(accentColor))
                }

                val extras = Bundle().apply {
                    putBoolean(Notification.EXTRA_REQUEST_PROMOTED_ONGOING, promote)
                }

                val builder = Notification.Builder(context, channelId)
                    .setSmallIcon(R.drawable.ic_stat_antigravity)
                    .setContentTitle(title)
                    .setContentText(status)
                    .setSubText("Antigravity")
                    .setColor(accentColor)
                    .setOngoing(true)
                    .setOnlyAlertOnce(true)
                    .setVisibility(Notification.VISIBILITY_PUBLIC)
                    .setCategory(Notification.CATEGORY_PROGRESS)
                    .setStyle(style)
                    .setRequestPromotedOngoing(promote)
                    .setShortCriticalText(safeChip)
                    .addExtras(extras)
                    .setContentIntent(pending)

                if (showChronometer) {
                    builder.setUsesChronometer(true).setWhen(startedAtMs).setShowWhen(true)
                } else {
                    builder.setWhen(System.currentTimeMillis()).setShowWhen(true)
                }

                return builder.build()
            }

            val compat = NotificationCompat.Builder(context, channelId)
                .setSmallIcon(R.drawable.ic_stat_antigravity)
                .setContentTitle(title)
                .setContentText(status)
                .setSubText("Antigravity")
                .setColor(accentColor)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setSilent(true)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setCategory(NotificationCompat.CATEGORY_PROGRESS)
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                .setContentIntent(pending)

            if (showChronometer) {
                compat.setUsesChronometer(true)
                    .setWhen(startedAtMs)
                    .setProgress(100, progress.coerceIn(0, 100), false)
            }

            return compat.build()
        }

        private fun getSystemProp(key: String): String {
            return runCatching {
                val cls = Class.forName("android.os.SystemProperties")
                val method = cls.getMethod("get", String::class.java, String::class.java)
                (method.invoke(null, key, "") as? String).orEmpty().trim()
            }.getOrDefault("")
        }

        fun inspectDiagnostics(context: Context): SystemIslandDiagnostics {
            ensureChannels(context)

            val oplusRom = getSystemProp("ro.build.version.oplusrom")
            val oppoRom = getSystemProp("ro.build.version.opporom")
            val mfr = Build.MANUFACTURER.orEmpty().lowercase()
            val brand = Build.BRAND.orEmpty().lowercase()
            val isColorOs = oplusRom.isNotBlank() || oppoRom.isNotBlank() ||
                mfr.contains("oppo") || mfr.contains("oneplus") || mfr.contains("realme") ||
                brand.contains("oppo") || brand.contains("oneplus") || brand.contains("realme")

            val romVersion = oplusRom.ifBlank { oppoRom }
            val romLabel = when {
                isColorOs && romVersion.isNotBlank() -> "ColorOS $romVersion · Android ${Build.VERSION.RELEASE}"
                isColorOs -> "ColorOS · Android ${Build.VERSION.RELEASE}"
                else -> "${Build.MANUFACTURER} · Android ${Build.VERSION.RELEASE}"
            }

            val supportsNative = Build.VERSION.SDK_INT >= 36
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            val notificationsEnabled = nm?.areNotificationsEnabled() ?: false
            val islandChannelEnabled = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && nm != null) {
                val ch = nm.getNotificationChannel(CHANNEL_ISLAND_ID)
                ch == null || (ch.importance != NotificationManager.IMPORTANCE_NONE &&
                    ch.importance != NotificationManager.IMPORTANCE_MIN)
            } else {
                true
            }
            val canPromote = if (Build.VERSION.SDK_INT >= 36 && nm != null) {
                runCatching { nm.canPostPromotedNotifications() }.getOrDefault(false)
            } else {
                false
            }
            val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
            val ignoringBattery = pm?.isIgnoringBatteryOptimizations(context.packageName) ?: false

            val diag = SystemIslandDiagnostics(
                romLabel = romLabel,
                isColorOs = isColorOs,
                supportsNativeLiveUpdates = supportsNative,
                notificationsEnabled = notificationsEnabled,
                islandChannelEnabled = islandChannelEnabled,
                canPostPromoted = canPromote,
                lastHasPromotableCharacteristics = _diagnostics.value.lastHasPromotableCharacteristics,
                isIgnoringBatteryOpt = ignoringBattery,
            )
            _diagnostics.value = diag
            return diag
        }

        private fun updateLastPromotable(context: Context, promotable: Boolean?) {
            val base = inspectDiagnostics(context)
            _diagnostics.value = base.copy(lastHasPromotableCharacteristics = promotable)
        }

        fun openSystemIslandSettings(context: Context) {
            ensureChannels(context)
            val intents = buildList {
                if (Build.VERSION.SDK_INT >= 36) {
                    add(
                        Intent(Settings.ACTION_APP_NOTIFICATION_PROMOTION_SETTINGS).apply {
                            putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        },
                    )
                }
                add(
                    Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                        putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    },
                )
                add(
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                        data = Uri.fromParts("package", context.packageName, null)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    },
                )
            }
            for (intent in intents) {
                val launched = runCatching {
                    context.startActivity(intent)
                    true
                }.getOrDefault(false)
                if (launched) return
            }
        }

        fun openBatteryOptimizationSettings(context: Context) {
            val direct = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                data = Uri.parse("package:${context.packageName}")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val fallback = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            runCatching { context.startActivity(direct) }.onFailure {
                runCatching { context.startActivity(fallback) }
            }
        }

        fun syncState(
            context: Context,
            useSystemIsland: Boolean,
            hasSession: Boolean,
            title: String?,
            status: String?,
            chipText: String?,
            count: Int,
            startedAtMs: Long,
            progress: Int,
            keepAliveEnabled: Boolean,
            keepAliveHost: String,
            keepAliveStatus: String,
        ) {
            val activeSession = hasSession && count > 0 && !title.isNullOrBlank()
            val needsService = (useSystemIsland && activeSession) ||
                keepAliveEnabled ||
                (!useSystemIsland && activeSession)

            if (!needsService) {
                if (!isRunning) return
                if (hasActiveTransient) {
                    // Preserve active transient capsule until its timer completes; just clear persistent state
                    val clearIntent = Intent(context, ActiveSessionIslandService::class.java).apply {
                        action = ACTION_SYNC_STATE
                        putExtra(EXTRA_USE_SYSTEM_ISLAND, useSystemIsland)
                        putExtra(EXTRA_HAS_SESSION, false)
                        putExtra(EXTRA_KEEP_ALIVE, false)
                    }
                    runCatching { context.startService(clearIntent) }
                    return
                }
                stop(context)
                return
            }

            val intent = Intent(context, ActiveSessionIslandService::class.java).apply {
                action = ACTION_SYNC_STATE
                putExtra(EXTRA_USE_SYSTEM_ISLAND, useSystemIsland)
                putExtra(EXTRA_HAS_SESSION, activeSession)
                putExtra(EXTRA_TITLE, title.orEmpty())
                putExtra(EXTRA_STATUS, status.orEmpty())
                putExtra(EXTRA_CHIP, chipText.orEmpty())
                putExtra(EXTRA_COUNT, count)
                putExtra(EXTRA_STARTED_AT, startedAtMs)
                putExtra(EXTRA_PROGRESS, progress)
                putExtra(EXTRA_KEEP_ALIVE, keepAliveEnabled)
                putExtra(EXTRA_KEEP_ALIVE_HOST, keepAliveHost)
                putExtra(EXTRA_KEEP_ALIVE_STATUS, keepAliveStatus)
            }
            runCatching {
                ContextCompat.startForegroundService(context, intent)
            }
        }

        fun showTransientEvent(
            context: Context,
            title: String,
            subtitle: String,
            chipText: String,
            accentColor: Int = COLOR_BLUE,
            durationMs: Long = 3600L,
        ) {
            val intent = Intent(context, ActiveSessionIslandService::class.java).apply {
                action = ACTION_TRANSIENT_EVENT
                putExtra(EXTRA_TITLE, title)
                putExtra(EXTRA_STATUS, subtitle)
                putExtra(EXTRA_CHIP, chipText)
                putExtra(EXTRA_ACCENT_COLOR, accentColor)
                putExtra(EXTRA_DURATION_MS, durationMs)
            }
            runCatching {
                ContextCompat.startForegroundService(context, intent)
            }.onFailure {
                // Fallback if background FGS launch is restricted: post directly via NotificationManager
                runCatching {
                    ensureChannels(context)
                    val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return@runCatching
                    val notif = buildPromotedNotification(
                        context = context,
                        channelId = CHANNEL_ISLAND_ID,
                        title = title.ifBlank { "Antigravity" },
                        status = subtitle,
                        chipText = chipText.ifBlank { "已更新" },
                        promote = true,
                        showChronometer = false,
                        startedAtMs = System.currentTimeMillis(),
                        progress = 100,
                        accentColor = accentColor,
                        isMultiSegment = false,
                    )
                    nm.notify(NOTIFICATION_ID, notif)
                }
            }
        }

        fun stop(context: Context) {
            runCatching {
                context.stopService(Intent(context, ActiveSessionIslandService::class.java))
            }
        }
    }
}
