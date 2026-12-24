package me.rerere.rikkahub

import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.ui.components.ai.SlashVarMessages
import me.rerere.rikkahub.ui.components.ai.SlashVarOp
import me.rerere.rikkahub.ui.components.ai.applyMacroVarSlash
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

/**
 * 变量斜杠命令语义测试（对齐酒馆官方 variables.js）。
 *
 * 用 SlashVarMessages 注入中文文案，避免依赖 Android Context。
 */
class MacroVarSlashOpsTest {

    private val chatKey = "chat-1"

    private val zh = SlashVarMessages(
        unset = "（未设置）",
        deleted = { name -> "已删除 $name" },
        empty = "（暂无变量）",
        listPrefix = "本对话: ",
        separator = "、",
    )

    private fun apply(
        settings: Settings,
        op: SlashVarOp,
        name: String = "",
        value: String = "",
        key: String = chatKey,
    ) = applyMacroVarSlash(zh, settings, op, name, value, key)

    @Test
    fun `set then get chat variable`() {
        var settings = Settings()
        val (s1, r1) = apply(settings, SlashVarOp.SET, "color", "red")
        assertEquals("color = red", r1)
        assertEquals("red", s1.macroChatVariables[chatKey]?.get("color"))

        val (s2, r2) = apply(s1, SlashVarOp.GET, "color")
        assertEquals("red", r2)
        assertEquals("red", s2.macroChatVariables[chatKey]?.get("color"))
    }

    @Test
    fun `get missing variable returns placeholder`() {
        val base = Settings()
        val (s, r) = apply(base, SlashVarOp.GET, "missing")
        assertEquals("（未设置）", r)
        // list 之外的操作都会 copy 出新的 Settings
        assertEquals(emptyMap<String, String>(), s.macroChatVariables[chatKey].orEmpty())
    }

    @Test
    fun `add performs numeric addition and string concatenation`() {
        var settings = Settings()
        val (s1, _) = apply(settings, SlashVarOp.SET, "score", "10")
        settings = s1

        val (s2, r2) = apply(settings, SlashVarOp.ADD, "score", "5")
        assertEquals("15", r2)
        assertEquals("15", s2.macroChatVariables[chatKey]?.get("score"))

        val (s3, r3) = apply(s2, SlashVarOp.ADD, "name", "小村")
        assertEquals("小村", r3)

        val (s4, r4) = apply(s3, SlashVarOp.ADD, "name", "学者")
        assertEquals("小村学者", r4)
        assertEquals("小村学者", s4.macroChatVariables[chatKey]?.get("name"))
    }

    @Test
    fun `inc and dec default to zero`() {
        val (s1, r1) = apply(Settings(), SlashVarOp.INC, "count")
        assertEquals("1", r1)

        val (s2, r2) = apply(s1, SlashVarOp.DEC, "count")
        assertEquals("0", r2)
    }

    @Test
    fun `flush deletes variable`() {
        val (s1, _) = apply(Settings(), SlashVarOp.SET, "temp", "x")
        val (s2, r2) = apply(s1, SlashVarOp.FLUSH, "temp")
        assertEquals("已删除 temp", r2)
        assertEquals(null, s2.macroChatVariables[chatKey]?.get("temp"))
    }

    @Test
    fun `list shows chat variables`() {
        val (s1, _) = apply(Settings(), SlashVarOp.SET, "a", "1")
        val (s2, _) = apply(s1, SlashVarOp.SET, "g", "9")

        val (s3, r) = apply(s2, SlashVarOp.LIST)
        assertEquals("本对话: a=1、g=9", r)
        assertSame(s2, s3)

        val (_, rEmpty) = apply(Settings(), SlashVarOp.LIST)
        assertEquals("（暂无变量）", rEmpty)
    }

    @Test
    fun `chat variables are scoped per conversation`() {
        val (s1, _) = apply(Settings(), SlashVarOp.SET, "secret", "v", key = "chat-1")
        val (_, r) = apply(s1, SlashVarOp.GET, "secret", key = "chat-2")
        assertEquals("（未设置）", r)
    }
}
