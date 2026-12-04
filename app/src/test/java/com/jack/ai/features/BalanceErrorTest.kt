package com.jack.ai.features

import com.jack.ai.api.ApiException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 查余额出错要变成一句话交给设置页，不能把异常漏出去（漏出去 App 就闪退）。用真实库抛出的异常测。 */
class BalanceErrorTest {
    private fun thrown(block: () -> Unit): Exception = try { block(); error("没抛异常") } catch (e: Exception) { e }

    @Test fun badBaseUrlSaysTheAddressIsWrong() {
        val e = thrown { okhttp3.Request.Builder().url("api.deepseek.com/user/balance") }
        assertTrue(e is IllegalArgumentException)
        assertTrue(SettingsFeature.balanceError(e).startsWith("接口地址不对"))
    }

    @Test fun nonJsonReplySaysItIsNotBalanceData() {
        val e = thrown { Json.parseToJsonElement("<html>502 Bad Gateway</html>") }
        assertEquals("服务返回的不是余额数据", SettingsFeature.balanceError(e))
    }

    @Test fun wrongJsonShapeSaysItIsNotBalanceData() {
        val e = thrown { Json.parseToJsonElement("[1,2]").jsonObject }
        assertEquals("服务返回的不是余额数据", SettingsFeature.balanceError(e))
    }

    @Test fun apiAndNetworkErrorsKeepTheirMessages() {
        assertEquals("Key 不对", SettingsFeature.balanceError(ApiException("Key 不对", 401)))
        assertEquals("网络连接失败", SettingsFeature.balanceError(java.net.UnknownHostException("api.deepseek.com")))
    }
}
