package com.tunefold.app;

import android.os.Handler;
import android.os.Looper;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Async Android facade over Rust's provider-neutral CatalogRegistry and StreamResolver. */
final class ProviderRegistry implements AutoCloseable {
    interface Callback<T> { void complete(T value, String error); }

    private final ExecutorService worker = Executors.newSingleThreadExecutor(r ->
            new Thread(r, "tunefold-provider"));
    /**
     * Source resolution runs off {@link #worker}, never on it.
     *
     * <p>A resolution that never returns would otherwise occupy the single
     * provider thread and take search, metadata and recommendations down with
     * it: cancelling the download changes the UI but cannot unblock a call that
     * is already stuck inside the resolver.
     *
     * <p>Two threads, not one: skipping tracks queues one resolution per tap,
     * and a stale call already inside the provider cannot be cancelled — with
     * a single thread the live request waited behind every superseded one,
     * which is what left playback stuck in buffering after a couple of quick
     * track changes. Stale requests additionally skip their own network call
     * on pickup (see {@link Freshness}), so the second thread is only ever
     * needed while one stale call is still draining.
     */
    private final ExecutorService resolutionWorker = java.util.concurrent.Executors.newFixedThreadPool(
            2, r -> new Thread(r, "tunefold-resolve"));
    /**
     * User-initiated search, on its own thread.
     *
     * <p>Search must never wait behind prefetch: lyrics, recommendations and
     * learned metadata share {@link #worker} and each costs a network round
     * trip, so after a couple of tracks the queue ahead of a search was
     * seconds long and typing felt stuck.
     */
    private final ExecutorService searchWorker = Executors.newSingleThreadExecutor(r ->
            new Thread(r, "tunefold-search"));
    private final ExecutorService artworkWorker = Executors.newFixedThreadPool(2, r ->
            new Thread(r, "tunefold-artwork"));
    private final Handler main = new Handler(Looper.getMainLooper());
    private volatile boolean available;
    private volatile ArtworkCache artworkCache;
    private volatile LocalMediaStore localMediaStore;

    /**
     * @param cacheDir purgeable storage for caches (artwork, provider internals)
     * @param filesDir durable storage for what the user explicitly saved
     */
    void initialize(String cacheDir, String filesDir, Callback<Boolean> callback) {
        worker.execute(() -> {
            artworkCache = new ArtworkCache(new java.io.File(cacheDir, "artwork"));
            // Downloads are user data, not a cache: under cacheDir Android is free
            // to delete them when storage runs low, which would silently drop
            // tracks out of `Descargadas` and lose an explicit user action.
            localMediaStore = new FileLocalMediaStore(new java.io.File(filesDir, "local_media"));
            boolean ready = BuildConfig.YOUTUBE_ENABLED
                    && TunefoldBridge.initializeYoutube(cacheDir);
            available = ready;
            deliver(callback, ready, ready ? null : "YouTube provider is disabled or unavailable");
        });
    }

    /** Artwork is fetched and decoded independently from source resolution. */
    void loadArtwork(MediaTrack track, int targetPx, Callback<android.graphics.Bitmap> callback) {
        ArtworkCache cache = artworkCache;
        if (cache == null || track.thumbnail.isEmpty()) {
            deliver(callback, null, "Artwork is unavailable");
            return;
        }
        String identity = track.key() == null ? track.thumbnail : track.key().toString();
        // Coalesce concurrent requests for the same cover: a fast scroll binds
        // dozens of rows for a handful of tracks, and without this each bind
        // queued its own download+decode of the same file behind the single
        // artwork worker. The first request does the work; the rest join it.
        synchronized (artworkInflight) {
            java.util.List<Callback<android.graphics.Bitmap>> waiting =
                    artworkInflight.get(identity);
            if (waiting != null) {
                waiting.add(callback);
                android.util.Log.d("TunefoldPerf", "event=artwork_coalesced");
                return;
            }
            java.util.List<Callback<android.graphics.Bitmap>> started = new ArrayList<>(4);
            started.add(callback);
            artworkInflight.put(identity, started);
        }
        artworkWorker.execute(() -> {
            long started = android.os.SystemClock.elapsedRealtimeNanos();
            // A memory hit still repaints, and still owns the accent: a cover that is
            // already decoded is the common case after a rotation, and skipping it
            // would leave the surface showing the previous track's colour. It is
            // checked HERE, on the artwork worker, because deriving the palette is
            // bitmap work and must never run where a frame is being produced.
            // Who asked decides what the answer has to be good enough for: a
            // thumbnail cannot be stretched into the player's slot, so it is not a hit
            // for a player-sized request, and a row's request never owns the palette.
            boolean ownsPalette = ownsPalette(targetPx);
            android.graphics.Bitmap cached = cache.memoryHit(identity);
            if (cached != null) {
                int cachedSide = Math.max(cached.getWidth(), cached.getHeight());
                int wantedSide = minSide(targetPx);
                if (cachedSide < wantedSide && cachedSide < cache.sourceSide(identity)) {
                    cached = null;
                }
            }
            if (cached != null) {
                android.util.Log.d("TunefoldPerf", "event=artwork_memory_hit");
                if (ownsPalette) applyDerivedAccent(cached);
                deliverArtwork(identity, cached, null);
                return;
            }
            java.io.File file = cache.getOrDownload(track.thumbnail);
            if (file != null) track.artworkCachePath = file.getAbsolutePath();
            int target = Math.max(DesignTokens.dp(DesignTokens.ARTWORK_THUMB),
                    Math.min(targetPx, DesignTokens.ARTWORK_DECODE_MAX_PX));
            DecodedArtwork decoded = file == null ? null : decodeArtwork(file, target);
            android.graphics.Bitmap bitmap = decoded == null ? null : decoded.bitmap;
            if (bitmap != null) cache.rememberDecoded(identity, bitmap, decoded.sourceSide);
            android.util.Log.i("TunefoldPerf", "event=artwork_cache_"
                    + (file == null ? "miss" : "ready") + " px=" + target
                    + " elapsed_ms="
                    + ((android.os.SystemClock.elapsedRealtimeNanos() - started) / 1_000_000L));
            if (bitmap != null && ownsPalette) applyDerivedAccent(bitmap);
            deliverArtwork(identity, bitmap, bitmap == null ? "Artwork unavailable" : null);
        });
    }

    /** In-flight artwork requests by identity, for request coalescing. */
    private final java.util.Map<String, java.util.List<Callback<android.graphics.Bitmap>>>
            artworkInflight = new java.util.HashMap<>();

    /**
     * Completes every request coalesced onto {@code identity}.
     *
     * <p>The list is taken under lock and delivered on the main thread, so a
     * slow decode fans out to all rows waiting for the same cover with one
     * download and one decode.
     */
    private void deliverArtwork(String identity, android.graphics.Bitmap bitmap, String error) {
        java.util.List<Callback<android.graphics.Bitmap>> waiting;
        synchronized (artworkInflight) {
            waiting = artworkInflight.remove(identity);
        }
        if (waiting == null) return;
        for (Callback<android.graphics.Bitmap> callback : waiting) {
            deliver(callback, bitmap, error);
        }
    }

    /**
     * Derives the two bar colours this cover implies and applies them on the UI
     * thread.
     *
     * <p>The palette arithmetic runs on the artwork worker, against a 32×32
     * downsample: {@code Bitmap.createScaledBitmap} on a 640² cover costs a
     * millisecond or two of work that must never happen where a frame is being
     * produced (the caller is always the artwork worker, never the UI thread).
     * Only the finished palette crosses to the main thread, and
     * {@link ArtworkTheme#setPalette} is a no-op when nothing moved, so a cover
     * that yields the brand mint repaints nothing at all.
     */
    /**
     * Whether this request is for a cover big enough to BE the player's cover.
     *
     * <p>Asked of the request, not of the decoded bitmap: providers hand out covers
     * of whatever size they like, and a 320px thumbnail of a 320px source is a fine
     * cover for the player — refusing to take its colours because the file was small
     * is refusing the palette, not protecting it.
     */
    private static boolean ownsPalette(int targetPx) {
        return targetPx >= DesignTokens.dp(DesignTokens.ARTWORK_MIN);
    }

    private static int minSide(int targetPx) {
        return Math.max(DesignTokens.dp(DesignTokens.ARTWORK_THUMB),
                Math.min(targetPx, DesignTokens.ARTWORK_DECODE_MAX_PX));
    }

    private void applyDerivedAccent(android.graphics.Bitmap bitmap) {
        int side = DesignTokens.ARTWORK_PALETTE_SAMPLE_PX;
        ArtworkPalette.Palette palette;
        try {
            android.graphics.Bitmap sample =
                    android.graphics.Bitmap.createScaledBitmap(bitmap, side, side, true);
            int[] pixels = new int[side * side];
            sample.getPixels(pixels, 0, side, 0, 0, side, side);
            if (sample != bitmap) sample.recycle();
            palette = ArtworkPalette.derive(pixels);
        } catch (RuntimeException failure) {
            // A palette that cannot be read is not a reason to lose the cover.
            android.util.Log.d("TunefoldPerf",
                    "event=artwork_palette_failed " + failure.getClass().getSimpleName());
            return;
        }
        // Once per cover, and only when something actually moved: the palette is the
        // one thing here whose outcome cannot be read off the screen afterwards.
        android.util.Log.i("TunefoldPerf", "event=artwork_palette derived=" + palette.derived
                + " primary=" + String.format(java.util.Locale.ROOT, "#%08X", palette.primary)
                + " secondary=" + String.format(java.util.Locale.ROOT, "#%08X",
                        palette.secondary));
        main.post(() -> ArtworkTheme.setPalette(palette));
    }

    /** The bounded local-media store, owned by this registry. */
    LocalMediaStore localMediaStore() { return localMediaStore; }

    /**
     * Synchronised lyrics for a track, parsed once per track.
     *
     * <p>The provider worker, because it is a network round trip and the main thread
     * must not spend eight seconds' worth of waiting. Nothing is cached here: the
     * session owns one lyric per identity for the life of the process, and a second
     * cache would be a second copy of the same answer.
     */
    void syncedLyrics(MediaTrack track, Callback<LyricTrack> callback) {
        if (track == null || track.title == null || track.title.trim().isEmpty()) {
            deliver(callback, null, "Track has no title to look lyrics up by");
            return;
        }
        // The lyrics native lives in the YouTube-gated module: without the
        // feature the binary has no such function and the call below throws
        // UnsatisfiedLinkError — an Error, not an Exception, so the catch
        // around it cannot see it and the uncaught throw kills the whole
        // process. That was the portrait-player crash on feature-less builds:
        // opening the player asks for lyrics once per track, unconditionally.
        String missing = youtubeMissingError(BuildConfig.YOUTUBE_ENABLED);
        if (missing != null) {
            deliver(callback, null, missing);
            return;
        }
        String who = !track.artist.isEmpty() ? track.artist : track.channel;
        worker.execute(() -> {
            long started = android.os.SystemClock.elapsedRealtimeNanos();
            try {
                String response = TunefoldBridge.syncedLyrics(track.title.trim(), who,
                        (int) Math.max(0L, track.durationMs));
                LyricTrack parsed = LyricTrack.parse(identityOf(track), response);
                if (parsed.isEmpty()) {
                    android.util.Log.i("TunefoldPerf", "event=LYRICS_NONE id=" + identityOf(track)
                            + " query=\"" + track.title.trim() + "\" / \"" + who + "\" / "
                            + track.durationMs + "ms bytes="
                            + (response == null ? -1 : response.length())
                            + " head=" + (response == null || response.isEmpty()
                                    ? "<vacio>" : response.substring(0, Math.min(90, response.length()))));
                    deliver(callback, null, "No synchronised lyrics");
                    return;
                }
                android.util.Log.i("TunefoldPerf", "event=LYRICS_READY id=" + identityOf(track)
                        + " lines=" + parsed.lines().size()
                        + " ms="
                        + ((android.os.SystemClock.elapsedRealtimeNanos() - started) / 1_000_000L));
                deliver(callback, parsed, null);
            } catch (Exception failure) {
                android.util.Log.i("TunefoldPerf", "event=LYRICS_FAILED id=" + identityOf(track)
                        + " error=" + failure.getClass().getSimpleName());
                deliver(callback, null, failure.toString());
            }
        });
    }

    /** Identity as the artwork and the logs spell it; the lyric is cached by it. */
    private static String identityOf(MediaTrack track) {
        TrackKey key = track.key();
        return key == null ? "" : key.toString();
    }

    /**
     * Error when the YouTube natives are absent from a binary built with
     * {@code youtubeEnabled}, or {@code null} when they are present.
     *
     * <p>Every YouTube-gated JNI entry must pass through here or through the
     * equivalent {@code available} check before touching native code: calling
     * a function the binary was compiled without throws
     * {@link UnsatisfiedLinkError}, an {@link Error} that no
     * {@code catch (Exception)} observes, and the uncaught throw takes the
     * whole process down with it.
     */
    static String youtubeMissingError(boolean youtubeEnabled) {
        return youtubeEnabled ? null : "YouTube provider is not initialized";
    }

    /**
     * Runs disk work away from the main thread.
     *
     * <p>Rewriting a sidecar is I/O and the UI thread must not pay for it (§27). The
     * work goes on the provider worker rather than a second executor, because it is
     * the same kind of work: the file behind what the user is looking at.
     */
    void runOffUi(Runnable action) {
        if (action == null) return;
        worker.execute(action);
    }

    /**
     * Tracks related to a video, for Home and autoplay (§15).
     *
     * <p>Uses the provider's own related list. Deduplication is NOT done here:
     * {@link Recommendations} owns that policy so it can be unit-tested without a
     * provider, and so there is exactly one set of rules.
     *
     * <p>Always completes; a failure yields an empty list, because a failed
     * recommendation must never become a global error (§25).
     */
    void related(String videoId, Callback<List<MediaTrack>> callback) {
        worker.execute(() -> {
            if (!available || videoId == null || videoId.isEmpty()) {
                deliver(callback, new ArrayList<>(), "Provider is not initialized");
                return;
            }
            long started = android.os.SystemClock.elapsedRealtimeNanos();
            String response = TunefoldBridge.relatedYoutube(videoId, 20);
            parseTracks(response, (tracks, error) -> {
                if (error != null) {
                    android.util.Log.i("TunefoldPerf", "event=RECOMMENDATIONS_FAILED " + error);
                    deliver(callback, new ArrayList<>(), null);
                    return;
                }
                android.util.Log.i("TunefoldPerf", "event=RECOMMENDATIONS_COMPLETE count="
                        + (tracks == null ? 0 : tracks.size()) + " elapsed_ms="
                        + ((android.os.SystemClock.elapsedRealtimeNanos() - started) / 1_000_000L));
                deliver(callback, tracks, null);
            });
        });
    }

    /**
     * The committed local audio file for a track, or {@code null}.
     *
     * <p>Reads off the UI thread: {@link LocalMediaStore} touches the filesystem
     * and must never be called from the UI thread (§27).
     */
    void localFile(MediaTrack track, Callback<java.io.File> callback) {
        worker.execute(() -> {
            LocalMediaStore store = localMediaStore;
            java.io.File file = (store == null || track == null)
                    ? null : store.get(track.provider, track.providerId);
            deliver(callback, file, null);
        });
    }

    /**
     * Fetches metadata and entries for an external YouTube playlist.
     *
     * <p>Completes with the raw JSON document so the caller can render a preview
     * without coupling this registry to a particular model.
     */
    void playlist(String playlistId, Callback<JSONObject> callback) {
        worker.execute(() -> {
            if (!available || playlistId == null || playlistId.trim().isEmpty()) {
                deliver(callback, null, "Provider is not initialized");
                return;
            }
            String response = TunefoldBridge.playlistYoutube(playlistId.trim());
            try {
                JSONObject root = new JSONObject(response);
                if (!root.optBoolean("ok")) {
                    deliver(callback, null,
                            root.optString("category", "provider_error") + ": "
                                    + root.optString("error", "Provider request failed"));
                    return;
                }
                JSONObject playlist = root.optJSONObject("playlist");
                if (playlist != null) root = playlist;
                // Keep an "ok" marker so callers can treat the unwrapped object uniformly.
                root.put("ok", true);
                deliver(callback, root, null);
            } catch (Exception error) {
                deliver(callback, null, error.toString());
            }
        });
    }

    /** Enumerates committed local media, backing the derived `Descargadas` view. */
    void localEntries(Callback<List<LocalMediaStore.Entry>> callback) {
        worker.execute(() -> {
            LocalMediaStore store = localMediaStore;
            List<LocalMediaStore.Entry> entries =
                    store == null ? java.util.Collections.emptyList() : store.entries();
            deliver(callback, entries, null);
        });
    }

    private static final class DecodedArtwork {
        final android.graphics.Bitmap bitmap;
        final int sourceSide;

        DecodedArtwork(android.graphics.Bitmap bitmap, int sourceSide) {
            this.bitmap = bitmap;
            this.sourceSide = sourceSide;
        }
    }

    /**
     * Decodes a cover no larger than {@code targetPx} on its long side.
     *
     * <p>Two passes: the first reads only the bounds, so the second can pick an
     * {@code inSampleSize} from the real dimensions instead of allocating a full
     * size bitmap and throwing it away. The sample stays at or above the target,
     * then a single exact scale removes the power-of-two remainder so a decoded
     * cover is never smaller than the caller asked for.
     */
    private static DecodedArtwork decodeArtwork(java.io.File file, int targetPx) {
        android.graphics.BitmapFactory.Options bounds = new android.graphics.BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        android.graphics.BitmapFactory.decodeFile(file.getAbsolutePath(), bounds);
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null;
        int sourceSide = Math.max(bounds.outWidth, bounds.outHeight);
        int sample = 1;
        while (sourceSide / (sample * 2) >= targetPx) sample *= 2;
        android.graphics.BitmapFactory.Options options = new android.graphics.BitmapFactory.Options();
        options.inSampleSize = sample;
        android.graphics.Bitmap decoded =
                android.graphics.BitmapFactory.decodeFile(file.getAbsolutePath(), options);
        if (decoded == null) return null;
        int longest = Math.max(decoded.getWidth(), decoded.getHeight());
        if (longest > targetPx) {
            float scale = targetPx / (float) longest;
            int width = Math.max(1, Math.round(decoded.getWidth() * scale));
            int height = Math.max(1, Math.round(decoded.getHeight() * scale));
            android.graphics.Bitmap scaled =
                    android.graphics.Bitmap.createScaledBitmap(decoded, width, height, true);
            if (scaled != decoded) decoded.recycle();
            decoded = scaled;
        }
        return new DecodedArtwork(decoded, sourceSide);
    }

    /**
     * How long a search may take before it fails on the app side.
     *
     * <p>Backstop for a native call stuck on a dead network: without it a
     * search on almost-no coverage hangs with no outcome and no way forward,
     * because the late answer — if it ever arrives — is still delivered
     * afterwards. With it, the timeout wins once and the late answer is
     * dropped by the same guard.
     */
    private static final long SEARCH_TIMEOUT_MS = 20_000L;

    void search(String query, Callback<List<MediaTrack>> callback) {
        Once<List<MediaTrack>> once = new Once<>(main, callback);
        once.timeoutAfter(SEARCH_TIMEOUT_MS,
                "Search timed out. Check your connection and try again.");
        searchWorker.execute(() -> {
            if (!available) { once.complete(null, "YouTube provider is not initialized"); return; }
            long start = android.os.SystemClock.elapsedRealtimeNanos();
            String response = TunefoldBridge.searchYoutube(query, 20);
            android.util.Log.i("TunefoldPerf", "event=search_complete elapsed_ms="
                    + ((android.os.SystemClock.elapsedRealtimeNanos() - start) / 1_000_000L));
            parseTracks(response, once);
        });
    }

    /**
     * Searches albums, reported as playable track lists' parents.
     *
     * <p>Albums are returned as {@link MediaTrack}-shaped rows (title, cover) so the
     * search surface can render them uniformly; tapping fetches their tracks through
     * {@link #albumTracks}.
     */
    void searchAlbums(String query, Callback<java.util.List<MediaTrack>> callback) {
        Once<java.util.List<MediaTrack>> once = new Once<>(main, callback);
        once.timeoutAfter(20_000L, "Search timed out. Check your connection and try again.");
        searchWorker.execute(() -> {
            if (!available) { once.complete(null, "YouTube provider is not initialized"); return; }
            String response = TunefoldBridge.searchAlbumsYoutube(query, 20);
            try {
                org.json.JSONObject root = new org.json.JSONObject(response);
                if (!root.optBoolean("ok")) {
                    once.complete(null, root.optString("error", "Search failed"));
                    return;
                }
                org.json.JSONArray albums = root.optJSONArray("albums");
                java.util.List<MediaTrack> result = new java.util.ArrayList<>();
                if (albums != null) for (int i = 0; i < albums.length(); i++) {
                    org.json.JSONObject a = albums.optJSONObject(i);
                    if (a == null) continue;
                    String thumb = a.optString("cover", "");
                    String albumId = a.optString("external_id", "");
                    if (albumId.isEmpty() || albumId.equals("0") || albumId.equalsIgnoreCase("null")) {
                        albumId = a.optString("id", "");
                    }
                    if (albumId.isEmpty() || albumId.equals("0") || albumId.equalsIgnoreCase("null")) {
                        albumId = a.optString("title", "Untitled");
                    }
                    result.add(new MediaTrack("Album", albumId, a.optString("title", "Untitled"),
                            "", "", a.optString("title", ""), "artist", -1, thumb, "", a.toString()));
                }
                once.complete(result, null);
            } catch (Exception e) { once.complete(null, e.toString()); }
        });
    }

    /**
     * Searches provider-hosted playlists, reported as list-shaped rows.
     *
     * <p>Same contract as {@link #searchAlbums}: a {@link MediaTrack} carries the
     * cover and title for the result row, {@code providerId} is the playlist id,
     * and tapping fetches the entries through {@link #playlist}.
     */
    void searchPlaylists(String query, Callback<java.util.List<MediaTrack>> callback) {
        Once<java.util.List<MediaTrack>> once = new Once<>(main, callback);
        once.timeoutAfter(20_000L, "Search timed out. Check your connection and try again.");
        searchWorker.execute(() -> {
            if (!available) { once.complete(null, "YouTube provider is not initialized"); return; }
            String response = TunefoldBridge.searchPlaylistsYoutube(query, 20);
            try {
                org.json.JSONObject root = new org.json.JSONObject(response);
                if (!root.optBoolean("ok")) {
                    once.complete(null, root.optString("error", "Search failed"));
                    return;
                }
                org.json.JSONArray playlists = root.optJSONArray("playlists");
                java.util.List<MediaTrack> result = new java.util.ArrayList<>();
                if (playlists != null) for (int i = 0; i < playlists.length(); i++) {
                    org.json.JSONObject p = playlists.optJSONObject(i);
                    if (p == null) continue;
                    String id = p.optString("external_id", "");
                    if (id.isEmpty() || "0".equals(id) || "null".equalsIgnoreCase(id)) continue;
                    String thumb = "";
                    org.json.JSONObject image = p.optJSONObject("thumbnail");
                    if (image != null) thumb = image.optString("url", "");
                    String owner = p.optString("owner", "");
                    String title = p.optString("title", "Untitled");
                    result.add(new MediaTrack("Playlist", id, title, owner, "", "", "artist",
                            -1, thumb, "", p.toString()));
                }
                once.complete(result, null);
            } catch (Exception e) { once.complete(null, e.toString()); }
        });
    }

    /** Fetches an artist's profile, tracks and albums. */
    void artistContent(String artistId, Callback<org.json.JSONObject> callback) {
        Once<org.json.JSONObject> once = new Once<>(main, callback);
        once.timeoutAfter(20_000L, "Search timed out. Check your connection and try again.");
        searchWorker.execute(() -> {
            if (!available) { once.complete(null, "YouTube provider is not initialized"); return; }
            try {
                org.json.JSONObject root = new org.json.JSONObject(TunefoldBridge.artistContentYoutube(artistId));
                if (!root.optBoolean("ok")) {
                    once.complete(null, root.optString("error", "Search failed"));
                    return;
                }
                once.complete(root, null);
            } catch (Exception e) { once.complete(null, e.toString()); }
        });
    }

    /** Fetches the tracks of an album. */
    void albumTracks(String albumId, Callback<java.util.List<MediaTrack>> callback) {
        worker.execute(() -> {
            if (!available) { deliver(callback, null, "YouTube provider is not initialized"); return; }
            String response = TunefoldBridge.albumTracksYoutube(albumId);
            parseTracks(response, (tracks, error) -> deliver(callback, tracks, error));
        });
    }

    void searchArtists(String query, Callback<java.util.List<MediaTrack>> callback) {
        Once<java.util.List<MediaTrack>> once = new Once<>(main, callback);
        once.timeoutAfter(20_000L, "Search timed out. Check your connection and try again.");
        searchWorker.execute(() -> {
            if (!available) { once.complete(null, "YouTube provider is not initialized"); return; }
            String response = TunefoldBridge.searchArtistsYoutube(query, 20);
            try {
                org.json.JSONObject root = new org.json.JSONObject(response);
                if (!root.optBoolean("ok")) {
                    once.complete(null, root.optString("error", "Search failed"));
                    return;
                }
                org.json.JSONArray artists = root.optJSONArray("artists");
                java.util.List<MediaTrack> result = new java.util.ArrayList<>();
                if (artists != null) for (int i = 0; i < artists.length(); i++) {
                    org.json.JSONObject a = artists.optJSONObject(i);
                    if (a == null) continue;
                    String thumb = a.optString("image", "");
                    String artistId = a.optString("external_id", "");
                    if (artistId.isEmpty() || artistId.equals("0") || artistId.equalsIgnoreCase("null")) {
                        artistId = a.optString("id", "");
                    }
                    if (artistId.isEmpty() || artistId.equals("0") || artistId.equalsIgnoreCase("null")) {
                        artistId = a.optString("name", "Unknown");
                    }
                    result.add(new MediaTrack("Artist", artistId, a.optString("name", "Unknown"),
                            a.optString("name", ""), "", "", "artist", -1, thumb, "", a.toString()));
                }
                once.complete(result, null);
            } catch (Exception e) { once.complete(null, e.toString()); }
        });
    }

    void resolve(String url, PlaybackTrace trace, Callback<MediaTrack> callback) {
        worker.execute(() -> {
            String trimmed = url == null ? "" : url.trim();
            if (isDirectStreamUrl(trimmed)) {
                if (trace != null) trace.mark("METADATA_RESOLUTION_START", "kind=direct_url");
                MediaTrack track = directStreamTrack(trimmed);
                if (trace != null) trace.mark(PlaybackTrace.METADATA_AVAILABLE, "kind=direct_url");
                deliver(callback, track, null);
                return;
            }
            if (!available) { deliver(callback, null, "YouTube provider is not initialized"); return; }
            if (trace != null) trace.mark("METADATA_RESOLUTION_START");
            String response = TunefoldBridge.resolveYoutubeUrl(url);
            parseTracks(response, (tracks, error) -> {
                if (trace != null) trace.mark(PlaybackTrace.METADATA_AVAILABLE);
                deliver(callback,
                        error == null && tracks != null && !tracks.isEmpty() ? tracks.get(0) : null,
                        error != null ? error : tracks == null || tracks.isEmpty() ? "No track found" : null);
            });
        });
    }

    /**
     * HTTP(S) URLs that are not YouTube links are played as direct streams.
     *
     * <p>The decoder has always accepted any http(s) source; only this facade
     * insisted every pasted URL was a YouTube link. A radio stream (ADTS, MP3,
     * Ogg, Icecast) therefore failed at metadata resolution even though the
     * playback pipeline could handle it. YouTube links still go through the
     * provider so they get signed stream URLs and full metadata.
     */
    private static boolean isDirectStreamUrl(String url) {
        if (!(url.startsWith("http://") || url.startsWith("https://"))) return false;
        return !isYoutubeUrl(url);
    }

    private static boolean isYoutubeUrl(String url) {
        android.net.Uri parsed = android.net.Uri.parse(url);
        String host = parsed.getHost();
        if (host == null) return false;
        host = host.toLowerCase(java.util.Locale.ROOT);
        return host.equals("youtu.be")
                || host.equals("youtube.com")
                || host.endsWith(".youtube.com")
                || host.equals("youtube-nocookie.com")
                || host.endsWith(".youtube-nocookie.com");
    }

    private static MediaTrack directStreamTrack(String url) {
        android.net.Uri parsed = android.net.Uri.parse(url);
        String host = parsed.getHost();
        String label = host == null || host.isEmpty() ? "Direct stream" : host;
        return new MediaTrack("URL", url, label, "", "", "", "artist", -1,
                "", url, "{}");
    }

    /**
     * Track → PlayableSource.
     *
     * <p>Strictly a resolution step: a hit in the LocalMediaStore short-circuits
     * it with a {@code file:} source, otherwise the provider resolves a
     * temporary URL. Resolution never downloads the whole track, and a resolved
     * URL is never stored as a permanent media reference.
     *
     * <p>A track reconstructed from a remembered identity carries no provider
     * metadata, only the provider's own URL for it. Rather than refusing those —
     * which is what every member of L1K3D met on a cold start, and every download
     * whose file was removed — the URL is resolved back into full metadata first
     * and the source is resolved from that.
     */
    /**
     * Answers whether a queued resolution is still wanted when a thread picks
     * it up.
     *
     * <p>Checked after the cheap local-store hit and before any blocking
     * provider call: a request superseded while waiting must not spend a
     * network round trip that only delays the track the user actually chose.
     * Skipped requests complete nothing — their owner already moved on and
     * ignores late answers by construction.
     */
    interface Freshness { boolean isFresh(); }

    void playableSource(MediaTrack track, PlaybackTrace trace, Callback<PlayableSource> callback) {
        playableSource(track, trace, null, callback);
    }

    void playableSource(MediaTrack track, PlaybackTrace trace, Freshness fresh,
                        Callback<PlayableSource> callback) {
        resolutionWorker.execute(() -> {
            LocalMediaStore local = localMediaStore;
            java.io.File localFile = local == null ? null : local.get(track.provider, track.providerId);
            if (localFile != null) {
                if (trace != null) trace.mark(PlaybackTrace.SOURCE_RESOLUTION_START,
                        "hit=local_media bytes=" + localFile.length());
                if (trace != null) trace.mark(PlaybackTrace.PLAYABLE_SOURCE_AVAILABLE,
                        "kind=local_media");
                deliver(callback, new PlayableSource(localFile.toURI().toString(), "[]"), null);
                return;
            }
            if ("URL".equals(track.provider)) {
                if (trace != null) trace.mark(PlaybackTrace.SOURCE_RESOLUTION_START, "kind=direct_url");
                if (trace != null) trace.mark(PlaybackTrace.PLAYABLE_SOURCE_AVAILABLE,
                        "kind=direct_url");
                deliver(callback, new PlayableSource(track.providerUrl, "[]"), null);
                return;
            }
            if (fresh != null && !fresh.isFresh()) {
                android.util.Log.i("TunefoldPerf", "event=RESOLVE_SUPERSEDED id="
                        + track.provider + "/" + track.providerId);
                return;
            }
            if (trace != null) trace.mark(PlaybackTrace.SOURCE_RESOLUTION_START, "hit=none");
            if (!available) { deliver(callback, null, "YouTube provider is not initialized"); return; }
            try {
                String trackJson = withProviderMetadata(track);
                if (trackJson == null) {
                    deliver(callback, null, "No provider metadata to resolve this track");
                    return;
                }
                long start = android.os.SystemClock.elapsedRealtimeNanos();
                // Entry/exit markers: a resolution that never returns is otherwise
                // indistinguishable from one that was never requested.
                android.util.Log.i("TunefoldPerf", "event=RESOLVE_ENTER id="
                        + track.provider + "/" + track.providerId);
                JSONObject root = new JSONObject(TunefoldBridge.resolveYoutubeSource(trackJson));
                android.util.Log.i("TunefoldPerf", "event=RESOLVE_EXIT id="
                        + track.provider + "/" + track.providerId + " ms="
                        + ((android.os.SystemClock.elapsedRealtimeNanos() - start) / 1_000_000L));
                if (!root.optBoolean("ok")) {
                    String failure = root.optString("category", "source_resolution_failed")
                            + ": " + root.optString("error", "Source resolution failed");
                    android.util.Log.w("Tunefold", "event=SOURCE_RESOLUTION_FAILED id="
                            + track.provider + "/" + track.providerId + " " + failure);
                    deliver(callback, null, failure);
                    return;
                }
                JSONObject source = root.getJSONObject("source");
                long elapsedMs = (android.os.SystemClock.elapsedRealtimeNanos() - start) / 1_000_000L;
                if (trace != null) trace.mark(PlaybackTrace.PLAYABLE_SOURCE_AVAILABLE,
                        "source_cache=" + root.optString("source_cache", "unknown")
                                + " resolution_ms=" + elapsedMs);
                deliver(callback, new PlayableSource(source.getString("uri"),
                        source.optJSONArray("headers") == null ? "[]"
                                : source.getJSONArray("headers").toString()), null);
            } catch (Exception error) {
                deliver(callback, null, error.toString());
            }
        });
    }

    /**
     * Metadata for an identity, answered by the provider and nowhere else.
     *
     * <p>For a track remembered from a session that is gone: L1K3D holds identities and
     * {@code Descargadas} holds files, and neither holds a cover, a duration or
     * anything to resolve a source from. The provider is the only thing that knows
     * what its own ids mean.
     */
    void trackMetadata(TrackKey key, Callback<MediaTrack> callback) {
        if (key == null || key.providerTrackId().isEmpty()) {
            deliver(callback, null, "Track has no identity");
            return;
        }
        worker.execute(() -> {
            if (!available) { deliver(callback, null, "YouTube provider is not initialized"); return; }
            long started = android.os.SystemClock.elapsedRealtimeNanos();
            try {
                JSONObject root = new JSONObject(TunefoldBridge.metadataYoutube(key.providerTrackId()));
                JSONArray values = root.optJSONArray("tracks");
                JSONObject first = values == null ? null : values.optJSONObject(0);
                if (first == null || !root.optBoolean("ok")) {
                    android.util.Log.i("TunefoldPerf", "event=METADATA_MISS id=" + key);
                    deliver(callback, null, root.optString("error", "No metadata for this track"));
                    return;
                }
                MediaTrack resolved = MediaTrack.fromJson(first);
                android.util.Log.i("TunefoldPerf", "event=METADATA_READY id=" + key
                        + " ms="
                        + ((android.os.SystemClock.elapsedRealtimeNanos() - started) / 1_000_000L));
                deliver(callback, resolved, null);
            } catch (Exception failure) {
                android.util.Log.i("TunefoldPerf", "event=METADATA_FAILED id=" + key
                        + " error=" + failure.getClass().getSimpleName());
                deliver(callback, null, failure.toString());
            }
        });
    }

    /**
     * The provider metadata {@link #playableSource} needs, or {@code null}.
     *
     * <p>Provider metadata is the track's own JSON, and a track that came from a
     * search or a recommendation carries it. A track that came from a remembered
     * identity does not, so it is asked for again: by the URL that was remembered when
     * there is one, and by the identity itself when there is not — which is the case
     * for everything saved before either was kept.
     */
    private String withProviderMetadata(MediaTrack track) {
        if (track == null) return null;
        String json = track.rawJson;
        if (json != null && !json.isEmpty() && !json.equals("{}")) return json;
        String url = track.providerUrl;
        if (url != null && !url.trim().isEmpty()) {
            String response = TunefoldBridge.resolveYoutubeUrl(url.trim());
            String parsed = firstTrackJson(response);
            if (parsed != null) {
                android.util.Log.i("TunefoldPerf", "event=RESOLVE_FROM_URL id="
                        + track.provider + "/" + track.providerId);
                return parsed;
            }
        }
        String byId = firstTrackJson(TunefoldBridge.metadataYoutube(track.providerId));
        if (byId != null) {
            android.util.Log.i("TunefoldPerf", "event=RESOLVE_FROM_ID id="
                    + track.provider + "/" + track.providerId);
        }
        return byId;
    }

    /** The first track of a provider answer, or {@code null} if there is none. */
    private static String firstTrackJson(String response) {
        try {
            JSONArray values = new JSONObject(response).optJSONArray("tracks");
            JSONObject first = values == null ? null : values.optJSONObject(0);
            return first == null ? null : first.toString();
        } catch (Exception malformed) {
            android.util.Log.i("TunefoldPerf", "event=RESOLVE_PARSE_FAILED error="
                    + malformed.getClass().getSimpleName());
            return null;
        }
    }

    /** Explicit local save hook; playback itself never downloads a complete file. */
    void storeLocalMedia(MediaTrack track, java.io.InputStream audio, Callback<Boolean> callback) {
        worker.execute(() -> {
            LocalMediaStore local = localMediaStore;
            boolean stored = local != null && local.store(track.provider, track.providerId, audio);
            deliver(callback, stored, stored ? null : "Local media could not be stored");
        });
    }

    private void parseTracks(String response, Callback<List<MediaTrack>> callback) {
        try {
            JSONObject root = new JSONObject(response);
            if (!root.optBoolean("ok")) {
                deliver(callback, null, root.optString("category", "provider_error")
                        + ": " + root.optString("error", "Provider request failed"));
                return;
            }
            JSONArray values = root.optJSONArray("tracks");
            List<MediaTrack> result = new ArrayList<>();
            if (values != null) for (int index = 0; index < values.length(); index++) {
                JSONObject item = values.optJSONObject(index);
                if (item != null) result.add(MediaTrack.fromJson(item));
            }
            deliver(callback, result, null);
        } catch (Exception error) { deliver(callback, null, error.toString()); }
    }

    /**
     * A callback that completes once and cancels its timeout when it does.
     *
     * <p>Search and artist requests arm a 20s backstop on the main looper. That
     * backstop used to stay queued after a fast answer, holding the callback and
     * its Activity until it fired; cancelling it keeps an idle app with no
     * pending work and no stale reference.
     */
    private static final class Once<T> implements Callback<T> {
        private final android.os.Handler main;
        private final Callback<T> target;
        private final java.util.concurrent.atomic.AtomicBoolean delivered =
                new java.util.concurrent.atomic.AtomicBoolean(false);
        private Runnable timeout;

        Once(android.os.Handler main, Callback<T> target) {
            this.main = main;
            this.target = target;
        }

        void timeoutAfter(long delayMs, String message) {
            timeout = () -> complete(null, message);
            main.postDelayed(timeout, delayMs);
        }

        @Override public void complete(T value, String error) {
            if (!delivered.compareAndSet(false, true)) return;
            Runnable pending = timeout;
            if (pending != null) main.removeCallbacks(pending);
            // Same hand-off as deliver(): provider workers never touch a view.
            main.post(() -> target.complete(value, error));
        }
    }

    private <T> void deliver(Callback<T> callback, T value, String error) {
        main.post(() -> callback.complete(value, error));
    }

    @Override public void close() {
        worker.shutdownNow();
        resolutionWorker.shutdownNow();
        searchWorker.shutdownNow();
        artworkWorker.shutdownNow();
        available = false;
    }
}
