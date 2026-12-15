package com.jack.ai.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StudioDiagnosticsTest {
    @Test fun reportsSampledIntervalsAndDoesNotInventMissingFrames() {
        val report = StudioDiagnostics.parse("""{"w":412,"h":860,"dpr":2.75,"gl1":true,"gl2":false,
            "intervals":[10,20,30],"errors":["JS TypeError /main.js:8:4"],"failed":["IMG 加载失败：/a.png"]}""")
        listOf("412×860", "2.75", "WebGL 1 可用", "2 无法创建", "50.0 FPS", "平均 20.0 ms", "P95 30.0 ms")
            .forEach { assertTrue(report.summary, it in report.summary) }
        assertEquals("JS TypeError /main.js:8:4", report.errors.single())
        assertEquals("IMG 加载失败：/a.png", report.failed.single())
        assertTrue("FPS 未知" in StudioDiagnostics.parse("""{"intervals":[]}""").summary)
        assertEquals("渲染诊断不可用", StudioDiagnostics.parse("null").summary)
    }

    @Test fun onlyKeepsLocalResourcePaths() {
        assertEquals("/assets/a.svg", StudioDiagnostics.resource("https://a-123.jack.local/assets/a.svg?key=secret#value"))
        for (raw in listOf("https://a-123.jack.local.evil/secret", "data:image/png;base64,secret", "file:///secret"))
            assertTrue("secret" !in StudioDiagnostics.resource(raw))
    }
}
