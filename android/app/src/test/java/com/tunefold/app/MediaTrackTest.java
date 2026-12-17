package com.tunefold.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** Duration units and durable metadata completion. */
public class MediaTrackTest {

    @Test public void durationsConvertFromSecondsAndNanosToMilliseconds() {
        assertEquals(213_000L, MediaTrack.durationMs(213L, 0L));
        assertEquals(213_500L, MediaTrack.durationMs(213L, 500_000_000L));
        assertEquals(1L, MediaTrack.durationMs(0L, 1_000_000L));
    }

    @Test public void missingOrZeroDurationsAreUnknown() {
        assertEquals(MediaTrack.UNKNOWN_DURATION, MediaTrack.durationMs(-1L, 0L));
        assertEquals(MediaTrack.UNKNOWN_DURATION, MediaTrack.durationMs(0L, 0L));
        assertEquals(MediaTrack.UNKNOWN_DURATION, MediaTrack.durationMs(0L, 500_000L));
        assertEquals(MediaTrack.UNKNOWN_DURATION, MediaTrack.durationMs(1L, -1L));
    }

    @Test public void constructorNormalisesNonPositiveDurations() {
        MediaTrack zero = new MediaTrack("YouTube", "a", "Title", "", "", "", "artist",
                0L, "", "", "{}");
        MediaTrack negative = new MediaTrack("YouTube", "b", "Title", "", "", "", "artist",
                -5L, "", "", "{}");
        assertEquals(MediaTrack.UNKNOWN_DURATION, zero.durationMs);
        assertEquals(MediaTrack.UNKNOWN_DURATION, negative.durationMs);
        assertTrue(!zero.hasDuration());
    }

    @Test public void fallbacksFillOnlyMissingFields() {
        MediaTrack sparse = new MediaTrack("YouTube", "a", "Title", "", "", "", "artist",
                -1L, "", "", "{}");
        MediaTrack completed = sparse.withFallbacks(
                "Remembered Artist", "Remembered Album", 213_000L,
                "https://img.example/a.jpg", "https://video.example/a");

        assertEquals("Title", completed.title);
        assertEquals("Remembered Artist", completed.artist);
        assertEquals("Remembered Album", completed.album);
        assertEquals(213_000L, completed.durationMs);
        assertEquals("https://img.example/a.jpg", completed.thumbnail);
        assertEquals("https://video.example/a", completed.providerUrl);
        assertEquals("a", completed.providerId);
    }

    @Test public void knownFieldsAreNeverReplacedByRememberedOnes() {
        MediaTrack fresh = new MediaTrack("YouTube", "a", "Fresh", "Fresh Artist", "", "Fresh Album",
                "artist", 100_000L, "https://img.example/fresh.jpg",
                "https://video.example/fresh", "{}");
        MediaTrack same = fresh.withFallbacks("Old Artist", "Old Album", 900_000L,
                "https://img.example/old.jpg", "https://video.example/old");

        assertSame(fresh, same);
    }

    @Test public void channelFallbackStaysAChannel() {
        MediaTrack video = new MediaTrack("YouTube", "a", "Video", "", "", "", "channel",
                -1L, "", "", "{}");
        MediaTrack completed = video.withFallbacks("Channel Name", null, -1L, null, null);

        assertEquals("Channel Name", completed.channel);
        assertEquals("", completed.artist);
    }

    @Test public void completedCopyKeepsTheDecodedArtworkPath() {
        MediaTrack sparse = new MediaTrack("YouTube", "a", "Title", "", "", "", "artist",
                -1L, "", "", "{}");
        sparse.artworkCachePath = "/cache/a.bin";
        MediaTrack completed = sparse.withFallbacks(null, null, 213_000L, null, null);
        assertEquals("/cache/a.bin", completed.artworkCachePath);
    }
}
