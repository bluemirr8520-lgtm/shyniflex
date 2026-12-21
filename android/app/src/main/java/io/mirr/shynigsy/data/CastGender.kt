package io.mirr.shynigsy.data

import org.json.JSONObject

enum class CastGender { MALE, FEMALE, UNKNOWN }

private val genderFields = arrayOf("gender", "sex", "gender_ko", "genderKo", "gender_label", "genderLabel",
    "person_gender", "personGender", "actor_gender", "actorGender", "성별", "tmdb_gender", "tmdbGender")

/** Only the person's own fields qualify. A generic provider's numeric codes are ambiguous. */
internal fun JSONObject.castGender(tmdbPerson: Boolean = false): CastGender {
    var result = CastGender.UNKNOWN
    for (key in genderFields) {
        val value = opt(key)?.toString()?.trim()?.lowercase() ?: continue
        val gender = when (value) {
            "male", "man", "m", "남성", "남자", "남", "男" -> CastGender.MALE
            "female", "woman", "f", "여성", "여자", "여", "女" -> CastGender.FEMALE
            "1", "2" -> {
                if (key != "tmdb_gender" && key != "tmdbGender" && !(key == "gender" && tmdbPerson)) continue
                if (value == "1") CastGender.FEMALE else CastGender.MALE
            }
            else -> continue
        }
        if (result != CastGender.UNKNOWN && result != gender) return CastGender.UNKNOWN
        result = gender
    }
    return result
}

/** Preserve the displayed card and its selection key. Never join people by translated name or role. */
internal fun List<CastMember>.withCastGenders(extra: List<CastMember> = emptyList()): List<CastMember> {
    if (none { it.gender != CastGender.UNKNOWN } && extra.none { it.gender != CastGender.UNKNOWN }) return this
    val people = this + extra
    fun unique(rows: List<CastMember>): CastGender = rows.map { it.gender }
        .filterNot { it == CastGender.UNKNOWN }.distinct().singleOrNull() ?: CastGender.UNKNOWN
    val byTmdb = people.filter { it.tmdbId != null }.groupBy { it.tmdbId }.mapValues { (_, rows) ->
        if (rows.mapNotNull { it.ppkey }.distinct().size > 1) CastGender.UNKNOWN else unique(rows)
    }
    val byKey = people.filter { it.ppkey != null }.groupBy { it.ppkey }.mapValues { (_, rows) ->
        if (rows.mapNotNull { it.tmdbId }.distinct().size > 1) CastGender.UNKNOWN else unique(rows)
    }
    return map { member ->
        val known = byTmdb[member.tmdbId] ?: byKey[member.ppkey] ?: return@map member
        if (known == member.gender) member else member.copy(gender = known)
    }
}
