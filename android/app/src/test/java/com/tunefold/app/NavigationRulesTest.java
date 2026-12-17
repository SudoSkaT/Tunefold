package com.tunefold.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * The rules the new surfaces are built on, tested where they are pure.
 *
 * <p>Each of these decides something a person would describe as "obviously right", and
 * each of them is a line of code that can be wrong without anything looking wrong on
 * screen: which of the four states a section is in, whether a query is a stream or a
 * search, where a scroll may legally stop, and how much of a library the app is
 * willing to describe at once.
 */
public class NavigationRulesTest {

    // ------------------------------------------------------------ scroll host

    /** The offset cannot go above the content, ever, whatever asked for it. */
    @Test public void scrollStopsAtTheContent() {
        assertEquals(0, ScrollHost.clampScroll(-500, 1200));
        assertEquals(1200, ScrollHost.clampScroll(9999, 1200));
        assertEquals(600, ScrollHost.clampScroll(600, 1200));
    }

    /** Content that fits needs no scrolling at all, and a negative range is nothing. */
    @Test public void contentThatFitsCannotScroll() {
        assertEquals(0, ScrollHost.clampScroll(50, 0));
        assertEquals(0, ScrollHost.clampScroll(-50, -1));
    }

    // -------------------------------------------------------------- search

    /** A link is a link, including direct streams outside YouTube. */
    @Test public void linksAreRecognisedAsLinks() {
        assertTrue(SearchSurface.isUrl("https://www.youtube.com/watch?v=abc"));
        assertTrue(SearchSurface.isUrl("https://youtu.be/abc"));
        assertTrue(SearchSurface.isUrl("https://www.youtube.com/shorts/abc"));
        assertTrue(SearchSurface.isUrl("HTTPS://WWW.YOUTUBE.COM/WATCH?V=ABC"));
        assertTrue(SearchSurface.isUrl("https://radio.example.org/live.mp3"));
        assertTrue(SearchSurface.isUrl("www.example.org/live.mp3"));
    }

    /**
     * A sentence that happens to contain the word is a sentence.
     *
     * <p>Searching for one is a normal thing to type, and treating it as a stream would
     * send it to a resolver that cannot play it.
     */
    @Test public void wordsAreNotLinks() {
        assertFalse(SearchSurface.isUrl("get lucky"));
        assertFalse(SearchSurface.isUrl("how to post on youtube.com/watch"));
        assertFalse(SearchSurface.isUrl("https://example.org is a site"));
        assertFalse(SearchSurface.isUrl("https://not a host"));
        assertFalse(SearchSurface.isUrl(""));
        assertFalse(SearchSurface.isUrl(null));
    }

    // -------------------------------------------------------------- sections

    /** The four states, decided from what is known and not from what is convenient. */
    @Test public void aSectionKnowsWhichOfTheFourItIs() {
        assertEquals(SectionState.Phase.LOADING, SectionState.phaseOf(true, false, 0));
        assertEquals(SectionState.Phase.CONTENT, SectionState.phaseOf(false, false, 3));
        assertEquals(SectionState.Phase.EMPTY, SectionState.phaseOf(false, false, 0));
        assertEquals(SectionState.Phase.ERROR, SectionState.phaseOf(true, true, 3));
    }

    /**
     * A failure outranks everything.
     *
     * <p>Showing "Loading…" over a request that already failed is the kind of small
     * lie a state machine makes when its branches are in the wrong order.
     */
    @Test public void aFailureIsNeverHiddenByAnotherState() {
        assertEquals(SectionState.Phase.ERROR, SectionState.phaseOf(false, true, 0));
    }

    /** A loading section that already has rows is not loading any more. */
    @Test public void rowsEndTheLoadingState() {
        assertEquals(SectionState.Phase.CONTENT, SectionState.phaseOf(true, false, 1));
    }

    // -------------------------------------------------------------- library

    /**
     * The bound on a list that cannot be scrolled through.
     *
     * <p>A thousand tracks would be a thousand descriptions resolved over a network to
     * show the first eight. The bound is a promise about how much work a destination
     * may do, and it has to be a number someone can point at.
     */
    @Test public void aLibraryIsDescribedUpToItsBound() {
        assertEquals(10, LibrarySurface.limit(10));
        assertEquals(LibrarySurface.MAX_TRACKS, LibrarySurface.limit(100_000));
        assertEquals(0, LibrarySurface.limit(0));
    }

    /** Albums and playlists share a screen but not a shelf. */
    @Test public void savedListsAreGroupedByCategory() {
        SavedCollection album = new SavedCollection(SavedCollection.Kind.ALBUM,
                "AL1", "Álbum", "", "", 3);
        SavedCollection playlist = new SavedCollection(SavedCollection.Kind.PLAYLIST,
                "PL1", "Lista", "", "", 9);
        java.util.List<SavedCollection> all = java.util.Arrays.asList(playlist, album, playlist);

        assertEquals(1, LibrarySurface.ofKind(all, SavedCollection.Kind.ALBUM).size());
        assertEquals("AL1", LibrarySurface.ofKind(all, SavedCollection.Kind.ALBUM)
                .get(0).id);
        assertEquals(2, LibrarySurface.ofKind(all, SavedCollection.Kind.PLAYLIST).size());
        assertTrue(LibrarySurface.ofKind(null, SavedCollection.Kind.ALBUM).isEmpty());
    }

    // ----------------------------------------------------------------- rows

    /** A row's status is what the track IS, not a menu of what it could become. */
    @Test public void aTrackWithoutAnyStateSaysNothing() {
        assertEquals("", TrackRow.statusOf(DownloadState.Phase.IDLE, -1, false));
        assertEquals("LIKED", TrackRow.statusOf(DownloadState.Phase.IDLE, -1, true));
    }

    /** A running download shows its own word: it is the only place it is visible. */
    @Test public void aRunningDownloadSaysSo() {
        assertEquals("SAVING", TrackRow.statusOf(
                DownloadState.Phase.DOWNLOADING, -1, false));
        assertEquals("SAVING 42%", TrackRow.statusOf(
                DownloadState.Phase.DOWNLOADING, 42, false));
        assertEquals("QUEUED", TrackRow.statusOf(
                DownloadState.Phase.QUEUED, -1, false));
        assertEquals("PREPARING", TrackRow.statusOf(
                DownloadState.Phase.RESOLVING_SOURCE, -1, false));
    }

    /** What a download finished as is worth more than what it was liked for. */
    @Test public void aFinishedDownloadOutranksALike() {
        assertEquals("SAVED", TrackRow.statusOf(
                DownloadState.Phase.COMPLETED, -1, true));
        assertEquals("FAILED", TrackRow.statusOf(
                DownloadState.Phase.FAILED, -1, false));
    }

    /** A list in L1K3D is saved, not liked; the row must not call it a song. */
    @Test public void aSavedCollectionSaysSavedNotLiked() {
        MediaTrack playlist = new MediaTrack("Playlist", "PL1", "Lista", "Curador",
                "", "", "artist", -1, "", "", "{}");
        MediaTrack album = new MediaTrack("Album", "AL1", "Disco", "Banda",
                "", "", "artist", -1, "", "", "{}");
        MediaTrack song = new MediaTrack("YouTube", "v1", "Canción", "Artista",
                "", "", "artist", -1, "", "", "{}");
        assertEquals("SAVED", TrackRow.statusOf(playlist, DownloadState.Phase.IDLE, -1, true));
        assertEquals("SAVED", TrackRow.statusOf(album, DownloadState.Phase.IDLE, -1, true));
        assertEquals("LIKED", TrackRow.statusOf(song, DownloadState.Phase.IDLE, -1, true));
    }
}
