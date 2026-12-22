// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.account.appapi

import com.hongguo.account.protocol.AccountCredentials
import com.hongguo.account.protocol.AccountProtocolException
import com.hongguo.account.protocol.ProtocolTransport
import com.hongguo.account.protocol.appRequestCookie
import com.hongguo.account.protocol.cloudResponse
import com.hongguo.account.protocol.oneShot
import com.hongguo.account.protocol.parseObject
import com.hongguo.api.service.AppSource
import com.hongguo.api.service.PlaybackDevice
import java.io.InterruptedIOException
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

/**
 * 红果 App 7.4.9.32 接口公共约定（`APP_API_DELIVERY.md` §2）。
 *
 * 本项目只接入三块匿名可用的页面级/搜索接口：§6 搜索、§13.2 榜单、§13.4 分类筛选。
 * 所有请求复用项目自身的签名栈：注册匿名身份 [PlaybackDevice.recommendation] +
 * [AppSource.signApp]（PureSign 生成 `x-gorgon`/`x-argus`/`x-ladon`）。
 *
 * 注意文档 §14.3 的实测结论：缺签名时 App 端表现为 **HTTP 200 + 空 body**（静默拦截），
 * 而不是 HTTP 444，因此空白响应必须报错而不是当成“无数据”。
 */
internal object AppProtocol {
    /** 文档 §2.2 实测版本。 */
    const val VERSION_CODE = "74932"
    const val VERSION_NAME = "7.4.9.32"

    const val API_HOST = "api5-normal-sinfonlinea.fqnovel.com"
    const val JSON = "application/json; charset=utf-8"

    /** 榜单/搜索响应可达数百 KB（榜单首屏 228 KB），2 MiB 的账号上限不够。 */
    const val RESPONSE_LIMIT = 16 * 1024 * 1024
}

/** 一次 App 接口调用的原始结果：解析后的 JSON 与响应头。 */
internal class AppWireReply(val json: JSONObject, val headers: Headers)

/** 业务接口统一校验 `code == 0`；错误文案只含本地提示与错误码，不回显响应正文。 */
internal fun JSONObject.requireOk(): JSONObject {
    val code = optInt("code", 0)
    if (code != 0) {
        throw AccountProtocolException("红果接口暂不可用（错误码 $code），请稍后重试", code, businessRefusal = true)
    }
    return this
}

internal fun JSONObject.objData(): JSONObject = optJSONObject("data") ?: JSONObject()
internal fun JSONObject.arrData(): JSONArray = optJSONArray("data") ?: JSONArray()

/**
 * App 接口传输层：主机轮换、签名、公共 query、登录态注入与响应解析。
 *
 * [credentials] 为 null 时以匿名身份请求（`user_is_login=0`）；带登录态时透传 Cookie，
 * 让服务端返回登录用户视角的结果。
 */
internal class AppApiClient(
    http: OkHttpClient,
    private val hosts: List<HttpUrl>,
    private val identities: () -> PlaybackDevice.Identity? = PlaybackDevice::recommendation,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val transport = ProtocolTransport(http)

    fun cancelAll() = transport.cancelAll()

    fun get(
        path: String,
        params: Map<String, String> = emptyMap(),
        credentials: AccountCredentials? = null,
    ): JSONObject = execute(path, params, null, credentials).json

    fun postJson(
        path: String,
        body: JSONObject,
        params: Map<String, String> = emptyMap(),
        credentials: AccountCredentials? = null,
    ): JSONObject = execute(path, params, body.toString().toByteArray(Charsets.UTF_8), credentials).json

    private fun execute(
        path: String,
        params: Map<String, String>,
        body: ByteArray?,
        credentials: AccountCredentials?,
    ): AppWireReply {
        val identity = identities()
            ?: throw AccountProtocolException("设备身份尚未就绪，请稍后重试", networkFailure = true)
        var failure: AccountProtocolException? = null
        for (host in hosts) {
            if (Thread.currentThread().isInterrupted) throw InterruptedIOException("接口请求已取消")
            val request = buildRequest(host, path, params, body, identity, credentials)
            try {
                return transport.execute(request) { response ->
                    AppWireReply(parseObject(cloudResponse(response, AppProtocol.RESPONSE_LIMIT)), response.headers)
                }
            } catch (cancelled: InterruptedIOException) {
                throw cancelled
            } catch (error: AccountProtocolException) {
                // 业务拒绝（code != 0 / 401）不换主机重放；网络、空响应、5xx 才尝试下一个域名。
                if (error.businessRefusal || error.requiresLogin) throw error
                failure = error
            }
        }
        throw (failure ?: AccountProtocolException("红果接口暂时不可用，请稍后重试", networkFailure = true))
    }

    private fun buildRequest(
        host: HttpUrl,
        path: String,
        params: Map<String, String>,
        body: ByteArray?,
        identity: PlaybackDevice.Identity,
        credentials: AccountCredentials?,
    ): Request {
        val base = host.toString().trimEnd('/') + path
        val cookie = credentials?.let { appRequestCookie(it) } ?: identity.cookie
        val signed = AppSource.signApp(base, identity, params, body, cookie, clock(),
            AppProtocol.VERSION_CODE, AppProtocol.VERSION_NAME)
        val builder = Request.Builder().url(signed.url)
        signed.headers.forEach { (name, value) -> builder.header(name, value) }
        credentials?.device?.get("x_tt_token")?.takeIf { it.isNotBlank() }?.let { builder.header("x-tt-token", it) }
        if (body != null) {
            builder.header("Content-Type", AppProtocol.JSON)
            builder.post(body.toRequestBody(AppProtocol.JSON.toMediaType()).oneShot())
        } else {
            builder.get()
        }
        return builder.build()
    }

    companion object {
        /** §2.1 业务域名（实测可用，按文档顺序 fallback）。 */
        val BUSINESS_HOSTS: List<HttpUrl> = listOf(
            "https://${AppProtocol.API_HOST}",
            "https://api5-normal-hl.fqnovel.com",
            "https://api5-normal-lf.fqnovel.com",
        ).map { it.toHttpUrl() }
    }
}
