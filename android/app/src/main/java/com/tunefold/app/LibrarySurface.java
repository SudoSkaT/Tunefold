package com.tunefold.app;

import android.content.Context;

import java.util.ArrayList;
import java.util.List;

/**
 * One membership or one store, rendered the same way.
 *
 * <p>L1K3D and Descargadas differ in where the tracks come from and in nothing else:
 * both are "a list of things the user kept", and the moment they stop sharing this
 * class is the moment a fix to one of them stops being a fix to both. What each of
 * them knows is passed in by the screen through {@link #submit}.
 *
 * <p>Neither keeps its tracks. The session owns membership and the store owns files, so
 * this surface holds the rendered window and nothing else, which is what makes it safe
 * to keep four of them alive at once.
 */
@android.annotation.SuppressLint("ViewConstructor")
final class LibrarySurface extends SectionSurface {

    /** How many tracks are described before the list is truncated. */
    static final int MAX_TRACKS = 500;

    private final TrackGroup group;
    private final RadioShelf radios;
    private final CollectionShelf albums;
    private final CollectionShelf playlists;
    private final IconButton shuffle;
    private final IconButton download;
    private final String heading;
    private final List<MediaTrack> shownTracks = new ArrayList<>();

    LibrarySurface(Context context, Host host, String heading) {
        this(context, host, heading, false);
    }

    LibrarySurface(Context context, Host host, String heading, boolean withCollections) {
        super(context, host);
        this.heading = heading;

        // L1K3D is more than one kind of thing now: songs, generated stations,
        // albums and playlists. Each category gets its own shelf, and the track
        // list stays last so a saved album is reachable without scrolling past
        // every liked song first.
        radios = withCollections ? new RadioShelf(context) : null;
        if (radios != null) {
            addView(radios, new LayoutParams(LayoutParams.MATCH_PARENT,
                    LayoutParams.WRAP_CONTENT));
        }
        albums = withCollections ? new CollectionShelf(context, "Álbumes guardados") : null;
        if (albums != null) {
            addView(albums, new LayoutParams(LayoutParams.MATCH_PARENT,
                    LayoutParams.WRAP_CONTENT));
        }
        playlists = withCollections ? new CollectionShelf(context, "Listas guardadas") : null;
        if (playlists != null) {
            addView(playlists, new LayoutParams(LayoutParams.MATCH_PARENT,
                    LayoutParams.WRAP_CONTENT));
        }

        group = new TrackGroup(context, heading, host.rowPool(), host, host.scrollHost());
        addView(group, new LayoutParams(LayoutParams.MATCH_PARENT,
                LayoutParams.WRAP_CONTENT));

        if (withCollections) {
            shuffle = new IconButton(context);
            shuffle.setAction(Icon.SHUFFLE, "Shuffle L1K3D");
            shuffle.setOnClickListener(view -> {
                MainActivity activity = (MainActivity) getContext();
                activity.shuffleTracks(new ArrayList<>(shownTracks));
            });
            group.addHeaderAction(shuffle);

            download = new IconButton(context);
            download.setAction(Icon.DOWNLOAD, "Download all of L1K3D");
            download.setOnClickListener(view -> {
                MainActivity activity = (MainActivity) getContext();
                activity.downloadTracks(new ArrayList<>(shownTracks));
            });
            group.addHeaderAction(download);
            updateActions();
        } else {
            shuffle = null;
            download = null;
        }
    }

    /**
     * Shows the whole lists this library holds, grouped by kind above the tracks.
     *
     * <p>A saved list is not a track member, so it gets its own shelf and its own
     * count; the track group below keeps counting tracks.
     */
    void submitCollections(List<SavedCollection> value, CollectionShelf.Callbacks callbacks,
            CollectionShelf.ArtworkLoader loader) {
        if (albums == null) return;
        albums.submit(ofKind(value, SavedCollection.Kind.ALBUM), callbacks, loader);
        playlists.submit(ofKind(value, SavedCollection.Kind.PLAYLIST), callbacks, loader);
    }

    /** The saved lists of one kind, in the order the library keeps them. */
    static List<SavedCollection> ofKind(List<SavedCollection> value, SavedCollection.Kind kind) {
        List<SavedCollection> out = new ArrayList<>();
        if (value == null || kind == null) return out;
        for (SavedCollection collection : value) {
            if (collection != null && collection.kind == kind) out.add(collection);
        }
        return out;
    }

    /**
     * Shows what the caller knows.
     *
     * <p>Truncating is not a compromise: a list with ten thousand rows would build ten
     * thousand worth of data to show eight, and the first screenful is the only part
     * anybody reaches by scrolling.
     */
    void submit(List<MediaTrack> tracks, boolean loading, CharSequence empty,
            CharSequence error) {
        shownTracks.clear();
        if (tracks != null) shownTracks.addAll(tracks);
        updateActions();
        // `empty` is the caller's wording for "there is nothing here yet"; the group's
        // own state machine decides whether that is an empty section or content.
        if (tracks == null || tracks.isEmpty()) {
            if (error != null) {
                group.setTitle(heading, 0);
                group.showError(error, null);
                return;
            }
            if (loading) {
                group.setTitle(heading, 0);
                group.showLoading();
                return;
            }
        }
        List<MediaTrack> value = tracks == null ? new ArrayList<>() : tracks;
        updateHeading(value.size());
        group.setActiveTrack(activeKey());
        if (error != null) {
            group.showError(error, null);
            return;
        }
        group.show(value, loading);
    }

    private void updateActions() {
        if (shuffle == null || download == null) return;
        boolean enabled = !shownTracks.isEmpty();
        shuffle.setEnabled(enabled);
        download.setEnabled(enabled);
        shuffle.setAlpha(enabled ? 1f : 0.5f);
        download.setAlpha(enabled ? 1f : 0.5f);

        MainActivity activity = (MainActivity) getContext();
        TrackDownloader.BatchProgress batch = activity.downloadProgress();
        if (batch != null && batch.isActive()) {
            download.setAction(Icon.DOWNLOAD,
                    batch.summary() + ". Toca para añadir más pistas.");
        } else if (enabled && allDownloaded(activity)) {
            download.setAction(Icon.DOWNLOADED, "Todas las pistas descargadas");
        } else {
            download.setAction(Icon.DOWNLOAD, "Download all of L1K3D");
        }
    }

    /** The heading stays a live summary while a batch is running. */
    private void updateHeading(int count) {
        TrackDownloader.BatchProgress batch =
                ((MainActivity) getContext()).downloadProgress();
        CharSequence title = heading;
        if (batch != null && batch.isActive()) {
            title = heading + " · " + batch.summary();
        }
        group.setTitle(title, count);
    }

    private boolean allDownloaded(MainActivity activity) {
        for (MediaTrack track : shownTracks) {
            if (track == null || !activity.downloadOf(track).isDownloaded()) return false;
        }
        return true;
    }

    @Override void onEnter() { }

    @Override void onShow() {
        group.setActiveTrack(activeKey());
        renderRadio();
    }

    @Override void setActiveKey(TrackKey key) { group.setActiveTrack(key); }

    private TrackKey activeKey() {
        MainActivity activity = (MainActivity) getContext();
        return activity.sessionForSurfaces() == null ? null
                : activity.sessionForSurfaces().snapshot().currentKey;
    }

    @Override void refresh() {
        group.refresh();
        updateActions();
        updateHeading(shownTracks.size());
        renderRadio();
    }

    private void renderRadio() {
        if (radios == null) return;
        PlaybackSession session = ((MainActivity) getContext()).sessionForSurfaces();
        if (session == null) {
            radios.submit(null, false);
            return;
        }
        radios.submit(session.snapshot().currentTrack, session.radioOn());
    }

    /** The truncation rule, as a pure function so the bound is a test. */
    static int limit(int count) { return count < MAX_TRACKS ? count : MAX_TRACKS; }
}