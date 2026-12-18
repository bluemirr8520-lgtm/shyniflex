package io.mirr.shynigsy.data

import okhttp3.Dispatcher
import okhttp3.OkHttpClient

/** The API normally contacts the same host just before Exo opens the first byte range.
 * Keep TLS and idle sockets, never copy per-account client state into a player. */
internal object MediaHttpTransport {
    private val base by lazy { OkHttpClient.Builder().followRedirects(false).followSslRedirects(false).build() }

    fun newBuilder(): OkHttpClient.Builder = base.newBuilder().dispatcher(Dispatcher())
}
