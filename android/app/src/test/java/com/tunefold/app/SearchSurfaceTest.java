package com.tunefold.app;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

/** The pure URL classification behind the search field. */
public class SearchSurfaceTest {

    @Test public void playlistUrlsYieldTheirListId() {
        assertEquals("PL123",
                SearchSurface.playlistIdFromUrl("https://www.youtube.com/playlist?list=PL123"));
        assertEquals("PL123",
                SearchSurface.playlistIdFromUrl(
                        "https://music.youtube.com/playlist?list=PL123&si=share"));
        assertEquals("PL123",
                SearchSurface.playlistIdFromUrl("https://youtube.com/watch?list=PL123"));
    }

    /** A video inside a list is still a request to play that video. */
    @Test public void videoUrlsDoNotBecomePlaylistOpenings() {
        assertNull(SearchSurface.playlistIdFromUrl(
                "https://www.youtube.com/watch?v=abc123&list=PL123"));
        assertNull(SearchSurface.playlistIdFromUrl(
                "https://www.youtube.com/watch?v=abc123"));
        assertNull(SearchSurface.playlistIdFromUrl("https://youtu.be/abc123?list=PL123"));
    }

    @Test public void aListParameterAloneIsStillAUrl() {
        // Not a URL at all: it must remain a search for those words.
        assertNull(SearchSurface.playlistIdFromUrl("playlist?list=PL123"));
        assertNull(SearchSurface.playlistIdFromUrl("how to share a list=PL123"));
    }

    @Test public void emptyListIdsAreRejected() {
        assertNull(SearchSurface.playlistIdFromUrl(
                "https://www.youtube.com/playlist?list="));
        assertNull(SearchSurface.playlistIdFromUrl(
                "https://www.youtube.com/playlist?list=&si=share"));
    }
}
