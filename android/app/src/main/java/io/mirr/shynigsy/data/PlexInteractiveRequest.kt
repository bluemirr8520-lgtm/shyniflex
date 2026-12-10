package io.mirr.shynigsy.data

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Foreground reads share the existing preparation slots instead of waiting behind catalog refreshes. */
internal object PlexInteractiveRequest : AbstractCoroutineContextElement(Key) {
    object Key : CoroutineContext.Key<PlexInteractiveRequest>
}
