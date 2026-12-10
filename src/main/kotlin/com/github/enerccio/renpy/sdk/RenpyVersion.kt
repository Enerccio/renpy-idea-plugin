package com.github.enerccio.renpy.sdk

/** Numeric dotted version, compared part by part (`8.10.0` > `8.9.9`). */
data class RenpyVersion(val text: String) : Comparable<RenpyVersion> {
    private val parts: List<Int> = text.split('.').map { it.toIntOrNull() ?: 0 }

    val major: Int get() = parts.firstOrNull() ?: 0

    override fun compareTo(other: RenpyVersion): Int {
        for (i in 0 until maxOf(parts.size, other.parts.size)) {
            val c = (parts.getOrNull(i) ?: 0).compareTo(other.parts.getOrNull(i) ?: 0)
            if (c != 0) return c
        }
        return 0
    }

    override fun toString(): String = text

    companion object {
        val COMPARATOR: Comparator<String> = Comparator { a, b -> RenpyVersion(a).compareTo(RenpyVersion(b)) }
    }
}
