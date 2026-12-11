package me.rerere.rikkahub.data.ai

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BashGuardTest {

    @Test
    fun `root find without depth limit is blocked`() {
        assertTrue(BashGuard.isExpensiveRootFind("find / -name locate.py 2>/dev/null"))
        assertTrue(BashGuard.isExpensiveRootFind("cd /root/ws && find / -name '*.md' | head"))
        assertTrue(BashGuard.isExpensiveRootFind("find /data -name foo"))
        assertTrue(BashGuard.isExpensiveRootFind("find /storage/emulated/0 -type d -name x"))
        assertTrue(BashGuard.isExpensiveRootFind("find /"))
        assertTrue(BashGuard.isExpensiveRootFind("ls refs; find / -path '*math-ocr*'"))
    }

    @Test
    fun `root find with depth limit or xdev passes`() {
        assertFalse(BashGuard.isExpensiveRootFind("find / -maxdepth 3 -name foo"))
        assertFalse(BashGuard.isExpensiveRootFind("find / -maxdepth=2 -name foo"))
        assertFalse(BashGuard.isExpensiveRootFind("find /data -xdev -name foo"))
        assertFalse(BashGuard.isExpensiveRootFind("find / -maxdepth 1 -type d"))
    }

    @Test
    fun `bounded find and other commands pass`() {
        assertFalse(BashGuard.isExpensiveRootFind("find /root/ws/rikkahub-plus -name '*.kt'"))
        assertFalse(BashGuard.isExpensiveRootFind("find . -name '*.md'"))
        assertFalse(BashGuard.isExpensiveRootFind("fd locate.py /root/ws"))
        assertFalse(BashGuard.isExpensiveRootFind("rg 圈积 /root/ws/note-finite-group"))
        assertFalse(BashGuard.isExpensiveRootFind("find /data/user/0/me.rerere.rikkahub -name foo"))
        assertFalse(BashGuard.isExpensiveRootFind("ls -la /root/ws"))
        assertFalse(BashGuard.isExpensiveRootFind("cat /root/a.md"))
    }

    @Test
    fun `find inside quotes is still detected`() {
        assertTrue(BashGuard.isExpensiveRootFind("sh -c \"find / -name rg\""))
    }
}
