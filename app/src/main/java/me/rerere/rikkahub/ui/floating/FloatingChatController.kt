package me.rerere.rikkahub.ui.floating

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.provider.Settings
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import androidx.compose.ui.platform.ComposeView
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import kotlin.math.abs
import kotlin.math.min
import kotlinx.coroutines.launch
import kotlin.uuid.Uuid
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.RouteActivity
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.ui.hooks.readStringPreference
import me.rerere.rikkahub.ui.theme.RikkahubTheme

private const val TAG = "FloatingChat"
private const val LAST_CONVERSATION_KEY = "lastConversationId"

/**
 * 轻量悬浮聊天：应用退到后台时在屏幕右侧显示一颗球，点开是最近消息和输入框。
 * 用 SYSTEM_ALERT_WINDOW 覆盖层；没有悬浮窗权限或没有活动会话时不显示。
 */
class FloatingChatController(
    private val context: Context,
    private val appScope: AppScope,
    private val settingsStore: SettingsStore,
    chatServiceProvider: () -> ChatService,
) : DefaultLifecycleObserver {
    private val chatService by lazy(chatServiceProvider)
    private val windowManager = context.getSystemService(WindowManager::class.java)
    private val density = context.resources.displayMetrics.density

    private var bubble: View? = null
    private var bubbleParams: WindowManager.LayoutParams? = null
    private var panel: View? = null
    private var panelHost: FloatingChatHost? = null
    private var conversationId: Uuid? = null

    init {
        ProcessLifecycleOwner.get().lifecycle.addObserver(this)
    }

    override fun onStart(owner: LifecycleOwner) {
        hideAll()
    }

    override fun onStop(owner: LifecycleOwner) {
        if (ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return
        showBubble()
    }

    // ---- 气泡 ----

    @SuppressLint("ClickableViewAccessibility")
    private fun showBubble() {
        if (bubble != null || panel != null) return
        if (!Settings.canDrawOverlays(context)) {
            Log.w(TAG, "no overlay permission")
            return
        }
        if (resolveConversationId() == null) return

        val size = dp(54)
        val view = TextView(context).apply {
            text = "墨"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0xFF4F6BFF.toInt())
            }
            elevation = dp(6).toFloat()
        }
        val params = WindowManager.LayoutParams(
            size,
            size,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = context.resources.displayMetrics.widthPixels - size - dp(8)
            y = context.resources.displayMetrics.heightPixels / 2
        }
        view.setOnTouchListener(BubbleTouch(params, view) { openPanel() })
        runCatching {
            windowManager.addView(view, params)
            bubble = view
            bubbleParams = params
        }.onFailure { Log.w(TAG, "showBubble failed", it) }
    }

    private fun hideBubble() {
        val view = bubble ?: return
        bubble = null
        bubbleParams = null
        runCatching { windowManager.removeViewImmediate(view) }
    }

    private inner class BubbleTouch(
        private val params: WindowManager.LayoutParams,
        private val view: View,
        private val onClick: () -> Unit,
    ) : View.OnTouchListener {
        private var downRawX = 0f
        private var downRawY = 0f
        private var startX = 0
        private var startY = 0
        private var moved = false

        override fun onTouch(v: View, event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX
                    downRawY = event.rawY
                    startX = params.x
                    startY = params.y
                    moved = false
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    if (abs(dx) > dp(6) || abs(dy) > dp(6)) moved = true
                    if (moved) {
                        val screen = context.resources.displayMetrics
                        params.x = (startX + dx).toInt().coerceIn(0, screen.widthPixels - params.width)
                        params.y = (startY + dy).toInt()
                            .coerceIn(0, screen.heightPixels - params.height)
                        runCatching { windowManager.updateViewLayout(view, params) }
                    }
                }

                MotionEvent.ACTION_UP -> {
                    if (!moved) onClick()
                }
            }
            return true
        }
    }

    // ---- 面板 ----

    private fun openPanel() {
        val id = resolveConversationId() ?: return
        if (panel != null) return
        conversationId = id
        hideBubble()

        val host = FloatingChatHost()
        val view = ComposeView(context)
        host.attach(view)
        view.setContent {
            RikkahubTheme {
                FloatingChatPanel(
                    conversationId = id,
                    settingsStore = settingsStore,
                    chatService = chatService,
                    onClose = { closePanel() },
                    onOpenConversation = { openConversation(id) },
                    onSend = { text -> send(id, text) },
                    onStop = { stop(id) },
                )
            }
        }

        val screen = context.resources.displayMetrics
        val width = screen.widthPixels - dp(24)
        val height = min(dp(580), (screen.heightPixels * 0.74f).toInt())
        val params = WindowManager.LayoutParams(
            width,
            height,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(12)
            y = dp(48)
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or
                WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE
        }
        runCatching {
            windowManager.addView(view, params)
            panel = view
            panelHost = host
            host.resume()
        }.onFailure {
            Log.w(TAG, "openPanel failed", it)
            host.destroy()
            showBubble()
        }

        appScope.launch {
            runCatching {
                chatService.addConversationReference(id)
                chatService.initializeConversation(id)
            }.onFailure { Log.w(TAG, "initializeConversation failed", it) }
        }
    }

    private fun closePanel() {
        val view = panel ?: return
        panel = null
        panelHost?.pause()
        panelHost?.destroy()
        panelHost = null
        runCatching { windowManager.removeViewImmediate(view) }
        if (!ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            showBubble()
        }
    }

    private fun hideAll() {
        hideBubble()
        closePanel()
    }

    // ---- 动作 ----

    private fun send(id: Uuid, text: String) {
        if (text.isBlank()) return
        chatService.sendMessage(id, listOf(UIMessagePart.Text(text)))
    }

    private fun stop(id: Uuid) {
        appScope.launch { runCatching { chatService.stopGeneration(id) } }
    }

    private fun openConversation(id: Uuid) {
        runCatching {
            context.startActivity(
                Intent(context, RouteActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    .putExtra("conversationId", id.toString()),
            )
        }.onFailure { Log.w(TAG, "openConversation failed", it) }
    }

    private fun resolveConversationId(): Uuid? {
        val raw = context.readStringPreference(LAST_CONVERSATION_KEY) ?: return null
        return runCatching { Uuid.parse(raw) }.getOrNull()
    }

    private fun dp(value: Int): Int = (value * density).toInt()
}
