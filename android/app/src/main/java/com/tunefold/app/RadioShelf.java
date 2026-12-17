package com.tunefold.app;

import android.content.Context;
import android.view.View;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;

/**
 * The Radio category of L1K3D: the two ways a station can start, as tiles.
 *
 * <p>The station itself is generated and belongs to the player, so this shelf
 * carries the starters and not a saved object. It updates from the current track
 * without rebuilding on every session tick.
 */
@android.annotation.SuppressLint("ViewConstructor")
final class RadioShelf extends LinearLayout {

    private final SectionHeader header;
    private final HorizontalScrollView scroll;
    private final LinearLayout row;
    private final DiscoveryTile songTile;
    private final DiscoveryTile artistTile;

    private String rendered = null;

    RadioShelf(Context context) {
        super(context);
        DesignTokens.init(context);
        setOrientation(VERTICAL);

        header = new SectionHeader(context);
        LayoutParams headerParams = new LayoutParams(LayoutParams.MATCH_PARENT,
                LayoutParams.WRAP_CONTENT);
        headerParams.topMargin = DesignTokens.dp(DesignTokens.SECTION_GAP);
        headerParams.bottomMargin = DesignTokens.dp(DesignTokens.GAP_TIGHT);
        addView(header, headerParams);
        header.setTitle("Radio", SectionHeader.NO_COUNT);

        scroll = new HorizontalScrollView(context);
        scroll.setHorizontalScrollBarEnabled(false);
        row = new LinearLayout(context);
        row.setOrientation(HORIZONTAL);
        scroll.addView(row, new LayoutParams(LayoutParams.WRAP_CONTENT,
                LayoutParams.WRAP_CONTENT));
        addView(scroll, new LayoutParams(LayoutParams.MATCH_PARENT,
                LayoutParams.WRAP_CONTENT));

        songTile = new DiscoveryTile(context);
        songTile.setVariant(DiscoveryTile.Variant.FEATURED);
        row.addView(songTile, new LayoutParams(DesignTokens.dp(160),
                LayoutParams.WRAP_CONTENT));

        artistTile = new DiscoveryTile(context);
        artistTile.setVariant(DiscoveryTile.Variant.FEATURED);
        row.addView(artistTile, new LayoutParams(DesignTokens.dp(160),
                LayoutParams.WRAP_CONTENT));

        setVisibility(GONE);
    }

    /**
     * Shows the current station starters, or hides the shelf with no track.
     *
     * @param current   what the player is on, or {@code null}
     * @param radioOn   whether a station is already running
     */
    void submit(MediaTrack current, boolean radioOn) {
        if (current == null) {
            setVisibility(GONE);
            rendered = "";
            return;
        }
        String artist = current.artist == null || current.artist.trim().isEmpty()
                ? (current.channel == null ? "" : current.channel.trim())
                : current.artist.trim();
        String identity = current.key() == null ? current.thumbnail : current.key().toString();
        String signature = identity + "\n" + current.title + "\n" + artist + "\n"
                + current.thumbnail + "\n" + radioOn;
        if (signature.equals(rendered)) return;
        rendered = signature;

        MainActivity activity = (MainActivity) getContext();
        setVisibility(VISIBLE);

        songTile.setIdentity(identity);
        songTile.setCoverSource(current.thumbnail);
        songTile.setTitle(radioOn ? "Detener radio" : "Radio de esta canción");
        songTile.setSubtitle(current.title);
        songTile.setCategory("Canción");
        loadCover(activity, current, songTile);
        songTile.setOnClickListener(view -> {
            if (radioOn) activity.stopRadio();
            else activity.startRadioFromCurrentTrack();
        });

        if (artist.isEmpty()) {
            artistTile.setVisibility(GONE);
            return;
        }
        artistTile.setVisibility(VISIBLE);
        artistTile.setIdentity(identity);
        artistTile.setCoverSource(current.thumbnail);
        artistTile.setTitle("Radio del artista");
        artistTile.setSubtitle(artist);
        artistTile.setCategory("Artista");
        loadCover(activity, current, artistTile);
        artistTile.setOnClickListener(view -> activity.startRadioFromCurrentArtist());
    }

    private static void loadCover(MainActivity activity, MediaTrack track, DiscoveryTile tile) {
        String identity = track.key() == null ? track.thumbnail : track.key().toString();
        tile.artwork().expectCover(identity);
        if (!track.thumbnail.isEmpty()) activity.loadAlbumArtwork(track, tile.artwork());
    }

    /** Test hook: whether the shelf is currently taking part in the page. */
    boolean shelfVisible() { return getVisibility() == View.VISIBLE; }
}
