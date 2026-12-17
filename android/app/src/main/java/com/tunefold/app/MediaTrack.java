package com.tunefold.app;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Provider-neutral subset of the Rust domain Track, retaining its canonical JSON
 * identity.
 *
 * <p>Identity is {@code provider + providerTrackId} (see {@link TrackKey}) and
 * is deliberately independent of this object's title, artist or any URL.
 */
final class MediaTrack {
    /** Duration meaning "not known"; non-positive values are normalised to this. */
    static final long UNKNOWN_DURATION = -1L;

    final String title, provider, providerId, providerUrl, thumbnail, rawJson;
    final String artist, channel, album, artistRole;
    final long durationMs;
    volatile String artworkCachePath = "";

    /**
     * Canonical construction.
     *
     * <p>{@link #fromJson} delegates here, so provider data and test data go
     * through exactly one path and cannot drift apart.
     */
    MediaTrack(String provider, String providerId, String title, String artist, String channel,
               String album, String artistRole, long durationMs, String thumbnail,
               String providerUrl, String rawJson) {
        this.provider = provider == null ? "" : provider;
        this.providerId = providerId == null ? "" : providerId;
        this.title = title == null ? "Untitled" : title;
        this.artist = artist == null ? "" : artist;
        this.channel = channel == null ? "" : channel;
        this.album = album == null ? "" : album;
        this.artistRole = artistRole == null ? "artist" : artistRole;
        this.durationMs = durationMs > 0L ? durationMs : UNKNOWN_DURATION;
        this.thumbnail = thumbnail == null ? "" : thumbnail;
        this.providerUrl = providerUrl == null ? "" : providerUrl;
        this.rawJson = rawJson == null ? "{}" : rawJson;
    }

    /** Parses the provider's JSON representation. */
    static MediaTrack fromJson(JSONObject value) {
        String title = value.optString("title", "Untitled");
        String provider = value.optString("source", "unknown");
        String providerId = value.optString("external_id", "");
        String providerUrl = value.optString("url", "");
        JSONObject image = value.optJSONObject("thumbnail");
        String thumbnail = image == null ? "" : image.optString("url", "");
        JSONObject duration = value.optJSONObject("duration");
        long durationMs = duration == null ? UNKNOWN_DURATION
                : durationMs(duration.optLong("secs", UNKNOWN_DURATION),
                        duration.optLong("nanos", 0L));
        JSONArray artists = value.optJSONArray("artists");
        String name = "";
        String role = "artist";
        if (artists != null && artists.length() > 0) {
            JSONObject first = artists.optJSONObject(0);
            if (first != null) {
                name = first.optString("name", "");
                role = first.optString("role", "artist");
            }
        }
        // A channel is an attribution, not a performing artist.
        String artist = "channel".equals(role) ? "" : name;
        String channel = "channel".equals(role) ? name : "";
        JSONObject collection = value.optJSONObject("album");
        String album = collection == null ? "" : collection.optString("title",
                collection.optString("name", ""));
        return new MediaTrack(provider, providerId, title, artist, channel, album, role,
                durationMs, thumbnail, providerUrl, value.toString());
    }

    /**
     * Converts the provider's {@code {secs,nanos}} pair to milliseconds.
     *
     * <p>Missing or non-positive values are unknown, never a fabricated
     * {@code 0:00}. A provider that omits the field and one that sends zero mean
     * the same thing to every caller.
     */
    static long durationMs(long seconds, long nanos) {
        if (seconds < 0L || nanos < 0L) return UNKNOWN_DURATION;
        long milliseconds = seconds * 1000L + nanos / 1_000_000L;
        return milliseconds > 0L ? milliseconds : UNKNOWN_DURATION;
    }

    /** True when this track's duration is known. */
    boolean hasDuration() { return durationMs > 0L; }

    /**
     * Fills metadata that outlived the provider object, without replacing what is
     * already known.
     *
     * <p>A queue entry can arrive with only an identity and a title while the
     * library or a download sidecar still remembers its cover, artist, album,
     * duration or source. This is the one merge rule those paths share, so a
     * remembered field can never overwrite a fresher one and a missing field can
     * never stay missing just because it arrived on a different path.
     */
    MediaTrack withFallbacks(String fallbackArtist, String fallbackAlbum,
            long fallbackDurationMs, String fallbackThumbnail, String fallbackSource) {
        String nextArtist = artist;
        String nextChannel = channel;
        String nextAlbum = album;
        String nextThumbnail = thumbnail;
        String nextSource = providerUrl;
        long nextDuration = durationMs;

        String rememberedArtist = clean(fallbackArtist);
        if (nextArtist.isEmpty() && nextChannel.isEmpty() && !rememberedArtist.isEmpty()) {
            if ("channel".equals(artistRole)) nextChannel = rememberedArtist;
            else nextArtist = rememberedArtist;
        }
        String rememberedAlbum = clean(fallbackAlbum);
        if (nextAlbum.isEmpty() && !rememberedAlbum.isEmpty()) nextAlbum = rememberedAlbum;
        if (nextDuration <= 0L && fallbackDurationMs > 0L) nextDuration = fallbackDurationMs;
        String rememberedThumbnail = clean(fallbackThumbnail);
        if (nextThumbnail.isEmpty() && !rememberedThumbnail.isEmpty()) {
            nextThumbnail = rememberedThumbnail;
        }
        String rememberedSource = clean(fallbackSource);
        if (nextSource.isEmpty() && !rememberedSource.isEmpty()) nextSource = rememberedSource;

        if (nextArtist.equals(artist) && nextChannel.equals(channel)
                && nextAlbum.equals(album) && nextDuration == durationMs
                && nextThumbnail.equals(thumbnail) && nextSource.equals(providerUrl)) {
            return this;
        }
        MediaTrack completed = new MediaTrack(provider, providerId, title, nextArtist, nextChannel,
                nextAlbum, artistRole, nextDuration, nextThumbnail, nextSource, rawJson);
        completed.artworkCachePath = artworkCachePath;
        return completed;
    }

    private static String clean(String value) {
        return value == null ? "" : value.trim();
    }

    /** Stable identity of this track, or {@code null} when it has none. */
    TrackKey key() { return TrackKey.of(provider, providerId); }

    /** True when this row came from the local download store, not the provider. */
    boolean isLocal() {
        return provider != null && provider.startsWith("Downloaded");
    }

    String displayText() {
        String attribution = artist.isEmpty() ? channel : artist;
        return attribution.isEmpty() ? title : title + " — " + attribution;
    }
}