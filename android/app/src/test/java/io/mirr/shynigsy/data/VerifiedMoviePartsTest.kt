package io.mirr.shynigsy.data

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class VerifiedMoviePartsTest {
    private fun movie(parts: String) = JSONObject("""{"id":23,"library_view_id":9,
        "view_item_id":601,"parts":$parts}""")
    private fun verify(row: JSONObject, current: Int = 90) = verifiedMovieParts(row, 9, 601, 23, current)

    @Test fun orderedPartsAreBoundWithoutPrivatePaths() {
        val row = movie("""[{"part_id":91,"part_index":2},{"part_id":90,"part_index":1}]""")
        val parts = requireNotNull(verify(row))
        assertEquals(listOf(90, 91), parts.partIds)
        assertEquals(91, parts.nextAfter(90))
        assertNull(parts.nextAfter(91))
        assertNull(parts.nextAfter(99))
    }

    @Test fun rejectsConflictingIdentityOrParts() {
        val correct = """[{"part_id":90,"part_index":1},{"part_id":91,"part_index":2}]"""
        assertNull(verify(movie(correct).put("view_item_id", 602)))
        assertNull(verify(movie(correct).put("library_view_id", 10)))
        assertNull(verify(movie(correct).put("id", 24)))
        assertNull(verify(movie(correct), current = 99))
        assertNull(verify(movie("""[{"part_id":90,"part_index":1},{"part_id":91,"part_index":3}]""")))
        assertNull(verify(movie("""[{"part_id":90,"part_index":1},{"part_id":91,"part_index":1}]""")))
        assertNull(verify(movie("""[{"part_id":90,"part_index":1},{"part_id":90,"part_index":2}]""")))
        assertNull(verify(movie("""[{"part_id":90,"part_index":1},{"part_id":91,"part_index":2,"metadata_item_id":24}]""")))
        assertNull(verify(movie("""[{"part_id":90,"part_index":1},null]""")))
    }

    @Test fun singleFileIsConfirmedButHasNoNextPart() {
        assertNull(requireNotNull(verify(movie("""[{"part_id":90,"part_index":1}]"""))).nextAfter(90))
        assertNull(requireNotNull(verify(movie("""[{"part_id":90}]"""))).nextAfter(90))
    }
    @Test fun progressRevisionDistinguishesMissingChangedAndUnknownHistory() {
        val empty = JSONObject("""{"items":[]}""")
        val missing = requireNotNull(multipartProgressRevision(empty, 23))
        assertEquals(64, missing.length)
        val row = JSONObject("""{"items":[{"metadata_item_id":23,"part_id":90,"position_ms":1000,
            "completed":false,"last_played_at":"2026-11-30T00:00:00Z"}]}""")
        val first = requireNotNull(multipartProgressRevision(row, 23))
        assertNotEquals(missing, first)
        row.getJSONArray("items").getJSONObject(0).put("position_ms", 2000)
        assertNotEquals(first, multipartProgressRevision(row, 23))
        row.getJSONArray("items").getJSONObject(0).put("library_view_id", 10)
        assertNull(multipartProgressRevision(row, 23, 9, 601))
        assertNull(multipartProgressRevision(JSONObject("{}"), 23))
        row.getJSONArray("items").getJSONObject(0).remove("last_played_at")
        assertNull(multipartProgressRevision(row, 23))
    }

    @Test fun progressIsLocalUntilThePartIsVerifiedAndIsNotIntermediate() {
        val parts = VerifiedMovieParts(listOf(90, 91))
        assertTrue(movieProgressLocalOnly(true, null, 90))
        assertTrue(movieProgressLocalOnly(true, parts, 90))
        assertTrue(movieProgressLocalOnly(true, parts, 99))
        assertFalse(movieProgressLocalOnly(true, parts, 91))
        assertTrue(movieProgressLocalOnly(true, parts, 91, automaticResume = true, resumeConfirmed = false))
        assertFalse(movieProgressLocalOnly(true, parts, 91, automaticResume = true, resumeConfirmed = true))
        assertFalse(movieProgressLocalOnly(true, VerifiedMovieParts(listOf(90)), 90))
        assertFalse(movieProgressLocalOnly(true, VerifiedMovieParts(listOf(90)), 90,
            automaticResume = true, resumeConfirmed = false))
        assertFalse(movieProgressLocalOnly(false, null, 90))
    }
}
