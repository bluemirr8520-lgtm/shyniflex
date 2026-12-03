package io.mirr.shynigsy.data

/** HTTP failures keep their status separate from transport exceptions. */
internal interface HttpStatusFailure {
    val httpStatus: Int
}
