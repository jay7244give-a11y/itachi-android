package com.itachi.android.hands

import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.net.Uri
import android.os.SystemClock
import android.view.KeyEvent
import com.itachi.android.core.guardian.Outcome
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * Android implementation of PlatformHands:
 * - App launch via PackageManager with Chinese/English nicknames
 * - Strict http/https scheme validation for URL opens
 * - AudioManager volume & media playback control
 * - Delegates UI inspection/click/type/scroll/nav to ItachiAccessibilityService
 */
class AndroidHands(private val context: Context) : PlatformHands {

    private val nicknames: Map<String, List<String>> = mapOf(
        "微信" to listOf("com.tencent.mm", "wechat"),
        "wechat" to listOf("com.tencent.mm"),
        "支付宝" to listOf("com.eg.android.AlipayGphone", "alipay"),
        "抖音" to listOf("com.ss.android.ugc.aweme", "douyin"),
        "bilibili" to listOf("tv.danmaku.bili", "哔哩哔哩", "b站"),
        "b站" to listOf("tv.danmaku.bili", "bilibili"),
        "哔哩哔哩" to listOf("tv.danmaku.bili"),
        "youtube" to listOf("com.google.android.youtube"),
        "chrome" to listOf("com.android.chrome"),
        "浏览器" to listOf("com.android.chrome", "org.mozilla.firefox", "com.microsoft.emmx"),
        "设置" to listOf("com.android.settings", "settings"),
        "settings" to listOf("com.android.settings"),
        "相机" to listOf("camera", "相机"),
        "日历" to listOf("calendar", "日历"),
        "计算器" to listOf("calculator", "计算器"),
        "音乐" to listOf("music", "spotify", "qqmusic", "cloudmusic", "音乐"),
        "地图" to listOf("maps", "autonavi", "baidumap", "高德", "地图"),
        "高德地图" to listOf("com.autonavi.minimap"),
        "whatsapp" to listOf("com.whatsapp"),
        "telegram" to listOf("org.telegram.messenger")
    )

    override fun isAccessibilityReady(): Boolean = ItachiAccessibilityService.instance != null

    override fun openApp(appName: String): Outcome {
        val q = appName.lowercase().trim()
        val pm = context.packageManager
        val hints = nicknames[q].orEmpty()

        for (pkg in hints) {
            pm.getLaunchIntentForPackage(pkg)?.let { intent ->
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(intent)
                return Outcome(true, "已打开应用「$appName」。", verified = true)
            }
        }

        val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val activities = pm.queryIntentActivities(launcherIntent, 0)
        val match = activities.firstOrNull { info ->
            val label = info.loadLabel(pm).toString().lowercase()
            val pkg = info.activityInfo.packageName.lowercase()
            label == q || pkg == q || hints.any { label.contains(it) || pkg.contains(it) }
        } ?: activities.firstOrNull { info ->
            val label = info.loadLabel(pm).toString().lowercase()
            val pkg = info.activityInfo.packageName.lowercase()
            label.contains(q) || pkg.contains(q)
        }

        if (match == null) {
            return Outcome(false, "未在手机上找到名为「$appName」的应用。")
        }
        val launch = pm.getLaunchIntentForPackage(match.activityInfo.packageName)
            ?: return Outcome(false, "无法启动应用「${match.loadLabel(pm)}」。")
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(launch)
        return Outcome(true, "已打开「${match.loadLabel(pm)}」。", verified = true)
    }

    override fun openUrl(url: String): Outcome {
        val full = if (url.contains("://")) url else "https://$url"
        val parsed = full.toHttpUrlOrNull()
            ?: return Outcome(false, "无效的网址格式。")
        if (parsed.host.isBlank() || parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) {
            return Outcome(false, "检测到异常或含认证信息的欺骗性网址，已拒绝打开。")
        }
        return runCatching {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(parsed.toString())).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            Outcome(true, "已在浏览器打开 ${parsed.host}。", verified = true)
        }.getOrElse {
            Outcome(false, "无法打开浏览器：${it.message}")
        }
    }

    override fun adjustVolume(directionOrPercent: String): Outcome {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val stream = AudioManager.STREAM_MUSIC
        val maxVol = am.getStreamMaxVolume(stream).coerceAtLeast(1)
        val cur = am.getStreamVolume(stream)
        val step = (maxVol / 7).coerceAtLeast(1)
        val arg = directionOrPercent.lowercase().trim()
        return when {
            arg == "up" -> {
                val target = (cur + step).coerceAtMost(maxVol)
                am.setStreamVolume(stream, target, AudioManager.FLAG_SHOW_UI)
                Outcome(true, "已调高媒体音量（${target * 100 / maxVol}%）。", verified = true)
            }
            arg == "down" -> {
                val target = (cur - step).coerceAtLeast(0)
                am.setStreamVolume(stream, target, AudioManager.FLAG_SHOW_UI)
                Outcome(true, "已调低媒体音量（${target * 100 / maxVol}%）。", verified = true)
            }
            arg == "mute" -> {
                am.setStreamVolume(stream, 0, AudioManager.FLAG_SHOW_UI)
                Outcome(true, "已将媒体音量静音。", verified = true)
            }
            arg == "unmute" -> {
                val target = (maxVol / 2).coerceAtLeast(1)
                am.setStreamVolume(stream, target, AudioManager.FLAG_SHOW_UI)
                Outcome(true, "已恢复媒体音量至 50%。", verified = true)
            }
            arg.toIntOrNull() != null -> {
                val pct = arg.toInt().coerceIn(0, 100)
                val target = (maxVol * pct / 100.0).toInt().coerceIn(0, maxVol)
                am.setStreamVolume(stream, target, AudioManager.FLAG_SHOW_UI)
                Outcome(true, "已将媒体音量设为 $pct%。", verified = true)
            }
            else -> Outcome(false, "无法识别的音量指令：$directionOrPercent")
        }
    }

    override fun controlMedia(action: String): Outcome {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val keyCode = when (action.lowercase()) {
            "play" -> KeyEvent.KEYCODE_MEDIA_PLAY
            "pause" -> KeyEvent.KEYCODE_MEDIA_PAUSE
            "next" -> KeyEvent.KEYCODE_MEDIA_NEXT
            "previous" -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
            else -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
        }
        val now = SystemClock.uptimeMillis()
        am.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0))
        am.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0))
        return Outcome(true, "已发送媒体控制指令（$action）。", verified = true)
    }

    override fun globalNav(action: String): Outcome {
        val svc = ItachiAccessibilityService.instance
            ?: return Outcome(false, "请先在系统设置中开启 ITACHI 无障碍服务以执行系统导航。")
        return svc.performNav(action)
    }

    override fun lookScreen(): ScreenSnapshot? =
        ItachiAccessibilityService.instance?.captureScreen()

    override fun pressByNumber(number: Int): Outcome {
        val svc = ItachiAccessibilityService.instance
            ?: return Outcome(false, "无障碍服务尚未开启。")
        return svc.pressByNumber(number)
    }

    override fun pressByLabel(label: String): Outcome {
        val svc = ItachiAccessibilityService.instance
            ?: return Outcome(false, "无障碍服务尚未开启。")
        return svc.pressByLabel(label)
    }

    override fun scrollScreen(down: Boolean): Outcome {
        val svc = ItachiAccessibilityService.instance
            ?: return Outcome(false, "无障碍服务尚未开启。")
        return svc.scroll(down)
    }

    override fun typeText(text: String, fieldHint: String?): Outcome {
        val svc = ItachiAccessibilityService.instance
            ?: return Outcome(false, "无障碍服务尚未开启。")
        return svc.typeIntoFocusedOrField(text, fieldHint)
    }
}
