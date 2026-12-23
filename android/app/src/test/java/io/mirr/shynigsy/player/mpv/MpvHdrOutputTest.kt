package io.mirr.shynigsy.player.mpv

import org.junit.Assert.*
import org.junit.Test

class MpvHdrOutputTest {
    private val base = mapOf("android-surface-colorspace" to "auto", "egl-output-format" to "auto",
        "target-trc" to "auto", "target-prim" to "auto")

    @Test fun recreatesOnlyWhenTransferChangesAndRestoresOriginals() {
        val options = base.toMutableMap()
        val writes = mutableListOf<Pair<String, String>>()
        val output = MpvHdrOutput(options::get) { k, v -> writes += k to v; options[k] = v; true }
        output.update("bt.1886", "bt.709", { null }, true)
        output.update("hlg", "bt.2020", { null }, true)
        output.update("pq", null, { null }, true)
        output.update("pq", "bt.709", { null }, true)
        assertTrue(writes.isEmpty())
        output.update("pq", "bt.2020", { "rgba16f" }, true)
        assertTrue(output.active)
        assertEquals("vo" to "null", writes.first())
        assertEquals("vo" to "gpu", writes.last())
        val count = writes.size
        output.update(null, null, { null }, true)
        output.update("pq", "bt.2020", { "rgba16f" }, true)
        assertEquals(count, writes.size)
        output.update("bt.1886", "bt.709", { null }, true)
        assertFalse(output.active)
        base.forEach { (k, v) -> assertEquals(v, options[k]) }
        output.update("pq", "bt.2020", { "rgb10_a2" }, true)
        assertTrue(output.active)
    }

    @Test fun stockRuntimeOrPartialConfigurationKeepsStandardOutput() {
        val stock = MpvHdrOutput({ null }) { _, _ -> error("Unsupported runtime was changed") }
        stock.update("pq", "bt.2020", { "rgba16f" }, true)
        val options = base.toMutableMap()
        val output = MpvHdrOutput(options::get) { k, v ->
            if (v == "rgba16f") false else { options[k] = v; true }
        }
        output.update("pq", "bt.2020", { "rgba16f" }, true)
        assertFalse(output.active)
        assertEquals(base + ("vo" to "gpu"), options)
        output.update("pq", "bt.2020", { error("Retried rejected surface") }, true)
    }
}
