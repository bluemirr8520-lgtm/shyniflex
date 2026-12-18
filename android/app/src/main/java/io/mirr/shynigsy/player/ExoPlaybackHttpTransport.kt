package io.mirr.shynigsy.player

import okhttp3.Authenticator
import okhttp3.CookieJar
import okhttp3.OkHttpClient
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
}
