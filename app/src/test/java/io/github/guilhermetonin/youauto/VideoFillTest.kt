package io.github.guilhermetonin.youauto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** FILL-01, 04..06 and ASPECT-01..09 (spec video-fill). */
class VideoFillTest {
    @Test
    fun `ASPECT-05 the saved aspect applies`() {
        assertEquals("cover", choice(MemoryPrefs().apply { map["aspect"] = "cover" }, ASPECT))
        assertEquals("fill", choice(MemoryPrefs().apply { map["aspect"] = "fill" }, ASPECT))
    }

    @Test
    fun `ASPECT-06 options are Fit blurred, Fit, Fill, Stretch in order`() {
        assertEquals(R.string.aspect_title, ASPECT.title)
        assertEquals(
            listOf(
                "blur" to R.string.aspect_fit_blur,
                "contain" to R.string.aspect_fit,
                "cover" to R.string.aspect_fill,
                "fill" to R.string.aspect_stretch,
            ),
            ASPECT.options.toList(),
        )
        assertTrue(ASPECT in CHOICES)
    }

    @Test
    fun `ASPECT-07 default on a fresh install is blur (fit with blurred background)`() {
        assertEquals("blur", choice(MemoryPrefs(), ASPECT))
        assertEquals("contain", videoAspectFitCss("blur"))
        assertTrue(backdropEnabled("blur"))
        assertEquals(false, backdropEnabled("contain"))
        assertEquals(false, backdropEnabled("cover"))
        assertEquals(false, backdropEnabled("fill"))
    }

    @Test
    fun `ASPECT-08 invalid stored aspect reads as the default`() {
        assertEquals("blur", choice(MemoryPrefs().apply { map["aspect"] = "stretch" }, ASPECT))
        assertEquals("contain", videoAspectFitCss("invalid"))
    }

    @Test
    fun `ASPECT-01 the button cycles blur contain cover fill blur from the default`() {
        val prefs = MemoryPrefs()
        assertEquals(listOf("contain", "cover", "fill", "blur"), (1..4).map { nextAspect(prefs) })
        // The cycle starts from the saved value.
        assertEquals("cover", nextAspect(MemoryPrefs().apply { map["aspect"] = "contain" }))
    }

    @Test
    fun `ASPECT-04 the button pick is saved as the default`() {
        val prefs = MemoryPrefs()
        nextAspect(prefs)
        assertEquals(mapOf<String, Any?>("aspect" to "contain"), prefs.map)
        assertEquals("contain", choice(prefs, ASPECT))
    }

    @Test
    fun `FIT-01 videoFitGeometry centers horizontal, vertical, square, and Coolwalk split sizes without crop`() {
        // 16:9 video on 800x480 screen -> top/bottom bars, centered vertically
        val h = videoFitGeometry(800, 480, 1920, 1080)
        assertEquals(VideoFitRect(0, 15, 800, 450, hasSideBars = false, hasTopBottomBars = true), h)

        // 9:16 vertical video (Shorts) on 1280x720 -> side bars, centered horizontally
        val v = videoFitGeometry(1280, 720, 1080, 1920)
        assertEquals(VideoFitRect(437, 0, 405, 720, hasSideBars = true, hasTopBottomBars = false), v)

        // 1:1 square video on 800x480 -> side bars, centered horizontally
        val sq = videoFitGeometry(800, 480, 1000, 1000)
        assertEquals(VideoFitRect(160, 0, 480, 480, hasSideBars = true, hasTopBottomBars = false), sq)

        // Exact aspect ratio match (16:9 on 1280x720) -> zero bars
        val exact = videoFitGeometry(1280, 720, 1920, 1080)
        assertEquals(VideoFitRect(0, 0, 1280, 720, hasSideBars = false, hasTopBottomBars = false), exact)

        // Coolwalk split tile (468x372) with 16:9 video -> centered, letterboxed, no crop
        val split = videoFitGeometry(468, 372, 1920, 1080)
        assertEquals(VideoFitRect(0, 54, 468, 263, hasSideBars = false, hasTopBottomBars = true), split)

        // Ultra-wide 21:9 video on 1280x720 -> top/bottom bars
        val ultra = videoFitGeometry(1280, 720, 2520, 1080)
        assertTrue(ultra.hasTopBottomBars)
        assertEquals(0, ultra.left)
        assertEquals(1280, ultra.width)
        assertEquals((720 - ultra.height) / 2, ultra.top)
    }

    @Test
    fun `FIT-02 backdropThumbUrl strictly validates YouTube video IDs`() {
        assertEquals("https://i.ytimg.com/vi/dQw4w9WgXcQ/hqdefault.jpg", backdropThumbUrl("dQw4w9WgXcQ"))
        assertEquals(null, backdropThumbUrl("../evil"))
        assertEquals(null, backdropThumbUrl("short"))
        assertEquals(null, backdropThumbUrl(null))
    }

    // Rects measured on the DHU (surface 800x400), as left, top, right, bottom.
    @Test
    fun `FILL-01 margins and hidden strips are covered`() {
        assertEquals(listOf(0, 0, 800, 400), webViewBounds(800, 400, listOf(12, 12, 788, 388)))
    }

    @Test
    fun `FILL-04 shown action strips do not shrink the page`() {
        assertEquals(listOf(0, 0, 800, 400), webViewBounds(800, 400, listOf(12, 88, 712, 388)))
    }

    @Test
    fun `FILL-05 a media card beside the app limits the page`() {
        assertEquals(listOf(0, 0, 464, 400), webViewBounds(800, 400, listOf(22, 34, 464, 376)))
        // Card on the left or at the bottom, the same rule.
        assertEquals(listOf(336, 0, 800, 400), webViewBounds(800, 400, listOf(336, 12, 788, 388)))
        assertEquals(listOf(0, 0, 800, 200), webViewBounds(800, 400, listOf(12, 12, 788, 200)))
        assertEquals(listOf(0, 300, 800, 400), webViewBounds(800, 400, listOf(12, 300, 788, 388)))
        // The cut is a third of the surface: 266 of 800 is covered, 267 limits the page.
        assertEquals(listOf(0, 0, 800, 400), webViewBounds(800, 400, listOf(266, 12, 534, 388)))
        assertEquals(listOf(267, 0, 800, 400), webViewBounds(800, 400, listOf(267, 12, 788, 388)))
        assertEquals(listOf(0, 0, 533, 400), webViewBounds(800, 400, listOf(12, 12, 533, 388)))
        assertEquals(listOf(0, 0, 800, 133), webViewBounds(800, 400, listOf(12, 12, 788, 133)))
    }

    @Test
    fun `FILL-06 no visible area yet fills the surface`() {
        assertEquals(listOf(0, 0, 800, 400), webViewBounds(800, 400, null))
    }

    @Test
    fun `FILL-07 an empty inverted or stale area fills the surface`() {
        assertEquals(listOf(0, 0, 800, 400), webViewBounds(800, 400, listOf(0, 0, 0, 0)))
        assertEquals(listOf(0, 0, 800, 400), webViewBounds(800, 400, listOf(500, 12, 300, 388)))
        // Left-card rect from an 800-wide surface after a rebuild to 300 wide.
        assertEquals(listOf(0, 0, 300, 400), webViewBounds(300, 400, listOf(336, 12, 788, 388)))
    }
}
