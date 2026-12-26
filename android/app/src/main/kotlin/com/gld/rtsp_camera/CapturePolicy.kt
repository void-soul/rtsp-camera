package com.gld.rtsp_camera

/** A normal preview session cannot use constrained high-speed configurations. */
internal object CapturePolicy {
    fun rates(advertised: List<Int>, minDurationNs: Long): List<Int> {
        if (minDurationNs < 0) return emptyList()
        return advertised.filter { fps ->
            // Allow 59.94 and 29.97, but do not infer 60/120 from missing duration metadata.
            fps > 0 && if (minDurationNs == 0L) fps <= 30 else minDurationNs * fps <= 1_002_000_000L
        }.distinct().sorted()
    }

    fun fallback(rates: List<Int>, requested: Int): Int? =
        rates.filter { it <= requested }.maxOrNull() ?: rates.minOrNull()

    fun validShutter(speed: Int, fps: Int, minNs: Long, maxNs: Long): Boolean =
        speed >= fps && speed > 0 && 1_000_000_000L / speed in minNs..maxNs
}

internal object StreamPaths {
    private val valid = Regex("""/[a-zA-Z0-9._~-]+(?:/[a-zA-Z0-9._~-]+)*""")
    fun normalize(text: String): String? {
        val path = "/" + text.trim().trim('/')
        return path.takeIf { it.length <= 128 && valid.matches(it) && it.split('/').none { p -> p == "." || p == ".." } }
    }

    fun distinct(main: String, preview: String): Boolean =
        main != preview && main != "$preview/track0" &&
            preview != "$main/track0" && preview != "$main/track1"
}
