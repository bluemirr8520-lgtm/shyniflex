package io.mirr.shynigsy.data

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

class CastGenderTest {
    private val client = ShyniClient("https://synthetic.example", "synthetic-account", deviceId = "synthetic-device")

    @Test fun readExplicitLabelsAndOnlyTmdbNumbering() {
        val values = listOf(
            JSONObject().put("gender", " FEMALE ") to CastGender.FEMALE,
            JSONObject().put("sex", "M") to CastGender.MALE,
            JSONObject().put("gender_ko", "여성") to CastGender.FEMALE,
            JSONObject().put("성별", "남자") to CastGender.MALE,
            JSONObject().put("tmdb_gender", 1) to CastGender.FEMALE,
            JSONObject().put("tmdbGender", "2") to CastGender.MALE,
            JSONObject().put("gender", 1) to CastGender.UNKNOWN,
            JSONObject().put("sex", 2) to CastGender.UNKNOWN,
            JSONObject().put("gender", "female").put("sex", "male") to CastGender.UNKNOWN,
            JSONObject().put("gender", "nonbinary") to CastGender.UNKNOWN,
            JSONObject().put("gender", JSONObject.NULL) to CastGender.UNKNOWN,
            JSONObject().put("id", 1).put("name", "남자").put("role", "여성") to CastGender.UNKNOWN,
        )
        for ((row, expected) in values) assertEquals(expected, row.castGender())
    }

    @Test fun shyniKeepsTranslatedCardAndOnlyJoinsExplicitIdentities() {
        val detail = JSONObject("""{
          "metadata_sections":[{"presentation":"person_row","items":[
            {"title":"번역 이름","action":{"type":"open_person","value":"71"}},
            {"title":"별칭","action":{"type":"actor_ppkey","value":"actor-72"}},
            {"title":"동일 이름"},
            {"title":"표시 이름","gender":"여성"}
          ]}],
          "extra":{"actors":[
            {"name":"Original","tmdb_id":71,"gender":1},
            {"name":"Other","tmdb_id":72,"ppkey":"actor-72","gender":2},
            {"name":"동일 이름","tmdb_id":73,"gender":1}
          ]}
        }""")
        val cast = client.parseCastMembers(detail)
        assertEquals(listOf(CastGender.FEMALE, CastGender.MALE, CastGender.UNKNOWN, CastGender.FEMALE),
            cast.map { it.gender })
        assertEquals("번역 이름", cast.first().name)
        assertEquals("tmdb:71", cast.first().key)
        assertEquals("ppkey:actor-72", cast[1].key)
    }

    @Test fun contradictoryDuplicateCreditsAndUnsupportedValuesStayUnknown() {
        val rows = JSONArray("""[
            {"name":"One","tmdb_id":77,"gender":1},
            {"name":"One","tmdb_id":77,"gender":2},
            {"name":"Two","tmdb_id":78,"gender":3},
            {"name":"Three","tmdb_id":79,"gender":0},
            {"name":"Four","gender":2}
        ]""")
        val members = client.parseCastMembers(JSONObject().put("extra", JSONObject().put("actors", rows)))
        assertEquals(List(4) { CastGender.UNKNOWN }, members.map { it.gender })
    }
}
