package com.tunefold.app;

import java.util.Objects;

/**
 * A whole album or playlist the user decided to keep.
 *
 * <p>L1K3D has always been membership of <em>tracks</em>, and that is still the
 * right model for a song. A list is a different thing: the user is saving the
 * collection, not the individual rows, so it gets its own identity, its own
 * persisted metadata and its own detail surface (the same one albums already
 * use). Opening a saved list fetches its entries from the provider, so the
 * membership stays honest even when the list changes upstream.
 *
 * <p>The provider field of {@link #asTrack()} is the kind marker the existing
 * album/playlist UI already understands: {@code "Album"} for an album,
 * {@code "Playlist"} for a provider-hosted playlist. The actual YouTube id is
 * {@link #id}.
 */
final class SavedCollection {

    enum Kind { ALBUM, PLAYLIST }

    final Kind kind;
    final String id;
    final String title;
    final String owner;
    final String thumbnail;
    /** Known entry count, or {@code -1} when the provider did not say. */
    final int trackCount;

    SavedCollection(Kind kind, String id, String title, String owner, String thumbnail,
            int trackCount) {
        this.kind = kind == null ? Kind.ALBUM : kind;
        this.id = id == null ? "" : id;
        String cleanTitle = clean(title);
        this.title = cleanTitle.isEmpty() ? "Sin título" : cleanTitle;
        this.owner = clean(owner);
        this.thumbnail = clean(thumbnail);
        this.trackCount = trackCount > 0 ? trackCount : -1;
    }

    /**
     * The Android JSON bridge stringifies a missing value as {@code "null"}.
     * Such a value is unknown, not a person or a title.
     */
    private static String clean(String value) {
        if (value == null) return "";
        String trimmed = value.trim();
        if (trimmed.equalsIgnoreCase("null") || trimmed.equalsIgnoreCase("undefined")) {
            return "";
        }
        return value;
    }

    /** The provider marker the existing album/playlist rows use. */
    String storageProvider() {
        return kind == Kind.PLAYLIST ? "Playlist" : "Album";
    }

    /** Stable identity across restarts. */
    String key() {
        return storageProvider() + "|" + id;
    }

    /** Identity used by artwork caches, which must not collide with track ids. */
    String artworkIdentity() {
        return "collection:" + key();
    }

    boolean isPlaylist() { return kind == Kind.PLAYLIST; }

    /** The shape the existing rows and the detail surface already understand. */
    MediaTrack asTrack() {
        return new MediaTrack(storageProvider(), id, title, owner, "", "", "artist", -1,
                thumbnail, "", "{}");
    }

    /** Second line of a collection row: what it is and how much it holds. */
    String subtitle() {
        StringBuilder text = new StringBuilder(isPlaylist() ? "Lista" : "Álbum");
        if (!owner.trim().isEmpty()) text.append(" · ").append(owner.trim());
        if (trackCount > 0) text.append(" · ").append(trackCount).append(" pistas");
        return text.toString();
    }

    /** Builds the saved form of an album or playlist row. */
    static SavedCollection fromTrack(MediaTrack track, int count) {
        Kind kind = kindOf(track);
        if (kind == null) return null;
        String owner = track.artist == null || track.artist.trim().isEmpty()
                ? (track.channel == null ? "" : track.channel) : track.artist;
        return new SavedCollection(kind, track.providerId, track.title, owner,
                track.thumbnail, count);
    }

    static Kind kindOf(MediaTrack track) {
        if (track == null) return null;
        if ("Playlist".equals(track.provider)) return Kind.PLAYLIST;
        if ("Album".equals(track.provider)) return Kind.ALBUM;
        return null;
    }

    /** Same list, possibly with metadata a provider round trip has just taught us. */
    SavedCollection withMetadata(String nextTitle, String nextOwner, String nextThumbnail,
            int nextCount) {
        String title = clean(nextTitle);
        String owner = clean(nextOwner);
        String thumbnail = clean(nextThumbnail);
        return new SavedCollection(kind, id,
                title.isEmpty() ? this.title : title,
                owner.isEmpty() ? this.owner : owner,
                thumbnail.isEmpty() ? this.thumbnail : thumbnail,
                nextCount > 0 ? nextCount : trackCount);
    }

    @Override public boolean equals(Object other) {
        if (this == other) return true;
        if (!(other instanceof SavedCollection)) return false;
        SavedCollection that = (SavedCollection) other;
        return kind == that.kind
                && id.equals(that.id)
                && title.equals(that.title)
                && owner.equals(that.owner)
                && thumbnail.equals(that.thumbnail)
                && trackCount == that.trackCount;
    }

    @Override public int hashCode() {
        return Objects.hash(kind, id, title, owner, thumbnail, trackCount);
    }
}
