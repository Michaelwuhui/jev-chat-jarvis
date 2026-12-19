package com.jev.probe.capture

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.widget.Toast
import com.jev.probe.MainActivity
import com.jev.probe.R
import com.jev.probe.core.AssistantSession
import com.jev.probe.core.Prefs

/** Standard listening mode re-reads process-only visibility whenever the panel opens. */
class AssistantTileService : TileService() {
    private val main = Handler(Looper.getMainLooper())
    private val refresh = Runnable { updateTile() }
    private val sessionListener: (Boolean) -> Unit = { main.post(refresh) }
    private val preferenceListener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> main.post(refresh) }
    private val preferences by lazy { getSharedPreferences(Prefs.PREFS_MAIN, MODE_PRIVATE) }
    private var listening = false

    override fun onStartListening() {
        super.onStartListening()
        listening = true
        AssistantSession.addListener(sessionListener)
        preferences.registerOnSharedPreferenceChangeListener(preferenceListener)
        updateTile()
    }

    override fun onStopListening() {
        stopListening()
        super.onStopListening()
    }

    override fun onDestroy() {
        stopListening()
        super.onDestroy()
    }

    private fun stopListening() {
        listening = false
        AssistantSession.removeListener(sessionListener)
        preferences.unregisterOnSharedPreferenceChangeListener(preferenceListener)
        main.removeCallbacks(refresh)
    }

    override fun onClick() {
        super.onClick()
        if (isLocked) unlockAndRun { toggleVisibility() } else toggleVisibility()
    }

    private fun setupReason(): String? = when {
        !Prefs(this).enabled -> "助手已关闭"
        !ChatCaptureService.isConnected -> "无障碍未连接"
        else -> null
    }

    private fun toggleVisibility() {
        // A disabled master switch or disconnected reader requires setup, not a fake active tile.
        if (setupReason() != null) {
            openSetup()
        } else if (AssistantSession.hidden) {
            AssistantSession.resume()
            Toast.makeText(this, "已恢复，收起控制中心后显示悬浮球", Toast.LENGTH_SHORT).show()
        } else {
            AssistantSession.hide()
            Toast.makeText(this, "助手本次已隐藏", Toast.LENGTH_SHORT).show()
        }
        updateTile()
    }

    private fun updateTile() {
        if (!listening) return
        val tile = qsTile ?: return
        val reason = setupReason()
        val active = reason == null && !AssistantSession.hidden
        val status = reason ?: if (active) "可显示 · 点击隐藏" else "已隐藏 · 点击恢复"
        tile.label = getString(R.string.assistant_tile_label)
        tile.subtitle = status
        tile.contentDescription = "${tile.label}，${status}"
        tile.stateDescription = status
        tile.icon = Icon.createWithResource(this, R.drawable.ic_notification_jev)
        tile.state = if (active) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.updateTile()
    }

    @Suppress("DEPRECATION")
    @SuppressLint("StartActivityAndCollapseDeprecated") // Intent overload is used only below API 34.
    private fun openSetup() {
        Toast.makeText(this, "请在 Jev 主页开启助手并检查权限", Toast.LENGTH_SHORT).show()
        val intent = Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        if (Build.VERSION.SDK_INT >= 34) {
            startActivityAndCollapse(PendingIntent.getActivity(this, 2, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
        } else {
            // PendingIntent overload does not exist on Android 11-13.
            startActivityAndCollapse(intent)
        }
    }
}
