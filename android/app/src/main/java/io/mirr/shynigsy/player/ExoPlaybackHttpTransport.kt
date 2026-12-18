package io.mirr.shynigsy.player

import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.okhttp.OkHttpDataSource
import okhttp3.Authenticator
import okhttp3.CookieJar
import okhttp3.OkHttpClient
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.util.concurrent.TimeUnit

/** Reuse sockets/TLS across Exo sources without retaining an account or request headers. */
internal object ExoPlaybackHttpTransport {
    // Each source still owns its OkHttpDataSource.Factory and scoped headers. Cancelling
    // that source cancels its Call; it must never shut down this shared dispatcher/pool.
    val client: OkHttpClient by lazy {
        io.mirr.shynigsy.data.MediaHttpTransport.newBuilder()
            .cookieJar(CookieJar.NO_COOKIES)
            .authenticator(Authenticator.NONE)
            .proxyAuthenticator(Authenticator.NONE)
            .followRedirects(false)
            .followSslRedirects(false)
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .build()
    }

    /** Provider credentials belong only to the negotiated byte origin, never a subtitle/server URL. */
    fun scopedFactory(sourceUrl: String, headers: Map<String, String>): DataSource.Factory = DataSource.Factory {
        val delegate = OkHttpDataSource.Factory(client).createDataSource()
        object : DataSource by delegate {
            override fun getResponseHeaders(): Map<String, List<String>> = delegate.responseHeaders
            override fun open(dataSpec: DataSpec): Long {
                delegate.clearAllRequestProperties()
                scopedPlaybackHeaders(sourceUrl, dataSpec.uri.toString(), headers).forEach(delegate::setRequestProperty)
                return delegate.open(dataSpec)
            }
        }
    }
}

internal fun scopedPlaybackHeaders(sourceUrl: String, requestUrl: String, headers: Map<String, String>): Map<String, String> {
    val source = sourceUrl.toHttpUrlOrNull() ?: return emptyMap()
    val request = requestUrl.toHttpUrlOrNull() ?: return emptyMap()
    return if (source.scheme == request.scheme && source.host == request.host && source.port == request.port)
        headers else emptyMap()
}
