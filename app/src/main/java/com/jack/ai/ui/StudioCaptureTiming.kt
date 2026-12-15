package com.jack.ai.ui

internal enum class StudioCaptureAt(val wire: String, val label: String) {
    AFTER_SCRIPT("after_script", "脚本结束后"),
    SCRIPT_START("script_start", "脚本启动后"),
    SCRIPT_MARKER("script_marker", "脚本标记后");

    companion object {
        fun parse(value: String): StudioCaptureAt =
            entries.firstOrNull { it.wire == value }
                ?: error("capture_at 只能是 after_script、script_start 或 script_marker")
    }
}

/** 只在检查脚本作用域提供标记。它不调用设备桥，也不改变旧版检查脚本的作用域。 */
internal const val STUDIO_MARKER_QUERY = "window.__jackStudioMark===true ? 'mark' : (window.__jackCheck ? 'finished' : '')"
internal const val STUDIO_MARKER_INIT = "window.__jackStudioMark=false;"
internal const val STUDIO_MARKER_HELPER = "const studioCapture=()=>{window.__jackStudioMark=true};"

/** 测试脚本包一层：可以 await，返回值转成 JSON 存起来，出错记下错误。 */
internal fun studioScriptWrapper(script: String, marker: Boolean = false): String =
        (if (marker) STUDIO_MARKER_INIT else "") +
            "window.__jackCheck=undefined;(async()=>{try{const v=await (async()=>{" +
            (if (marker) STUDIO_MARKER_HELPER else "") + "\n$script\n})();" +
            "window.__jackCheck=JSON.stringify({ok:v===undefined?null:v})}catch(e){window.__jackCheck=JSON.stringify({error:String(e&&e.stack||e)})}})();"
