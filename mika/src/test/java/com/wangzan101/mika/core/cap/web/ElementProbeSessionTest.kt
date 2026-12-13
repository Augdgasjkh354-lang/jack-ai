package com.wangzan101.mika.core.cap.web

import com.wangzan101.mika.core.cap.web.cdp.CdpSession
import com.wangzan101.mika.core.cap.web.cdp.CdpStream
import com.wangzan101.mika.core.cap.web.cdp.WebSocketConnection
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream

class ElementProbeSessionTest {
    @Test fun sameIdInParentAndChildUsesParentOffsetAndVerifiesActualClippedPoint() = runBlocking {
        // 主页面的 iframe 和子进程的按钮都叫 7。错把按钮内容当外框会算出 (164.5,94.5)。
        val stream = object : CdpStream {
            override val input = PipedInputStream(4096)
            val reply = DataOutputStream(PipedOutputStream(input))
            override fun close() { reply.close(); input.close() }

            // 仅在内存里响应这次定位用到的命令，保留真实 CDP 会话与会话编号。
            override val output = object : ByteArrayOutputStream() {
                override fun flush() {
                    val bytes = toByteArray()
                    reset()
                    if (bytes[0] == 'G'.code.toByte()) {
                        val key = String(bytes).substringAfter("Sec-WebSocket-Key: ").substringBefore("\r\n")
                        reply.writeBytes("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
                            "Sec-WebSocket-Accept: " + WebSocketConnection.acceptFor(key) + "\r\n\r\n")
                    } else if (bytes[0].toInt() and 15 == 8) {
                        reply.writeShort(0x8800)
                    } else {
                        val offset = if (bytes[1].toInt() and 127 == 126) 8 else 6
                        val body = ByteArray(bytes.size - offset) { i ->
                            (bytes[offset + i].toInt() xor bytes[offset - 4 + i % 4].toInt()).toByte()
                        }
                        val message = Json.parseToJsonElement(String(body)).jsonObject
                        val child = message["sessionId"]?.jsonPrimitive?.content == "child"
                        val args = message.getValue("params").jsonObject
                        val result = when (message.getValue("method").jsonPrimitive.content) {
                            "Target.attachToTarget" -> """{"sessionId":"child"}"""
                            "DOM.scrollIntoViewIfNeeded" -> "{}"
                            "DOM.getBoxModel" -> if (child)
                                """{"model":{"border":[43,43,243,43,243,103,43,103],"content":[51,46,235,46,235,100,51,100]}}"""
                            else """{"model":{"content":[39,81,489,81,489,301,39,301]}}"""
                            "DOM.getNodeForLocation" -> {
                                val x = args.getValue("x").jsonPrimitive.int
                                val y = args.getValue("y").jsonPrimitive.int
                                // 原中心未被挡，裁剪后实际派发的点在子框架内被别的元素遮住。
                                if (!child || (x == 143 && y == 73)) """{"backendNodeId":7}""" else """{"backendNodeId":8}"""
                            }
                            else -> error("非预期命令")
                        }
                        val payload = """{"id":${message.getValue("id")},"result":$result}""".toByteArray()
                        reply.writeByte(0x81)
                        if (payload.size < 126) reply.writeByte(payload.size)
                        else { reply.writeByte(126); reply.writeShort(payload.size) }
                        reply.write(payload)
                    }
                    reply.flush()
                }
            }
        }
        CdpSession(WebSocketConnection.connect(stream, "/fixture")).use { session ->
            val probe = ElementProbe(session)
            suspend fun locate(width: Double) = probe.locate(7, 7, ElementFusion.Box(0.0, 0.0, width, 800.0), "frame")
            val placed = requireNotNull(locate(800.0))
            assertEquals(182.0, placed.x, 0.0)
            assertEquals(154.0, placed.y, 0.0)
            assertNull(locate(202.0))
        }
    }
}
