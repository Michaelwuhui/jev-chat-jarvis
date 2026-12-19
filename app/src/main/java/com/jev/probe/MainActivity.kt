package com.jev.probe

import android.Manifest
import android.app.StatusBarManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Bundle
import android.os.Build
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.activity.result.contract.ActivityResultContracts
import com.jev.probe.capture.A11yServices
import com.jev.probe.capture.KeepAliveService
import com.jev.probe.capture.AssistantTileService
import com.jev.probe.core.AssistantSession
import com.jev.probe.core.Prefs
import kotlin.math.roundToInt

/**
 * Home / setup screen. Card-based layout with a live readiness summary, a
 * guided permission checklist (each row reflects its real granted state), a
 * prominent on/off switch, and a link to settings.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var prefs: Prefs
    private lateinit var container: LinearLayout
    private var addingTile = false
    private val sessionListener: (Boolean) -> Unit = { runOnUiThread { build() } }
    private val requestNotifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        KeepAliveService.refreshNotification(this)
        build()
    }

    private val accent = Color.parseColor("#3A7AFE")
    private val green = Color.parseColor("#16A34A")
    private val red = Color.parseColor("#DC2626")
    private val ink = Color.parseColor("#111827")
    private val sub = Color.parseColor("#6B7280")

    private fun dp(v: Int) = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).roundToInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        window.decorView.setBackgroundColor(Color.parseColor("#F2F3F5"))

        val scroll = ScrollView(this)
        container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(22), dp(18), dp(28))
        }
        container.padForSystemBars()   // edge-to-edge: keep the title off the status bar
        scroll.addView(container)
        setContentView(scroll)
    }

    override fun onStart() {
        super.onStart()
        AssistantSession.addListener(sessionListener)
    }

    override fun onStop() {
        AssistantSession.removeListener(sessionListener)
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        build()
    }

    private fun build() {
        container.removeAllViews()

        container.addView(text("Jev 聊天助手", 24f, ink, bold = true))
        val version = packageManager.getPackageInfo(packageName, 0)
        container.addView(text("版本 ${version.versionName}（${version.longVersionCode}）", 12f, sub))
        container.addView(text("在聊天 App 旁读对方消息（已支持微信、QQ、X、飞书），给出判断和候选回复。发送始终由你手动点。",
            13f, sub).apply { setPadding(0, dp(6), 0, dp(16)) })

        val a11y = A11yServices.isEnabled(this)
        val key = prefs.hasKey()   // judge route key: the one analysis cannot run without
        // No overlay permission any more: the floating panel is an accessibility
        // overlay drawn by the service itself (see OverlayController.overlayType).
        val ready = a11y && key

        // Readiness card
        container.addView(statusCard(ready, a11y, key))
        container.addView(quickSettingsCard())

        // Master toggle, beside the shortcut setup and before the permission checklist.
        val toggle = bigToggle(prefs.enabled, AssistantSession.hidden)
        toggle.setOnClickListener {
            if (prefs.enabled && AssistantSession.hidden) {
                AssistantSession.resume()
            } else {
                prefs.enabled = !prefs.enabled
                if (prefs.enabled) AssistantSession.resume()
            }
            KeepAliveService.refreshNotification(this)
            build()
        }
        container.addView(toggle)

        // Permission checklist
        container.addView(sectionLabel("权限设置"))
        container.addView(permCard("无障碍权限", "读取当前聊天文字；关闭后 Jev 完全停手", a11y, manageWhenGranted = true) {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        })
        container.addView(text("只注册了一个无障碍服务（Jev助手）。读不到正文时，可复制消息用「收集会话」或翻译工具。",
            12f, sub).apply { setPadding(dp(2), dp(6), dp(2), dp(4)) })
        container.addView(text("悬浮窗现在由无障碍服务直接绘制，不用再去系统里开「显示在其他应用上层」；旧版本给过这个权限的，可以在系统设置里关掉。",
            12f, sub).apply { setPadding(dp(2), 0, dp(2), dp(4)) })
        container.addView(notificationCard())
        container.addView(permCard("自启动 + 省电无限制", "小米/HyperOS 必做，否则服务被冻结、读不到消息", null) {
            runCatching {
                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
            }
        })

        // The one conflict a user can actually fix from here: WeChat's own
        // screenshot refuses to work when it distrusts an enabled accessibility
        // service. Show which service is on, and how to switch.
        container.addView(sectionLabel("微信截屏"))
        container.addView(wechatShotCard(a11y))

        // Actions
        container.addView(sectionLabel("其他"))
        container.addView(actionRow("设置", "密钥 · 模型 · 关系 · 透明度 · 会话白名单") {
            startActivity(Intent(this, SettingsActivity::class.java))
        })

    }

    // ---------------------------------------------------------------- cards

    private fun quickSettingsCard(): View {
        val card = cardBox()
        card.addView(text("控制中心快捷按钮", 15f, ink, bold = true))
        card.addView(text("固定“Jev 助手”，点击显示／隐藏；亮起表示可显示，变灰表示隐藏。长按按钮可打开主页。", 12f, sub))
        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(8), 0, 0)
        }
        actions.addView(btn("添加到控制中心", true) { requestAssistantTile() })
        actions.addView(btn("手动添加方法", true) { showTileGuide() }.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT).apply { leftMargin = dp(8) }
        })
        card.addView(actions)
        return card
    }

    private fun requestAssistantTile() {
        if (Build.VERSION.SDK_INT < 33) { showTileGuide(); return }
        if (addingTile) return
        val statusBar = getSystemService(StatusBarManager::class.java)
        if (statusBar == null) { showTileGuide(); return }
        addingTile = true
        try {
            statusBar.requestAddTileService(ComponentName(this, AssistantTileService::class.java),
                getString(R.string.assistant_tile_label), Icon.createWithResource(this, R.drawable.ic_notification_jev),
                mainExecutor) { result ->
                addingTile = false
                if (isFinishing || isDestroyed) return@requestAddTileService
                when (result) {
                    StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED ->
                        Toast.makeText(this, "已添加，可在控制中心编辑并拖到常用位置", Toast.LENGTH_LONG).show()
                    StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED ->
                        Toast.makeText(this, "按钮已存在，可在控制中心编辑并调整位置", Toast.LENGTH_LONG).show()
                    StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_NOT_ADDED ->
                        Toast.makeText(this, "本次未添加，也可查看手动添加方法", Toast.LENGTH_LONG).show()
                    else -> showTileGuide()
                }
            }
        } catch (_: RuntimeException) {
            addingTile = false
            showTileGuide()
        }
    }

    private fun showTileGuide() {
        AlertDialog.Builder(this).setTitle("添加 Jev 快捷按钮")
            .setMessage("下拉打开控制中心 → 编辑／编辑快捷开关 → 在可添加的按钮中找到“Jev 助手” → 拖到常用位置并保存。\n\n不同手机的编辑入口位置可能不同。添加后点击即可显示／隐藏助手，收起控制中心后继续使用。这个按钮不依赖通知权限。")
            .setPositiveButton("知道了", null).show()
    }

    private fun notificationCard(): View {
        val enabled = KeepAliveService.notificationsEnabled(this)
        val card = cardBox()
        card.addView(text("通知栏快捷入口", 15f, ink, bold = true))
        card.addView(text(if (enabled) "已开启 · 隐藏后可点 Jev 通知恢复悬浮球"
            else "未开启 · 允许通知后，可从通知栏恢复隐藏的助手", 12f, sub))
        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(8), 0, 0)
        }
        if (!enabled) actions.addView(btn("开启通知", true) {
            if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                requestNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
            } else openNotificationSettings()
        })
        actions.addView(btn("通知设置", true) { openNotificationSettings() })
        card.addView(actions)
        return card
    }

    private fun openNotificationSettings() {
        startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, packageName))
    }

    private fun statusCard(ready: Boolean, a11y: Boolean, key: Boolean): View {
        val c = cardBox()
        val hidden = prefs.enabled && AssistantSession.hidden
        val statusColor = if (hidden) sub else if (ready) green else red
        val head = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        head.addView(dot(statusColor).apply {
            (layoutParams as LinearLayout.LayoutParams).rightMargin = dp(10)
        })
        head.addView(text(if (hidden) "助手本次已隐藏" else if (ready) "已就绪，可以用了" else "尚未就绪",
            16f, if (hidden) sub else if (ready) green else ink, bold = true))
        c.addView(head)
        if (hidden) c.addView(text("自动分析已暂停，点击下方按钮恢复后返回聊天。", 12f, sub))
        c.addView(checkLine("无障碍", a11y))
        c.addView(checkLine("密钥", key, okWord = "已设", noWord = "未设"))
        // History recording is opt-in (off by default). Mention it here, never block on it.
        if (!prefs.contextEnabled) {
            c.addView(text("关联上下文未开启，可在设置里开启", 12f, sub).apply {
                setPadding(0, dp(8), 0, 0)
            })
        }
        return c
    }

    private fun checkLine(label: String, ok: Boolean, okWord: String = "已开", noWord: String = "未开"): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(5), 0, 0)
        }
        row.addView(text(if (ok) "✓" else "✗", 14f, if (ok) green else red, bold = true).apply {
            (this as TextView).width = dp(22)
        })
        row.addView(text(label + (if (ok) okWord else noWord), 13f, sub))
        return row
    }

    private fun permCard(title: String, desc: String, granted: Boolean?, manageWhenGranted: Boolean = false, onClick: () -> Unit): View {
        val c = cardBox()
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val left = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        left.addView(text(title, 15f, ink, bold = true))
        left.addView(text(desc, 12f, sub).apply { setPadding(0, dp(3), 0, 0) })
        if (granted == true) left.addView(text("✓ 已开启", 12f, green, bold = true).apply { setPadding(0, dp(4), 0, 0) })
        row.addView(left)
        val canManage = granted == true && manageWhenGranted
        row.addView(btn(if (canManage) "管理" else if (granted == true) "已开启" else "去开启",
            granted != true || canManage, onClick))
        c.addView(row)
        return c
    }

    private fun actionRow(title: String, desc: String, onClick: () -> Unit): View {
        val c = cardBox()
        c.setOnClickListener { onClick() }
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val left = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        left.addView(text(title, 15f, ink, bold = true))
        left.addView(text(desc, 12f, sub).apply { setPadding(0, dp(3), 0, 0) })
        row.addView(left)
        row.addView(text("›", 22f, sub))
        c.addView(row)
        return c
    }

    private fun bigToggle(on: Boolean, hidden: Boolean): View {
        return TextView(this).apply {
            text = if (on && hidden) "助手本次已隐藏 · 点击恢复"
                else if (on) "助手已开启 · 点击关闭" else "助手已关闭 · 点击开启"
            textSize = 15f; gravity = Gravity.CENTER; setTypeface(typeface, Typeface.BOLD)
            setTextColor(if (on) Color.WHITE else accent)
            background = roundBg(dp(14), if (on) accent else Color.WHITE, stroke = !on)
            setPadding(dp(16), dp(15), dp(16), dp(15))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(18) }
        }
    }

    // ---------------------------------------------------------------- atoms

    private fun cardBox(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = roundBg(dp(14), Color.WHITE)
        setPadding(dp(14), dp(13), dp(14), dp(13))
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(10) }
    }

    private fun sectionLabel(t: String) = text(t, 12f, sub, bold = true).apply {
        setPadding(dp(2), dp(18), 0, dp(2))
    }

    private fun text(t: String, size: Float, color: Int, bold: Boolean = false) = TextView(this).apply {
        text = t; textSize = size; setTextColor(color)
        if (bold) setTypeface(typeface, Typeface.BOLD)
    }

    private fun dot(color: Int) = View(this).apply {
        background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(color) }
        layoutParams = LinearLayout.LayoutParams(dp(10), dp(10))
    }

    private fun btn(label: String, enabled: Boolean, onClick: () -> Unit) = TextView(this).apply {
        text = label; textSize = 13f; gravity = Gravity.CENTER; setTypeface(typeface, Typeface.BOLD)
        setTextColor(if (enabled) Color.WHITE else sub)
        background = roundBg(dp(10), if (enabled) accent else Color.parseColor("#E5E7EB"))
        setPadding(dp(16), dp(8), dp(16), dp(8))
        if (enabled) setOnClickListener { onClick() }
    }

    private fun roundBg(radius: Int, color: Int, stroke: Boolean = false) = GradientDrawable().apply {
        cornerRadius = radius.toFloat(); setColor(color)
        if (stroke) setStroke(dp(1), accent)
    }

    private fun wechatShotCard(a11y: Boolean): View {
        val c = cardBox()
        c.addView(text("微信自带截屏", 15f, ink, bold = true))
        c.addView(text("当前：无障碍服务${if (a11y) "已开启" else "未开启"}", 13f,
            if (a11y) ink else sub, bold = true).apply { setPadding(0, dp(5), 0, 0) })
        c.addView(text(A11yServices.summary(a11y), 12f, sub).apply { setPadding(0, dp(4), 0, 0) })
        c.addView(text(
            "如果微信仍提示「由于应用限制该页面无法截屏」，按顺序做这三步，每步之间都要「强行停止微信」再试：\n" +
                "1. 先什么都不改，只强行停止微信（设置 → 应用 → 微信 → 强行停止），再截一次。\n" +
                "2. 系统设置 → 应用 → Jev助手 → 其他权限，关掉「显示在其他应用上层」，再截一次。\n" +
                "3. 卸载 Jev（记下密钥和设置），再截一次：能截 = 问题由 Jev 安装造成；不能截 = 与 Jev 无关，问题在微信/系统侧。\n" +
                "做完任一步都请点「复制自查信息」把结果发回来。",
            12f, sub).apply { setPadding(0, dp(6), 0, 0) })
        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(9), 0, 0)
        }
        actions.addView(btn("打开无障碍设置", true) {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        })
        actions.addView(btn("复制自查信息", true) { copySelfCheck() }.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT).apply { leftMargin = dp(8) }
        })
        c.addView(actions)
        return c
    }

    /** Versions + permissions + enabled services on the clipboard, ready to paste. */
    private fun copySelfCheck() {
        val version = packageManager.getPackageInfo(packageName, 0)
        val enabled = Settings.Secure.getString(contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty().ifBlank { "（空）" }
        // getPackageInfo throws when the package is not visible to us (or is
        // installed in a work profile / dual-app user), so say which it is.
        val wechat = runCatching {
            val info = packageManager.getPackageInfo("com.tencent.mm", 0)
            "${info.versionName}（${info.longVersionCode}）"
        }.getOrElse { "查不到（未安装，或装在应用分身/工作资料里）" }
        val notifications = KeepAliveService.notificationsEnabled(this)
        val text = buildString {
            appendLine("Jev ${version.versionName}（${version.longVersionCode}）")
            appendLine("无障碍服务：${if (A11yServices.isEnabled(this@MainActivity)) "已开启" else "未开启"}")
            appendLine("已启用无障碍服务：$enabled")
            appendLine("悬浮窗：无障碍覆盖层（不需要悬浮窗权限）")
            appendLine("通知：${if (notifications) "可用" else "不可用"}")
            appendLine("微信：$wechat")
            appendLine("系统：Android ${Build.VERSION.RELEASE}（SDK ${Build.VERSION.SDK_INT}）")
            append("机型：${Build.MANUFACTURER} ${Build.MODEL} / ${Build.DISPLAY}")
        }
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("jev_selfcheck", text))
        Toast.makeText(this, "自查信息已复制，可直接粘贴给开发者", Toast.LENGTH_LONG).show()
    }
}
