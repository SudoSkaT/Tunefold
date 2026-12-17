package com.tunefold.app;

import android.content.Context;
import android.view.View;
import android.widget.HorizontalScrollView;
import android.widget.ScrollView;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.Set;
import java.util.List;

/**
 * Home: what to play next, in the order a person reaches for it.
 *
 * <p><b>The order is the design.</b> There is exactly one thing the screen is for:
 * starting something, or continuing what is already started. So the screen is
 * <ol>
 *   <li><b>Continue listening</b>, when something is playing — the queue as a list,
 *       which the user can edit, not a picture of one;</li>
 *   <li><b>Start here</b>, when nothing is: what can be played right now, which is
 *       either what they saved or the one action that can produce something to save;</li>
 *   <li><b>L1K3D</b>, as a <em>preview</em> — a handful of the most recent, with the
 *       heading leading to all of them;</li>
 *   <li><b>Recommended</b>, asked for once per track.</li>
 * </ol>
 *
 * <p><b>Nothing is shown twice.</b> A block that previews something the user can
 * already open is not a second copy of it, it is a way in; and the count in the
 * heading is the true count, not the number of rows that survived the preview. Before
 * this, Home carried the whole of L1K3D and nothing anywhere led out of it.
 *
 * <h3>Reload policy</h3>
 * Recommendations are a provider round trip, so they are asked for once per track, not
 * once per render. The local blocks are local and re-derive when their input moves —
 * membership for L1K3D, the queue for "continue listening" — and not one time in
 * between. The session notifies its observers twice a second for every reason at
 * once, and a screen that rebuilds itself on each of those notifications is rebuilding
 * the same rows to show the same picture while the user reads it.
 *
 * <p>The player is deliberately <b>not</b> here: it is one tap away in the strip at
 * the bottom, always, and embedding it would make Home a screen whose main content is
 * a control the user already has.
 */
@android.annotation.SuppressLint("ViewConstructor")
final class HomeSurface extends SectionSurface {

    /** Where the blocks lead; the screen owns navigation, the surface owns content. */
    interface Navigation {
        void openSearch();
        void openLiked();
        void openDownloads();
    }

    /**
     * How much of L1K3D a preview shows.
     *
     * <p>Enough to recognise what it is and enough to start from; the rest is one tap
     * away on the heading. A preview that is the whole list is not a preview, and a
     * library of five hundred rows on the discovery screen is a list the user has to
     * scroll past to reach anything else.
     */
    private static final int PREVIEW_ROWS = 6;

    private final Navigation navigation;
    private final HorizontalScrollView discoveryScroll;
    private final android.widget.LinearLayout discoveryRow;
    private final android.widget.TextView discoveryTitle;
    private final HorizontalScrollView artistsScroll;
    private final android.widget.LinearLayout artistsRow;
    private final android.widget.TextView artistsTitle;
    private final HorizontalScrollView albumsScroll;
    private final android.widget.LinearLayout albumsRow;
    private final android.widget.TextView albumsTitle;

    private final android.widget.TextView continueTitle;
    private final HorizontalScrollView continueScroll;
    private final android.widget.LinearLayout continueRow;
    private final android.widget.TextView continueState;
    private final android.widget.TextView likedTitle;
    private final HorizontalScrollView likedScroll;
    private final android.widget.LinearLayout likedRow;
    private final android.widget.TextView likedState;
    private final android.widget.TextView recommendedTitle;
    private final HorizontalScrollView recommendedScroll;
    private final android.widget.LinearLayout recommendedRow;
    private final SectionState recommendedState;
    private String renderedDiscoveryKey = null;
    private String renderedDiscoveryIdentity = null;
    private DiscoveryTile radioTile;
    private long discoveryGeneration;
    private String renderedArtistQuery;
    private String renderedAlbumQuery;
    /** The first thing on the screen: who Tunefold is and what the library holds. */
    private final MastheadView masthead;

    /** Identity the recommendations were asked for; {@code null} for "never". */
    private String recommendationsFor = null;
    private boolean built;

    /** Last inputs the local blocks were derived from; see the note above. */
    private TrackKey renderedActiveKey;
    private String renderedQueueSignature = "";
    private int renderedLikedRevision = -1;
    /** Download set as it was last derived; see the note at its use. */
    private int renderedDownloadsRevision = -1;
    /**
     * Revisions the masthead's counts were last read at.
     *
     * <p>Revisions, not counts: reading the counts is the expensive half, and a
     * revision is the cheap half that tells you whether the expensive half would
     * change anything.
     */
    private int renderedMastheadLikedRevision = -1;
    private int renderedMastheadDownloadsRevision = -1;
    /** Whether the masthead's last caption mentioned something playing. */
    private boolean renderedMastheadPlaying;

    HomeSurface(Context context, Host host, Navigation navigation) {
        super(context, host);
        this.navigation = navigation;
        // The order this screen is read in.
        masthead = new MastheadView(context);
        addView(masthead, new LayoutParams(LayoutParams.MATCH_PARENT,
                LayoutParams.WRAP_CONTENT));

        continueTitle = new android.widget.TextView(context);
        continueTitle.setText("Sigue escuchando");
        continueTitle.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, DesignTokens.TYPE_TITLE_SIZE);
        continueTitle.setTextColor(DesignTokens.Palette.ON_SURFACE);
        addView(continueTitle, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));
        continueScroll = new HorizontalScrollView(context);
        continueScroll.setHorizontalScrollBarEnabled(false);
        continueRow = new android.widget.LinearLayout(context);
        continueRow.setOrientation(android.widget.LinearLayout.HORIZONTAL);
        continueScroll.addView(continueRow, new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT));
        addView(continueScroll, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));
        continueState = new android.widget.TextView(context);
        continueState.setTextColor(DesignTokens.Palette.ON_SURFACE_MUTED);
        addView(continueState, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));

        likedTitle = new android.widget.TextView(context);
        likedTitle.setText("L1K3D");
        likedTitle.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, DesignTokens.TYPE_TITLE_SIZE);
        likedTitle.setTextColor(DesignTokens.Palette.ON_SURFACE);
        addView(likedTitle, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));
        likedScroll = new HorizontalScrollView(context);
        likedScroll.setHorizontalScrollBarEnabled(false);
        likedRow = new android.widget.LinearLayout(context);
        likedRow.setOrientation(android.widget.LinearLayout.HORIZONTAL);
        likedScroll.addView(likedRow, new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT));
        addView(likedScroll, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));
        likedState = new android.widget.TextView(context);
        likedState.setTextColor(DesignTokens.Palette.ON_SURFACE_MUTED);
        addView(likedState, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));

        recommendedTitle = new android.widget.TextView(context);
        recommendedTitle.setText("Recomendado");
        recommendedTitle.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, DesignTokens.TYPE_TITLE_SIZE);
        recommendedTitle.setTextColor(DesignTokens.Palette.ON_SURFACE);
        addView(recommendedTitle, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));
        recommendedScroll = new HorizontalScrollView(context);
        recommendedScroll.setHorizontalScrollBarEnabled(false);
        recommendedRow = new android.widget.LinearLayout(context);
        recommendedRow.setOrientation(android.widget.LinearLayout.HORIZONTAL);
        recommendedScroll.addView(recommendedRow, new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT));
        addView(recommendedScroll, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));
        recommendedState = new SectionState(context, recommendedScroll);
        recommendedState.setActionHost(() -> loadRecommendations(true));
        recommendedState.setAction(Icon.RETRY, "Reintentar");
        addView(recommendedState, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));

        discoveryTitle = new android.widget.TextView(context);
        discoveryTitle.setText("Descubre");
        discoveryTitle.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, DesignTokens.TYPE_TITLE_SIZE);
        discoveryTitle.setTextColor(DesignTokens.Palette.ON_SURFACE);
        addView(discoveryTitle, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));

        discoveryScroll = new HorizontalScrollView(context);
        discoveryScroll.setHorizontalScrollBarEnabled(false);
        discoveryRow = new android.widget.LinearLayout(context);
        discoveryRow.setOrientation(android.widget.LinearLayout.HORIZONTAL);
        discoveryScroll.addView(discoveryRow, new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT));
        addView(discoveryScroll, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));

        artistsTitle = new android.widget.TextView(context);
        artistsTitle.setText("Artistas para descubrir");
        artistsTitle.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, DesignTokens.TYPE_TITLE_SIZE);
        artistsTitle.setTextColor(DesignTokens.Palette.ON_SURFACE);
        addView(artistsTitle, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));
        artistsScroll = new HorizontalScrollView(context);
        artistsScroll.setHorizontalScrollBarEnabled(false);
        artistsRow = new android.widget.LinearLayout(context);
        artistsRow.setOrientation(android.widget.LinearLayout.HORIZONTAL);
        artistsScroll.addView(artistsRow, new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT));
        addView(artistsScroll, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));

        albumsTitle = new android.widget.TextView(context);
        albumsTitle.setText("Álbumes para descubrir");
        albumsTitle.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, DesignTokens.TYPE_TITLE_SIZE);
        albumsTitle.setTextColor(DesignTokens.Palette.ON_SURFACE);
        addView(albumsTitle, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));
        albumsScroll = new HorizontalScrollView(context);
        albumsScroll.setHorizontalScrollBarEnabled(false);
        albumsRow = new android.widget.LinearLayout(context);
        albumsRow.setOrientation(android.widget.LinearLayout.HORIZONTAL);
        albumsScroll.addView(albumsRow, new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT));
        addView(albumsScroll, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));

    }

    /**
     * Puts the one control this screen's header may carry in the masthead row.
     *
     * <p>The diagnostics toggle is a development tool and belongs to the surface
     * the developer is looking at, not to the Activity's chrome: parked in the
     * masthead it costs 48&nbsp;dp of a row that is already there instead of a
     * full-width strip of its own above the identity.
     */
    void setAccessory(View accessory) { masthead.setAccessory(accessory); }

    private boolean force;

    @Override void onEnter() { built = true; }

    @Override void onShow() {
        if (!built) onEnter();
        // Arriving is a moment where re-deriving is right: the session may have
        // learned things — a resolved title, a new membership — while this surface
        // was on the other side of the screen.
        render(true);
    }

    @Override void onSessionChanged() { render(false); }

    /**
     * Re-derives the local blocks and asks for recommendations if they are stale.
     *
     * @param force re-derive even if no input moved; used on arrival
     */
    void render(boolean force) {
        PlaybackSession session = session();
        if (session == null) return;
        PlaybackSession.Snapshot snapshot = session.snapshot();
        TrackKey active = snapshot.currentKey;
        int likedRevision = session.libraryRevision();
        applyMasthead(session, snapshot, force);

        // Exactly one of the two top blocks is ever on screen: what is playing, or
        // what could be. Both at once would be the same information twice, which is
        // what this screen is being reorganised to stop doing.
        boolean playing = snapshot.currentTrack != null;

        // "Keep going" is the queue from the current track onwards: it changes when
        // the track or the queue does, and not one single time in between. The
        // downloads revision is in the guard because the store scan lands after the
        // first render — without it the block is drawn once, empty, and stays empty,
        // which is the same bug the downloads view had and the same fix.
        int downloadsRevision = session.downloadsRevision();
        String queueSignature = queueSignature(snapshot.queue, snapshot.queueIndex, 12);
        boolean queueMoved = !queueSignature.equals(renderedQueueSignature);
        boolean downloadsMoved = downloadsRevision != renderedDownloadsRevision;
        renderedDownloadsRevision = downloadsRevision;
        if (force || playing != (renderedActiveKey != null) || queueMoved || downloadsMoved) {
            renderedActiveKey = active;
            renderedQueueSignature = queueSignature;
            if (playing) {
                setTitleAction(continueTitle, "Sigue escuchando", null);
                java.util.List<MediaTrack> cont = continuing();
                populateSongRail(continueRow, cont, cont);
                continueState.setText(cont == null || cont.isEmpty() ? "Todavía no hay nada que reproducir." : "");
                continueScroll.setVisibility(cont == null || cont.isEmpty() ? View.GONE : View.VISIBLE);
            } else {
                renderStartHere(session, force);
            }
        }

        // L1K3D is a membership set, and a membership set has a revision.
        if (force || likedRevision != renderedLikedRevision) {
            renderedLikedRevision = likedRevision;
            List<TrackKey> keys = session.likedKeys();
            int start = previewStart(keys.size(), PREVIEW_ROWS);
            List<MediaTrack> likedPreview = new ArrayList<>();
            for (int index = start; index < keys.size(); index++) {
                MediaTrack track = session.describeRemembered(keys.get(index));
                if (track != null) likedPreview.add(track);
            }
            if (keys.isEmpty()) {
                setTitleAction(likedTitle, "L1K3D", null);
                likedState.setText("Todavía no hay nada en L1K3D.");
                likedScroll.setVisibility(View.GONE);
            } else {
                setTitleAction(likedTitle,
                        keys.size() > PREVIEW_ROWS ? "L1K3D · Ver todo" : "L1K3D",
                        keys.size() > PREVIEW_ROWS ? navigation::openLiked : null);
                populateSongRail(likedRow, likedPreview, likedPreview);
                likedState.setText("");
                likedScroll.setVisibility(View.VISIBLE);
            }
        }

        renderDiscovery(session, snapshot, force);

        MediaTrack current = snapshot.currentTrack;
        if (current == null) {
            recommendedTitle.setVisibility(View.GONE);
            recommendedState.setVisibility(View.GONE);
            recommendationsFor = null;
            return;
        }
        recommendedTitle.setVisibility(View.VISIBLE);
        recommendedState.setVisibility(View.VISIBLE);
        loadRecommendations(force = false);
    }

    /**
     * What can be played right now, for someone who has not played anything yet.
     *
     * <p>One block, and one idea: <b>what they saved to disk</b>. Not the whole
     * library — L1K3D is right below and a discovery screen that shows the same tracks
     * twice is not a discovery screen, it is a list with a heading on it. Downloads are
     * the part that is genuinely different from a taste: they are playable with no
     * network, which is exactly what somebody opening the app for the first time
     * needs.
     *
     * <p>And when there is nothing downloaded, there is nothing to offer but the one
     * action that can produce something: a recommendation is a function of something
     * played, and nothing has been played, so inventing one would mean inventing
     * tracks the app has never been told about.
     */
    private void renderStartHere(PlaybackSession session, boolean force) {
        List<TrackKey> keys = session.downloadedKeys();
        if (keys.isEmpty()) {
            setTitleAction(continueTitle, "Empieza aquí", null);
            continueState.setText("Todavía no hay nada que reproducir. Busca algo y empieza por ahí.");
            continueScroll.setVisibility(View.GONE);
            return;
        }
        setTitleAction(continueTitle,
                keys.size() > PREVIEW_ROWS ? "Empieza aquí · Ver descargas" : "Empieza aquí",
                keys.size() > PREVIEW_ROWS ? navigation::openDownloads : null);
        int start = previewStart(keys.size(), PREVIEW_ROWS);
        List<MediaTrack> previewSaved = new ArrayList<>();
        for (int index = start; index < keys.size(); index++) {
            MediaTrack track = session.describeRemembered(keys.get(index));
            if (track != null) previewSaved.add(track);
        }
        populateSongRail(continueRow, previewSaved, previewSaved);
        continueState.setText("");
        continueScroll.setVisibility(View.VISIBLE);
    }

    /**
     * The masthead: who Tunefold is, and what the library holds.
     *
     * <p><b>Cheap on purpose, and the cheapness is the whole point.</b> The session
     * notifies twice a second for every reason at once, and reading the two counts
     * is not free: L1K3D hands over a copied list and a downloads count taken from
     * identities that each have to be walked. So the counts are asked for only when a
     * <em>revision</em> moved, which is a field load — the same rule the rest of this
     * screen follows for the same reason. The greeting is compared inside the
     * masthead, because the hour moves three times a day and the label is written
     * once for each of them.
     *
     * <p>Nothing here is owned by this surface: L1K3D is membership and downloads
     * are a derived view of the store, and this only says what they currently hold.
     */
    private void applyMasthead(PlaybackSession session, PlaybackSession.Snapshot snapshot,
            boolean force) {
        boolean playing = snapshot.currentTrack != null;
        int likedRevision = session.libraryRevision();
        int downloadsRevision = session.downloadsRevision();
        String greeting = greetingForHour();
        if (force || playing != renderedMastheadPlaying
                || likedRevision != renderedMastheadLikedRevision
                || downloadsRevision != renderedMastheadDownloadsRevision
                || !greeting.equals(renderedGreeting)) {
            renderedMastheadLikedRevision = likedRevision;
            renderedMastheadDownloadsRevision = downloadsRevision;
            renderedMastheadPlaying = playing;
            // El saludo se compara aquí y no dentro del masthead porque depende de
            // dos cosas —la hora y el nombre— y sólo una de ellas la resuelve la
            // vista; si el nombre cambia, la frase cambia aunque la hora no.
            renderedGreeting = greeting;
            masthead.apply(greeting, session.likedKeys().size(),
                    session.downloadedKeys().size(), playing);
        }
    }

    /** La última frase de saludo escrita, para no repetirla. */
    private String renderedGreeting = "";

    /**
     * Part of day and name, resolved once per render.
     *
     * <p>El nombre se lee de las preferencias del propio contexto, que es donde vive
     * y no en esta pantalla: los ajustes lo escriben, esta pantalla sólo lo dice.
     */
    private String greetingForHour() {
        return MastheadView.greetingForHour(
                java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY),
                UiTheme.displayName(getContext()));
    }

    /**
     * The rows a preview shows: the most recent ones, in order.
     *
     * <p>The tail, not the head: L1K3D is membership in the order it was built, and
     * what somebody wants from a preview of their own library is what they added last —
     * which is also the only part of the list that is not already old enough to have
     * been heard on Home before.
     *
     * @param all   the whole list, in membership order
     * @param limit how many rows the preview may show
     */
    static java.util.List<MediaTrack> distinctArtists(java.util.List<MediaTrack> tracks) {
        return artistsFrom(tracks);
    }

    static java.util.List<MediaTrack> artistsFrom(java.util.List<MediaTrack> tracks) {
        java.util.List<MediaTrack> out = new java.util.ArrayList<>();
        java.util.Set<String> seen = new java.util.HashSet<>();
        if (tracks == null) return out;
        for (MediaTrack track : tracks) {
            if (track == null) continue;
            String name = track.artist == null || track.artist.trim().isEmpty()
                    ? (track.channel == null ? "" : track.channel.trim())
                    : track.artist.trim();
            if (name.isEmpty() || !seen.add(name)) continue;
            out.add(new MediaTrack(track.provider, name, name, name, track.channel, "",
                    "artist", -1, track.thumbnail, "", track.rawJson));
        }
        return out;
    }

    static java.util.List<MediaTrack> artistTiles(java.util.List<MediaTrack> tracks) {
        return artistsFrom(tracks);
    }

    static java.util.List<MediaTrack> distinctAlbums(java.util.List<MediaTrack> tracks) {
        return albumsFrom(tracks);
    }

    static java.util.List<MediaTrack> albumsFrom(java.util.List<MediaTrack> tracks) {
        java.util.List<MediaTrack> out = new java.util.ArrayList<>();
        java.util.Set<String> seen = new java.util.HashSet<>();
        if (tracks == null) return out;
        for (MediaTrack track : tracks) {
            if (track == null) continue;
            String name = track.album == null ? "" : track.album.trim();
            if (name.isEmpty()) name = track.title == null ? "" : track.title.trim();
            if (name.isEmpty() || !seen.add(name)) continue;
            out.add(new MediaTrack("Album", name, name, track.artist == null ? "" : track.artist,
                    "", name, "artist", -1, track.thumbnail, "", track.rawJson));
        }
        return out;
    }

    static java.util.List<MediaTrack> albumTiles(java.util.List<MediaTrack> tracks) {
        return albumsFrom(tracks);
    }

    static int previewStart(int size, int limit) {
        int count = Math.max(0, size);
        if (limit <= 0) return count;
        return Math.max(0, count - limit);
    }

    static java.util.List<MediaTrack> preview(java.util.List<MediaTrack> all, int limit) {
        java.util.List<MediaTrack> source = all == null ? java.util.Collections.emptyList()
                : all;
        // A block that shows nothing is empty; it is not a block that shows
        // everything because someone asked for zero rows.
        if (limit <= 0) return java.util.Collections.emptyList();
        int start = previewStart(source.size(), limit);
        if (start <= 0) return source;
        return new ArrayList<>(source.subList(start, source.size()));
    }

    /** The queue from the current track onwards: what "keep going" means. */
    private List<MediaTrack> continuing() {
        PlaybackSession session = session();
        if (session == null) return null;
        PlaybackSession.Snapshot snapshot = session.snapshot();
        if (snapshot.currentTrack == null) return null;
        List<MediaTrack> tracks = new ArrayList<>();
        tracks.add(snapshot.currentTrack);
        int from = Math.max(0, snapshot.queueIndex + 1);
        for (int i = from; i < snapshot.queue.size() && tracks.size() < 12; i++) {
            MediaTrack track = snapshot.queue.at(i);
            if (track != null) tracks.add(track);
        }
        return tracks;
    }

    private static void setTitleAction(android.widget.TextView title, CharSequence text,
            Runnable action) {
        title.setText(text);
        boolean enabled = action != null;
        title.setClickable(enabled);
        title.setFocusable(enabled);
        title.setOnClickListener(enabled ? v -> action.run() : null);
    }

    private void renderDiscovery(PlaybackSession session, PlaybackSession.Snapshot snapshot, boolean force) {
        MediaTrack current = snapshot.currentTrack;
        String identity = current == null ? "none" : identityOf(current);
        String signature = current == null ? "none"
                : identity + "\n" + current.title + "\n" + current.artist + "\n"
                        + current.channel + "\n" + current.album + "\n"
                        + current.thumbnail + "\n" + session.radioOn();
        boolean identityChanged = !identity.equals(renderedDiscoveryIdentity);
        if (!force && signature.equals(renderedDiscoveryKey)) return;
        if (identityChanged) {
            renderedDiscoveryIdentity = identity;
            discoveryGeneration++;
        }
        renderedDiscoveryKey = signature;
        long generation = discoveryGeneration;

        if (current == null) {
            discoveryRow.removeAllViews();
            artistsRow.removeAllViews();
            albumsRow.removeAllViews();
            radioTile = null;
            discoveryTitle.setVisibility(View.GONE);
            discoveryScroll.setVisibility(View.GONE);
            artistsTitle.setVisibility(View.GONE);
            artistsScroll.setVisibility(View.GONE);
            albumsTitle.setVisibility(View.GONE);
            albumsScroll.setVisibility(View.GONE);
            renderedArtistQuery = null;
            renderedAlbumQuery = null;
            return;
        }
        discoveryTitle.setVisibility(View.VISIBLE);
        discoveryScroll.setVisibility(View.VISIBLE);

        MainActivity activity = (MainActivity) getContext();
        String radioIdentity = identityOf(current);
        boolean radioChanged = radioTile == null || !radioIdentity.equals(radioTile.identity());
        if (radioChanged) {
            discoveryRow.removeAllViews();
            radioTile = new DiscoveryTile(getContext());
            radioTile.setVariant(DiscoveryTile.Variant.FEATURED);
            discoveryRow.addView(radioTile, new android.widget.LinearLayout.LayoutParams(DesignTokens.dp(160),
                    android.widget.LinearLayout.LayoutParams.WRAP_CONTENT));
        }
        radioTile.setTitle(session.radioOn() ? "Detener radio" : "Radio");
        radioTile.setSubtitle(current.title);
        radioTile.setCategory("Estación");
        boolean radioCoverChanged = radioChanged || !current.thumbnail.equals(radioTile.coverSource());
        if (radioCoverChanged) {
            radioTile.setCoverSource(current.thumbnail);
            radioTile.artwork().expectCover(radioIdentity);
            if (!current.thumbnail.isEmpty()) activity.loadTileArtwork(current, radioTile.artwork());
        }
        radioTile.setOnClickListener(v -> {
            if (session.radioOn()) session.setRadioEnabled(false);
            else session.setRadioEnabled(true);
        });

        // Artistas reales.
        String artistQuery = current.artist == null ? "" : current.artist.trim();
        if (artistQuery.isEmpty()) artistQuery = current.channel == null ? "" : current.channel.trim();
        if (!artistQuery.equals(renderedArtistQuery)) {
            final String requestedArtist = artistQuery;
            renderedArtistQuery = requestedArtist;
            artistsRow.removeAllViews();
            if (requestedArtist.isEmpty()) {
                artistsTitle.setVisibility(View.GONE);
                artistsScroll.setVisibility(View.GONE);
            } else {
                artistsTitle.setVisibility(View.VISIBLE);
                artistsScroll.setVisibility(View.VISIBLE);
                activity.loadHomeArtists(requestedArtist, tracks -> {
                    if (generation != discoveryGeneration
                            || !requestedArtist.equals(renderedArtistQuery)) return;
                    if (getVisibility() != View.VISIBLE) {
                        renderedArtistQuery = null;
                        return;
                    }
                    artistsRow.removeAllViews();
                    if (tracks == null || tracks.isEmpty()) {
                        artistsTitle.setVisibility(View.GONE);
                        artistsScroll.setVisibility(View.GONE);
                        return;
                    }
                    for (MediaTrack a : tracks) {
                        if (a == null) continue;
                        DiscoveryTile tile = new DiscoveryTile(getContext());
                        tile.setTitle(a.title);
                        tile.setSubtitle("Artista");
                        tile.setCategory("Artista");
                        if (!a.thumbnail.isEmpty()) tile.artwork().expectCover(a.thumbnail);
                        activity.loadTileArtwork(a, tile.artwork());
                        tile.setOnClickListener(v -> activity.openArtistDetail(a));
                        artistsRow.addView(tile, new android.widget.LinearLayout.LayoutParams(DesignTokens.dp(120),
                                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT));
                    }
                });
            }
        }

        // Álbumes reales.
        String albumQuery = current.album == null ? "" : current.album.trim();
        if (albumQuery.isEmpty()) albumQuery = current.title == null ? "" : current.title.trim();
        if (!albumQuery.equals(renderedAlbumQuery)) {
            final String requestedAlbum = albumQuery;
            renderedAlbumQuery = requestedAlbum;
            albumsRow.removeAllViews();
            if (requestedAlbum.isEmpty()) {
                albumsTitle.setVisibility(View.GONE);
                albumsScroll.setVisibility(View.GONE);
            } else {
                albumsTitle.setVisibility(View.VISIBLE);
                albumsScroll.setVisibility(View.VISIBLE);
                activity.loadHomeAlbums(requestedAlbum, tracks -> {
                    if (generation != discoveryGeneration
                            || !requestedAlbum.equals(renderedAlbumQuery)) return;
                    if (getVisibility() != View.VISIBLE) {
                        renderedAlbumQuery = null;
                        return;
                    }
                    albumsRow.removeAllViews();
                    if (tracks == null || tracks.isEmpty()) {
                        albumsTitle.setVisibility(View.GONE);
                        albumsScroll.setVisibility(View.GONE);
                        return;
                    }
                    for (MediaTrack a : tracks) {
                        if (a == null) continue;
                        DiscoveryTile tile = new DiscoveryTile(getContext());
                        tile.setTitle(a.title);
                        tile.setSubtitle(a.artist == null ? "" : a.artist);
                        tile.setCategory("Álbum");
                        if (!a.thumbnail.isEmpty()) tile.artwork().expectCover(a.thumbnail);
                        activity.loadTileArtwork(a, tile.artwork());
                        tile.setOnClickListener(v -> activity.openAlbumDetail(a));
                        albumsRow.addView(tile, new android.widget.LinearLayout.LayoutParams(DesignTokens.dp(120),
                                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT));
                    }
                });
            }
        }
    }

    /**
     * Recommendations, at most one request per track.
     *
     * <p>A failure leaves the rest of Home usable and offers the one action that can
     * fix it, rather than an error screen over a surface that works.
     */
    private void populateSongRail(android.widget.LinearLayout row, java.util.List<MediaTrack> tracks, java.util.List<MediaTrack> playList) {
        if (tracks == null || tracks.isEmpty()) {
            row.removeAllViews();
            return;
        }
        java.util.Map<String, DiscoveryTile> reusable = new java.util.HashMap<>();
        for (int i = 0; i < row.getChildCount(); i++) {
            View child = row.getChildAt(i);
            if (child instanceof DiscoveryTile) {
                DiscoveryTile tile = (DiscoveryTile) child;
                if (!tile.identity().isEmpty()) reusable.put(tile.identity(), tile);
            }
        }
        row.removeAllViews();
        MainActivity activity = (MainActivity) getContext();
        for (MediaTrack track : tracks) {
            if (track == null) continue;
            String identity = identityOf(track);
            DiscoveryTile tile = reusable.remove(identity);
            if (tile == null) tile = new DiscoveryTile(getContext());
            boolean identityChanged = !identity.equals(tile.identity());
            boolean coverChanged = !track.thumbnail.equals(tile.coverSource());
            tile.setIdentity(identity);
            tile.setCoverSource(track.thumbnail);
            tile.setTitle(track.title);
            tile.setSubtitle(track.artist == null || track.artist.isEmpty() ? track.channel : track.artist);
            tile.setCategory("Canción");
            if (identityChanged || (coverChanged && !track.thumbnail.isEmpty())) {
                tile.artwork().expectCover(identity);
                if (!track.thumbnail.isEmpty()) activity.loadTileArtwork(track, tile.artwork());
            }
            tile.setOnClickListener(v -> {
                PlaybackSession s = session();
                if (s != null && playList != null) s.playList(playList, track);
            });
            row.addView(tile, new android.widget.LinearLayout.LayoutParams(DesignTokens.dp(120),
                    android.widget.LinearLayout.LayoutParams.WRAP_CONTENT));
        }
    }

    private void loadRecommendations(boolean retry) {
        PlaybackSession session = session();
        if (session == null) return;
        MediaTrack current = session.snapshot().currentTrack;
        if (current == null) return;
        String identity = identityOf(current);
        if (!retry && identity.equals(recommendationsFor)) return;
        recommendationsFor = identity;
        recommendedState.show(SectionState.Phase.LOADING, "Cargando…", false);
        session.recommendationsForHome(current, (candidates, error) -> {
            if (!identity.equals(recommendationsFor)) return;
            if (getVisibility() != View.VISIBLE) {
                recommendationsFor = null;
                return;
            }
            if (error != null) {
                recommendedState.show(SectionState.Phase.ERROR, error, true);
                return;
            }
            List<MediaTrack> tracks = candidates == null ? new ArrayList<>() : candidates;
            populateSongRail(recommendedRow, tracks, tracks);
            recommendedState.show(tracks.isEmpty() ? SectionState.Phase.EMPTY
                            : SectionState.Phase.CONTENT,
                    tracks.isEmpty() ? "Sin recomendaciones todavía." : "", false);
            PlaybackSession s = session();
            if (s != null) renderDiscovery(s, s.snapshot(), false);
        });
    }

    @Override void setActiveKey(TrackKey key) { }

    @Override void refresh() { }

    @Override MediaTrack activeTrack() {
        return session() == null ? null : session().snapshot().currentTrack;
    }

    private PlaybackSession session() {
        return ((MainActivity) getContext()).sessionForSurfaces();
    }

    private static String identityOf(MediaTrack track) {
        TrackKey key = track.key();
        return key == null ? "" : key.toString();
    }

    static String queueSignature(PlaybackQueue queue, int index, int limit) {
        if (queue == null || index < 0 || index >= queue.size() || limit <= 0) return "";
        int end = Math.min(queue.size(), index + limit);
        StringBuilder out = new StringBuilder();
        for (int i = index; i < end; i++) {
            if (out.length() > 0) out.append('\n');
            MediaTrack track = queue.at(i);
            if (track == null) {
                out.append("");
            } else {
                out.append(identityOf(track)).append('|')
                        .append(track.title).append('|')
                        .append(track.artist).append('|')
                        .append(track.channel).append('|')
                        .append(track.thumbnail);
            }
        }
        return out.toString();
    }
}