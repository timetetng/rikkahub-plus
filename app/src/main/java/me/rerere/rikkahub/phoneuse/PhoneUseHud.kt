package me.rerere.rikkahub.phoneuse

import android.accessibilityservice.AccessibilityService
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.WindowManager
import android.widget.TextView

private const val TAG = "PhoneUseHud"

/**
 * Phone Use 的简易悬浮提示：用无障碍服务的覆盖层显示当前动作，不需要悬浮窗权限。
 * 不接收触摸；截图和派发手势前由 [PhoneUseManager.setActing] 触发隐藏，不会出现在截图里。
 */
class PhoneUseHud(private val service: AccessibilityService) {
    private val windowManager = service.getSystemService(WindowManager::class.java)
    private var view: TextView? = null
    private var attached = false

    fun show(text: String) {
        val existing = view
        if (existing != null) {
            existing.text = text
            return
        }
        val density = service.resources.displayMetrics.density
        val label = TextView(service).apply {
            this.text = text
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            val paddingH = (14 * density).toInt()
            val paddingV = (7 * density).toInt()
            setPadding(paddingH, paddingV, paddingH, paddingV)
            background = GradientDrawable().apply {
                cornerRadius = 18 * density
                setColor(Color.argb(215, 24, 24, 24))
                setStroke((1 * density).toInt(), Color.argb(90, 255, 255, 255))
            }
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = (48 * density).toInt()
        }
        try {
            windowManager.addView(label, params)
            view = label
            attached = true
        } catch (e: Exception) {
            Log.w(TAG, "show: failed to add overlay", e)
        }
    }

    fun hide() {
        val current = view ?: return
        view = null
        if (attached) {
            attached = false
            runCatching { windowManager.removeViewImmediate(current) }
        }
    }

    fun dismiss() = hide()
}

/** 动作名转成给用户看的中文短标签 */
internal fun phoneUseActionLabel(action: String): String = when (action) {
    "observe" -> "读取屏幕"
    "screenshot" -> "截图"
    "tap" -> "点击"
    "long_press" -> "长按"
    "swipe" -> "滑动"
    "scroll" -> "滚动"
    "type" -> "输入文字"
    "press" -> "按键"
    "open_app" -> "打开应用"
    "list_apps" -> "列出应用"
    "wait" -> "等待界面"
    else -> action
}
