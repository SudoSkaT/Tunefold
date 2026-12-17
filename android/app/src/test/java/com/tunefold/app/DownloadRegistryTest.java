package com.tunefold.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Before;
import org.junit.Test;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Download deduplication and state derivation (§6, §7, §29).
 *
 * <p>The central guarantee: a track reachable through several playlists still
 * has exactly one download state, so it can never produce two files.
 */
public class DownloadRegistryTest {

    private DownloadRegistry registry;
    private Set<TrackKey> onDisk;

    @Before public void setUp() {
        onDisk = new HashSet<>();
        registry = new DownloadRegistry(onDisk::contains);
    }

    private static TrackKey key(String id) { return TrackKey.of("YouTube", id); }

    @Test public void idleForAnUnknownTrack() {
        DownloadState state = registry.stateOf(key("a"));
        assertEquals(DownloadState.Phase.IDLE, state.phase);
        assertEquals("unknown total must not fabricate a percentage", -1, state.progressPercent());
        assertFalse(registry.isDownloaded(key("a")));
        assertTrue(registry.canStart(key("a")));
    }

    @Test public void aStoredFileWinsOverIdle() {
        onDisk.add(key("a"));
        DownloadState state = registry.stateOf(key("a"));
        assertEquals(DownloadState.Phase.COMPLETED, state.phase);
        assertTrue(registry.isDownloaded(key("a")));
        assertFalse("a downloaded track must not start another download",
                registry.canStart(key("a")));
    }

    @Test public void queuedWorkIsVisibleAndBlocksAFreshStart() {
        TrackKey key = key("a");
        registry.enqueue(key);
        DownloadState state = registry.stateOf(key);
        assertEquals(DownloadState.Phase.QUEUED, state.phase);
        assertTrue("a queued row must be able to cancel", state.isQueued());
        assertFalse("queued is not resolving or transferring", state.isActive());
        assertFalse("queued work must not start twice", registry.canStart(key));
        assertTrue("a queued batch pins the playback service", registry.hasActiveWork());
        assertEquals("Queued", state.label());

        registry.beginResolving(key);
        assertEquals(DownloadState.Phase.RESOLVING_SOURCE, registry.stateOf(key).phase);
        registry.cancel(key);
        assertEquals(DownloadState.Phase.CANCELLED, registry.stateOf(key).phase);
    }

    @Test public void secondRequestWhileDownloadingIsRefused() {
        TrackKey key = key("a");
        assertTrue(registry.canStart(key));
        registry.beginResolving(key);
        assertTrue(registry.isActive(key));
        assertFalse("no concurrent second download", registry.canStart(key));

        registry.progress(key, 500, 2000, 100);
        assertTrue(registry.isActive(key));
        assertFalse("still refused while bytes move", registry.canStart(key));
    }

    @Test public void activeWorkKeepsThePlaybackServiceAlive() {
        assertFalse(registry.hasActiveWork());
        TrackKey key = key("a");
        registry.beginResolving(key);
        assertTrue("source resolution is active work", registry.hasActiveWork());
        registry.progress(key, 500, 2000, 100);
        assertTrue("transferring bytes is active work", registry.hasActiveWork());
        registry.complete(key, 2000, null);
        assertFalse("a completed download does not pin the service",
                registry.hasActiveWork());
    }

    @Test public void completedBlocksAFreshDownload() {
        TrackKey key = key("a");
        registry.beginResolving(key);
        registry.complete(key, 2000, null);
        assertTrue(registry.isDownloaded(key));
        assertFalse(registry.canStart(key));
    }

    @Test public void failedStateIsRetryableAndUnblocks() {
        TrackKey key = key("a");
        registry.fail(key, "network");
        DownloadState state = registry.stateOf(key);
        assertEquals(DownloadState.Phase.FAILED, state.phase);
        assertTrue(state.isRetryable());
        assertFalse(registry.isActive(key));
        assertTrue("a failed download may be retried", registry.canStart(key));
    }

    @Test public void cancelledStateIsNotDownloadedAndNotAFile() {
        TrackKey key = key("a");
        registry.beginResolving(key);
        registry.progress(key, 900, 2000, 100);
        registry.cancel(key);
        DownloadState state = registry.stateOf(key);
        assertEquals(DownloadState.Phase.CANCELLED, state.phase);
        assertFalse("a cancelled download never claims a file", state.isDownloaded());
        assertFalse(registry.isDownloaded(key));
        assertTrue(registry.canStart(key));
    }

    @Test public void oneTrackAcrossManyDimensionsHasOneStateAndOneFile() {
        // The same song reached from search, L1K3D, Descargadas and the queue.
        TrackKey key = key("dQw4w9WgXcQ");
        registry.beginResolving(key);
        registry.complete(key, 3_449_447, null);

        // Membership in a playlist does not create a second identity.
        assertTrue(registry.isDownloaded(key));
        assertFalse(registry.canStart(key));
        assertFalse(registry.canStart(key));
        assertEquals(DownloadState.Phase.COMPLETED, registry.stateOf(key).phase);
    }

    @Test public void forgettingReConsultsTheStoreSoDescargadasUpdates() {
        TrackKey key = key("a");
        registry.beginResolving(key);
        registry.complete(key, 2000, null);
        assertTrue(registry.isDownloaded(key));

        // The file is deleted: Descargadas must drop it immediately.
        onDisk.remove(key);
        DownloadState afterDelete = registry.forget(key);
        assertEquals(DownloadState.Phase.IDLE, afterDelete.phase);
        assertFalse(registry.isDownloaded(key));
    }

    @Test public void seededEntriesBecomeDownloaded() {
        List<LocalMediaStore.Entry> entries = new ArrayList<>();
        entries.add(new LocalMediaStore.Entry(key("a"), 111L, null, null));
        entries.add(new LocalMediaStore.Entry(key("b"), 222L, null, null));
        registry.seedStored(entries);

        assertTrue(registry.isDownloaded(key("a")));
        assertTrue(registry.isDownloaded(key("b")));
        assertFalse(registry.isDownloaded(key("c")));
    }

    @Test public void progressPercentIsHonestAboutUnknownTotals() {
        TrackKey key = key("a");
        registry.progress(key, 4096, -1, -1);
        assertEquals(-1, registry.stateOf(key).progressPercent());

        registry.progress(key, 500, 1000, 250);
        assertEquals(50, registry.stateOf(key).progressPercent());

        registry.progress(key, 5000, 1000, 250);
        assertEquals("never exceeds 100", 100, registry.stateOf(key).progressPercent());
    }

    @Test public void alreadyDownloadedIsDistinctFromCompleted() {
        TrackKey key = key("a");
        registry.alreadyDownloaded(key, 500);
        DownloadState state = registry.stateOf(key);
        assertEquals(DownloadState.Phase.ALREADY_DOWNLOADED, state.phase);
        assertTrue(state.isDownloaded());
        assertEquals("Downloaded", state.label());
    }

    @Test public void labelsDescribeEachPhase() {
        assertEquals("Download", DownloadState.idle(key("a")).label());
        assertEquals("Queued",
                new DownloadState(key("a"), DownloadState.Phase.QUEUED, 0, -1, -1, "").label());
        assertEquals("Resolving source",
                new DownloadState(key("a"), DownloadState.Phase.RESOLVING_SOURCE, 0, -1, -1, "").label());
        assertEquals("Downloading",
                new DownloadState(key("a"), DownloadState.Phase.DOWNLOADING, 10, -1, -1, "").label());
        assertEquals("Downloading 40%",
                new DownloadState(key("a"), DownloadState.Phase.DOWNLOADING, 40, 100, 1, "").label());
        assertEquals("Download failed",
                new DownloadState(key("a"), DownloadState.Phase.FAILED, 0, -1, -1, "x").label());
    }

    @Test public void listenerSeesEveryTransition() {
        List<String> events = new ArrayList<>();
        registry.setListener((key, state) -> events.add(state.phase + ":" + key));
        TrackKey key = key("a");
        registry.beginResolving(key);
        registry.progress(key, 1, 2, 1);
        registry.complete(key, 2, null);
        assertEquals(3, events.size());
        assertEquals("RESOLVING_SOURCE:" + key, events.get(0));
        assertEquals("COMPLETED:" + key, events.get(2));
    }

    @Test public void seedingAnnouncesEveryTrackItFound() {
        List<String> announced = new ArrayList<>();
        registry.setListener((key, state) -> announced.add(key.toString()));
        TrackKey a = key("a");
        registry.seedStored(entries(a));
        assertEquals("the UI must learn about pre-existing files", 1, announced.size());
        assertEquals(a.toString(), announced.get(0));
    }

    @Test public void storedKeysComeFromKnownStateNotDisk() {
        registry.seedStored(entries(key("a"), key("b")));
        assertEquals(2, registry.storedKeys().size());
        assertTrue(registry.storedKeys().contains(key("a")));
        assertEquals("seeded sizes survive", 42, registry.storedSize(key("a")));
        assertEquals("absent identity is not stored", 0, registry.storedSize(key("z")));
    }

    @Test public void afterAScanTheDiskIsNeverAskedAgain() {
        // A probe that throws stands in for "filesystem access on the UI thread":
        // once the store has been enumerated, no read may reach it.
        DownloadRegistry guarded = new DownloadRegistry(key -> {
            throw new AssertionError("disk consulted after the store scan: " + key);
        });
        guarded.seedStored(entries(key("a")));
        assertTrue(guarded.isDownloaded(key("a")));
        assertFalse("unknown means not stored once the scan is complete",
                guarded.isDownloaded(key("z")));
        assertTrue(guarded.canStart(key("z")));
    }

    @Test public void beforeAScanTheStoreIsStillAsked() {
        onDisk.add(key("a"));
        assertTrue(registry.isDownloaded(key("a")));
        assertFalse(registry.isDownloaded(key("z")));
    }

    // ------------------------------------------------- memory-only hot path

    /**
     * The snapshot/row-bind read must never reach the filesystem: it runs on
     * the main thread twice a second (notification) and per row per bind
     * (scroll), and the probe is a file read plus JSON parse plus a
     * last-modified write.
     */
    @Test public void cachedReadNeverConsultsTheDisk() {
        DownloadRegistry guarded = new DownloadRegistry(key -> {
            throw new AssertionError("disk consulted from the hot path: " + key);
        });
        assertEquals(DownloadState.Phase.IDLE, guarded.stateOfCached(key("a")).phase);
        assertFalse(guarded.stateOfCached(key("a")).isDownloaded());
        assertEquals(DownloadState.Phase.IDLE,
                guarded.stateOfCached(TestTracks.of("YouTube", "a")).phase);
    }

    @Test public void cachedReadSeesMemoryState() {
        TrackKey key = key("a");
        registry.beginResolving(key);
        assertEquals(DownloadState.Phase.RESOLVING_SOURCE,
                registry.stateOfCached(key).phase);
        registry.complete(key, 2000, null);
        assertTrue(registry.stateOfCached(key).isDownloaded());
    }

    @Test public void cachedReadFollowsTheSeed() {
        assertEquals(DownloadState.Phase.IDLE,
                registry.stateOfCached(key("a")).phase);
        registry.seedStored(entries(key("a")));
        assertTrue(registry.stateOfCached(key("a")).isDownloaded());
    }

    /**
     * The title a download was committed under must be readable again after a restart,
     * which is the whole reason it is remembered: identity alone renders a bare id.
     */
    @Test public void aSeededTitleIsReadableFromMemory() {
        registry.seedStored(java.util.Collections.singletonList(
                new LocalMediaStore.Entry(key("dl"), 42, null, "Never Gonna Give You Up")));
        assertEquals("Never Gonna Give You Up", registry.titleOf(key("dl")));
    }

    /** The commit path remembers the title too, not just the scan. */
    @Test public void aCommittedTitleIsReadableFromMemory() {
        registry.complete(key("dl"), 4096, "Nice Title");
        assertEquals("Nice Title", registry.titleOf(key("dl")));
    }

    /** A blank or missing title must never become an empty row label. */
    @Test public void aBlankTitleIsNotRemembered() {
        registry.complete(key("dl"), 4096, "   ");
        assertEquals(null, registry.titleOf(key("dl")));
        assertFalse(registry.rememberTitle(key("dl"), ""));
        assertFalse(registry.rememberTitle(key("dl"), null));
        assertEquals(null, registry.titleOf(key("dl")));
    }

    /** Titles are trimmed, so a stray newline cannot break the row's single line. */
    @Test public void aTitleIsTrimmedOnce() {
        registry.complete(key("dl"), 4096, "  Nice Title\n");
        assertEquals("Nice Title", registry.titleOf(key("dl")));
    }

    /** An unknown identity has no title rather than a fabricated one. */
    @Test public void anUnknownTrackHasNoTitle() {
        assertEquals(null, registry.titleOf(key("never-seen")));
        assertEquals(null, registry.titleOf(null));
    }

    // ------------------------------------------------------------- remembered covers

    /**
     * The cover a file was downloaded with has to come back with the file.
     *
     * <p>The sidecar is written with the artwork the track had when it was saved, and
     * this is the only copy of it left: {@code Descargadas} renders from identities in
     * memory, so a row that cannot be handed a cover URL asks for nothing and stays a
     * grey square — which is how the list the user saved their music into came back
     * without a single cover on it.
     */
    @Test public void aSeededCoverIsReadableFromMemory() {
        registry.seedStored(java.util.Collections.singletonList(
                new LocalMediaStore.Entry(key("dl"), 42, null, "Nice Title",
                        "https://img.example/dl.jpg")));
        assertEquals("https://img.example/dl.jpg", registry.thumbnailOf(key("dl")));
    }

    /** The commit path remembers the cover too, not just the scan. */
    @Test public void aCommittedCoverIsReadableFromMemory() {
        registry.rememberThumbnail(key("dl"), "https://img.example/dl.jpg");
        assertEquals("https://img.example/dl.jpg", registry.thumbnailOf(key("dl")));
    }

    /** A blank or missing cover is "unknown", never an empty URL to fetch. */
    @Test public void aBlankCoverIsNotRemembered() {
        assertFalse(registry.rememberThumbnail(key("dl"), "   "));
        assertFalse(registry.rememberThumbnail(key("dl"), ""));
        assertFalse(registry.rememberThumbnail(key("dl"), null));
        assertEquals(null, registry.thumbnailOf(key("dl")));
    }

    /** Covers are trimmed exactly like titles. */
    @Test public void aCoverIsTrimmedOnce() {
        registry.rememberThumbnail(key("dl"), "  https://img.example/dl.jpg\n");
        assertEquals("https://img.example/dl.jpg", registry.thumbnailOf(key("dl")));
    }

    @Test public void anUnknownTrackHasNoCover() {
        assertEquals(null, registry.thumbnailOf(key("never-seen")));
        assertEquals(null, registry.thumbnailOf(null));
    }

    /** Deleting the file must delete the cover that described it. */
    @Test public void forgettingATrackForgetsItsCover() {
        registry.rememberThumbnail(key("gone"), "https://img.example/gone.jpg");
        registry.forget(key("gone"));
        assertEquals(null, registry.thumbnailOf(key("gone")));
    }

    /** A sidecar written without a cover must not invent one. */
    @Test public void aSidecarWithoutACoverRemembersNothing() {
        registry.seedStored(java.util.Collections.singletonList(
                new LocalMediaStore.Entry(key("dl"), 42, null, "Nice Title", null)));
        assertEquals(null, registry.thumbnailOf(key("dl")));
    }

    /** Deleting the file must delete the label that described it. */
    @Test public void forgettingATrackForgetsItsTitle() {
        registry.complete(key("gone"), 100, "Nice Title");
        registry.forget(key("gone"));
        assertEquals("a label must not outlive the file it describes",
                null, registry.titleOf(key("gone")));
    }

    private static List<LocalMediaStore.Entry> entries(TrackKey... keys) {
        List<LocalMediaStore.Entry> entries = new ArrayList<>();
        for (TrackKey key : keys) {
            entries.add(new LocalMediaStore.Entry(key, 42, null, null));
        }
        return entries;
    }

    // ---------------------------------------------- remembered durations

    @Test public void aSeededDurationIsReadableFromMemory() {
        registry.seedStored(java.util.Collections.singletonList(
                new LocalMediaStore.Entry(key("dl"), 42, null, "Nice Title",
                        "https://img.example/dl.jpg", "Artist", "Album", 213_000L)));
        assertEquals(213_000L, registry.durationOf(key("dl")));
        assertEquals("Artist", registry.artistOf(key("dl")));
        assertEquals("Album", registry.albumOf(key("dl")));
    }

    @Test public void unknownDurationIsTheSharedNegativeSentinel() {
        registry.seedStored(java.util.Collections.singletonList(
                new LocalMediaStore.Entry(key("dl"), 42, null, "Nice Title")));
        assertEquals(-1L, registry.durationOf(key("dl")));
        assertEquals(-1L, registry.durationOf(key("never-seen")));
        assertEquals(-1L, registry.durationOf(null));
    }

    @Test public void aCommittedDurationSurvivesAndZeroDoesNotEraseIt() {
        TrackKey key = key("dl");
        registry.complete(key, 4096, "Nice Title");
        assertTrue(registry.rememberDuration(key, 213_000L));
        assertEquals(213_000L, registry.durationOf(key));
        assertFalse(registry.rememberDuration(key, 0L));
        assertFalse(registry.rememberDuration(key, -1L));
        assertEquals(213_000L, registry.durationOf(key));
    }

    @Test public void anAttemptInProgressCountsAsActive() {
        // Documents the trap that silently disabled every download: a caller that
        // asks "may I start" while its own RESOLVING_SOURCE attempt is in flight is
        // told no, because resolving is itself an active phase.
        TrackKey key = key("a");
        registry.beginResolving(key);
        assertTrue("resolving is active", registry.isActive(key));
        assertFalse("so canStart refuses the same identity", registry.canStart(key));
    }

    @Test public void cancellingClearsTheActiveRefusal() {
        TrackKey key = key("a");
        registry.beginResolving(key);
        registry.cancel(key);
        assertFalse(registry.isActive(key));
        assertTrue("a cancelled attempt may be retried", registry.canStart(key));
    }

    @Test public void nullIdentityIsNeverDownloadable() {
        assertFalse(registry.canStart(null));
        assertFalse(registry.isDownloaded((TrackKey) null));
        assertFalse(registry.isActive((TrackKey) null));
    }

    // ------------------------------------------------- membership revision

    /**
     * Guards the "did the list itself change" signal.
     *
     * <p>{@code Descargadas} is a derived view. It used to be rendered once, at bind
     * time — before the store scan that reads the download directory had reported
     * anything — and the scan's own notification only re-bound rows. With no rows
     * there was nothing to bind, so the view stayed empty for the rest of the
     * session even though the files were on disk. A view needs to be able to tell
     * "a row changed" from "this is a different list", and this counter is that.
     */
    @Test public void revisionMovesWhenTheStoreScanFinishes() {
        int before = registry.revision();
        registry.seedStored(entries(key("a"), key("b")));
        assertTrue("the scan must be observable", registry.revision() > before);
        assertEquals(2, registry.storedKeys().size());
    }

    @Test public void revisionDoesNotMoveWhenTheScanFindsNothing() {
        int before = registry.revision();
        registry.seedStored(new ArrayList<>());
        assertEquals("an empty scan changes nothing", before, registry.revision());
    }

    @Test public void revisionMovesWhenATrackFinishesDownloading() {
        TrackKey key = key("fresh");
        int before = registry.revision();
        registry.complete(key, 4096, null);
        assertTrue("a committed download joins the derived list",
                registry.revision() > before);
        assertEquals(1, registry.storedKeys().size());
    }

    /** A second completion of the same track is not a new member. */
    @Test public void revisionDoesNotMoveWhenAnAlreadyStoredTrackRepeats() {
        TrackKey key = key("same");
        registry.complete(key, 100, null);
        int after = registry.revision();
        registry.complete(key, 100, null);
        assertEquals("re-completing is not a membership change", after, registry.revision());
    }

    @Test public void revisionMovesWhenADownloadIsRemoved() {
        TrackKey key = key("gone");
        registry.complete(key, 100, null);
        int after = registry.revision();
        registry.forget(key);
        assertTrue("removing a download must leave the derived list",
                registry.revision() > after);
        assertEquals(0, registry.storedKeys().size());
    }

    /** Progress is not membership: a tick must not make a view rebuild. */
    @Test public void progressDoesNotMoveTheRevision() {
        TrackKey key = key("busy");
        registry.beginResolving(key);
        int before = registry.revision();
        registry.progress(key, 512, 4096, 64);
        registry.progress(key, 1024, 4096, 64);
        assertEquals("progress is state, not membership", before, registry.revision());
    }
}
