package com.tunefold.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;

/** Shuffling a generated station keeps what is playing where it is. */
public class PlaybackSessionShuffleTest {

    private static List<MediaTrack> tracks(String... ids) {
        List<MediaTrack> out = new ArrayList<>();
        for (String id : ids) out.add(TestTracks.of("YouTube", id));
        return out;
    }

    private static List<String> ids(List<MediaTrack> tracks) {
        List<String> out = new ArrayList<>();
        for (MediaTrack track : tracks) out.add(track.providerId);
        return out;
    }

    @Test public void theCurrentTrackStaysFirst() {
        List<MediaTrack> shuffled = PlaybackSession.shuffledKeepingCurrent(
                tracks("a", "b", "c", "d"), TrackKey.of("YouTube", "c"), new Random(7));
        assertEquals(4, shuffled.size());
        assertEquals("c", shuffled.get(0).providerId);
    }

    @Test public void everyTrackSurvivesTheShuffle() {
        List<MediaTrack> source = tracks("a", "b", "c", "d", "e");
        List<MediaTrack> shuffled = PlaybackSession.shuffledKeepingCurrent(
                source, TrackKey.of("YouTube", "a"), new Random(3));
        assertEquals(new HashSet<>(ids(source)), new HashSet<>(ids(shuffled)));
        Set<String> unique = new HashSet<>(ids(shuffled));
        assertEquals("no duplicate is introduced", source.size(), unique.size());
    }

    @Test public void theShuffleIsSeededAndReproducible() {
        List<MediaTrack> source = tracks("a", "b", "c", "d", "e", "f");
        assertEquals(ids(PlaybackSession.shuffledKeepingCurrent(
                        source, TrackKey.of("YouTube", "a"), new Random(11))),
                ids(PlaybackSession.shuffledKeepingCurrent(
                        source, TrackKey.of("YouTube", "a"), new Random(11))));
    }

    @Test public void anAbsentCurrentStillProducesTheWholeList() {
        List<MediaTrack> source = tracks("a", "b", "c");
        List<MediaTrack> shuffled = PlaybackSession.shuffledKeepingCurrent(
                source, TrackKey.of("YouTube", "missing"), new Random(1));
        assertEquals(3, shuffled.size());
        assertTrue(new HashSet<>(ids(source)).containsAll(ids(shuffled)));
    }

    @Test public void anEmptyOrNullListHasNothingToShuffle() {
        assertTrue(PlaybackSession.shuffledKeepingCurrent(
                null, TrackKey.of("YouTube", "a"), new Random(1)).isEmpty());
        assertTrue(PlaybackSession.shuffledKeepingCurrent(
                new ArrayList<>(), TrackKey.of("YouTube", "a"), new Random(1)).isEmpty());
        assertFalse(PlaybackSession.shuffledKeepingCurrent(
                tracks("a"), TrackKey.of("YouTube", "a"), new Random(1)).isEmpty());
    }
}
