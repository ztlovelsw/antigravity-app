package com.antigravity.remote.service

import android.annotation.SuppressLint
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
import java.util.concurrent.atomic.AtomicLong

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
 * Uses separate notification IDs for promoted Live Updates ([NOTIFICATION_ID_ISLAND]) and silent
 * background keep-alive ([NOTIFICATION_ID_KEEPALIVE]), and maintains authoritative desired state
 * in-process so background completions always dismiss the island & status bar notification cleanly.
 */
class ActiveSessionIslandService : Service() {

    private var activeNotificationId: Int = 0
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
        activeNotificationId = 0
        lastPostedPersistent = null
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        if (!desiredPersistent.needsService()) {
            cancelAllNotifications(this)
        }
        super.onDestroy()
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        // Android 15+ enforces time limits on FOREGROUND_SERVICE_TYPE_DATA_SYNC; stop cleanly to avoid system crash.
        clearTransientRunnable?.let { mainHandler.removeCallbacks(it) }
        clearTransientRunnable = null
        hasActiveTransient = false
        stopAndClearNotifications()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ensureChannels(this)

        if (intent == null) {
            // Process was restarted by the system without an in-memory ViewModel session; clean up gracefully.
            if (!desiredPersistent.needsService()) {
                stopAndClearNotifications()
                return START_NOT_STICKY
            }
            applyPersistentOrStop(startedByForegroundCall = false)
            return START_NOT_STICKY
        }

        when (intent.action) {
            ACTION_STOP -> {
                clearTransientRunnable?.let { mainHandler.removeCallbacks(it) }
                clearTransientRunnable = null
                hasActiveTransient = false
                desiredPersistent = PersistentState()
                stopAndClearNotifications()
                return START_NOT_STICKY
            }

            ACTION_SYNC_STATE -> {
                // desiredPersistent was already updated synchronously in syncState(); only update immediately
                // when no transient notice is actively displayed or pending.
                if (!hasActiveTransient && clearTransientRunnable == null) {
                    applyPersistentOrStop(startedByForegroundCall = true)
                } else if (activeNotificationId == 0 && desiredPersistent.needsService()) {
                    applyPersistentOrStop(startedByForegroundCall = true)
                }
            }

            ACTION_TRANSIENT_EVENT -> {
                val title = intent.getStringExtra(EXTRA_TITLE).orEmpty().ifBlank { "Antigravity" }
                val subtitle = intent.getStringExtra(EXTRA_STATUS).orEmpty()
                val chip = intent.getStringExtra(EXTRA_CHIP).orEmpty().ifBlank { "已更新" }
                val accentColor = intent.getIntExtra(EXTRA_ACCENT_COLOR, COLOR_BLUE)
                val durationMs = intent.getLongExtra(EXTRA_DURATION_MS, 3600L).coerceIn(1800L, 8000L)
                val seq = intent.getLongExtra(EXTRA_TRANSIENT_SEQ, transientSeq.get())

                if (transientSeq.get() != seq) {
                    applyPersistentOrStop(startedByForegroundCall = true)
                    return START_NOT_STICKY
                }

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
                    onlyAlertOnce = false,
                    showChronometer = false,
                    startedAtMs = System.currentTimeMillis(),
                    progress = 100,
                    accentColor = accentColor,
                    isMultiSegment = false,
                )
                postForeground(NOTIFICATION_ID_TRANSIENT, notification, isPromotedIsland = true)
                // Dismiss any active "running" capsule so the OS animates the fresh completion island popup
                cancelNotification(this, NOTIFICATION_ID_ISLAND)

                val runnable = Runnable {
                    clearTransientRunnable = null
                    if (transientSeq.get() == seq) {
                        hasActiveTransient = false
                        applyPersistentOrStop(startedByForegroundCall = false)
                    }
                }
                clearTransientRunnable = runnable
                mainHandler.postDelayed(runnable, durationMs)
            }
        }

        // Use START_NOT_STICKY because WebSocket ownership lives in the in-process ViewModel;
        // if the OS kills the process, avoid restarting an empty zombie foreground service.
        return START_NOT_STICKY
    }

    private fun applyPersistentOrStop(startedByForegroundCall: Boolean) {
        val st = desiredPersistent
        when {
            st.isPromotedIslandActive() -> {
                // Skip redundant notification updates that could flicker the system capsule
                val comparable = st.copy(keepAliveStatus = "")
                if (lastPostedPersistent == comparable && activeNotificationId == NOTIFICATION_ID_ISLAND) return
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
                    showChronometer = st.sessionStartedAtMs > 0L,
                    startedAtMs = st.sessionStartedAtMs,
                    progress = st.sessionProgress,
                    accentColor = COLOR_BLUE,
                    isMultiSegment = true,
                )
                postForeground(NOTIFICATION_ID_ISLAND, notification, isPromotedIsland = true)
                cancelNotification(this, NOTIFICATION_ID_TRANSIENT)
            }

            st.keepAliveEnabled || (!st.useSystemIsland && st.hasActiveSession && st.sessionCount > 0) -> {
                if (lastPostedPersistent == st && activeNotificationId == NOTIFICATION_ID_KEEPALIVE) return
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
                postForeground(NOTIFICATION_ID_KEEPALIVE, notification, isPromotedIsland = false)
                // Ensure any previous promoted island or transient notification ID is explicitly dismissed
                cancelNotification(this, NOTIFICATION_ID_ISLAND)
                cancelNotification(this, NOTIFICATION_ID_TRANSIENT)
            }

            else -> {
                if (startedByForegroundCall && activeNotificationId == 0) {
                    // Fulfill Android's startForegroundService() contract before immediately tearing down
                    postForeground(
                        NOTIFICATION_ID_KEEPALIVE,
                        buildKeepAliveNotification("Antigravity", "任务已结束"),
                        isPromotedIsland = false,
                    )
                }
                stopAndClearNotifications()
            }
        }
    }

    private fun stopAndClearNotifications() {
        lastPostedPersistent = null
        activeNotificationId = 0
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        cancelAllNotifications(this)
        stopSelf()
    }

    private fun postForeground(notificationId: Int, notification: Notification, isPromotedIsland: Boolean) {
        if (isPromotedIsland && Build.VERSION.SDK_INT >= 36) {
            val promotable = runCatching { notification.hasPromotableCharacteristics() }.getOrNull()
            updateLastPromotable(this, promotable)
        }
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    notificationId,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
                )
            } else {
                startForeground(notificationId, notification)
            }
            activeNotificationId = notificationId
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
        ) {
            fun isPromotedIslandActive(): Boolean =
                useSystemIsland && hasActiveSession && sessionCount > 0 && sessionTitle.isNotBlank()

            fun needsService(): Boolean =
                isPromotedIslandActive() || keepAliveEnabled || (!useSystemIsland && hasActiveSession && sessionCount > 0)
        }

        private const val LEGACY_CHANNEL_ID = "antigravity_live_island"
        private const val CHANNEL_ISLAND_ID = "antigravity_fluid_cloud_v2"
        private const val CHANNEL_KEEPALIVE_ID = "antigravity_bg_keepalive"
        private const val NOTIFICATION_ID_ISLAND = 18765
        private const val NOTIFICATION_ID_KEEPALIVE = 18766
        private const val NOTIFICATION_ID_TRANSIENT = 18767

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
        private const val EXTRA_TRANSIENT_SEQ = "transient_seq"

        const val COLOR_BLUE = 0xFF1A73E8.toInt()
        const val COLOR_INDIGO = 0xFF5E60CE.toInt()
        const val COLOR_TEAL = 0xFF00ACC1.toInt()
        const val COLOR_GREEN = 0xFF1EA362.toInt()
        const val COLOR_AMBER = 0xFFEF6C00.toInt()
        const val COLOR_RED = 0xFFD93025.toInt()

        private val mainHandler = Handler(Looper.getMainLooper())
        private val transientSeq = AtomicLong(0L)

        @Volatile
        private var desiredPersistent: PersistentState = PersistentState()

        @Volatile
        private var isRunning: Boolean = false

        @Volatile
        private var hasActiveTransient: Boolean = false

        private val _diagnostics = MutableStateFlow(SystemIslandDiagnostics())
        val diagnostics: StateFlow<SystemIslandDiagnostics> = _diagnostics.asStateFlow()

        private fun cancelNotification(context: Context, id: Int) {
            runCatching {
                val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                nm?.cancel(id)
            }
        }

        private fun cancelAllNotifications(context: Context) {
            runCatching {
                val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                nm?.cancel(NOTIFICATION_ID_ISLAND)
                nm?.cancel(NOTIFICATION_ID_KEEPALIVE)
                nm?.cancel(NOTIFICATION_ID_TRANSIENT)
            }
        }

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

        @SuppressLint("NewApi", "InlinedApi")
        private fun buildPromotedNotification(
            context: Context,
            channelId: String,
            title: String,
            status: String,
            chipText: String,
            promote: Boolean,
            onlyAlertOnce: Boolean = true,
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
                    .setOnlyAlertOnce(onlyAlertOnce)
                    .setVisibility(Notification.VISIBILITY_PUBLIC)
                    .setCategory(Notification.CATEGORY_PROGRESS)
                    .setStyle(style)
                    .setShortCriticalText(safeChip)
                    .addExtras(extras)
                    .setContentIntent(pending)

                runCatching { builder.setRequestPromotedOngoing(promote) }

                if (showChronometer && startedAtMs > 0L) {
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
                .setOnlyAlertOnce(onlyAlertOnce)
                .setSilent(true)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setCategory(NotificationCompat.CATEGORY_PROGRESS)
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                .setContentIntent(pending)

            if (showChronometer && startedAtMs > 0L) {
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
            val next = PersistentState(
                useSystemIsland = useSystemIsland,
                hasActiveSession = activeSession,
                sessionTitle = title.orEmpty(),
                sessionStatus = status.orEmpty(),
                sessionChip = chipText.orEmpty(),
                sessionCount = if (activeSession) count else 0,
                sessionStartedAtMs = startedAtMs,
                sessionProgress = progress.coerceIn(5, 100),
                keepAliveEnabled = keepAliveEnabled,
                keepAliveHost = keepAliveHost,
                keepAliveStatus = keepAliveStatus,
            )
            desiredPersistent = next

            val needsService = next.needsService()
            if (!needsService) {
                if (hasActiveTransient && useSystemIsland) {
                    // Desired persistent state is already cleared in memory; when the transient timer finishes,
                    // applyPersistentOrStop() will immediately stop the service and dismiss notifications.
                    return
                }
                if (hasActiveTransient && !useSystemIsland) {
                    transientSeq.incrementAndGet()
                    hasActiveTransient = false
                }
                if (isRunning) {
                    stop(context)
                }
                cancelAllNotifications(context)
                return
            }

            val intent = Intent(context, ActiveSessionIslandService::class.java).apply {
                action = ACTION_SYNC_STATE
                putExtra(EXTRA_USE_SYSTEM_ISLAND, next.useSystemIsland)
                putExtra(EXTRA_HAS_SESSION, next.hasActiveSession)
                putExtra(EXTRA_TITLE, next.sessionTitle)
                putExtra(EXTRA_STATUS, next.sessionStatus)
                putExtra(EXTRA_CHIP, next.sessionChip)
                putExtra(EXTRA_COUNT, next.sessionCount)
                putExtra(EXTRA_STARTED_AT, next.sessionStartedAtMs)
                putExtra(EXTRA_PROGRESS, next.sessionProgress)
                putExtra(EXTRA_KEEP_ALIVE, next.keepAliveEnabled)
                putExtra(EXTRA_KEEP_ALIVE_HOST, next.keepAliveHost)
                putExtra(EXTRA_KEEP_ALIVE_STATUS, next.keepAliveStatus)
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
            val safeDuration = durationMs.coerceIn(1800L, 8000L)
            val mySeq = transientSeq.incrementAndGet()
            hasActiveTransient = true
            val intent = Intent(context, ActiveSessionIslandService::class.java).apply {
                action = ACTION_TRANSIENT_EVENT
                putExtra(EXTRA_TITLE, title)
                putExtra(EXTRA_STATUS, subtitle)
                putExtra(EXTRA_CHIP, chipText)
                putExtra(EXTRA_ACCENT_COLOR, accentColor)
                putExtra(EXTRA_DURATION_MS, safeDuration)
                putExtra(EXTRA_TRANSIENT_SEQ, mySeq)
            }
            runCatching {
                ContextCompat.startForegroundService(context, intent)
            }.onFailure {
                // Fallback if background FGS launch is restricted: post directly via NotificationManager
                // and schedule automatic dismissal so completed notices never remain stuck.
                val appContext = context.applicationContext
                runCatching {
                    ensureChannels(appContext)
                    val nm = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                        ?: return@runCatching
                    val notif = buildPromotedNotification(
                        context = appContext,
                        channelId = CHANNEL_ISLAND_ID,
                        title = title.ifBlank { "Antigravity" },
                        status = subtitle,
                        chipText = chipText.ifBlank { "已更新" },
                        promote = true,
                        onlyAlertOnce = false,
                        showChronometer = false,
                        startedAtMs = System.currentTimeMillis(),
                        progress = 100,
                        accentColor = accentColor,
                        isMultiSegment = false,
                    )
                    nm.cancel(NOTIFICATION_ID_ISLAND)
                    nm.notify(NOTIFICATION_ID_TRANSIENT, notif)
                    mainHandler.postDelayed(
                        {
                            if (transientSeq.get() == mySeq) {
                                hasActiveTransient = false
                                cancelNotification(appContext, NOTIFICATION_ID_TRANSIENT)
                            }
                        },
                        safeDuration,
                    )
                }.onFailure {
                    if (transientSeq.get() == mySeq) {
                        hasActiveTransient = false
                    }
                }
            }
        }

        fun stop(context: Context) {
            runCatching {
                context.stopService(Intent(context, ActiveSessionIslandService::class.java))
            }
            cancelAllNotifications(context)
        }
    }
}
