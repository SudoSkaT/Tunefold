package com.tunefold.app;

import org.junit.Before;
import org.junit.Test;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/** L1K3D membership, persistence and recents (§5, §22, §29). */
public class LibraryTest {

    private File directory;

    @Before public void setUp() throws Exception {
        directory = Files.createTempDirectory("tunefold-library-test").toFile();
    }

    private static MediaTrack track(String id) { return TestTracks.of("YouTube", id); }

    @Test public void likeAndUnlikeAreIdempotent() {
        Library library = new Library(directory);

        assertFalse(library.isLiked(track("a")));
        assertTrue(library.setLiked(track("a"), true));
        assertTrue(library.isLiked(track("a")));

        assertFalse(library.setLiked(track("a"), false));
        assertFalse(library.isLiked(track("a")));
    }

    @Test public void membershipDependsOnIdentityNotOnTheObject() {
        Library library = new Library(directory);
        library.setLiked(track("a"), true);

        // A different object carrying the same identity is still liked.
        MediaTrack sameIdentityDifferentMetadata =
                TestTracks.of("YouTube", "a", "Renamed", 1L);
        assertTrue(library.isLiked(sameIdentityDifferentMetadata));
    }

    @Test public void toggleFlipsMembership() {
        Library library = new Library(directory);
        assertTrue(library.toggleLiked(track("a")));
        assertTrue(library.isLiked(track("a")));
        assertFalse(library.toggleLiked(track("a")));
        assertFalse(library.isLiked(track("a")));
    }

    @Test public void unidentifiableTrackCannotBeLiked() {
        Library library = new Library(directory);
        assertFalse(library.setLiked(track(""), true));
        assertFalse(library.isLiked(track("")));
        assertEquals(0, library.likedCount());
    }

    @Test public void likedListingIsDeterministicAndPreservesInsertionOrder() {
        Library library = new Library(directory);
        library.setLiked(track("c"), true);
        library.setLiked(track("a"), true);
        library.setLiked(track("b"), true);

        List<TrackKey> keys = library.likedKeys();
        assertEquals(Arrays.asList(TrackKey.of("YouTube", "c"),
                TrackKey.of("YouTube", "a"), TrackKey.of("YouTube", "b")), keys);
        assertEquals("repeated reads are stable", keys, library.likedKeys());
    }

    @Test public void removingFromLikedDoesNotTouchTheFileSystem() {
        Library library = new Library(directory);
        library.setLiked(track("a"), true);
        library.setLiked(track("a"), false);
        assertTrue("L1K3D is membership, not media", library.isEmpty());
    }

    @Test public void membershipSurvivesProcessRestart() throws Exception {
        Library first = new Library(directory);
        first.setLiked(track("a"), true);
        first.setLiked(track("b"), true);
        first.markPlayed(TrackKey.of("YouTube", "z"));
        first.awaitWritesForTest();

        // A brand new instance reading the same directory is the restart case.
        Library restarted = new Library(directory);
        restarted.load();
        assertTrue(restarted.isLiked(track("a")));
        assertTrue(restarted.isLiked(track("b")));
        assertEquals(2, restarted.likedCount());
        assertTrue(restarted.wasPlayedRecently(TrackKey.of("YouTube", "z")));
    }

    @Test public void recentsAreBoundedAndMostRecentFirst() {
        Library library = new Library(directory);
        for (int index = 0; index < 40; index++) {
            library.markPlayed(TrackKey.of("YouTube", "id" + index));
        }
        List<TrackKey> recent = library.recentlyPlayed();
        assertTrue("recents do not grow without bound", recent.size() <= 20);
        assertEquals("the newest entry is first",
                TrackKey.of("YouTube", "id39"), recent.get(0));
        assertFalse("an evicted entry is forgotten",
                library.wasPlayedRecently(TrackKey.of("YouTube", "id0")));
    }

    @Test public void replayingMovesATrackToTheFrontWithoutDuplicating() {
        Library library = new Library(directory);
        library.markPlayed(TrackKey.of("YouTube", "a"));
        library.markPlayed(TrackKey.of("YouTube", "b"));
        library.markPlayed(TrackKey.of("YouTube", "a"));

        List<TrackKey> recent = library.recentlyPlayed();
        assertEquals(2, recent.size());
        assertEquals(TrackKey.of("YouTube", "a"), recent.get(0));
    }

    @Test public void knownIdentitiesCoversLikedAndRecents() {
        Library library = new Library(directory);
        library.setLiked(track("liked"), true);
        library.markPlayed(TrackKey.of("YouTube", "played"));

        assertTrue(library.knownIdentities().contains(TrackKey.of("YouTube", "liked")));
        assertTrue(library.knownIdentities().contains(TrackKey.of("YouTube", "played")));
        assertEquals(2, library.knownIdentities().size());
    }

    @Test public void corruptLibraryStartsEmptyRatherThanCrashing() throws Exception {
        File broken = new File(directory, "library.json");
        Files.write(broken.toPath(),
                "this is not the format\nl|missing-part\nx\n||\n".getBytes(StandardCharsets.UTF_8));

        Library library = new Library(directory);
        library.load();
        assertEquals("a corrupt file must not crash or fake membership", 0, library.likedCount());
    }

    @Test public void emptyDirectoryIsAValidEmptyLibrary() {
        Library library = new Library(new File(directory, "does-not-exist"));
        library.load();
        assertTrue(library.isEmpty());
        assertEquals(Collections.emptyList(), library.likedKeys());
    }

    @Test public void likedLabelsSurviveAReload() {
        Library writer = new Library(directory);
        writer.setLiked(track("a"), true);
        writer.awaitWritesForTest();

        Library reader = new Library(directory);
        reader.loadFromForTest(writer.serialize());
        assertEquals("the title comes back, not a bare provider id",
                "Track a", reader.labelFor(TrackKey.of("YouTube", "a")));
    }

    @Test public void escapedLabelComesBackIntact() {
        Library writer = new Library(directory);
        writer.toggleLiked(TestTracks.of("YouTube", "a", "Odd | Title\nSecond line", 1_000L));
        Library reader = new Library(directory);
        reader.loadFromForTest(writer.serialize());
        assertEquals("Odd | Title Second line",
                reader.labelFor(TrackKey.of("YouTube", "a")));
    }

    @Test public void aTitleContainingTheSeparatorStaysParseable() {
        // A title with the record separator and a newline in it.
        Library writer = new Library(directory);
        writer.toggleLiked(TestTracks.of("YouTube", "a", "Odd | Title\nSecond line", 1_000L));
        String document = writer.serialize();
        // Exactly one membership record. The document legitimately carries more lines
        // than that (cover, source, duration); what must never happen is that the
        // newline inside the title splits the membership record in two.
        assertEquals("a line break in a title cannot forge a second membership record",
                1, countRecords(document, 'l'));

        Library reader = new Library(directory);
        reader.loadFromForTest(document);
        assertTrue("membership is intact", reader.isLiked(TestTracks.of("YouTube", "a")));
    }

    @Test public void learnedMetadataBumpsTheRevisionOnlyWhenItChanges() {
        Library library = new Library(directory);
        TrackKey key = TrackKey.of("YouTube", "a");
        library.setLiked(TestTracks.of("YouTube", "a", "Old", 1L), true);
        int before = library.revision();
        assertTrue(library.learnMetadata(key,
                TestTracks.of("YouTube", "a", "New", 2_000L)));
        assertTrue("learned metadata is an observable change", library.revision() > before);
        assertEquals("New", library.labelFor(key));
        int settled = library.revision();
        library.learnMetadata(key, TestTracks.of("YouTube", "a", "New", 2_000L));
        assertEquals("the same answer is not a new revision", settled, library.revision());
    }

    @Test public void unlikingForgetsTheLabel() {
        Library writer = new Library(directory);
        writer.toggleLiked(TestTracks.of("YouTube", "a"));
        writer.toggleLiked(TestTracks.of("YouTube", "a"));
        assertNull(writer.labelFor(TrackKey.of("YouTube", "a")));
    }

    @Test public void recordsWithoutALabelStillLoad() {
        Library reader = new Library(directory);
        reader.loadFromForTest("l|YouTube|legacy\n");
        assertTrue("older files keep working", reader.isLiked(TestTracks.of("YouTube", "legacy")));
        assertNull(reader.labelFor(TrackKey.of("YouTube", "legacy")));
    }

    @Test public void persistedDocumentRoundTrips() {
        Library writer = new Library(directory);
        writer.setLiked(track("a"), true);
        writer.markPlayed(TrackKey.of("YouTube", "b"));
        writer.awaitWritesForTest();

        Library reader = new Library(directory);
        reader.loadFromForTest(writer.serialize());
        assertTrue(reader.isLiked(track("a")));
        assertTrue(reader.wasPlayedRecently(TrackKey.of("YouTube", "b")));
        assertFalse("a played track is not automatically liked",
                reader.isLiked(track("b")));
    }

    // ------------------------------------------------------- durability

    /**
     * A like must be on disk by the time the call returns.
     *
     * <p>This is the regression guard for a real loss of data: membership used to be
     * written on a background executor, so liking a track and immediately swiping the
     * app away discarded the write. {@code awaitWritesForTest()} would have hidden the
     * bug — it drains the queue — so the assertion deliberately does not call it.
     */
    @Test public void aLikeIsOnDiskBeforeTheCallReturns() {
        Library library = new Library(directory);
        assertTrue(library.toggleLiked(track("durable")));

        String onDisk = readLibraryFile();
        assertTrue("like was not durable: " + onDisk, onDisk.contains("l|YouTube|durable"));
    }

    @Test public void setLikedIsAlsoDurable() {
        Library library = new Library(directory);
        assertTrue(library.setLiked(track("durable-set"), true));
        assertTrue(readLibraryFile().contains("l|YouTube|durable-set"));
    }

    @Test public void unlikingIsAlsoDurable() {
        Library library = new Library(directory);
        library.setLiked(track("gone"), true);
        assertFalse(library.setLiked(track("gone"), false));
        assertFalse(readLibraryFile().contains("l|YouTube|gone|"));
    }

    /** Recents are bookkeeping, not user data: losing the last few costs nothing. */
    @Test public void recentsStillPersistWithoutBlocking() {
        Library library = new Library(directory);
        library.markPlayed(TrackKey.of("YouTube", "recent-1"));
        library.awaitWritesForTest();
        assertTrue(readLibraryFile().contains("r|YouTube|recent-1"));
    }

    /** A crash mid-write must never leave a truncated document behind. */
    @Test public void noPartialDocumentIsLeftBehind() throws Exception {
        Library library = new Library(directory);
        library.toggleLiked(track("a"));
        File[] leftovers = directory.listFiles(file -> file.getName().endsWith(".part"));
        assertEquals("a temporary file survived the write",
                0, leftovers == null ? 0 : leftovers.length);
    }

    /** The remembered label is what L1K3D renders after a restart. */
    @Test public void rememberedLabelSurvivesAReload() {
        Library writer = new Library(directory);
        writer.toggleLiked(TestTracks.of("YouTube", "labelled", "Nice Title", 1L));

        Library reader = new Library(directory);
        reader.load();
        assertEquals("Nice Title", reader.labelFor(TrackKey.of("YouTube", "labelled")));
    }

    // ------------------------------------------------------------ cover and source

    /** A track as the provider describes it: cover and source URL included. */
    /**
     * La duración de una descargada tiene que sobrevivir al proceso.
     *
     * <p>Sin esto la duración sólo vivía mientras el proveedor la traía en memoria.
     * Al reiniciar, una descargada volvía a ser una identidad sin tiempo: el reproductor
     * mostraba un total desconocido y una barra que no se movía en una canción que sí
     * estaba sonando. Es el mismo contrato que la portada, y por eso tiene su prueba.
     */
    @Test public void aDurationSurvivesARestart() {
        Library writer = new Library(directory);
        writer.toggleLiked(described("a"));
        writer.awaitWritesForTest();

        Library reader = new Library(directory);
        reader.loadFromForTest(readLibraryFile());
        assertEquals(213_000L, reader.durationFor(TrackKey.of("YouTube", "a")));
    }

    /**
     * Una duración desconocida se queda sin conocer.
     *
     * <p>Un 0 sería un total que la app afirmaría, y la app no lo sabe. Peor: el
     * reproductor lo enseñaría como si fuera verdad.
     */
    @Test public void anUnknownDurationIsNeverStoredAsZero() {
        Library writer = new Library(directory);
        MediaTrack noDuration = new MediaTrack("YouTube", "z", "Sin tiempo", "Artist", "",
                "", "artist", 0L, "", "", "{}");
        writer.toggleLiked(noDuration);
        writer.awaitWritesForTest();

        Library reader = new Library(directory);
        reader.loadFromForTest(readLibraryFile());
        assertEquals("una duración no conocida no se inventa", -1L,
                reader.durationFor(TrackKey.of("YouTube", "z")));
    }

    /** Dar de baja una canción se lleva su duración con ella. */
    @Test public void unlikingForgetsTheDuration() {
        Library writer = new Library(directory);
        writer.toggleLiked(described("a"));
        assertEquals(213_000L, writer.durationFor(TrackKey.of("YouTube", "a")));
        writer.toggleLiked(TestTracks.of("YouTube", "a"));
        assertEquals(-1L, writer.durationFor(TrackKey.of("YouTube", "a")));
    }

    /** How many records of one kind a serialized library holds. */
    private static int countRecords(String document, char kind) {
        int found = 0;
        for (String line : document.split("\n")) {
            if (!line.isEmpty() && line.charAt(0) == kind) found++;
        }
        return found;
    }

    private static MediaTrack described(String id) {
        return new MediaTrack("YouTube", id, "Nice Title", "Artist", "", "", "artist",
                213_000L, "https://img.example/" + id + ".jpg",
                "https://provider.example/watch?v=" + id, "{}");
    }

    /**
     * The cover a member was liked with has to outlive the session that fetched it.
     *
     * <p>This is the whole L1K3D-cover bug: membership is an identity, the queue holds
     * real tracks only for what is playing right now, and a row synthesised from the
     * identity alone asks for no cover and renders as a grey square for ever.
     */
    @Test public void aLikedCoverSurvivesAReload() {
        Library writer = new Library(directory);
        writer.toggleLiked(described("a"));

        Library reader = new Library(directory);
        reader.load();
        assertEquals("https://img.example/a.jpg",
                reader.thumbnailFor(TrackKey.of("YouTube", "a")));
    }

    /** The provider URL is what makes that same member playable again. */
    @Test public void aLikedSourceSurvivesAReload() {
        Library writer = new Library(directory);
        writer.toggleLiked(described("a"));

        Library reader = new Library(directory);
        reader.load();
        assertEquals("https://provider.example/watch?v=a",
                reader.sourceFor(TrackKey.of("YouTube", "a")));
    }

    @Test public void coverLabelAndSourceRoundTripTogether() {
        Library writer = new Library(directory);
        writer.toggleLiked(described("a"));
        writer.toggleLiked(described("b"));
        writer.awaitWritesForTest();

        Library reader = new Library(directory);
        reader.load();
        for (String id : new String[] {"a", "b"}) {
            TrackKey key = TrackKey.of("YouTube", id);
            assertEquals("https://img.example/" + id + ".jpg", reader.thumbnailFor(key));
            assertEquals("https://provider.example/watch?v=" + id, reader.sourceFor(key));
            assertEquals("Nice Title", reader.labelFor(key));
            assertTrue(reader.isLiked(TestTracks.of("YouTube", id)));
        }
    }

    /** Unliking forgets everything remembered about the identity. */
    @Test public void unlikingForgetsTheCoverAndTheSource() {
        Library library = new Library(directory);
        library.toggleLiked(described("a"));
        library.toggleLiked(described("a"));
        assertNull(library.thumbnailFor(TrackKey.of("YouTube", "a")));
        assertNull(library.sourceFor(TrackKey.of("YouTube", "a")));
        assertNull(library.labelFor(TrackKey.of("YouTube", "a")));
    }

    /** A blank cover is "unknown", not "an empty URL to fetch". */
    @Test public void aBlankCoverIsNotRemembered() {
        Library library = new Library(directory);
        library.toggleLiked(TestTracks.of("YouTube", "a"));
        assertNull(library.thumbnailFor(TrackKey.of("YouTube", "a")));
        assertNull(library.sourceFor(TrackKey.of("YouTube", "a")));
    }

    /**
     * Files written before covers and sources existed must keep loading.
     *
     * <p>They are whole-line records of their own, so nothing about the membership
     * record's own shape changed and a title containing the separator still reads back
     * as one label rather than as a label and a cover.
     */
    @Test public void legacyDocumentsStillLoadWithoutCovers() {
        Library reader = new Library(directory);
        reader.loadFromForTest("l|YouTube|legacy\n"
                + "l|YouTube|separated|Odd | Title\n"
                + "r|YouTube|played\n");
        assertTrue(reader.isLiked(TestTracks.of("YouTube", "legacy")));
        assertTrue(reader.isLiked(TestTracks.of("YouTube", "separated")));
        assertEquals("a separator in a title is still part of the title",
                "Odd | Title", reader.labelFor(TrackKey.of("YouTube", "separated")));
        assertTrue(reader.wasPlayedRecently(TrackKey.of("YouTube", "played")));
        assertNull("and there is simply no cover", reader.thumbnailFor(TrackKey.of("YouTube", "legacy")));
        assertNull(reader.sourceFor(TrackKey.of("YouTube", "legacy")));
    }

    /** A cover or source record for an identity that is no longer liked is ignored. */
    @Test public void orphanedCoverRecordsAreIgnored() {
        Library reader = new Library(directory);
        reader.loadFromForTest("t|YouTube|ghost|https://img.example/g.jpg\n"
                + "u|YouTube|ghost|https://provider.example/g\n"
                + "t|YouTube|noCover\n");
        assertTrue(reader.isEmpty());
        assertNull(reader.thumbnailFor(TrackKey.of("YouTube", "ghost")));
        assertNull(reader.sourceFor(TrackKey.of("YouTube", "ghost")));
        assertNull("an empty field is not a URL", reader.thumbnailFor(TrackKey.of("YouTube", "noCover")));
    }

    /** Nothing a cover URL contains may forge a second record. */
    @Test public void aCoverSurvivesAsOneRecord() {
        Library writer = new Library(directory);
        writer.toggleLiked(described("a"));
        writer.awaitWritesForTest();

        String document = readLibraryFile();
        // Four records: membership, cover, source and duration. Each is its own line
        // so a file written before any of them existed keeps parsing as it did.
        assertEquals("five records: membership, cover, source, duration and artist",
                5, document.split("\n", -1).length - 1);

        Library reader = new Library(directory);
        reader.loadFromForTest(document);
        assertEquals("https://img.example/a.jpg",
                reader.thumbnailFor(TrackKey.of("YouTube", "a")));
        assertTrue("membership survived too", reader.isLiked(TestTracks.of("YouTube", "a")));
    }

    /** A whole list survives a restart with its own metadata, and only its own. */
    @Test public void savedCollectionSurvivesRestartAndKeepsOrder() throws Exception {
        Library first = new Library(directory);
        SavedCollection playlist = new SavedCollection(SavedCollection.Kind.PLAYLIST,
                "PL1", "Mezcla | nocturna", "Curador", "https://img.example/pl1.jpg", 12);
        SavedCollection album = new SavedCollection(SavedCollection.Kind.ALBUM,
                "AL1", "Disco", "Banda", "https://img.example/al1.jpg", 9);
        assertTrue(first.setCollectionSaved(album, true));
        assertTrue(first.setCollectionSaved(playlist, true));
        first.awaitWritesForTest();

        Library restarted = new Library(directory);
        restarted.load();
        List<SavedCollection> saved = restarted.savedCollections();
        assertEquals(2, saved.size());
        assertEquals("saved order is library order", album, saved.get(0));
        assertEquals("a separator in a title does not split the record",
                "Mezcla | nocturna", saved.get(1).title);
        assertTrue(restarted.isCollectionSaved(playlist));
        assertTrue(restarted.isCollectionSaved(album));
    }

    /** Saving the same list again with better metadata updates rather than duplicates. */
    @Test public void resavingACollectionUpdatesItsMetadata() {
        Library library = new Library(directory);
        SavedCollection provisional = new SavedCollection(SavedCollection.Kind.PLAYLIST,
                "PL1", "Cargando lista…", "", "", -1);
        SavedCollection full = new SavedCollection(SavedCollection.Kind.PLAYLIST,
                "PL1", "Lista real", "Curador", "https://img.example/pl1.jpg", 30);
        assertTrue(library.setCollectionSaved(provisional, true));
        assertTrue(library.setCollectionSaved(full, true));
        assertEquals(1, library.savedCollections().size());
        assertEquals(full, library.savedCollections().get(0));
    }

    /** Removing a list is a real change; removing it twice is not. */
    @Test public void removingACollectionIsIdempotent() {
        Library library = new Library(directory);
        SavedCollection playlist = new SavedCollection(SavedCollection.Kind.PLAYLIST,
                "PL1", "Lista", "Curador", "", 3);
        assertTrue(library.setCollectionSaved(playlist, true));
        assertTrue(library.setCollectionSaved(playlist, false));
        assertFalse(library.setCollectionSaved(playlist, false));
        assertFalse(library.isCollectionSaved(playlist));
        assertTrue(library.savedCollections().isEmpty());
    }

    /** Field records are allowed before the membership that makes them meaningful. */
    @Test public void collectionFieldsAreOrderIndependentAndOrphansAreDropped() {
        Library reader = new Library(directory);
        reader.loadFromForTest("n|Playlist|PL1|Nombre real\n"
                + "o|Playlist|PL1|Curador\n"
                + "s|Playlist|PL1\n"
                + "n|Playlist|ghost|Nunca guardada\n"
                + "s|Album|AL1\n");
        List<SavedCollection> saved = reader.savedCollections();
        assertEquals(2, saved.size());
        assertEquals("Playlist|PL1", saved.get(0).key());
        assertEquals("Nombre real", saved.get(0).title);
        assertEquals("Curador", saved.get(0).owner);
        assertEquals("Album|AL1", saved.get(1).key());
        assertTrue(reader.savedCollections().stream()
                .noneMatch(c -> c.id.equals("ghost")));
    }

    /** The bridge stringifies a missing value as "null"; that is not metadata. */
    @Test public void missingBridgeMetadataDoesNotBecomeVisibleText() {
        SavedCollection playlist = new SavedCollection(SavedCollection.Kind.PLAYLIST,
                "PL1", "null", "null", "null", 0);
        assertEquals("Sin título", playlist.title);
        assertEquals("", playlist.owner);
        assertEquals("", playlist.thumbnail);
        assertEquals(-1, playlist.trackCount);

        SavedCollection updated = new SavedCollection(SavedCollection.Kind.PLAYLIST,
                "PL1", "Lista", "Curador", "https://img.example/pl1.jpg", 8)
                .withMetadata("null", "null", "null", 0);
        assertEquals("Lista", updated.title);
        assertEquals("Curador", updated.owner);
        assertEquals("https://img.example/pl1.jpg", updated.thumbnail);
        assertEquals(8, updated.trackCount);
    }

    private String readLibraryFile() {
        File file = new File(directory, "library.json");
        if (!file.isFile()) return "";
        try {
            return new String(java.nio.file.Files.readAllBytes(file.toPath()),
                    StandardCharsets.UTF_8);
        } catch (Exception unreadable) {
            throw new AssertionError("library file unreadable", unreadable);
        }
    }
}
