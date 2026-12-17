package com.tunefold.app;

import android.content.Context;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

final class AlbumDetailSurface extends SectionSurface {

    private final ArtworkView artwork;
    private final TextView title;
    private final TextView artist;
    private final TextView meta;
    private final TrackGroup tracks;
    private final IconButton back;
    private final IconButton play;
    private final IconButton save;
    private final IconButton download;

    private MediaTrack album;
    private SavedCollection collection;
    private List<MediaTrack> loadedTracks = new ArrayList<>();

    AlbumDetailSurface(Context context, Host host) {
        super(context, host);
        setVisibility(View.GONE);

        LinearLayout header = new LinearLayout(context);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        back = new IconButton(context);
        back.setAction(Icon.BACK, "Back");
        back.setOnClickListener(view -> ((MainActivity) context).closeAlbumDetail());
        header.addView(back, new LinearLayout.LayoutParams(
                DesignTokens.dp(DesignTokens.CONTROL_TARGET),
                DesignTokens.dp(DesignTokens.CONTROL_TARGET)));
        title = new TextView(context);
        title.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, DesignTokens.TYPE_TITLE_SIZE);
        title.setTextColor(DesignTokens.Palette.ON_SURFACE);
        title.setMaxLines(2);
        title.setEllipsize(android.text.TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams titleParams = new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        titleParams.leftMargin = DesignTokens.dp(DesignTokens.SPACE_2);
        header.addView(title, titleParams);
        addView(header, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));

        artwork = new ArtworkView(context);
        artwork.setCornerRadiusDp(DesignTokens.RADIUS_LARGE);
        int side = DesignTokens.dp(160);
        LinearLayout.LayoutParams artParams = new LinearLayout.LayoutParams(side, side);
        artParams.gravity = Gravity.CENTER_HORIZONTAL;
        artParams.topMargin = DesignTokens.dp(DesignTokens.SPACE_3);
        addView(artwork, artParams);

        artist = new TextView(context);
        artist.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, DesignTokens.TYPE_BODY_SIZE);
        artist.setTextColor(DesignTokens.Palette.ON_SURFACE_MUTED);
        artist.setGravity(Gravity.CENTER_HORIZONTAL);
        addView(artist, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));

        meta = new TextView(context);
        meta.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, DesignTokens.TYPE_CAPTION_SIZE);
        meta.setTextColor(DesignTokens.Palette.ON_SURFACE_MUTED);
        meta.setGravity(Gravity.CENTER_HORIZONTAL);
        addView(meta, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));

        LinearLayout controls = new LinearLayout(context);
        controls.setOrientation(LinearLayout.HORIZONTAL);
        controls.setGravity(Gravity.CENTER);
        play = new IconButton(context);
        play.setAction(Icon.PLAY, "Play album");
        play.setOnClickListener(view -> playAlbum(false));
        controls.addView(play, new LinearLayout.LayoutParams(
                DesignTokens.dp(DesignTokens.CONTROL_TARGET),
                DesignTokens.dp(DesignTokens.CONTROL_TARGET)));
        IconButton shuffle = new IconButton(context);
        shuffle.setAction(Icon.SHUFFLE, "Play album shuffled");
        shuffle.setOnClickListener(view -> playAlbum(true));
        controls.addView(shuffle, new LinearLayout.LayoutParams(
                DesignTokens.dp(DesignTokens.CONTROL_TARGET),
                DesignTokens.dp(DesignTokens.CONTROL_TARGET)));
        save = new IconButton(context);
        save.setAction(Icon.HEART, "Save to L1K3D");
        save.setOnClickListener(view -> toggleSaved());
        controls.addView(save, new LinearLayout.LayoutParams(
                DesignTokens.dp(DesignTokens.CONTROL_TARGET),
                DesignTokens.dp(DesignTokens.CONTROL_TARGET)));
        download = new IconButton(context);
        download.setAction(Icon.DOWNLOAD, "Download all");
        download.setOnClickListener(view -> downloadAll());
        controls.addView(download, new LinearLayout.LayoutParams(
                DesignTokens.dp(DesignTokens.CONTROL_TARGET),
                DesignTokens.dp(DesignTokens.CONTROL_TARGET)));
        addView(controls, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));

        tracks = new TrackGroup(context, "Tracks", host.rowPool(), host, host.scrollHost());
        tracks.setRangeListener((first, count) -> { });
        addView(tracks, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));
    }

    void open(MediaTrack value) {
        collection = SavedCollection.fromTrack(value, -1);
        bindHeader(value);
    }

    /** Opens a whole list the user already saved, with its known metadata. */
    void openCollection(SavedCollection value) {
        if (value == null) return;
        collection = value;
        bindHeader(value.asTrack());
        title.setText(value.title);
        artist.setText(value.owner);
        meta.setText(value.subtitle());
    }

    private void bindHeader(MediaTrack value) {
        album = value;
        loadedTracks.clear();
        title.setText(value == null ? "" : value.title);
        String attribution = value == null ? ""
                : (value.artist.isEmpty() ? value.channel : value.artist);
        artist.setText(attribution);
        meta.setText("");
        boolean list = collection != null && collection.isPlaylist();
        play.setAction(Icon.PLAY, list ? "Play list" : "Play album");
        tracks.showLoading();
        tracks.setVisibleGroup(true);
        refreshActions();
        if (value != null) {
            ((MainActivity) getContext()).loadAlbumArtwork(value, artwork);
            artwork.expectCover(value.key() == null ? "" : value.key().toString());
        }
    }

    void setTracks(List<MediaTrack> value, String error) {
        if (album == null) return;
        loadedTracks = value == null ? new ArrayList<>() : new ArrayList<>(value);
        if (collection != null && error == null) {
            collection = new SavedCollection(collection.kind, collection.id, collection.title,
                    collection.owner, collection.thumbnail, loadedTracks.size());
        }
        refreshActions();
        if (error != null) {
            meta.setText("");
            tracks.showError(error, () -> { });
            return;
        }
        if (loadedTracks.isEmpty()) {
            tracks.showEmpty("No tracks");
            updateMeta();
            return;
        }
        updateMeta();
        tracks.show(loadedTracks, false);
        tracks.setRangeListener((first, count) -> { });
    }

    /** Keeps the two whole-list actions truthful about what the header knows. */
    private void refreshActions() {
        SavedCollection current = collection;
        boolean savable = current != null && !current.id.isEmpty()
                && !"DownloadedAlbum".equals(album == null ? "" : album.provider);
        save.setVisibility(savable ? View.VISIBLE : View.GONE);
        download.setVisibility(savable ? View.VISIBLE : View.GONE);
        if (!savable) return;
        boolean saved = ((MainActivity) getContext()).isCollectionSaved(current);
        save.setAction(saved ? Icon.HEART_FILLED : Icon.HEART,
                saved ? "Remove from L1K3D" : "Save to L1K3D");
        boolean canDownload = !loadedTracks.isEmpty();
        download.setEnabled(canDownload);
        download.setAlpha(canDownload ? 1f : 0.5f);

        MainActivity activity = (MainActivity) getContext();
        TrackDownloader.BatchProgress batch = activity.downloadProgress();
        if (batch != null && batch.isActive()) {
            download.setAction(Icon.DOWNLOAD,
                    batch.summary() + ". Toca para añadir más pistas.");
        } else if (canDownload && allDownloaded(activity)) {
            download.setAction(Icon.DOWNLOADED, "Todas las pistas descargadas");
        } else {
            download.setAction(Icon.DOWNLOAD, "Download all");
        }
        updateMeta();
    }

    private boolean allDownloaded(MainActivity activity) {
        for (MediaTrack track : loadedTracks) {
            if (track == null || !activity.downloadOf(track).isDownloaded()) return false;
        }
        return true;
    }

    private void updateMeta() {
        String base = summary(loadedTracks);
        TrackDownloader.BatchProgress batch =
                ((MainActivity) getContext()).downloadProgress();
        meta.setText(batch != null && batch.isActive()
                ? base + " · " + batch.summary() : base);
    }

    private void toggleSaved() {
        SavedCollection current = collection;
        if (current == null || current.id.isEmpty()) return;
        MainActivity activity = (MainActivity) getContext();
        boolean saved = activity.isCollectionSaved(current);
        activity.setCollectionSaved(current, !saved);
        refreshActions();
    }

    private void downloadAll() {
        if (loadedTracks.isEmpty()) return;
        ((MainActivity) getContext()).downloadTracks(new ArrayList<>(loadedTracks));
    }

    private void playAlbum(boolean shuffleMode) {
        if (loadedTracks.isEmpty()) return;
        List<MediaTrack> toPlay = new ArrayList<>(loadedTracks);
        if (shuffleMode) Collections.shuffle(toPlay);
        ((MainActivity) getContext()).playAlbumTracks(toPlay);
    }

    /**
     * Honest album summary: the total appears only when every loaded track has a
     * known duration. A partial sum would silently under-report the album.
     */
    static String summary(List<MediaTrack> tracks) {
        int songs = tracks == null ? 0 : tracks.size();
        if (songs == 0) return "0 songs";
        long totalMs = 0L;
        for (MediaTrack track : tracks) {
            if (track == null || !track.hasDuration()) return songs + " songs";
            totalMs += track.durationMs;
        }
        return songs + " songs · " + TimeFormat.time(totalMs);
    }

    @Override void onEnter() { }

    @Override void onShow() { refreshActions(); }

    /** Download notifications arrive through the session; keep rows and actions current. */
    @Override void refresh() {
        tracks.refresh();
        refreshActions();
    }

    @Override void setActiveKey(TrackKey key) {
        tracks.setActiveTrack(key);
    }

}