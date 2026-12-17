package com.tunefold.app;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;

/** Album totals must be formatted by the shared formatter and never under-report. */
public class AlbumDetailTest {

    @Test public void summaryUsesTheSharedFormatter() {
        assertEquals("2 songs · 3:33",
                AlbumDetailSurface.summary(Arrays.asList(
                        TestTracks.of("YouTube", "a", "A", 93_000L),
                        TestTracks.of("YouTube", "b", "B", 120_000L))));
    }

    @Test public void summaryIncludesHours() {
        assertEquals("1 songs · 1:00:01",
                AlbumDetailSurface.summary(Collections.singletonList(
                        TestTracks.of("YouTube", "a", "A", 3_601_000L))));
    }

    @Test public void partialOrUnknownDurationsNeverClaimATotal() {
        assertEquals("2 songs",
                AlbumDetailSurface.summary(Arrays.asList(
                        TestTracks.of("YouTube", "a", "A", 93_000L),
                        TestTracks.of("YouTube", "b", "B", -1L))));
        assertEquals("1 songs",
                AlbumDetailSurface.summary(Collections.singletonList(
                        TestTracks.of("YouTube", "a", "A", 0L))));
    }

    @Test public void emptyAlbumReadsZeroSongs() {
        assertEquals("0 songs", AlbumDetailSurface.summary(Collections.emptyList()));
        assertEquals("0 songs", AlbumDetailSurface.summary(null));
    }
}
