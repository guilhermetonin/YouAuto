package io.github.guilhermetonin.youauto

import java.util.concurrent.Executor

/**
 * SponsorBlock: fetches a new video's segments once on the bounded I/O executor, then jumps each one as playback
 * enters it ([onSkip] gets the segment's end, in seconds). A seek back into a segment already jumped plays it.
 */
internal class SponsorSkip(
    private val main: Executor,
    private val io: Executor = AppExecutors.io,
    private val onSkip: (Double) -> Unit,
) {
    // Segments of video [id], and those already jumped.
    private var id = ""
    private var segments: List<Pair<Double, Double>> = emptyList()
    private val skipped = mutableSetOf<Pair<Double, Double>>()

    /** The URL's video [videoId] is at [seconds]. */
    fun onTime(videoId: String, seconds: Int) {
        if (videoId != id) {
            id = videoId
            segments = emptyList()
            skipped.clear()
            val epoch = SessionManager.currentEpoch()
            runCatching {
                io.execute {
                    if (!SessionManager.isCurrent(epoch)) return@execute
                    // 404 means no segments for that prefix: the same empty list as a failure.
                    val segs = runCatching {
                        val body = SecureHttp.getText(
                            url = sponsorUrl(videoId),
                            isAllowed = UrlPolicy::isAllowedSponsorBlockUrl,
                            maxBytes = 512 * 1024,
                        )
                        parseSegments(body, videoId)
                    }.getOrDefault(emptyList())
                    main.execute { if (SessionManager.isCurrent(epoch) && id == videoId) segments = segs }
                }
            }
            return
        }
        val seg = segmentAt(segments, seconds) ?: return
        if (!skipped.add(seg)) return
        onSkip(seg.second)
    }

    fun reset() {
        id = ""
        segments = emptyList()
        skipped.clear()
    }
}
