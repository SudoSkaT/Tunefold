package com.tunefold.app;

import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.io.File;
import java.util.HashMap;
import java.util.Map;

/**
 * Explicit, user-initiated track download.
 *
 * <p>This is a capability of its own, deliberately separated from playback:
 * nothing here runs during Play, metadata resolution, artwork fetch, preload or
 * buffering. A download starts only when the user asks for it.
 *
 * <p>It reuses the existing Range transport and Symphonia/AudioTrack pipeline —
 * there is no second player. Once the file is committed, the same
 * {@code PlayableSource} contract serves it as a {@code file:} source.
 *
 * <h3>Why downloads cannot be duplicated (§6)</h3>
 * All observable state lives in {@link DownloadRegistry}, keyed by
 * {@link TrackKey}. A track that appears in search results, L1K3D,
 * `Descargadas` and the queue resolves to one key, so:
 * <ul>
 *   <li>a request for an already-downloaded track is answered from state and
 *       starts nothing;</li>
 *   <li>a request while a download is running is refused, so there is never a
 *       second concurrent transfer for the same file;</li>
 *   <li>the file itself is named by the store's digest of the same identity,
 *       so even a hypothetical race would collide on one path rather than
 *       creating a second file.</li>
 * </ul>
 */
final class TrackDownloader implements AutoCloseable {
    private static final String TAG = "TunefoldPerf";
    /** How often the UI is told about progress. */
    private static final long POLL_MS = 200;
    /** Progress is only reported once this many bytes moved, to keep it cheap. */
    private static final long PROGRESS_STEP_BYTES = 64 * 1024;
    /**
     * How long source resolution may take before the download fails.
     *
     * <p>Resolution is a network call to a provider that can hang. Without a
     * deadline the button would read "Resolving source" forever and cancelling
     * would only change the label, leaving the user with no outcome and no way
     * forward (§26).
     */
    private static final long RESOLVE_TIMEOUT_MS = 30_000;

    interface Observer { void onDownloadChanged(TrackKey key, DownloadState state); }

    /** A snapshot of the current batch, for headers and diagnostics. */
    static final class BatchProgress {
        final int total;
        final int settled;
        final int failed;
        final int queued;
        final int running;

        BatchProgress(int total, int settled, int failed, int queued, int running) {
            this.total = Math.max(0, total);
            this.settled = Math.max(0, settled);
            this.failed = Math.max(0, failed);
            this.queued = Math.max(0, queued);
            this.running = Math.max(0, running);
        }

        /** True while at least one accepted track is still waiting or transferring. */
        boolean isActive() { return queued + running > 0; }

        /** True once every accepted track reached a terminal state. */
        boolean isComplete() { return total > 0 && settled >= total; }

        /** Short, honest summary for a header action. */
        String summary() {
            if (total == 0) return "";
            if (isActive()) {
                return "Descargando " + settled + " de " + total;
            }
            if (failed > 0) {
                return "Descargas: " + (total - failed) + " de " + total
                        + ", " + failed + " con error";
            }
            return "Descargas completadas: " + total;
        }
    }

    /**
     * Supplies the native engine handle at the moment it is needed.
     *
     * <p>A {@code long} captured once was the root of two separate download failures.
     * The engine is created on the controller's worker thread, so a handle read during
     * startup could be a cached {@code 0} — every download then refused with "could not
     * start" — and it used to be freed on every stop and error, so a handle cached
     * before the first track ended pointed at released memory and the next call
     * dereferenced it. Resolving per call removes both, and costs one volatile read.
     */
    interface EngineSource {
        /** The live engine handle, or 0 when there is none. */
        long handle();
    }

    /** One in-flight native download. */
    private static final class Job {
        final TrackKey key;
        final MediaTrack track;
        final long id;
        final long resolveAttempt;
        volatile long lastReported;
        final long startedAtMs = android.os.SystemClock.elapsedRealtime();

        Job(TrackKey key, MediaTrack track, long id) {
            this(key, track, id, 0L);
        }

        Job(TrackKey key, MediaTrack track, long id, long resolveAttempt) {
            this.key = key;
            this.track = track;
            this.id = id;
            this.resolveAttempt = resolveAttempt;
        }

        long speed(long received) {
            long elapsed = android.os.SystemClock.elapsedRealtime() - startedAtMs;
            if (elapsed <= 0) return -1;
            return received * 1000L / elapsed;
        }
    }

    private final ProviderRegistry providers;
    private final LocalMediaStore store;
    private final File directory;
    private final EngineSource engines;
    private final RecoveryPolicy recovery = new RecoveryPolicy();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Map<TrackKey, Job> jobs = new HashMap<>();
    /** Batches run two at a time: one list should not saturate the connection. */
    private static final int MAX_CONCURRENT_BATCH = 2;
    private final java.util.ArrayDeque<MediaTrack> batchQueue = new java.util.ArrayDeque<>();
    private final java.util.HashSet<TrackKey> batchQueued = new java.util.HashSet<>();
    private final java.util.HashSet<TrackKey> batchRunning = new java.util.HashSet<>();
    /** Every identity accepted into the current batch, even after it settles. */
    private final java.util.HashSet<TrackKey> batchTracked = new java.util.HashSet<>();
    /** Batch identities that reached any terminal state. */
    private final java.util.HashSet<TrackKey> batchSettled = new java.util.HashSet<>();
    /** Batch identities that ended in FAILED or CANCELLED. */
    private final java.util.HashSet<TrackKey> batchFailed = new java.util.HashSet<>();
    /** Token of the live source-resolution request per identity. */
    private final Map<TrackKey, Long> resolveAttempts = new HashMap<>();
    private long nextResolveAttempt = 1L;
    private final DownloadRegistry registry;
    private volatile Observer observer;
    private volatile boolean closed;

    TrackDownloader(ProviderRegistry providers, LocalMediaStore store, EngineSource engines) {
        this.providers = providers;
        this.store = store;
        // The store owns the location; the downloader must not invent one.
        this.directory = store.directory();
        this.engines = engines;
        this.registry = new DownloadRegistry(key -> store.get(key.provider(), key.providerTrackId()) != null);
        this.registry.setListener((key, state) -> notifyChanged(key, state));
    }

    /**
     * Walks the download directory once, on its own thread, removing interrupted
     * {@code .part} files.
     *
     * <p>Off the calling thread on purpose: it is a recursive directory walk with a
     * {@code stat} and an {@code unlink} per entry, and it used to run inline from the
     * constructor, which the service builds on the main looper.
     */
    void cleanAbandonedPartsAsync() {
        File target = directory;
        CLEANER.execute(() -> {
            try {
                int removed = TunefoldBridge.cleanAbandonedDownloads(target.getAbsolutePath());
                if (removed > 0) Log.i(TAG, "event=DOWNLOAD_CLEAN_PARTS removed=" + removed);
            } catch (Throwable failure) {
                Log.w(TAG, "could not clean abandoned downloads: " + failure);
            }
        });
    }

    /** Daemon worker for the one-off startup directory walk. */
    private static final java.util.concurrent.ExecutorService CLEANER =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                Thread thread = new Thread(r, "tunefold-download-cleanup");
                thread.setDaemon(true);
                return thread;
            });

    /** The dedup authority: other components read state from here, never guess. */
    DownloadRegistry registry() { return registry; }

    /** Re-points the observer when the Activity is recreated. */
    void setObserver(Observer value) { observer = value; }

    /** Current download state for a track; never {@code null}. */
    DownloadState stateOf(MediaTrack track) { return registry.stateOf(track); }

    DownloadState stateOf(TrackKey key) { return registry.stateOf(key); }

    /**
     * Hot-path read for snapshots and row binds (main thread, high frequency).
     *
     * <p>Memory only: unlike {@link #stateOf}, this never consults the store on
     * disk, so a notification tick or a scroll frame cannot block on I/O.
     */
    DownloadState stateOfCached(MediaTrack track) { return registry.stateOfCached(track); }

    DownloadState stateOfCached(TrackKey key) { return registry.stateOfCached(key); }

    /** True when a valid local file exists for this identity. */
    boolean isDownloaded(MediaTrack track) { return registry.isDownloaded(track); }

    /**
     * Seeds committed files discovered on disk.
     *
     * <p>This is what backs `Descargadas`: the view is the store's contents, not
     * a second copy of the library, so a deleted file disappears from it
     * automatically and a downloaded track shows up without ever being added.
     */
    void seedFromStore() {
        providers.localEntries((entries, error) -> {
            if (closed || entries == null) return;
            registry.seedStored(entries);
        });
    }

    /**
     * Downloads a whole album or playlist.
     *
     * <p>Not a second download path: every entry goes through {@link #start}, so the
     * dedup rules and the native transfer are exactly the same as a single track.
     * Entries that are already downloaded or already running are skipped, and a
     * small window keeps a long list from opening one connection per song.
     */
    void startAll(java.util.List<MediaTrack> tracks) {
        if (closed || tracks == null || tracks.isEmpty()) return;
        java.util.List<TrackKey> accepted = new java.util.ArrayList<>();
        synchronized (this) {
            // A new batch starts only when the previous one has no work left. This
            // keeps the totals honest without a second, UI-owned counter.
            if (batchQueued.isEmpty() && batchRunning.isEmpty()) {
                batchTracked.clear();
                batchSettled.clear();
                batchFailed.clear();
            }
            for (MediaTrack track : tracks) {
                TrackKey key = TrackKey.of(track);
                if (key == null || batchQueued.contains(key) || batchRunning.contains(key)) continue;
                if (batchTracked.contains(key)) continue;
                if (registry.isDownloaded(key) || registry.isActive(key)) continue;
                batchQueued.add(key);
                batchQueue.add(track);
                batchTracked.add(key);
                accepted.add(key);
            }
        }
        // Mark every accepted identity before the window opens: the user asked for
        // the whole list, so even the ones waiting for a slot must say so.
        for (TrackKey key : accepted) registry.enqueue(key);
        drainBatch();
    }

    /** Starts queued batch entries until the window is full or the queue is empty. */
    private void drainBatch() {
        while (true) {
            MediaTrack next;
            TrackKey key;
            synchronized (this) {
                if (batchRunning.size() >= MAX_CONCURRENT_BATCH) return;
                next = batchQueue.poll();
                if (next == null) return;
                key = TrackKey.of(next);
                if (key == null) continue;
                batchQueued.remove(key);
            }
            if (!start(next)) settleBatch(key);
        }
    }

    /** Frees a batch slot and starts the next entry, if any. */
    private void releaseBatch(TrackKey key) {
        if (key == null) return;
        boolean released;
        synchronized (this) { released = batchRunning.remove(key); }
        settleBatch(key);
        if (released) drainBatch();
    }

    /**
     * Records that one batch identity reached a terminal state.
     *
     * <p>Idempotent: failure and cancellation paths both call it, and a retry of
     * the same identity clears the settled flags again when it starts.
     */
    private void settleBatch(TrackKey key) {
        if (key == null) return;
        synchronized (this) {
            if (!batchTracked.contains(key) || !batchSettled.add(key)) return;
            batchQueued.remove(key);
            DownloadState state = registry.stateOfCached(key);
            if (state.phase == DownloadState.Phase.FAILED
                    || state.phase == DownloadState.Phase.CANCELLED) {
                batchFailed.add(key);
            }
        }
    }

    /**
     * Starts the download of {@code track}, unless that would duplicate work.
     *
     * <p>Refusals are reported through the observer rather than silently ignored
     * (§26: every action gets a visible response).
     *
     * @return {@code true} when a new download actually started.
     */
    boolean start(MediaTrack track) {
        if (closed) return false;
        TrackKey key = TrackKey.of(track);
        if (key == null) {
            notifyChanged(null, registry.stateOf(key));
            return false;
        }

        // §6: consult the LocalMediaStore through the logical identity FIRST.
        if (registry.isDownloaded(key)) {
            // Size comes from the seeded scan, not from a disk read: this runs
            // on the thread that received the tap (§27).
            registry.alreadyDownloaded(key, registry.storedSize(key));
            Log.i(TAG, "event=DOWNLOAD_ALREADY_EXISTS id=" + key);
            return false;
        }
        if (registry.isActive(key)) {
            Log.i(TAG, "event=DOWNLOAD_ALREADY_RUNNING id=" + key);
            return false;
        }

        synchronized (jobs) {
            if (jobs.containsKey(key)) return false;
        }
        // A tap on a row that is waiting for a batch slot starts it now instead
        // of leaving the same entry to be picked up twice.
        long attempt;
        boolean inBatch;
        synchronized (this) {
            boolean wasQueued = batchQueued.remove(key);
            if (wasQueued) batchQueue.removeIf(next -> key.equals(TrackKey.of(next)));
            inBatch = batchTracked.contains(key);
            if (inBatch) {
                batchSettled.remove(key);
                batchFailed.remove(key);
                batchRunning.add(key);
            }
            attempt = nextResolveAttempt++;
            resolveAttempts.put(key, attempt);
        }
        registry.beginResolving(key);
        PlaybackTrace.markCurrent(PlaybackTrace.DOWNLOAD_START, "id=" + key);
        // Deadline for this attempt. Guards the case where the resolver never
        // calls back at all, which would otherwise strand the state machine.
        Job pending = new Job(key, track, 0, attempt);
        scheduleResolveTimeout(pending);
        providers.playableSource(track, null, (source, failure) ->
                main.post(() -> onSourceResolved(pending, source, failure)));
        return true;
    }

    /** Fails a download whose source resolution never answered. */
    private void scheduleResolveTimeout(Job pending) {
        main.postDelayed(() -> {
            if (closed) return;
            TrackKey key = pending.key;
            synchronized (TrackDownloader.this) {
                Long current = resolveAttempts.get(key);
                if (current == null || current != pending.resolveAttempt) return;
                resolveAttempts.remove(key);
            }
            if (registry.stateOf(key).phase != DownloadState.Phase.RESOLVING_SOURCE) return;
            Log.i(TAG, "event=DOWNLOAD_RESOLVE_TIMEOUT id=" + key);
            registry.fail(key, "Source resolution timed out");
            releaseBatch(key);
        }, RESOLVE_TIMEOUT_MS);
    }

    /**
     * Starts the transfer once a source exists.
     *
     * <p>Isolated so a throw here becomes a reported failure instead of a
     * download frozen in RESOLVING_SOURCE forever.
     */
    private void onSourceResolved(Job pending, PlayableSource source, String failure) {
        if (closed) return;
        TrackKey key = pending.key;
        synchronized (this) {
            Long current = resolveAttempts.get(key);
            if (current == null || current != pending.resolveAttempt) {
                Log.i(TAG, "event=DOWNLOAD_SUPERSEDED id=" + key);
                return;
            }
            resolveAttempts.remove(key);
        }
        if (failure != null || source == null) {
            registry.fail(key, failure == null ? "Source resolution failed" : failure);
            releaseBatch(key);
            return;
        }
        // Deliberately NOT registry.canStart(): that answers "may the user start
        // a download", and it counts RESOLVING_SOURCE as already running, so it
        // refused the attempt that set it. Here the question is whether THIS
        // attempt is still the live one.
        if (registry.stateOf(key).phase != DownloadState.Phase.RESOLVING_SOURCE) {
            Log.i(TAG, "event=DOWNLOAD_SUPERSEDED id=" + key);
            releaseBatch(key);
            return;
        }
        if (registry.isDownloaded(key)) {
            registry.alreadyDownloaded(key, registry.storedSize(key));
            Log.i(TAG, "event=DOWNLOAD_ALREADY_EXISTS id=" + key);
            releaseBatch(key);
            return;
        }
        long id;
        try {
            id = TunefoldBridge.startDownload(engines.handle(), directory.getAbsolutePath(),
                    key.provider(), key.providerTrackId(), source.url, source.headersJson);
        } catch (Throwable failureStarting) {
            registry.fail(key, "Download could not start: " + failureStarting);
            releaseBatch(key);
            return;
        }
        if (id <= 0) {
            registry.fail(key, "Download could not start");
            releaseBatch(key);
            return;
        }
        Job job = new Job(key, pending.track, id);
        synchronized (jobs) { jobs.put(key, job); }
        poll(job);
    }

    /** Cancels an in-flight download. The {@code .part} file is removed. */
    boolean cancel(MediaTrack track) { return cancel(TrackKey.of(track)); }

    boolean cancel(TrackKey key) {
        if (key == null) return false;
        boolean wasQueued;
        synchronized (this) {
            wasQueued = batchQueued.remove(key);
            if (wasQueued) batchQueue.removeIf(next -> key.equals(TrackKey.of(next)));
            resolveAttempts.remove(key);
        }
        Job job;
        synchronized (jobs) { job = jobs.remove(key); }
        if (job != null) TunefoldBridge.cancelDownload(engines.handle(), job.id);
        DownloadState state = registry.cancel(key);
        PlaybackTrace.markCurrent(PlaybackTrace.DOWNLOAD_CANCELLED, "id=" + key);
        if (wasQueued) settleBatch(key);
        releaseBatch(key);
        return state.phase == DownloadState.Phase.CANCELLED;
    }

    /** Retries a failed or cancelled download, subject to the retry budget. */
    boolean retry(MediaTrack track) {
        TrackKey key = TrackKey.of(track);
        if (key == null) return false;
        if (!recovery.takeDownloadRetry()) {
            // Budget exhausted: the failure becomes terminal rather than looping.
            registry.fail(key, "Too many download attempts");
            return false;
        }
        return start(track);
    }

    /** Removes a committed download. Playback falls back to streaming. */
    boolean remove(MediaTrack track) {
        TrackKey key = TrackKey.of(track);
        if (key == null) return false;
        cancel(key);
        if (!store.remove(key.provider(), key.providerTrackId())) {
            registry.fail(key, "Download could not be removed");
            return false;
        }
        // Forget the in-memory state so `Descargadas` drops the track at once.
        registry.forget(key);
        return true;
    }

    /**
     * Polls the native download and registers the committed file when it ends.
     *
     * <p>Guarded by the live-job map: a cancel removes the job, and the already
     * scheduled tick for the removed job becomes a no-op instead of finishing
     * a download the user just cancelled.
     */
    private void poll(Job job) {
        if (closed || job.key == null) return;
        synchronized (jobs) {
            Job live = jobs.get(job.key);
            if (live == null || live.id != job.id) return;
        }
        String raw = TunefoldBridge.getDownloadProgress(engines.handle(), job.id);
        if (raw == null) {
            synchronized (jobs) { jobs.remove(job.key); }
            finish(job);
            return;
        }
        String[] parts = raw.split("\t");
        if (parts.length >= 2) {
            try {
                long received = Long.parseLong(parts[0]);
                long total = Long.parseLong(parts[1]);
                if (received - job.lastReported >= PROGRESS_STEP_BYTES) {
                    job.lastReported = received;
                    registry.progress(job.key, received, total, job.speed(received));
                    PlaybackTrace.markCurrent(PlaybackTrace.DOWNLOAD_PROGRESS,
                            "id=" + job.key + " received=" + received + " total=" + total);
                }
            } catch (NumberFormatException malformed) {
                Log.w(TAG, "malformed download progress: " + raw);
            }
        }
        main.postDelayed(() -> poll(job), POLL_MS);
    }

    /**
     * The native job is gone, so it either committed or gave up.
     *
     * <p>Rust already renamed {@code .part} to the final file; the store is
     * still the authority on validity, so we ask it to register the file it
     * owns rather than trusting the download's own success. A track is only
     * reported as downloaded once that registration succeeded — never before the
     * atomic commit (§9).
     */
    private void finish(Job job) {
        synchronized (jobs) { jobs.remove(job.key); }
        recovery.onDownloadFinished();
        TrackKey key = job.key;
        String committed = TunefoldBridge.localMediaPath(directory.getAbsolutePath(),
                key.provider(), key.providerTrackId());
        // The title is registered with the file rather than kept in the session: the
        // file is what survives, and a download row that lost its name on every restart
        // read as a bare provider id.
        String title = job.track == null ? null
                : firstNonBlank(job.track.title, registry.titleOf(key));
        String thumbnail = job.track == null ? null
                : firstNonBlank(job.track.thumbnail, registry.thumbnailOf(key));
        String artist = job.track == null ? null
                : firstNonBlank(firstNonBlank(job.track.artist, job.track.channel),
                        registry.artistOf(key));
        String album = job.track == null ? null
                : firstNonBlank(job.track.album, registry.albumOf(key));
        long durationMs = job.track == null ? -1L : job.track.durationMs;
        if (durationMs <= 0L) durationMs = registry.durationOf(key);
        boolean registered = committed != null
                && store.register(key.provider(), key.providerTrackId(), new File(committed), title, thumbnail,
                        artist, album, durationMs);
        // Remembered as well as written: the sidecar only reaches the list again when
        // the store is next scanned, and the row for this track is on screen now.
        if (thumbnail != null) registry.rememberThumbnail(key, thumbnail);
        if (artist != null && !artist.trim().isEmpty()) registry.rememberArtist(key, artist);
        if (album != null && !album.trim().isEmpty()) registry.rememberAlbum(key, album);
        if (durationMs > 0L) registry.rememberDuration(key, durationMs);
        if (!registered) {
            String message = readError();
            if (message.isEmpty()) {
                // No file and no error: the user cancelled.
                registry.cancel(key);
                PlaybackTrace.markCurrent(PlaybackTrace.DOWNLOAD_CANCELLED, "id=" + key);
            } else {
                registry.fail(key, message);
                PlaybackTrace.markCurrent(PlaybackTrace.DOWNLOAD_FAILED,
                        "id=" + key + " error=" + message);
            }
            releaseBatch(key);
            return;
        }
        File audio = store.get(key.provider(), key.providerTrackId());
        long size = audio == null ? 0 : audio.length();
        registry.complete(key, size, title);
        PlaybackTrace.markCurrent(PlaybackTrace.DOWNLOAD_COMPLETE, "id=" + key + " bytes=" + size);
        Log.i(TAG, "event=DOWNLOAD_COMPLETE id=" + key + " bytes=" + size);
        releaseBatch(key);
    }

    /**
     * Rewrites a download's sidecar with metadata the provider has just taught us.
     *
     * <p>The file is the authority and the store owns its sidecar, so this goes back
     * through {@link LocalMediaStore#register} rather than editing a JSON file beside
     * it. Off the UI thread (§27), and best-effort: losing a cover is a row that goes
     * back to its placeholder, not a download that stops working.
     */
    void learnMetadata(MediaTrack track) {
        TrackKey key = TrackKey.of(track);
        if (key == null || track == null || !registry.isDownloaded(key)) return;
        // Fill only the gaps: a provider answer that omits a field must not erase
        // the cover, attribution or duration the sidecar already had, otherwise a
        // partial repair would make the rounded metadata worse instead of better.
        String title = firstNonBlank(track.title, registry.titleOf(key));
        String thumbnail = firstNonBlank(track.thumbnail, registry.thumbnailOf(key));
        String learnArtist = firstNonBlank(
                firstNonBlank(track.artist, track.channel), registry.artistOf(key));
        String album = firstNonBlank(track.album, registry.albumOf(key));
        long durationMs = track.hasDuration() ? track.durationMs : registry.durationOf(key);
        boolean changed = title != null && registry.rememberTitle(key, title);
        changed |= thumbnail != null && registry.rememberThumbnail(key, thumbnail);
        changed |= learnArtist != null && registry.rememberArtist(key, learnArtist);
        changed |= album != null && registry.rememberAlbum(key, album);
        changed |= durationMs > 0L && registry.rememberDuration(key, durationMs);
        // A provider that repeats what the sidecar already says must not rewrite
        // the file: repair asks once per remembered identity at startup, and the
        // write is measured in disk syncs, not in nanoseconds.
        if (!changed) return;
        final String storedTitle = title;
        final String storedThumbnail = thumbnail;
        final String storedArtist = learnArtist;
        final String storedAlbum = album;
        final long storedDuration = durationMs;
        providers.runOffUi(() -> {
            File audio = store.get(key.provider(), key.providerTrackId());
            if (audio == null) return;
            store.register(key.provider(), key.providerTrackId(), audio,
                    storedTitle, storedThumbnail, storedArtist, storedAlbum, storedDuration);
        });
    }

    private static String firstNonBlank(String preferred, String fallback) {
        if (preferred != null && !preferred.trim().isEmpty()) return preferred.trim();
        if (fallback != null && !fallback.trim().isEmpty()) return fallback.trim();
        return null;
    }

    private String readError() {
        try {
            String error = TunefoldBridge.getLastError(engines.handle());
            return error == null ? "" : error;
        } catch (Throwable unavailable) {
            return "";
        }
    }

    private void notifyChanged(TrackKey key, DownloadState state) {
        Observer current = observer;
        if (current == null) return;
        main.post(() -> {
            if (!closed && current != null) current.onDownloadChanged(key, state);
        });
    }

    /**
     * True while any download is queued, resolving or transferring.
     *
     * <p>The jobs map is the authoritative set of in-flight work; the registry
     * covers a job that has already committed its first state but has not been
     * added to the map yet. Either one means the playback service must not be
     * released.
     */
    boolean hasActiveWork() {
        synchronized (this) {
            if (!batchQueue.isEmpty() || !batchRunning.isEmpty()) return true;
        }
        synchronized (jobs) {
            if (!jobs.isEmpty()) return true;
        }
        return registry.hasActiveWork();
    }

    /** Current batch counters, for headers and diagnostics. */
    BatchProgress batchProgress() {
        synchronized (this) {
            return new BatchProgress(batchTracked.size(), batchSettled.size(),
                    batchFailed.size(), batchQueued.size(), batchRunning.size());
        }
    }

    /** A short summary of the recovery budget, for the diagnostics panel. */
    String recoverySummary() { return recovery.describe(); }

    @Override public void close() {
        closed = true;
        synchronized (this) {
            batchQueue.clear();
            batchQueued.clear();
            batchRunning.clear();
            batchTracked.clear();
            batchSettled.clear();
            batchFailed.clear();
            resolveAttempts.clear();
        }
        synchronized (jobs) {
            for (Job job : jobs.values()) {
                TunefoldBridge.cancelDownload(engines.handle(), job.id);
            }
            jobs.clear();
        }
    }
}