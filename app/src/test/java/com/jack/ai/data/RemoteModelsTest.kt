package com.jack.ai.data

import com.jack.ai.data.integrations.RemoteClient
import com.jack.ai.data.integrations.RemoteModels
import kotlinx.serialization.json.*
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test

class RemoteModelsTest {
    private val provider = Provider(id = "private-provider-id", name = "测试服务", baseUrl = "https://test.invalid",
        apiKey = "fake-local-secret", models = listOf(ProviderModel("model-a", vision = true, reasoning = true)))
    private val key = customModelKey(provider.id, "model-a")
    private val phone = Settings(apiKey = "fake-default-secret", providers = listOf(provider), model = MODEL_FLASH,
        fallbackModels = listOf(MODEL_PRO))
    private val catalog = RemoteModels(phone, false)
    private val ref = catalog.receipt(key)!!.first

    @Test fun overrideIsLocalAndNeverUsesBackups() {
        assertSame(phone, catalog.forTurn(null))
        val turn = catalog.forTurn(ref)!!
        assertEquals(key, turn.model)
        assertEquals("model-a", turn.endpoint()!!.model)
        assertTrue(turn.endpoint()!!.fallbacks.isEmpty())
        assertEquals(MODEL_FLASH, phone.model)
        assertEquals(MODEL_PRO, phone.endpoint()!!.fallbacks.single().model)
        assertNull(catalog.forTurn(""))
        assertNull(catalog.forTurn("m_" + "0".repeat(32)))
        val plan = provider.copy(baseUrl = CHATGPT_PROVIDER_URL, apiKey = CHATGPT_API_KEY)
        assertNull(RemoteModels(phone.copy(providers = listOf(plan)), false).forTurn(ref))
        assertNull(RemoteModels(phone.copy(providers = listOf(provider.copy(models = emptyList()))), false).forTurn(ref))
        assertNull(RemoteModels(phone.copy(providers = listOf(provider.copy(apiKey = ""))), false).forTurn(ref))
    }

    @Test fun catalogOnlyContainsPublicFields() {
        val caps = catalog.capabilities()
        assertEquals(setOf("version", "defaultRef", "models", "modes"), caps.keys)
        assertEquals(1, caps.getValue("version").jsonPrimitive.int)
        assertEquals(catalog.receipt(MODEL_FLASH)!!.first, caps.getValue("defaultRef").jsonPrimitive.content)
        assertTrue(ref.matches(Regex("m_[0-9a-f]{32}")))
        val entry = caps.getValue("models").jsonArray.single { it.jsonObject["ref"] == JsonPrimitive(ref) }
        assertEquals(Json.parseToJsonElement("""{"ref":"$ref","label":"model-a","providerLabel":"测试服务","vision":true,"thinking":true}"""), entry)
        val hidden = RemoteModels(phone.copy(providers = listOf(provider.copy(name = provider.baseUrl))), false).capabilities()
        for (secret in listOf(provider.id, provider.baseUrl, phone.apiKey, provider.apiKey)) {
            assertFalse(hidden.toString().contains(secret))
        }
        val empty = RemoteModels(Settings(), false).capabilities()
        assertEquals(JsonNull, empty["defaultRef"])
        assertEquals(0, empty.getValue("models").jsonArray.size)
    }

    @Test fun oldSiteAndSelectedModelWireFormat() {
        MockWebServer().use { site ->
            val client = RemoteClient(site.url("/").toString(), "local-only", OkHttpClient())
            site.enqueue(MockResponse().setResponseCode(404))
            assertFalse(client.capabilities(catalog.capabilities()))
            val req = site.takeRequest()
            assertEquals("/api/device/capabilities", req.path)
            assertEquals("Bearer local-only", req.getHeader("Authorization"))
            assertEquals(catalog.capabilities().toString(), req.body.readUtf8())
            site.enqueue(MockResponse().setBody("""{"messages":[{"id":1},{"id":2,"modelRef":"$ref"},{"id":3,"modelRef":null}]}"""))
            assertEquals(listOf(null, ref, null), client.poll().messages.map { it.modelRef })
            assertEquals("/api/device/poll?protocol=4", site.takeRequest().path)
            site.enqueue(MockResponse().setBody("{}"))
            client.reply(2, "好", emptyList(), emptyList(), "done", catalog.receipt(key))
            val body = Json.parseToJsonElement(site.takeRequest().body.readUtf8()).jsonObject
            assertEquals(JsonPrimitive(ref), body["actualModelRef"])
            assertEquals(JsonPrimitive("model-a"), body["actualModelLabel"])
        }
    }
}
