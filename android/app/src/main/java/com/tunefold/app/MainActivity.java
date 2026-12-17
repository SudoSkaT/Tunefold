package com.tunefold.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ComponentName;
import android.content.Intent;
import android.content.ServiceConnection;
import org.json.JSONArray;
import org.json.JSONObject;
import android.content.res.Configuration;
import android.graphics.drawable.ColorDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.ScrollView;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Tunefold Android UI.
 *
 * <p><b>One screen, four destinations, one player.</b> Home, Search, L1K3D and
 * Descargadas are four {@link SectionSurface}s behind a bottom navigation bar; the
 * player is a view that can cover them. Navigating is a visibility change, so no
 * navigation ever recreates the Activity, and nothing the user did in a destination is
 * lost by leaving it.
 *
 * <p><b>This Activity holds no playback state.</b> It binds to
 * {@link ForegroundPlaybackService}, renders {@link PlaybackSession} snapshots and
 * sends commands. The strip at the bottom is a second view onto the same snapshot —
 * there is no second playback model anywhere in the UI, which is the only way two
 * surfaces can be trusted to agree.
 *
 * <h3>What this class is responsible for</h3>
 * Composition and commands only. Every dimension comes from {@link DesignTokens},
 * every glyph from {@link Icon}, and every control from the shared components. The
 * Activity builds its tree once in {@link #buildInterface} and then only mutates it.
 *
 * <h3>Playback is the centre</h3>
 * When the player is open, the navigation is not on screen at all: the thing the user
 * came for gets the whole display, and one back gesture returns them exactly where
 * they were.
 */
public final class MainActivity extends Activity
        implements SearchSurface.SearchHost, HomeSurface.Navigation, SettingsSurface.Host {

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    /** La pista cuya letra ya se pidió, y la que ya llegó: una comparación por repintado. */
    private String lyricsRequestedFor;
    private String lyricsDeliveredFor;
    /** La pista para la que ya se pidieron recomendados; uno por pista. */
    private String recsRequestedFor;
    /** Stable observer identity, so add/remove pair up across reconnects. */
    private final PlaybackSession.Observer sessionObserver = this::onSessionChanged;
    /** Reused across every tick, so polling the position allocates nothing. */
    private final PlaybackPosition position = new PlaybackPosition();
    /** Row handlers, held once so recycling never re-allocates a listener. */
    private final TrackRow.Callbacks rowCallbacks = new TrackRow.Callbacks() {
        @Override public void onPlay(TrackRow row) { playFromRow(row); }
        @Override public void onToggleLike(TrackRow row) { toggleLike(row.track()); }
        @Override public void onAdvanceDownload(TrackRow row) {
            advanceDownload(row.track());
        }
    };
    /** Whole-list tiles: open, shuffle and download all go through the detail fetch. */
    private final CollectionShelf.Callbacks collectionCallbacks =
            new CollectionShelf.Callbacks() {
        @Override public void onOpen(SavedCollection collection) {
            openSavedCollection(collection, false, false);
        }
        @Override public void onShuffle(SavedCollection collection) {
            openSavedCollection(collection, true, false);
        }
        @Override public void onDownload(SavedCollection collection) {
            openSavedCollection(collection, false, true);
        }
    };
    private PlaybackController controller;
    private ProviderRegistry providers;
    private PlaybackSession session;
    private Library library;
    private TrackDownloader downloader;
    private ForegroundPlaybackService.LocalBinder serviceBinder;
    private boolean bound;
    private boolean started;
    private boolean destroyed;
    /** Whether the 20 Hz visual tick is currently posted on the main handler. */
    private boolean visualTickScheduled;
    /** The window the interface was last adapted to; {@code null} before the first. */
    private LayoutRules.Profile window;

    // ---- the tree ----
    private FrameLayout root;
    private ScrollHost scroller;
    private LinearLayout content;
    private MiniPlayer mini;
    private LinearLayout bottomBar;
    private LinearLayout navBar;
    private FrameLayout player;
    /** The player's scroller; it carries the gutter when the card fills the window. */
    private ScrollView playerScroller;

    private PlaybackDebugPanel debugPanel;
    private LiveAudioBars bars;

    private TrackList.RowPool rowPool;
    private HomeSurface homeSurface;
    private SearchSurface searchSurface;
    private LibrarySurface likedSurface;
    private LibrarySurface downloadsSurface;
    private SettingsSurface settingsSurface;
    private AlbumDetailSurface albumDetailSurface;
    private ArtistDetailSurface artistDetailSurface;
    private final SectionSurface[] surfaces = new SectionSurface[Section.values().length];
    private final NavigationItem[] navItems = new NavigationItem[Section.values().length];

    private NowPlayingView nowPlaying;

    /** Which destination the content area is showing. */
    private enum Section { HOME, SEARCH, LIKED, DOWNLOADED, SETTINGS, ALBUM_DETAIL, ARTIST_DETAIL }
    private Section section = Section.HOME;
    /**
     * The destination to land on once the session binds, read from the saved state.
     *
     * <p>A theme change has to recreate the Activity — most views read their colours
     * once, at construction — and recreating dropped the user back on Home. That is
     * the one thing a settings screen must not do: you pick a theme to look at the
     * theme, and the screen you were reading leaves. It also means a rotation, or a
     * trip through the system's process death, no longer loses the place either.
     */
    private Section restoredSection = Section.HOME;
    /** Where Search returns to; {@code null} means "wherever you were". */
    private Section returnFromSearch = Section.HOME;
    private Section returnFromDetail = Section.HOME;
    /** Last scroll offset per destination, so switching tabs does not reset it. */
    private final int[] sectionScroll = new int[Section.values().length];
    /** URL compartida pendiente de previsualizar, si la app se abrió por share. */
    private String pendingSharedUrl;
    /** Identifies the search whose results are still allowed to paint. */
    private final SearchGuard searchGuard = new SearchGuard();
    /** Whether the player is covering the navigation. */
    private boolean playerOpen;

    private int downloadsRenderedRevision = -1;
    private int likedRenderedRevision = -1;
    private int queueRenderedRevision = -1;

    /** Request code for the runtime POST_NOTIFICATIONS prompt. */
    private static final String STATE_SECTION = "section";
    private static final String STATE_RETURN_FROM_SEARCH = "returnFromSearch";
    private static final int NOTIFICATION_PERMISSION_REQUEST = 4201;

    // Row menu items. Named, because a menu whose branches are the numbers 1..5 is
    // a menu where adding an item silently reroutes another one.
    private static final int MENU_LIKE = 1;
    private static final int MENU_DOWNLOAD = 2;
    private static final int MENU_QUEUE = 3;
    private static final int MENU_QUEUE_CLEAR = 4;

    /** Visible to the surfaces, which need the session and the screen's own pieces. */
    PlaybackSession sessionForSurfaces() { return session; }

    private final ServiceConnection connection = new ServiceConnection() {
        @Override public void onServiceConnected(ComponentName name, IBinder service) {
            ForegroundPlaybackService.LocalBinder binder =
                    (ForegroundPlaybackService.LocalBinder) service;
            serviceBinder = binder;
            controller = binder.controller();
            providers = binder.providers();
            session = binder.session();
            library = binder.library();
            downloader = binder.downloader();
            // One live-audio source per binding, owned by the screen: it holds a
            // single reusable buffer, so a second one would only mean a second
            // copy of the same bars.
            bars = new LiveAudioBars(controller);
            // A stable field, so adding is idempotent and removing actually
            // matches: a method reference created twice is a different object,
            // which let a reconnect stack duplicate observers.
            session.addObserver(sessionObserver);
            applyWindow(true);
            showSection(restoredSection, true);
            render();
            if (getIntent().getBooleanExtra("runtime_smoke_test", false)) resolveAndPlay();
            applyRuntimeDownloadHook();
            if (pendingSharedUrl != null) {
                showSharedPlaylistPreview(pendingSharedUrl);
                pendingSharedUrl = null;
            }
        }

        @Override public void onServiceDisconnected(ComponentName name) {
            session = null;
            controller = null;
            providers = null;
            downloader = null;
            serviceBinder = null;
            // The source reads the engine of a controller the service owned: with
            // the service gone, that handle must not be touched again.
            bars = null;
            if (nowPlaying != null) nowPlaying.attachSound(null);
            stopVisualTick();
        }
    };

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        // Before anything measures: every dimension in the tree comes from a token.
        DesignTokens.init(this);
        // Antes de construir nada: desde aquí la tabla de colores vale para el
        // tema del usuario y ninguna vista nace con un color que haya que
        // corregir después.
        UiTheme.load(this);
        // Antes de enlazar: la sesión llega asíncrona y showSection lee este campo.
        // Leerlo en onRestoreInstanceState sería una carrera sin motivo, ya que el
        // estado guardado está disponible aquí mismo.
        if (savedInstanceState != null) {
            restoredSection = sectionFrom(savedInstanceState.getString(STATE_SECTION),
                    Section.HOME);
            returnFromSearch = sectionFrom(
                    savedInstanceState.getString(STATE_RETURN_FROM_SEARCH), Section.HOME);
        }
        getWindow().setBackgroundDrawable(
                new ColorDrawable(DesignTokens.Palette.SURFACE_BASE));
        buildInterface();
        handleSharedIntent(getIntent());
        requestNotificationPermissionIfNeeded();
        Intent service = new Intent(this, ForegroundPlaybackService.class);
        bound = bindService(service, connection, BIND_AUTO_CREATE);
    }

    @Override protected void onStart() {
        super.onStart();
        started = true;
        // The poll lives only while the Activity can be seen. onDestroy used to be
        // the only place that removed it, so a backgrounded player kept rendering,
        // requesting covers and polling the engine at 5 Hz.
        mainHandler.removeCallbacks(poll);
        mainHandler.post(poll);
        if (session != null) onSessionChanged();
        syncVisualTick();
    }

    @Override protected void onStop() {
        super.onStop();
        started = false;
        mainHandler.removeCallbacks(poll);
        stopVisualTick();
    }

    @Override protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        outState.putString(STATE_SECTION, section.name());
        outState.putString(STATE_RETURN_FROM_SEARCH, returnFromSearch.name());
    }

    private static Section sectionFrom(String name, Section fallback) {
        if (name == null) return fallback;
        try {
            return Section.valueOf(name);
        } catch (IllegalArgumentException unknown) {
            return fallback;
        }
    }

    /**
     * Asks for {@code POST_NOTIFICATIONS} on the versions that require it.
     *
     * <p>Declaring the permission is not enough from Android 13 on: without the runtime
     * grant the media notification is never shown, so lock-screen and headset controls
     * would look broken. Asked once per install; the system remembers a refusal, and
     * playback never depends on the answer.
     */
    private void requestNotificationPermissionIfNeeded() {
        if (android.os.Build.VERSION.SDK_INT < 33) return;
        if (checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
                == android.content.pm.PackageManager.PERMISSION_GRANTED) return;
        requestPermissions(new String[] {android.Manifest.permission.POST_NOTIFICATIONS},
                NOTIFICATION_PERMISSION_REQUEST);
    }

    // ------------------------------------------------------------------ UI

    private void buildInterface() {
        rowPool = new TrackList.RowPool(this, rowCallbacks);
        rowPool.setArtworkLoader(this::loadRowArtwork);
        rowPool.setOverflowHost(this);

        root = new FrameLayout(this);
        root.setBackgroundColor(DesignTokens.Palette.SURFACE_BASE);

        scroller = new ScrollHost(this);
        int gutter = DesignTokens.dp(DesignTokens.CONTENT_PADDING_HORIZONTAL);
        content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(gutter, DesignTokens.dp(DesignTokens.CONTENT_PADDING_TOP),
                gutter, DesignTokens.dp(DesignTokens.CONTENT_PADDING_BOTTOM));
        // Stop the search field from grabbing focus at launch, which raised the
        // keyboard over the player before the user asked for it.
        content.setFocusableInTouchMode(true);
        content.requestFocus();
        scroller.addView(content);
        FrameLayout.LayoutParams scrollerParams = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT);
        root.addView(scroller, scrollerParams);

        buildSurfaces();
        buildPlayer();
        buildBottomBar();
        setContentView(root);
        applySystemBars();
        applyWindow(true);
    }

    /**
     * The rule along the top of the destinations.
     *
     * <p>It belongs to the strip's own edge only while the strip is not there: with
     * something playing the strip draws its own rule at the top of the bar, and two
     * rules 56&nbsp;dp apart would say "there is a surface here" where there is
     * only one. Without any rule at all, a list that scrolls under the bar simply
     * stops, which reads as a rendering fault rather than as "there is more below".
     */
    private void syncBottomBarRule() {
        boolean stripGone = mini.getVisibility() != View.VISIBLE;
        boolean moved = stripGone != bottomBarRuleShown;
        bottomBarRuleShown = stripGone;
        navBar.setForeground(stripGone ? bottomBarRule : null);
        // The strip's height is part of the page's bottom padding, so a change in
        // the strip is also a change in how far the last row can scroll clear.
        if (moved) mainHandler.post(() -> syncBottomBarPadding());
    }

    private TopRule bottomBarRule;
    private boolean bottomBarRuleShown;

    /**
     * The diagnostics toggle, parked in Home's masthead row.
     *
     * <p>A development tool is a thing that must be reachable and a thing that must
     * not be in the way: one 48dp target inside a row the screen already has, which
     * opens a panel that is hidden by default and costs nothing until it is asked
     * for. It used to be a full-width strip above the masthead, which read as a
     * broken header bar to anyone who did not know what it was. It is Home's control
     * because Home is where a developer is looking, so {@link HomeSurface} is where
     * it lives — the screen owns the content, the Activity owns the command.
     */
    private void buildSurfaces() {
        debugPanel = new PlaybackDebugPanel(this);
        content.addView(debugPanel.view(), spaced(DesignTokens.SPACE_2));

        homeSurface = new HomeSurface(this, this, this);
        IconButton diagnostics = new IconButton(this, DesignTokens.CONTROL_TARGET,
                DesignTokens.ICON_SIZE_SMALL);
        diagnostics.setAction(Icon.DIAGNOSTICS, "Diagnostics");
        diagnostics.setOnClickListener(view -> {
            debugPanel.toggle();
            renderDiagnostics();
        });
        homeSurface.setAccessory(diagnostics);
        searchSurface = new SearchSurface(this, this);
        likedSurface = new LibrarySurface(this, this, "L1K3D", true);
        downloadsSurface = new LibrarySurface(this, this, "Descargadas");
        settingsSurface = new SettingsSurface(this, this);
        albumDetailSurface = new AlbumDetailSurface(this, this);
        artistDetailSurface = new ArtistDetailSurface(this, this);
        surfaces[Section.HOME.ordinal()] = homeSurface;
        surfaces[Section.SEARCH.ordinal()] = searchSurface;
        surfaces[Section.LIKED.ordinal()] = likedSurface;
        surfaces[Section.DOWNLOADED.ordinal()] = downloadsSurface;
        surfaces[Section.SETTINGS.ordinal()] = settingsSurface;
        surfaces[Section.ALBUM_DETAIL.ordinal()] = albumDetailSurface;
        surfaces[Section.ARTIST_DETAIL.ordinal()] = artistDetailSurface;
        for (SectionSurface surface : surfaces) {
            content.addView(surface, spaced(0f));
        }
    }

    /**
     * The player, which covers the navigation when it is open.
     *
     * <p>A view in this Activity and not a second Activity on purpose: an Activity
     * switch would tear down the window, rebuild the strip, re-decode the cover and
     * hand the service a new binding, all to show a view that was already built.
     */
    private void buildPlayer() {
        player = new FrameLayout(this);
        player.setBackgroundColor(DesignTokens.Palette.SURFACE_BASE);
        player.setVisibility(View.GONE);

        nowPlaying = new NowPlayingView(this, new NowPlayingView.Actions() {
            @Override public void onPlayPause() { session.togglePause(); }
            @Override public void onNext() { session.next(); }
            @Override public void onPrevious() { session.previous(); }
            @Override public void onLike() {
                session.toggleLike();
                refreshLists();
            }

            @Override public void onDownload() {
                // El botón del reproductor llega aquí en los dos estados en que no hay
                // descarga corriendo: lo que no está descargado —donde quitar no
                // significa nada y el toque se iba sin hacer nada— y lo que ya está
                // descargado, donde sí tiene que quitar. Antes estas dos cosas eran la
                // misma llamada, `remove`, y descargar desde el reproductor era
                // imposible: se cancelaba lo que no existía.
                MediaTrack track = session.snapshot().currentTrack;
                if (track == null || downloader == null) return;
                if (downloader.isDownloaded(track)) downloader.remove(track);
                else downloader.start(track);
                refreshLists();
            }

            @Override public void onCancelDownload() {
                MediaTrack track = session.snapshot().currentTrack;
                if (track != null) downloader.cancel(track);
            }

            @Override public void onRetryDownload() {
                MediaTrack track = session.snapshot().currentTrack;
                if (track != null) downloader.retry(track);
            }

            @Override public void onRetryPlayback() { session.retry(); }

            @Override public void onSkipToNext() { session.skipToNext(); }

            @Override public void onToggleAutoplay() {
                session.setAutoplayEnabled(!session.autoplayEnabled());
            }

            @Override public void onEnqueueRecommended(MediaTrack track) {
                if (session == null || track == null || track.key() == null) return;
                session.enqueue(track);
                // What joined Sigue is not offered again: the row goes and the
                // rest stay exactly where they were.
                nowPlaying.removeRecommended(track.key());
            }

            @Override public void onCreateRadio() {
                startRadioFromCurrentTrack();
            }

            @Override public void onCreateArtistRadio() {
                startRadioFromCurrentArtist();
            }

            @Override public void onStopRadio() {
                stopRadio();
            }

            @Override public void onShuffleRadio() {
                if (session != null && session.shuffleQueueFromCurrent()) refreshLists();
            }

            @Override public void onDownloadRadio() {
                if (session == null || downloader == null) return;
                downloader.startAll(session.snapshot().queue.snapshot());
                refreshLists();
            }
        });
        nowPlaying.setQueuedTrackChosen(new NowPlayingView.QueuedTrackChosen() {
            @Override public void onQueuedTrackChosen(MediaTrack track) {
                playFromUpNext(track);
            }

            @Override public void onQueuedTrackRemoved(MediaTrack track) {
                removeFromQueue(track);
            }
        });

        ScrollView playerScroller = new ScrollView(this);
        playerScroller.setFillViewport(true);
        playerScroller.setBackgroundColor(DesignTokens.Palette.SURFACE_BASE);
        playerScroller.addView(nowPlaying.view(), new ScrollView.LayoutParams(-1, -2));
        this.playerScroller = playerScroller;
        FrameLayout.LayoutParams scrollerParams = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT);
        player.addView(playerScroller, scrollerParams);

        // One control, top left, that means exactly what the system gesture means.
        // It lives inside the card's own top rail: as a sibling in this frame it sat
        // on top of the cover's corner in portrait, and its margin had to be
        // re-derived every time the column width changed.
        nowPlaying.setOnClose(this::closePlayer);

        root.addView(player, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));
    }

    /**
     * The bottom of the screen: the strip and the destinations.
     *
     * <p>Two views in one column because they are one thing: what is playing and where
     * you can go are both "the bottom of the screen", and the strip is anchored to the
     * destinations so they cannot drift apart when one of them hides.
     */
    private void buildBottomBar() {
        bottomBar = new LinearLayout(this);
        bottomBar.setOrientation(LinearLayout.VERTICAL);
        bottomBar.setBackgroundColor(DesignTokens.bottomNavSurface());
        bottomBarRule = new TopRule(this);

        mini = new MiniPlayer(this, new MiniPlayer.Actions() {
            @Override public void onPlayPause() {
                if (session != null) session.togglePause();
            }

            @Override public void onExpand() { openPlayer(); }

            @Override public void onLike() {
                if (session == null) return;
                session.toggleLike();
                refreshLists();
                render();
            }

            @Override public void onDownload() {
                if (session == null || downloader == null) return;
                MediaTrack track = session.snapshot().currentTrack;
                if (track == null) return;
                DownloadState state = downloader.stateOf(track);
                if (state.isActive() || state.isQueued()) downloader.cancel(track);
                else if (state.isRetryable()) downloader.retry(track);
                else if (state.isDownloaded()) downloader.remove(track);
                else downloader.start(track);
                refreshLists();
                render();
            }
        });
        bottomBar.addView(mini, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                DesignTokens.dp(DesignTokens.MINI_PLAYER_HEIGHT)));

        navBar = buildNavigation();
        bottomBar.addView(navBar, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                DesignTokens.dp(DesignTokens.BOTTOM_NAV_HEIGHT)));

        LinearLayout.LayoutParams bottomParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        bottomParams.gravity = Gravity.BOTTOM;
        root.addView(bottomBar, new FrameLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM));
        // The strip starts hidden, so the bar's top edge is the first thing the page
        // scrolls under: it needs its rule from the first frame, not from the first
        // snapshot.
        syncBottomBarRule();
    }

    /**
     * The four destinations, at the bottom, as glyphs with captions.
     *
     * <p>Built once. Switching destination only flips each slot's selected state, so
     * the bar never re-inflates and its width never depends on the current label.
     */
    private LinearLayout buildNavigation() {
        LinearLayout nav = new LinearLayout(this);
        nav.setOrientation(LinearLayout.HORIZONTAL);
        int height = DesignTokens.dp(DesignTokens.CONTROL_TARGET_NAVIGATION);
        Section[] order = {Section.HOME, Section.SEARCH, Section.LIKED, Section.DOWNLOADED,
                Section.SETTINGS};
        for (int index = 0; index < order.length; index++) {
            Section target = order[index];
            NavigationItem item = new NavigationItem(this, glyphFor(target), labelFor(target));
            item.setOnClickListener(view -> showSection(target, true));
            navItems[target.ordinal()] = item;
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, height, 1f);
            if (index > 0) params.leftMargin = DesignTokens.dp(DesignTokens.SPACE_1);
            nav.addView(item, params);
        }
        return nav;
    }

/**
     * The system's own bars are the window's, not ours: we pad and never draw them.
 *
     * <p>Insets are remembered rather than applied twice: the window the layout rules
     * measure is the window <em>after</em> them, and a phone in landscape is 2388 px
     * shorter than the display once the navigation bar and the cutout have taken their
     * share. Handing them to {@link #applyWindow} is what keeps a phone on its side
     * from being laid out as if it were standing up.
 *
     * <p>One listener, installed once, for the life of the screen: a second one would
     * be a second set of writes on every inset change, and the two would fight.
     */
    @SuppressWarnings("deprecation")
    private void applySystemBars() {
        paintSystemBars();
        root.setOnApplyWindowInsetsListener((view, system) -> {
            int left = system.getSystemWindowInsetLeft();
            int top = system.getSystemWindowInsetTop();
            int right = system.getSystemWindowInsetRight();
            int bottom = system.getSystemWindowInsetBottom();
            boolean moved = insets.left != left || insets.top != top
                    || insets.right != right || insets.bottom != bottom;
            insets.set(left, top, right, bottom);
            bottomBar.setPadding(0, 0, 0, bottom);
            if (moved) applyWindow(true);
            return system;
        });
    }

    /**
     * The status and navigation bars, in the brand.
     *
     * <p>They were the platform default, which is pure black, and a black band above
     * and below an olive page is the most expensive kind of palette leak there is: it
     * is the one place the app is not the app. It is set from the tokens like
     * everything else, and the icon appearance follows from the contrast — the field
     * is dark, so the light icons are right and no flag is needed.
     *
     * <p>Guarded because Android 15 draws these transparent and lays the window out
     * edge to edge, where the colour calls are ignored: there the olive is drawn by
     * the root view itself and this method has nothing to do.
     */
    @SuppressWarnings("deprecation")
    private void paintSystemBars() {
        // Los colores dejan de valer en 35 (borde a borde); los iconos no, y sin
        // ellos un tema claro se queda con el reloj en blanco sobre el campo claro.
        if (android.os.Build.VERSION.SDK_INT < 35) {
            getWindow().setStatusBarColor(DesignTokens.Palette.SURFACE_BASE);
            getWindow().setNavigationBarColor(DesignTokens.bottomNavSurface());
        }
        paintSystemBarIcons();
    }

    /**
     * Puts the clock and the battery in a colour that can be read on the field the
     * theme actually paints.
     *
     * <p>API 35 draws edge to edge and ignores the colour calls, so the icons are
     * the only thing left in the system's hands there; below it the flags are the
     * mechanism. Either way the decision is the same one the palette already makes
     * everywhere else: a pale field wants dark icons. Six of the six themes ship a
     * pale field in some role, and white-on-pale is not a style, it is a clock
     * nobody can read.
     *
     * <p>The legacy path edits the visibility flags in place rather than assigning
     * them, because the layout flags that keep the bars from flickering on a scroll
     * live in the same word.
     */
    @SuppressWarnings("deprecation")
    private void paintSystemBarIcons() {
        boolean darkIcons = ColorMath.luminance(DesignTokens.Palette.SURFACE_BASE) > 0.5d;
        int mask = android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                | android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            android.view.WindowInsetsController controller = getWindow().getInsetsController();
            if (controller != null) {
                controller.setSystemBarsAppearance(darkIcons ? mask : 0, mask);
            }
            return;
        }
        int flags = getWindow().getDecorView().getSystemUiVisibility();
        if (darkIcons) {
            flags |= View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
        } else {
            flags &= ~(View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
                    | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
        }
        getWindow().getDecorView().setSystemUiVisibility(flags);
    }

    private static Icon glyphFor(Section target) {
        switch (target) {
            case HOME: return Icon.HOME;
            case SEARCH: return Icon.SEARCH;
            case LIKED: return Icon.HEART;
            case SETTINGS: return Icon.SETTINGS;
            default: return Icon.DOWNLOADS;
        }
    }

    private static CharSequence labelFor(Section target) {
        switch (target) {
            case HOME: return "Home";
            case SEARCH: return "Search";
            case LIKED: return "L1K3D";
            case SETTINGS: return "Ajustes";
            default: return "Descargadas";
        }
    }

    private LinearLayout.LayoutParams spaced(float gapDp) {
        LinearLayout.LayoutParams params =
                new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT);
        if (gapDp > 0f) params.topMargin = DesignTokens.dp(gapDp);
        return params;
    }

    private LinearLayout.LayoutParams spaced(int gapDp) { return spaced((float) gapDp); }

    /** The app's rounded background, so a surface cannot invent another one. */
    static android.graphics.drawable.Drawable roundDrawable(int color, float radiusDp) {
        android.graphics.drawable.GradientDrawable shape =
                new android.graphics.drawable.GradientDrawable();
        shape.setColor(color);
        shape.setCornerRadius(DesignTokens.dp(radiusDp));
        return shape;
    }

    // ------------------------------------------------------------ navigation

    /**
     * Shows one destination.
     *
     * <p>The switch is a visibility change on views that already exist, so it costs no
     * inflation, no Activity recreation and no state loss: a destination keeps whatever
     * the user did to it until they ask for something else.
     */
    private void showSection(Section target, boolean userInitiated) {
        if (section != Section.SEARCH && target == Section.SEARCH && userInitiated) {
            returnFromSearch = section;
        }
        if (section != target) {
            sectionScroll[section.ordinal()] = scroller.scrollY();
        }
        section = target;
        for (Section candidate : Section.values()) {
            boolean active = candidate == target;
            if (navItems[candidate.ordinal()] != null)
                navItems[candidate.ordinal()].setActiveDestination(active);
            if (surfaces[candidate.ordinal()] != null)
                surfaces[candidate.ordinal()].setVisibility(active ? View.VISIBLE : View.GONE);
        }
        // Restore after the target surface has filled in; a scroll offset saved
        // against the old content height is clamped by ScrollHost on measure.
        int restore = sectionScroll[target.ordinal()];
        scroller.scrollTo(restore);
        scroller.post(() -> scroller.scrollTo(restore));
        if (session == null) return;
        refreshSection();
        surfaces[target.ordinal()].onShow();
    }

    /** Fills the visible destination from the session, once. */
    private void refreshSection() {
        switch (section) {
            // Home re-derives in its own onShow(): one place, one decision, and the
            // "arriving" semantics are the surface's rather than the screen's.
            case SEARCH:
                searchSurface.showPrompt();
                break;
            case LIKED:
                renderLiked();
                break;
            case DOWNLOADED:
                renderDownloaded();
                break;
            case SETTINGS:
                break;
            default:
                break;
        }
    }

    @Override public void onSearchBack() {
        showSection(returnFromSearch, false);
    }

    @Override public void onSubmit(String query, SearchSurface.Intent intent) {
        if (session == null) return;
        if (intent == SearchSurface.Intent.URL) {
            // A pasted URL supersedes any search still in flight: its results
            // must not paint over the player the URL opened.
            searchGuard.invalidate();
            String playlistId = SearchSurface.playlistIdFromUrl(query);
            if (playlistId != null) {
                openPlaylistDetail(playlistId);
                return;
            }
            session.playUrl(query);
            return;
        }
        long generation = searchGuard.begin();
        searchSurface.showSearching();
        if (intent == SearchSurface.Intent.SEARCH_ALBUMS) {
            if (providers == null) { searchSurface.showError("Provider not initialized"); return; }
            providers.searchAlbums(query, (tracks, error) -> {
                if (!isCurrentSearch(generation)) return;
                if (error != null) {
                    searchSurface.showError(error);
                    return;
                }
                searchSurface.showResults(tracks == null ? new ArrayList<>() : tracks);
            });
            return;
        }
        if (intent == SearchSurface.Intent.SEARCH_PLAYLISTS) {
            if (providers == null) { searchSurface.showError("Provider not initialized"); return; }
            providers.searchPlaylists(query, (tracks, error) -> {
                if (!isCurrentSearch(generation)) return;
                if (error != null) {
                    searchSurface.showError(error);
                    return;
                }
                searchSurface.showResults(tracks == null ? new ArrayList<>() : tracks);
            });
            return;
        }
        if (intent == SearchSurface.Intent.SEARCH_ARTISTS) {
            if (providers == null) { searchSurface.showError("Provider not initialized"); return; }
            providers.searchArtists(query, (tracks, error) -> {
                if (!isCurrentSearch(generation)) return;
                if (error != null) {
                    searchSurface.showError(error);
                    return;
                }
                searchSurface.showResults(tracks == null ? new ArrayList<>() : tracks);
            });
            return;
        }
        session.search(query, (tracks, error) -> {
            if (!isCurrentSearch(generation)) return;
            if (error != null) {
                searchSurface.showError(error);
                return;
            }
            searchSurface.showResults(tracks == null ? new ArrayList<>() : tracks);
        });
    }

    /** A late answer is stale when a newer query, URL or empty query replaced it. */
    private boolean isCurrentSearch(long generation) {
        return !destroyed && section == Section.SEARCH && searchGuard.isCurrent(generation);
    }

    @Override public void onSearchEmpty(SearchSurface.Intent mode) {
        if (session == null) return;
        searchGuard.invalidate();
        java.util.List<MediaTrack> downloaded = session.downloadedTracks();
        java.util.List<MediaTrack> grouped = new java.util.ArrayList<>();
        if (mode == SearchSurface.Intent.SEARCH_ALBUMS) {
            java.util.Map<String, MediaTrack> albums = new java.util.LinkedHashMap<>();
            java.util.Map<String, String> albumThumbs = new java.util.LinkedHashMap<>();
            for (MediaTrack track : downloaded) {
                String key = track.album == null || track.album.trim().isEmpty() ? track.title : track.album.trim();
                if (!albumThumbs.containsKey(key) || (albumThumbs.get(key).isEmpty()
                        && !track.thumbnail.isEmpty())) {
                    albumThumbs.put(key, track.thumbnail == null ? "" : track.thumbnail);
                }
                if (!albums.containsKey(key)) {
                    albums.put(key, new MediaTrack("DownloadedAlbum", key, key,
                            track.artist, "", track.album, "artist", -1,
                            albumThumbs.get(key), "", "{}"));
                } else if (albums.get(key).thumbnail.isEmpty() && !track.thumbnail.isEmpty()) {
                    // Replace the row when a later track carries the cover.
                    albums.put(key, new MediaTrack("DownloadedAlbum", key, key,
                            track.artist, "", track.album, "artist", -1,
                            track.thumbnail, "", "{}"));
                }
            }
            grouped.addAll(albums.values());
        } else if (mode == SearchSurface.Intent.SEARCH_ARTISTS) {
            java.util.Map<String, MediaTrack> artists = new java.util.LinkedHashMap<>();
            java.util.Map<String, String> artistThumbs = new java.util.LinkedHashMap<>();
            for (MediaTrack track : downloaded) {
                String key = track.artist == null || track.artist.trim().isEmpty() ? "Unknown" : track.artist.trim();
                if (!artistThumbs.containsKey(key) || (artistThumbs.get(key).isEmpty()
                        && !track.thumbnail.isEmpty())) {
                    artistThumbs.put(key, track.thumbnail == null ? "" : track.thumbnail);
                }
                if (!artists.containsKey(key)) {
                    artists.put(key, new MediaTrack("DownloadedArtist", key, key,
                            key, "", "", "artist", -1, artistThumbs.get(key), "", "{}"));
                } else if (artists.get(key).thumbnail.isEmpty() && !track.thumbnail.isEmpty()) {
                    artists.put(key, new MediaTrack("DownloadedArtist", key, key,
                            key, "", "", "artist", -1, track.thumbnail, "", "{}"));
                }
            }
            grouped.addAll(artists.values());
        } else if (mode == SearchSurface.Intent.SEARCH_PLAYLISTS) {
            for (SavedCollection collection : session.savedCollections()) {
                grouped.add(collection.asTrack());
            }
            searchSurface.showResults(grouped, "Listas guardadas");
            return;
        } else {
            grouped.addAll(downloaded);
        }
        searchSurface.showResults(grouped, "Descargas locales");
    }

    @Override public void onSearchIdle() { }

    // ------------------------------------------------------------- settings

    /**
     * Un tema ha sido puesto.
     *
     * <p>La ventana se reconstruye entera en lugar de repintar las quince vistas
     * que cachean un color. El motivo está en {@link UiTheme}: una cache de color
     * olvidada es un bug que sólo aparece en el tercer tema que alguien prueba.
     * El estado de reproducción no se pierde porque la sesión vive en el servicio.
     */
    @Override public void onThemeChosen(ThemeSpec theme) {
        ArtworkTheme.reset();
        recreate();
    }

    /**
     * El nombre ha cambiado.
     *
     * <p>Sin reconstrucción: son dos cadenas y la portada las vuelve a leer en su
     * siguiente render, que ocurre en cuanto la sesión notifique.
     */
    @Override public void onDisplayNameChanged(String name) {
        if (homeSurface != null) homeSurface.render(true);
    }

    // --------------------------------------------------------------- the player

    /** Al tocar "sigue", esa pista suena ahora; la lista no es un adorno. */
    private void playFromUpNext(MediaTrack track) {
        if (track == null || track.key() == null) return;
        if (session.playQueued(track.key())) {
            PlaybackTrace.markCurrent(PlaybackTrace.QUEUE_NEXT, "upnext=" + track.key());
            render();
        }
    }

    /** Opens the full player, hiding the navigation behind it. */
    private void openPlayer() {
        if (playerOpen) return;
        playerOpen = true;
        player.setVisibility(View.VISIBLE);
        scroller.setVisibility(View.GONE);
        bottomBar.setVisibility(View.GONE);
        // The bars only run while somebody can see them.
        nowPlaying.attachSound(bars);
        render();
    }

    /** Closes the player and gives the screen back exactly as it was. */
    private void closePlayer() {
        if (!playerOpen) return;
        playerOpen = false;
        player.setVisibility(View.GONE);
        scroller.setVisibility(View.VISIBLE);
        bottomBar.setVisibility(View.VISIBLE);
        nowPlaying.attachSound(null);
        stopVisualTick();
    }

    /** One back gesture means one thing: leave the player, then leave Search. */
    @Override public void onBackPressed() {
        if (playerOpen) {
            closePlayer();
            return;
        }
        if (section != Section.SEARCH) {
            super.onBackPressed();
            return;
        }
        showSection(returnFromSearch, false);
    }

    // ------------------------------------------------------------ behaviour

    private void resolveAndPlay() {
        String url = getIntent().getStringExtra("runtime_stream_url");
        if (url == null || session == null) return;
        session.playUrl(url);
        openPlayer();
    }

    /**
     * Deterministic hook so download flows can be exercised without screen taps.
     *
     * <p>It drives the same public commands the controls call — no second code path — and
     * only acts when the extra is present, so normal launches are unaffected.
     */
    private void applyRuntimeDownloadHook() {
        if (!getIntent().getBooleanExtra("runtime_download", false)) return;
        String action = getIntent().getStringExtra("runtime_download_action");
        String label = getIntent().getStringExtra("runtime_track_label");
        MediaTrack track = label == null ? null : new MediaTrack(
                "YouTube", label, label, "", "", "", "artist", -1, "", "", "{}");
        if (track == null) {
            return;
        }
        showSection(Section.SEARCH, false);
        if ("start".equals(action)) {
            session.play(track);
            startDownload();
        } else if ("cancel".equals(action)) {
            cancelDownload();
        } else if ("retry".equals(action)) {
            retryDownload();
        } else if ("like".equals(action)) {
            toggleLike(track);
        } else if ("remove".equals(action)) {
            downloader.remove(track);
        }
        render();
    }

    private void startDownload() {
        MediaTrack track = session == null ? null : session.snapshot().currentTrack;
        if (track == null || downloader == null) return;
        // §6: the downloader decides whether this is a start, a no-op because the file
        // exists, or a refusal because one is already running.
        downloader.start(track);
        refreshLists();
    }

    private void retryDownload() {
        MediaTrack track = session == null ? null : session.snapshot().currentTrack;
        if (track != null && downloader != null) downloader.retry(track);
    }

    /**
     * Cancels the in-flight download of the current track (§8). This must reach the
     * downloader: a control that only repainted would look functional and do nothing
     * (§26).
     */
    private void cancelDownload() {
        MediaTrack track = session == null ? null : session.snapshot().currentTrack;
        if (track != null && downloader != null) downloader.cancel(track);
        refreshLists();
        render();
    }

    /** Plays a track chosen from a row and shows its cover. */
    private void playFromRow(TrackRow row) {
        if (session == null || row == null) return;
        MediaTrack track = row.track();
        if (track == null) return;
        if ("Album".equals(track.provider) && track.providerId != null && !track.providerId.isEmpty()) {
            openAlbumDetail(track);
            return;
        }
        if ("Playlist".equals(track.provider) && track.providerId != null && !track.providerId.isEmpty()) {
            SavedCollection collection = SavedCollection.fromTrack(track, trackCountOf(track));
            if (collection != null) openSavedCollection(collection, false, false);
            return;
        }
        if ("DownloadedAlbum".equals(track.provider)) {
            openDownloadedAlbumDetail(track);
            return;
        }
        if ("Artist".equals(track.provider) && track.providerId != null && !track.providerId.isEmpty()) {
            openArtistDetail(track);
            return;
        }
        if ("DownloadedArtist".equals(track.provider)) {
            java.util.List<MediaTrack> matches = new java.util.ArrayList<>();
            for (MediaTrack t : session.downloadedTracks()) {
                String key = t.artist == null || t.artist.trim().isEmpty() ? "Unknown" : t.artist.trim();
                if (key.equals(track.providerId)) matches.add(t);
            }
            if (!matches.isEmpty() && searchSurface != null) {
                searchSurface.showResults(matches, track.providerId);
            }
            return;
        }
        // The whole list the row is in becomes the queue, starting at the tapped track.
        session.playList(row.listTracks(), track);
    }

    void openAlbumDetail(MediaTrack album) {
        if (album == null) return;
        if (section != Section.ALBUM_DETAIL) returnFromDetail = section;
        showSection(Section.ALBUM_DETAIL, false);
        albumDetailSurface.open(album);
        if (providers == null) {
            albumDetailSurface.setTracks(null, "Provider not initialized");
            return;
        }
        providers.albumTracks(album.providerId, (tracks, error) -> {
            if (destroyed) return;
            albumDetailSurface.setTracks(tracks, error);
        });
    }

    /**
     * Opens a saved list (or a link) in the album detail surface.
     *
     * <p>One surface for both is deliberate: an album and a playlist are the same
     * shape to the user — cover, title, owner, songs, shuffle — and keeping them
     * apart would mean fixing the same control twice. The metadata shown first may be
     * the search result's; the provider answer replaces it as soon as it arrives.
     *
     * @param shuffle  start playing shuffled once the entries arrive
     * @param download queue every entry for download once they arrive
     */
    void openSavedCollection(SavedCollection collection, boolean shuffle, boolean download) {
        if (collection == null || collection.id.isEmpty()) return;
        if (section != Section.ALBUM_DETAIL) returnFromDetail = section;
        showSection(Section.ALBUM_DETAIL, false);
        albumDetailSurface.openCollection(collection);
        if (providers == null) {
            albumDetailSurface.setTracks(null, "Provider not initialized");
            return;
        }
        if (collection.isPlaylist()) {
            fetchPlaylist(collection, shuffle, download);
        } else {
            providers.albumTracks(collection.id, (tracks, error) -> {
                if (destroyed) return;
                finishCollectionLoad(collection, tracks, error, shuffle, download);
            });
        }
    }

    /** A playlist id from a link, without metadata in hand yet. */
    private void openPlaylistDetail(String playlistId) {
        if (playlistId == null || playlistId.trim().isEmpty()) return;
        SavedCollection provisional = new SavedCollection(SavedCollection.Kind.PLAYLIST,
                playlistId.trim(), "Cargando lista…", "", "", -1);
        openSavedCollection(provisional, false, false);
    }

    private void fetchPlaylist(SavedCollection collection, boolean shuffle, boolean download) {
        providers.playlist(collection.id, (root, error) -> {
            if (destroyed) return;
            if (error != null || root == null) {
                albumDetailSurface.setTracks(null, error == null ? "Playlist unavailable" : error);
                return;
            }
            java.util.List<MediaTrack> tracks = uniqueTracks(root.optJSONArray("tracks"));
            String title = root.optString("title", collection.title);
            if (title == null || title.trim().isEmpty()) title = collection.title;
            String owner = root.optString("owner", collection.owner);
            String cover = collection.thumbnail;
            JSONObject image = root.optJSONObject("thumbnail");
            if (image != null) {
                String candidate = image.optString("url", "");
                if (!candidate.isEmpty()) cover = candidate;
            }
            SavedCollection full = new SavedCollection(SavedCollection.Kind.PLAYLIST,
                    collection.id, title, owner, cover, tracks.size());
            albumDetailSurface.openCollection(full);
            finishCollectionLoad(full, tracks, null, shuffle, download);
            // A saved list that just taught us its real title or cover keeps them.
            if (isCollectionSaved(full)) setCollectionSaved(full, true);
        });
    }

    private void finishCollectionLoad(SavedCollection collection, java.util.List<MediaTrack> tracks,
            String error, boolean shuffle, boolean download) {
        albumDetailSurface.setTracks(tracks, error);
        if (error != null || tracks == null || tracks.isEmpty()) return;
        if (download && downloader != null) {
            downloader.startAll(tracks);
            refreshLists();
        }
        if (shuffle && session != null) {
            java.util.List<MediaTrack> ordered = new ArrayList<>(tracks);
            java.util.Collections.shuffle(ordered);
            session.playList(ordered, ordered.get(0));
        }
    }

    /** Remote lists may repeat a video or list one whose metadata is gone. */
    private static java.util.List<MediaTrack> uniqueTracks(JSONArray entries) {
        java.util.LinkedHashMap<String, MediaTrack> unique = new java.util.LinkedHashMap<>();
        if (entries != null) for (int i = 0; i < entries.length(); i++) {
            JSONObject object = entries.optJSONObject(i);
            if (object == null) continue;
            MediaTrack track = MediaTrack.fromJson(object);
            if (track.key() == null) continue;
            unique.putIfAbsent(track.key().toString(), track);
        }
        return new java.util.ArrayList<>(unique.values());
    }

    /** The entry count a search row carried, when it carried one. */
    private static int trackCountOf(MediaTrack track) {
        if (track == null || track.rawJson == null || track.rawJson.isEmpty()) return -1;
        try {
            return new JSONObject(track.rawJson).optInt("track_count", -1);
        } catch (Exception ignored) {
            return -1;
        }
    }

    private void openDownloadedAlbumDetail(MediaTrack album) {
        if (album == null || session == null) return;
        java.util.List<MediaTrack> matches = new java.util.ArrayList<>();
        for (MediaTrack t : session.downloadedTracks()) {
            String key = t.album == null || t.album.trim().isEmpty() ? t.title : t.album.trim();
            if (key.equals(album.providerId)) matches.add(t);
        }
        showSection(Section.ALBUM_DETAIL, false);
        albumDetailSurface.open(album);
        albumDetailSurface.setTracks(matches, matches.isEmpty() ? "No tracks" : null);
    }

    void closeAlbumDetail() {
        showSection(returnFromDetail, false);
    }

    void openArtistDetail(MediaTrack artist) {
        if (artist == null) return;
        if (section != Section.ARTIST_DETAIL) returnFromDetail = section;
        showSection(Section.ARTIST_DETAIL, false);
        artistDetailSurface.open(artist);
        if (providers == null) {
            artistDetailSurface.setTracksAndAlbums(null, null, "Provider not initialized");
            return;
        }
        fetchArtistContent(artist, artistDetailSurface);
    }

    void closeArtistDetail() {
        showSection(returnFromDetail, false);
    }

    void fetchArtistContent(MediaTrack artist, ArtistDetailSurface surface) {
        providers.artistContent(artist.providerId, (root, error) -> {
            if (destroyed) return;
            if (error != null || root == null) {
                surface.setTracksAndAlbums(null, null, error);
                return;
            }
            try {
                org.json.JSONArray trackArray = root.optJSONArray("tracks");
                java.util.List<MediaTrack> tracks = new java.util.ArrayList<>();
                if (trackArray != null) for (int i = 0; i < trackArray.length(); i++) {
                    org.json.JSONObject item = trackArray.optJSONObject(i);
                    if (item != null) tracks.add(MediaTrack.fromJson(item));
                }
                org.json.JSONArray albumArray = root.optJSONArray("albums");
                java.util.List<MediaTrack> albums = new java.util.ArrayList<>();
                if (albumArray != null) for (int i = 0; i < albumArray.length(); i++) {
                    org.json.JSONObject a = albumArray.optJSONObject(i);
                    if (a == null) continue;
                    String thumb = a.optString("cover", "");
                    String id = a.optString("external_id", a.optString("id", ""));
                    albums.add(new MediaTrack("Album", id, a.optString("title", "Untitled"),
                            "", "", a.optString("title", ""), "artist", -1, thumb, "", a.toString()));
                }
                org.json.JSONObject artistObj = root.optJSONObject("artist");
                if (artistObj != null && artist != null) {
                    String img = artistObj.optString("image", "");
                    if (!img.isEmpty() && (artist.thumbnail == null || artist.thumbnail.isEmpty())) {
                        // no-op: keep original thumbnail
                    }
                }
                surface.setTracksAndAlbums(tracks, albums, null);
            } catch (Exception e) {
                surface.setTracksAndAlbums(null, null, e.toString());
            }
        });
    }

    void loadHomeArtists(String query, java.util.function.Consumer<java.util.List<MediaTrack>> callback) {
        if (providers == null || query == null || query.trim().isEmpty()) {
            if (callback != null) callback.accept(new java.util.ArrayList<>());
            return;
        }
        providers.searchArtists(query.trim(), (tracks, error) -> {
            if (destroyed) return;
            if (callback != null) callback.accept(tracks == null ? new java.util.ArrayList<>() : tracks);
        });
    }

    void loadHomeAlbums(String query, java.util.function.Consumer<java.util.List<MediaTrack>> callback) {
        if (providers == null || query == null || query.trim().isEmpty()) {
            if (callback != null) callback.accept(new java.util.ArrayList<>());
            return;
        }
        providers.searchAlbums(query.trim(), (tracks, error) -> {
            if (destroyed) return;
            if (callback != null) callback.accept(tracks == null ? new java.util.ArrayList<>() : tracks);
        });
    }

    void loadTileArtwork(MediaTrack track, ArtworkView view) {
        if (providers == null || track == null || view == null) return;
        String identity = track.key() == null ? track.thumbnail : track.key().toString();
        view.expectCover(identity);
        if (track.thumbnail == null || track.thumbnail.isEmpty()) return;
        providers.loadArtwork(track, DesignTokens.dp(DesignTokens.ARTWORK_THUMB), (bitmap, error) -> {
            if (destroyed || bitmap == null) return;
            view.setCover(identity, bitmap);
        });
    }

    void loadAlbumArtwork(MediaTrack track, ArtworkView view) {
        if (providers == null || track == null || track.thumbnail.isEmpty() || view == null) return;
        String identity = track.key() == null ? track.thumbnail : track.key().toString();
        view.expectCover(identity);
        providers.loadArtwork(track, DesignTokens.dp(160), (bitmap, error) -> {
            if (destroyed || bitmap == null) return;
            view.setCover(identity, bitmap);
        });
    }

    void playAlbumTracks(java.util.List<MediaTrack> tracks) {
        if (session == null || tracks == null || tracks.isEmpty()) return;
        session.playList(tracks, tracks.get(0));
    }

    /** Starts a shuffled queue from any whole list the user is looking at. */
    void shuffleTracks(java.util.List<MediaTrack> tracks) {
        if (session == null || tracks == null || tracks.isEmpty()) return;
        java.util.List<MediaTrack> ordered = new ArrayList<>(tracks);
        java.util.Collections.shuffle(ordered);
        session.playList(ordered, ordered.get(0));
    }

    void startRadioFromCurrentTrack() {
        if (session != null) session.setRadioEnabled(true);
    }

    void startRadioFromCurrentArtist() {
        if (session == null) return;
        MediaTrack current = session.snapshot().currentTrack;
        String who = current == null ? ""
                : (!current.artist.isEmpty() ? current.artist : current.channel);
        if (!who.isEmpty()) session.setArtistRadioEnabled(true, who);
    }

    void stopRadio() {
        if (session != null) session.setRadioEnabled(false);
    }

    /** A saved-list row's cover takes the same decode path as an album header. */
    void loadCollectionArtwork(SavedCollection collection, ArtworkView view) {
        if (collection == null) return;
        loadAlbumArtwork(collection.asTrack(), view);
    }

    private void toggleLike(MediaTrack track) {
        if (track == null) return;
        // A whole-list row says "keep this album/playlist", not "keep this song".
        // Same surface, different membership table.
        SavedCollection collection = SavedCollection.fromTrack(track, trackCountOf(track));
        if (collection != null) {
            boolean saved = isCollectionSaved(collection);
            setCollectionSaved(collection, !saved);
            return;
        }
        // Through the session, not the library: a like from a row changes the
        // same track the player is showing, and every surface (notification
        // included) must be notified once.
        if (session != null) {
            session.setLiked(track, !session.isLiked(track));
        } else if (library != null) {
            library.toggleLiked(track);
        }
        if (section == Section.LIKED) renderLiked();
        else refreshLists();
    }

    /** Keeps or forgets a whole album/playlist and republishes L1K3D once. */
    void setCollectionSaved(SavedCollection collection, boolean saved) {
        if (session == null || collection == null) return;
        if (session.setCollectionSaved(collection, saved) && section == Section.LIKED) {
            renderLiked();
        }
    }

    boolean isCollectionSaved(SavedCollection collection) {
        return session != null && session.isCollectionSaved(collection);
    }

    /** Queues every entry of a list, with the downloader's own dedup rules. */
    void downloadTracks(java.util.List<MediaTrack> tracks) {
        if (downloader == null || tracks == null || tracks.isEmpty()) return;
        downloader.startAll(tracks);
        refreshLists();
    }

    /**
     * Advances a row's download by one step.
     *
     * <p>The row's own rendered phase decides which step that is, and the control stays
     * enabled while a download runs so it can act as Cancel: an action the user cannot
     * reach would make cancellation look broken (§8, §26).
     */
    private void advanceDownload(MediaTrack track) {
        if (downloader == null || track == null) return;
        SavedCollection collection = SavedCollection.fromTrack(track, trackCountOf(track));
        if (collection != null) {
            // A list's rows carry no single file: the honest response is to open it
            // and queue every entry, where the user can see what is being saved.
            openSavedCollection(collection, false, true);
            return;
        }
        DownloadState state = downloader.stateOf(track);
        if (state.isActive() || state.isQueued()) downloader.cancel(track);
        else if (state.isRetryable()) downloader.retry(track);
        else if (state.isDownloaded()) downloader.remove(track);
        else downloader.start(track);
        refreshLists();
    }

    // ------------------------------------------------------------ navigation

    /**
     * Where Home's blocks lead.
     *
     * <p>The surface owns what a block says and this owns where a block goes: a view
     * that navigated would have to know about destinations, and a destination switch is
     * a visibility change on views that already exist — which is the whole reason it
     * costs nothing.
     */
    @Override public void openSearch() { showSection(Section.SEARCH, true); }

    @Override public void openLiked() { showSection(Section.LIKED, true); }

    @Override public void openDownloads() { showSection(Section.DOWNLOADED, true); }

    // ------------------------------------------------------------ row actions

    @Override public TrackList.RowPool rowPool() { return rowPool; }

    @Override public ScrollHost scrollHost() { return scroller; }

    @Override public boolean isLiked(MediaTrack track) {
        SavedCollection collection = SavedCollection.fromTrack(track, trackCountOf(track));
        if (collection != null) return isCollectionSaved(collection);
        return library != null && library.isLiked(track);
    }

    @Override public DownloadState downloadOf(MediaTrack track) {
        if (downloader == null || track == null) return DownloadState.idle(null);
        // Memory only: one call per visible row per bind, on the main thread
        // during scroll. The probing read would stat the disk per row.
        return downloader.stateOfCached(track);
    }

    /** Batch progress for the whole downloader, or {@code null} before it exists. */
    TrackDownloader.BatchProgress downloadProgress() {
        return downloader == null ? null : downloader.batchProgress();
    }

    /**
     * A row's contextual actions, from its button or its long press.
     *
     * <p>Built per row because the actions depend on the row: a liked track offers to
     * unlike it, a downloaded one offers to remove it, a running download offers to
     * cancel it, and a track that is in the queue offers to take it out of it. A menu
     * that offered the same items regardless would be lying about two of them.
     */
    @Override public void onOverflow(TrackRow row, View anchor) {
        MediaTrack track = row.track();
        if (track == null) return;
        PopupMenu menu = new PopupMenu(this, anchor);
        boolean liked = row.isLiked();
        menu.getMenu().add(0, MENU_LIKE, 0, liked ? "Quitar de L1K3D" : "Añadir a L1K3D");
        DownloadState.Phase phase = row.downloadPhase();
        switch (phase) {
            case QUEUED:
            case RESOLVING_SOURCE:
            case DOWNLOADING:
                menu.getMenu().add(0, MENU_DOWNLOAD, 1, "Cancelar descarga");
                break;
            case COMPLETED:
            case ALREADY_DOWNLOADED:
                menu.getMenu().add(0, MENU_DOWNLOAD, 1, "Quitar descarga");
                break;
            case FAILED:
            case CANCELLED:
                menu.getMenu().add(0, MENU_DOWNLOAD, 1, "Reintentar descarga");
                break;
            default:
                menu.getMenu().add(0, MENU_DOWNLOAD, 1, "Descargar");
                break;
        }
        // The queue is a decision the user can change, not a picture of one. It is
        // only offered where there is one: a track that is not queued has nothing to
        // take out of, and an item that always appears and always fails is worse than
        // one that is absent.
        if (session != null && session.isQueued(track.key())) {
            menu.getMenu().add(0, MENU_QUEUE, 2, "Quitar de la cola");
            if (session.snapshot().queue.size() > 1) {
                menu.getMenu().add(0, MENU_QUEUE_CLEAR, 3, "Vaciar la cola");
            }
        }
        menu.setOnMenuItemClickListener(item -> {
            switch (item.getItemId()) {
                case MENU_LIKE: toggleLike(track); break;
                case MENU_DOWNLOAD: advanceDownload(track); break;
                case MENU_QUEUE: removeFromQueue(track); break;
                default: clearQueue(); break;
            }
            return true;
        });
        menu.show();
    }

    /**
     * Takes a track out of the queue and re-derives whatever shows it.
     *
     * <p>Home's "continue listening" is that queue, so a removal that did not refresh
     * it would leave the row on screen claiming to be next.
     */
    private void removeFromQueue(MediaTrack track) {
        if (session == null || track == null) return;
        if (!session.removeFromQueue(track.key())) return;
        refreshLists();
        if (section == Section.HOME) homeSurface.render(true);
    }

    /** Empties the queue; the song playing keeps playing. */
    private void clearQueue() {
        if (session == null) return;
        if (!session.clearQueue()) return;
        refreshLists();
        if (section == Section.HOME) homeSurface.render(true);
    }

    // ---------------------------------------------------------- list sources

    /** L1K3D: membership only. Downloads are a separate, derived playlist. */
    private void renderLiked() {
        likedRenderedRevision = session.libraryRevision();
        List<TrackKey> keys = session.likedKeys();
        List<MediaTrack> tracks = new ArrayList<>(Math.min(keys.size(), 64));
        int limit = LibrarySurface.limit(keys.size());
        for (int index = 0; index < limit; index++) {
            TrackKey key = keys.get(index);
            MediaTrack track = session.describeRemembered(key);
            // Membership is durable, but we may not hold the metadata yet. Showing the
            // identity beats pretending the track is gone.
            tracks.add(track != null ? track : placeholderFor(key));
        }
        likedSurface.submit(tracks, false,
                keys.isEmpty() ? "Nothing here yet. Use Like on any track." : null, null);
        likedSurface.submitCollections(session.savedCollections(), collectionCallbacks,
                this::loadCollectionArtwork);
    }

    /**
     * `Descargadas`: a derived view of the LocalMediaStore (§5).
     *
     * <p>No membership list is stored. A deleted file disappears from here on the next
     * enumeration, and a downloaded track appears without ever being added.
     */
    private void renderDownloaded() {
        downloadsRenderedRevision = session.downloadsRevision();
        // Described by the session, which is where the remembered cover and title live.
        // Reading identities here and describing them as plain likes — which is what
        // this used to do for downloads — threw the cover away, so every row of the
        // list the user saved their music into rendered as a grey square.
        List<TrackKey> keys = session.downloadedKeys();
        int limit = LibrarySurface.limit(keys.size());
        List<MediaTrack> tracks = new ArrayList<>(Math.min(limit, 64));
        for (int index = 0; index < limit; index++) {
            TrackKey key = keys.get(index);
            MediaTrack track = session.describeRemembered(key);
            tracks.add(track != null ? track : placeholderFor(key));
        }
        downloadsSurface.submit(tracks, false,
                keys.isEmpty() ? "No downloads yet. Use Download on any track." : null, null);
    }

    private MediaTrack placeholderFor(TrackKey key) {
        return new MediaTrack(key.provider(), key.providerTrackId(), key.providerTrackId(),
                "", "", "", "artist", -1, "", "", "{}");
    }

    /**
     * Re-applies like and download state to whatever rows are on screen.
     *
     * <p>Rebinding is O(window) and allocation-free, and it does not touch the layout
     * when nothing changed — which is what a list of fifty rows used to do several
     * times a second, rebuilding the section and moving the scroll position out from
     * under the user.
     */
    private void refreshLists() {
        TrackKey active = session == null ? null : session.snapshot().currentKey;
        for (SectionSurface surface : surfaces) {
            if (surface == null) continue;
            surface.setActiveKey(active);
            surface.refresh();
        }
    }

    // ------------------------------------------------------------- artwork

    /**
     * The one path covers take, at whatever size they will be drawn.
     *
     * <p>Rows ask through here when they are bound, which means a row that was never
     * built never asks: the windowing and the artwork loading are the same decision
     * seen from two sides.
     */
    private void loadRowArtwork(MediaTrack track, String identity, int sidePx) {
        if (providers == null || track == null || identity == null || identity.isEmpty()) return;
        if (track.thumbnail.isEmpty()) {
            // Only real tracks can be re-described by the provider; album and
            // artist rows carry their own cover URL (or none) and their id is
            // not a video id, so asking the provider would be meaningless.
            if (!"YouTube".equals(track.provider) && !"URL".equals(track.provider)) return;
            if (session == null) return;
            session.learnMetadata(track.key(), (learned, failure) -> {
                if (destroyed || learned == null || learned.thumbnail.isEmpty()) return;
                // Drop the answer when no row is still waiting for it: a fast scroll
                // or rebind has already moved on, and painting it now would only
                // resurrect a stale cover.
                lists.clear();
                collectLists(content, lists);
                boolean wanted = false;
                for (int i = 0; i < lists.size(); i++) {
                    if (lists.get(i).wantsArtwork(identity)) { wanted = true; break; }
                }
                if (!wanted) {
                    android.util.Log.d("TunefoldPerf", "event=artwork_callback_discarded");
                    return;
                }
                loadRowArtwork(learned, identity, sidePx);
            });
            return;
        }
        providers.loadArtwork(track, sidePx, (bitmap, error) -> {
            if (destroyed || bitmap == null) return;
            // The row refuses any identity it is not waiting for, so a decode that
            // finishes after a fast scroll cannot paint the wrong cover on a row that
            // has already been rebound to something else.
            lists.clear();
            collectLists(content, lists);
            boolean wanted = false;
            for (int i = 0; i < lists.size(); i++) {
                if (lists.get(i).wantsArtwork(identity)) { wanted = true; break; }
            }
            if (!wanted) {
                android.util.Log.d("TunefoldPerf", "event=artwork_callback_discarded");
                return;
            }
            for (int i = 0; i < lists.size(); i++) {
                lists.get(i).onArtwork(identity, bitmap);
            }
        });
    }

    /** Reused, so a decode answering does not allocate while it paints. */
    private final ArrayList<TrackList> lists = new ArrayList<>(8);

    /** Every list under {@code root}, in one pass over the tree. */
    private static void collectLists(View root, List<TrackList> into) {
        if (root instanceof TrackList) into.add((TrackList) root);
        if (!(root instanceof android.view.ViewGroup)) return;
        android.view.ViewGroup group = (android.view.ViewGroup) root;
        for (int i = 0; i < group.getChildCount(); i++) {
            collectLists(group.getChildAt(i), into);
        }
    }

    /**
     * The cover of whatever is playing, decoded once for the size the player shows.
     *
     * <p>The strip and the player share the bitmap: a cover is the largest object in
     * the app, and decoding it twice for two views of one thing is how a screen that
     * looks simple ends up costing megabytes.
     */
    private void loadPlayerArtwork(MediaTrack track) {
        if (providers == null || track == null || track.thumbnail.isEmpty()) return;
        String identity = identityOf(track);
        if (identity.isEmpty()) return;
        if (identity.equals(playerCoverIdentity)) return;
        playerCoverIdentity = identity;
        nowPlaying.expectArtwork(identity);
        mini.expectArtwork(identity);
        providers.loadArtwork(track, nowPlaying.artworkSidePx(), (bitmap, error) -> {
            if (destroyed || bitmap == null) return;
            // A track change in the meantime supersedes this decode: never
            // let it repaint a cover the player has already moved past.
            if (!identity.equals(playerCoverIdentity)) return;
            nowPlaying.setArtwork(identity, bitmap);
            mini.setArtwork(identity, bitmap);
        });
    }

    /** Identity of the Sigue window whose covers are already loading. */
    private String queueArtKey = "";

    /**
     * Covers of the Sigue window, once per window.
     *
     * <p>The view owns which tracks are shown; this owns loading their covers.
     * Asked once per window identity rather than once per render, so a
     * notification-heavy minute does not requeue the same four decodes.
     */
    private void loadQueueArtwork() {
        if (session == null || providers == null) return;
        java.util.List<MediaTrack> shown = nowPlaying.queuedShown();
        StringBuilder identity = new StringBuilder(shown.size());
        for (MediaTrack track : shown) {
            TrackKey key = track.key();
            identity.append(key == null ? "" : key.toString()).append('\u0001');
        }
        String stamp = identity.toString();
        if (stamp.equals(queueArtKey)) return;
        queueArtKey = stamp;
        for (MediaTrack track : shown) loadThumbArtwork(track, nowPlaying::setQueueArtwork);
    }

    /**
     * One row-size cover delivery.
     *
     * <p>Shared by the Sigue window and the recommendations: same size, same
     * identity guard, different painter.
     */
    private void loadThumbArtwork(MediaTrack track,
                                  ThumbArtworkDrop drop) {
        if (providers == null || track == null || track.thumbnail.isEmpty()) return;
        TrackKey key = track.key();
        if (key == null) return;
        String identity = key.toString();
        providers.loadArtwork(track, DesignTokens.dp(DesignTokens.ARTWORK_THUMB),
                (bitmap, error) -> {
                    if (destroyed || bitmap == null) return;
                    drop.set(identity, bitmap);
                });
    }

    /** Where a decoded row cover lands. */
    private interface ThumbArtworkDrop {
        void set(String identity, android.graphics.Bitmap bitmap);
    }

    /** Identity of the cover currently on screen, so it is decoded once per track. */
    private String playerCoverIdentity = "";

    private static String identityOf(MediaTrack track) {
        TrackKey key = track.key();
        return key == null ? "" : key.toString();
    }

    // -------------------------------------------------------------- render

    /** Observer entry point: the session can change for reasons the UI did not cause. */
    private void onSessionChanged() {
        if (!started || destroyed || session == null) return;
        render();
        if (section == Section.DOWNLOADED
                && session.downloadsRevision() != downloadsRenderedRevision) {
            // A newly downloaded track has no row to rebind; the store scan that
            // finishes after binding does the same.
            renderDownloaded();
        } else {
            refreshLists();
        }
        if (section == Section.LIKED && session.libraryRevision() != likedRenderedRevision) {
            renderLiked();
        }
        if (section == Section.HOME) homeSurface.onSessionChanged();
    }

    /**
     * Applies one snapshot to every part of the surface.
     *
     * <p>Deliberately narrow calls rather than one render: each one compares against
     * what it last rendered, so a change that touches nothing visible costs a handful
     * of comparisons instead of a dozen {@code setText} calls and the layout passes
     * they schedule.
     */
    private void render() {
        if (!started || destroyed || session == null) return;
        PlaybackSession.Snapshot snapshot = session.snapshot();
        mini.apply(snapshot);
        syncBottomBarRule();
        if (playerOpen) {
            nowPlaying.applyTrack(snapshot);
            nowPlaying.applyPlaybackState(snapshot);
            nowPlaying.applyLibraryState(snapshot);
            nowPlaying.applyDownloadState(snapshot);
            nowPlaying.applyError(snapshot);
            if (snapshot.queue.revision() != queueRenderedRevision) {
                queueRenderedRevision = snapshot.queue.revision();
                nowPlaying.setUpNextFrom(snapshot.queue, snapshot.currentKey);
                loadQueueArtwork();
            }
            nowPlaying.applyRadio(session.radioOn(), session.radioLabel());
            requestLyrics(snapshot);
            requestRecommendations(snapshot);
        }
        // One cover for both surfaces, decoded once at the size the player shows: the
        // strip is 40dp of it and the cache already holds it, so the strip costs
        // nothing of its own and the player opens with the picture already there.
        if (snapshot.currentTrack != null) loadPlayerArtwork(snapshot.currentTrack);
        if (debugPanel.isVisible()) renderDiagnostics();
        syncVisualTick();
    }

    /**
     * Pide la letra de lo que suena, una vez por pista.
     *
     * <p>El fallo se guarda como respuesta vacía a propósito: una canción sin letra
     * sincronizada es el resultado normal, no un error, y reintentarla en cada
     * repintado convertiría una respuesta de "no hay" en tráfico de red constante.
     */
    private void requestLyrics(PlaybackSession.Snapshot snapshot) {
        MediaTrack track = snapshot.currentTrack;
        TrackKey key = snapshot.currentKey;
        if (key == null || Objects.equals(lyricsRequestedFor, key.toString())) return;
        lyricsRequestedFor = key.toString();
        nowPlaying.setLyrics(null);
        session.lyrics(track, (lyric, error) -> {
            if (destroyed || key.toString().equals(lyricsDeliveredFor)) return;
            if (key.equals(session.snapshot().currentKey)) {
                lyricsDeliveredFor = key.toString();
                nowPlaying.setLyrics(lyric);
            }
        });
    }

    /**
     * Pide los recomendados de lo que suena, una vez por pista.
     *
     * <p>Descubrimiento, no autoplay: la sesión ya quita lo que suena y lo
     * encolado. Lo encolado desde la repisa desaparece de la oferta en cuanto
     * entra en Sigue.
     */
    private void requestRecommendations(PlaybackSession.Snapshot snapshot) {
        TrackKey key = snapshot.currentKey;
        String identity = key == null ? "" : key.toString();
        if (identity.equals(recsRequestedFor)) return;
        recsRequestedFor = identity;
        nowPlaying.clearRecommendations();
        if (key == null || session == null) return;
        MediaTrack track = snapshot.currentTrack;
        session.recommendationsForDisplay(track, (candidates, error) -> {
            if (destroyed || !identity.equals(recsRequestedFor)) return;
            List<MediaTrack> offered = candidates == null
                    ? new ArrayList<>() : new ArrayList<>(candidates);
            nowPlaying.setRecommendations(identity, offered);
            for (MediaTrack candidate : offered) loadRecommendedArtwork(candidate);
        });
    }

    /**
     * The cover of one recommended row, at row size.
     *
     * <p>One request per row per list: the view refuses any identity it is not
     * waiting for, so a decode that finishes after the list moved on cannot
     * paint the wrong cover.
     */
    private void loadRecommendedArtwork(MediaTrack track) {
        loadThumbArtwork(track, nowPlaying::setRecommendedArtwork);
    }

    private void renderDiagnostics() {
        if (session == null || !debugPanel.isVisible()) return;
        StringBuilder text = new StringBuilder(256);
        PlaybackSession.Snapshot snapshot = session.snapshot();
        // First, because it is the one line a reviewer of this surface came for, and
        // the panel caps its height: anything appended below the decoder trace can be
        // scrolled out of sight.
        text.append(nowPlaying.progressStats()).append('\n');
        text.append("state=").append(snapshot.state).append('\n');
        text.append("queue=").append(snapshot.queue.size())
                .append(" index=").append(snapshot.queueIndex).append('\n');
        lists.clear();
        collectLists(content, lists);
        StringBuilder window = new StringBuilder(64);
        for (int i = 0; i < lists.size(); i++) {
            if (i > 0) window.append(' ');
            int[] range = lists.get(i).currentWindow();
            window.append(range[0]).append('+').append(range[1])
                    .append('/').append(lists.get(i).trackCount());
        }
        text.append("lists=").append(window)
                .append(" built=").append(rowPool.builtCount())
                .append(" pooled=").append(rowPool.pooledCount()).append('\n');
        text.append("accent=").append(String.format(java.util.Locale.ROOT, "#%08X",
                        ArtworkTheme.accent()))
                .append(" bars=").append(String.format(java.util.Locale.ROOT, "#%08X/#%08X",
                        ArtworkTheme.barsPrimary(), ArtworkTheme.barsSecondary()))
                .append('\n');
        text.append("autoplay=").append(snapshot.autoplayEnabled).append('\n');
        if (downloader != null) {
            text.append("recovery=").append(downloader.recoverySummary()).append('\n');
        }
        if (session.diagnostics() != null) text.append(session.diagnostics()).append('\n');
        debugPanel.update(text.toString(), session.trace());
    }

    /**
     * Position tick at 5 Hz.
     *
     * <p>It reads through the cheap path — no snapshot, no queue copy, no
     * allocation — and only while the screen is started. The bars have their own
     * 20 Hz tick so a position change and a new audio window never force each
     * other's cadence. When the player is closed there is nothing position-driven
     * on screen, so the tick falls back to the service cadence.
     */
    private final Runnable poll = new Runnable() {
        @Override public void run() {
            if (!UiCadence.uiPollEnabled(started, destroyed)) return;
            if (serviceBinder != null && downloader == null) {
                // The store may have finished initializing after we bound.
                TrackDownloader ready = serviceBinder.downloader();
                if (ready != null) {
                    downloader = ready;
                    if (session != null) session.attachDownloader(ready);
                }
            }
            if (session != null && playerOpen) {
                // One consistent read per tick: identity and position always come from
                // the same instant, so a tick can never pair one track with another
                // track's time.
                PlaybackPosition now = session.readPosition(position);
                nowPlaying.setPosition(now.key, now.positionMs, now.durationMs);
                // The only thing the tick animates: the working indicator, and only
                // while something is actually being waited for.
                nowPlaying.tick();
                mainHandler.postDelayed(this, DesignTokens.POSITION_INTERVAL_MS);
            } else if (downloader == null) {
                // Still waiting for the store to finish: keep the attach check alive.
                mainHandler.postDelayed(this, DesignTokens.SESSION_REFRESH_INTERVAL_MS);
            } else {
                // Attached and nothing position-driven on screen: a liveness check
                // is enough, not five wake-ups a second.
                mainHandler.postDelayed(this, 2000L);
            }
        }
    };

    /**
     * Visual tick at 20 Hz, alive only while a visible player can hear new audio.
     *
     * <p>A paused or buffering player keeps its frozen frame; reading the engine
     * there would only confirm that the generation has not moved. Both this tick
     * and the position tick stop in {@link #onStop()}.
     */
    private final Runnable visualTick = new Runnable() {
        @Override public void run() {
            if (!UiCadence.visualTickEnabled(started, playerOpen,
                    nowPlaying != null && nowPlaying.soundPlayable())) {
                visualTickScheduled = false;
                return;
            }
            nowPlaying.refreshSound();
            if (visualTickScheduled) {
                mainHandler.postDelayed(this, DesignTokens.VISUAL_INTERVAL_MS);
            }
        }
    };

    private void syncVisualTick() {
        boolean wanted = nowPlaying != null && UiCadence.visualTickEnabled(
                started, playerOpen, nowPlaying.soundPlayable());
        if (!wanted) {
            stopVisualTick();
            return;
        }
        if (visualTickScheduled) return;
        visualTickScheduled = true;
        mainHandler.post(visualTick);
    }

    private void stopVisualTick() {
        visualTickScheduled = false;
        mainHandler.removeCallbacks(visualTick);
    }

    // ------------------------------------------------------------ lifecycle

    /**
     * Re-applies the validation hooks when the Activity is already running.
     *
     * <p>Needed to reproduce rapid track switches deterministically: delivering a second
     * intent while the first track is still resolving is the only way to exercise the
     * supersede path on a real device. Validation-only, and it calls exactly the same
     * commands a tap would.
     */
    private String extractPlaylistId(String url) {
        if (url == null) return null;
        int idx = url.indexOf("list=");
        if (idx < 0) return null;
        String rest = url.substring(idx + 5);
        int end = rest.length();
        for (int i = 0; i < rest.length(); i++) {
            char c = rest.charAt(i);
            if (c == '&' || c == '#' || c == '?' || Character.isWhitespace(c)) { end = i; break; }
        }
        String id = rest.substring(0, end);
        return id.isEmpty() ? null : id;
    }

    private void showSharedPlaylistPreview(String url) {
        if (providers == null) { pendingSharedUrl = url; return; }
        String id = extractPlaylistId(url);
        if (id == null) {
            new AlertDialog.Builder(this).setTitle("Enlace no soportado")
                    .setMessage("No se reconoció una playlist de YouTube.")
                    .setPositiveButton("OK", null).show();
            return;
        }
        // The list opens as a destination, not as a dialog: it can be played,
        // shuffled, saved and downloaded from there, and a preview could do none
        // of those without becoming a second copy of the detail surface.
        openPlaylistDetail(id);
    }

    /** Extrae una URL compartida (ACTION_SEND/ACTION_VIEW) sin bloquear la UI. */
    private void handleSharedIntent(Intent intent) {
        if (intent == null) return;
        String url = null;
        if (Intent.ACTION_SEND.equals(intent.getAction())) {
            url = intent.getStringExtra(Intent.EXTRA_TEXT);
        } else if (Intent.ACTION_VIEW.equals(intent.getAction()) && intent.getData() != null) {
            url = intent.getData().toString();
        }
        if (url != null && !url.trim().isEmpty()) {
            pendingSharedUrl = url.trim();
        }
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleSharedIntent(intent);
        if (destroyed || session == null) return;
        if (intent.getBooleanExtra("runtime_smoke_test", false)) resolveAndPlay();
        applyRuntimeDownloadHook();
    }

    /**
     * Adapts the whole interface to the window it is in.
     *
     * <p><b>Once per change.</b> The numbers come from {@link LayoutRules}, which is
     * pure arithmetic, so the window is read here, once, and handed to the surfaces
     * that care. Nothing downstream recomputes a dimension: the cover's side is
     * decided in one place and every listener reads the result, which is what stops a
     * rotation from being three layout passes over a card holding the largest bitmap
     * in the app.
     *
     * <p><b>Insets are part of the window.</b> The content box is what is left of
     * the display after the status bar, the navigation bar and any cutout, and the
     * rules are applied to that box rather than to the panel — otherwise a phone in
     * landscape is measured as taller than the screen it is on.
     *
     * @param force re-read the display even if the layout rules did not change
     */
    private void applyWindow(boolean force) {
        if (nowPlaying == null) return;
        android.util.DisplayMetrics metrics = getResources().getDisplayMetrics();
        int widthPx = Math.max(1, metrics.widthPixels - insets.left - insets.right);
        int heightPx = Math.max(1, metrics.heightPixels - insets.top - insets.bottom);
        // The screen's smaller side, in dp: what decides whether this is a phone or a
        // tablet, in every orientation.
        int smallestPx = Math.min(metrics.widthPixels, metrics.heightPixels);
        float density = Math.max(0.01f, metrics.density);
        LayoutRules.Profile profile = LayoutRules.of(Math.round(widthPx / density),
                Math.round(heightPx / density), Math.round(smallestPx / density),
                widthPx > heightPx);
        if (!force && LayoutRules.sameLayout(profile, window)) return;
        window = profile;
        // One line per configuration change, never per frame. It is the trace that
        // turns "the layout looked wrong on that tablet" into a number: the window
        // the app read, the rules it derived from it and the decision it took.
        android.util.Log.i("Tunefold", "window " + widthPx + "x" + heightPx
                + " @" + density + " -> " + profile.key()
                + " gutter=" + profile.gutterDp() + "dp"
                + " column=" + (profile.contentMaxDp() > 0
                        ? profile.contentMaxDp() + "dp" : "full")
                + " cover=" + Math.round(widthPx / (float) density) + "dp space");

        // One column of content, centred, with a maximum width: a tablet should not
        // turn a card into a letterbox, and a phone should not pay for a limit it
        // will never reach.
        applyContentWidth(profile);

        // The card's own width, not the window's: a tablet caps the column, and a
        // cover sized against the window would be wider than the column it sits in.
        // A phone has no cap, so the card takes the window minus the gutter the
        // scroller keeps on each side — measuring the cover against the window here
        // would let it ask for a width the card no longer has.
        int cardWidthPx = profile.contentMaxDp() > 0
                ? DesignTokens.dp(profile.contentMaxDp())
                : Math.max(0, widthPx - DesignTokens.dp(profile.gutterDp()) * 2);
        int inner = Math.max(0, cardWidthPx - DesignTokens.dp(DesignTokens.CARD_PADDING) * 2);
        // Height is only known once the player is on screen and measured; until then
        // the width rule alone decides, which is the safer of the two errors.
        int innerHeight = player != null && player.getHeight() > 0
                ? Math.max(0, player.getHeight() - DesignTokens.dp(DesignTokens.CARD_PADDING) * 2)
                : 0;
        nowPlaying.setWindow(profile, Math.round(inner / density), Math.round(innerHeight / density));
    }

    /**
     * Caps and centres the content column.
     *
     * <p>{@code 0} for a phone, which has no width to spare and keeps its gutter as
     * padding. On anything larger the column stops at {@link LayoutRules#CONTENT_MAX_DP}
     * and the leftover becomes margin around it, which is the difference between a
     * composition that breathes and one stretched across the window. Both the width
     * and the padding are written only when they change: this runs on every insets
     * change, and a {@code setLayoutParams} here is a measure of the whole content.
     */
    private void applyContentWidth(LayoutRules.Profile profile) {
        int max = profile.contentMaxDp();
        int gutterDp = profile.gutterDp();
        FrameLayout.LayoutParams params =
                (FrameLayout.LayoutParams) content.getLayoutParams();
        if (max <= 0) {
            if (params.width != FrameLayout.LayoutParams.MATCH_PARENT
                    || params.gravity != Gravity.NO_GRAVITY) {
                params.width = FrameLayout.LayoutParams.MATCH_PARENT;
                params.gravity = Gravity.NO_GRAVITY;
                content.setLayoutParams(params);
            }
            setContentPadding(gutterDp);
            applyCardWidth(0);
            return;
        }
        int limited = DesignTokens.dp(max);
        if (params.width != limited || params.gravity != Gravity.CENTER_HORIZONTAL) {
            params.width = limited;
            params.gravity = Gravity.CENTER_HORIZONTAL;
            content.setLayoutParams(params);
        }
        setContentPadding(0);
        applyCardWidth(limited);
    }

    /**
     * Caps the player's card at the same column as the lists.
     *
     * <p>The player is a different view over the same window, and a maximum width that
     * only the lists obey is a maximum width the player quietly ignores: on a tablet
     * the card stretched the whole way across while the lists beside it stopped at
     * 560dp, which is the letterbox this rule exists to prevent.
     *
     * @param widthPx {@code 0} for "the whole width", which is what a phone wants
     */
    private void applyCardWidth(int widthPx) {
        if (nowPlaying == null) return;
        View card = nowPlaying.view();
        FrameLayout.LayoutParams cardParams = (FrameLayout.LayoutParams) card.getLayoutParams();
        int wanted = widthPx <= 0 ? FrameLayout.LayoutParams.MATCH_PARENT : widthPx;
        int gravity = widthPx <= 0 ? Gravity.NO_GRAVITY : Gravity.CENTER_HORIZONTAL;
        if (cardParams.width == wanted && cardParams.gravity == gravity) return;
        cardParams.width = wanted;
        cardParams.gravity = gravity;
        card.setLayoutParams(cardParams);
        // A phone has no column maximum, so the card would run edge to edge and its
        // dark well would read as "the whole screen changed colour" rather than as a
        // panel. The page gutter becomes the scroller's padding: the card keeps the
        // same width on both forms, and on a tablet the capped column already
        // carries its own margins so nothing is subtracted twice.
        int gutter = widthPx <= 0 && window != null
                ? DesignTokens.dp(window.gutterDp()) : 0;
        int playerBottom = DesignTokens.dp(DesignTokens.CONTENT_PADDING_BOTTOM) + insets.bottom;
        if (playerScroller != null
                && (playerScroller.getPaddingLeft() != gutter
                || playerScroller.getPaddingRight() != gutter
                || playerScroller.getPaddingBottom() != playerBottom)) {
            playerScroller.setPadding(gutter, 0, gutter, playerBottom);
        }
    }

    /**
     * The page padding: the gutter on the sides, the status bar inset on top.
     *
     * <p>Written only when a number moved, because the inset listener calls this on
     * every inset change and padding is a measure of the whole content.
     *
     * @param horizontalDp side padding, already converted; {@code 0} when the column
     *                     carries its own width instead
     */
    private void setContentPadding(int horizontalDp) {
        int left = DesignTokens.dp(horizontalDp);
        int right = left;
        int top = DesignTokens.dp(DesignTokens.CONTENT_PADDING_TOP) + insets.top;
        int bottom = contentBottomPadding();
        if (content.getPaddingLeft() == left && content.getPaddingTop() == top
                && content.getPaddingRight() == right && content.getPaddingBottom() == bottom) {
            return;
        }
        content.setPadding(left, top, right, bottom);
    }

    /**
     * How much room the last row of a list needs below it.
     *
     * <p><b>The bar is drawn over the page, not under it.</b> The navigation bar
     * and the strip sit in the same frame as the content and float over it, so the
     * last row of every list was scrolling straight underneath them and stopping
     * with its title hidden — which does not read as "there is more below", it
     * reads as a list whose last item is broken.
     *
     * <p>So the page carries the bar's height as bottom padding, and the card in
     * the player carries the same breathing room. Both are what make the last thing
     * on the screen the last thing you can read.
     *
     * <p>The bar's real height is preferred over the sum of its tokens because the
     * strip appears and disappears with playback; the token sum is the floor for the
     * first layout, when nothing has been measured yet.
     */
    private int contentBottomPadding() {
        int bar = bottomBar == null ? 0 : bottomBar.getHeight();
        int floor = DesignTokens.dp(DesignTokens.MINI_PLAYER_HEIGHT
                + DesignTokens.BOTTOM_NAV_HEIGHT);
        return DesignTokens.dp(DesignTokens.CONTENT_PADDING_BOTTOM) + Math.max(bar, floor);
    }

    /**
     * Re-applies the bottom reserve after the bar changes shape.
     *
     * <p>Called when the strip appears or disappears, because a strip that is
     * 56&nbsp;dp shorter than the one that was there before it is 56&nbsp;dp of
     * page that the last row would otherwise slide under again.
     */
    private void syncBottomBarPadding() {
        if (content == null) return;
        int bottom = contentBottomPadding();
        if (content.getPaddingBottom() == bottom) return;
        content.setPadding(content.getPaddingLeft(), content.getPaddingTop(),
                content.getPaddingRight(), bottom);
        int gutter = playerScroller == null ? 0 : playerScroller.getPaddingLeft();
        int playerBottom = DesignTokens.dp(DesignTokens.CONTENT_PADDING_BOTTOM) + insets.bottom;
        if (playerScroller != null && playerScroller.getPaddingBottom() != playerBottom) {
            playerScroller.setPadding(gutter, 0, gutter, playerBottom);
        }
    }

    /** Insets the system has handed us, in pixels; zero until it does. */
    private final android.graphics.Rect insets = new android.graphics.Rect();

    @Override public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        // The user's font scale can change with the configuration; tokens must follow.
        DesignTokens.init(this);
        // Forced: a configuration change can change the insets without changing any
        // dimension the rules look at, and the column has to follow the bar.
        applyWindow(true);
    }

    @Override protected void onDestroy() {
        destroyed = true;
        started = false;
        mainHandler.removeCallbacks(poll);
        stopVisualTick();
        if (session != null) session.removeObserver(sessionObserver);
        // The card listens to the palette to decide how to compose, and a palette
        // listener that outlives its Activity keeps the whole window alive.
        if (nowPlaying != null) {
            nowPlaying.attachSound(null);
            nowPlaying.release();
        }
        if (bound) unbindService(connection);
        // Pooled rows are Views: dropping the pool is what lets the Activity and its
        // window go, instead of being retained by rows nobody will ever show again.
        if (rowPool != null) rowPool.clear();
        session = null;
        controller = null;
        providers = null;
        library = null;
        downloader = null;
        serviceBinder = null;
        super.onDestroy();
    }
}