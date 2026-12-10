package com.fersaiyan.cyanbridge.codecapture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CodeCaptureEngineTest {
    @Test
    fun parsesStructuredReply() {
        val reply = """===FILE===
main.py | python
===NEW_CODE===
```python
print("hi")
```
===TRANSCRIPT===
```python
import os
print("hi")
```
===ADVICE===
os 를 사용하지 않습니다.
===SPOKEN===
사용하지 않는 import 가 있어요."""
        val p = CodeCaptureEngine.parseReply(reply)
        assertFalse(p.duplicate)
        assertEquals("main.py | python", p.file)
        assertEquals("import os\nprint(\"hi\")", p.transcript)
        assertTrue(p.newCode.startsWith("// main.py | python\n```python"))
        assertEquals("os 를 사용하지 않습니다.", p.advice)
        assertEquals("사용하지 않는 import 가 있어요.", p.spoken)
    }

    @Test
    fun duplicateMarker() {
        assertTrue(CodeCaptureEngine.parseReply("  ===DUPLICATE===\n").duplicate)
    }

    @Test
    fun unformattedReplyBecomesAdvice() {
        val p = CodeCaptureEngine.parseReply("그냥 답변")
        assertEquals("그냥 답변", p.advice)
        assertEquals("", p.transcript)
    }
}
