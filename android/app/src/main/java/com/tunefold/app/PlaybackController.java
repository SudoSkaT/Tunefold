package com.tunefold.app;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;

/** Service-owned command and state boundary for the existing Rust/AudioTrack pipeline. */
final class PlaybackController implements AudioTrackOutput.Listener {
    static final int IDLE = 0, LOADING = 1, PLAYING = 2, PAUSED = 3,
            STOPPED = 4, ERROR = 5;

    interface Observer { void onPlaybackChanged(); }
    interface TrackCallback { void onTrack(MediaTrack track, String error); }
    /** Notified once when the current track reaches its end of media. */
    /**
     * Reports the end of a track, tagged with the play attempt that produced it.
     *
     * <p>The tag is what makes a stale end-of-track detectable: without it a
     * decoder from a superseded attempt is indistinguishable from the one the
     * user is actually hearing, and the queue advances for no reason.
     */
    interface TrackFinishedListener { void onTrackFinished(long attempt); }
    /** Notified once the engine accepted the source and is starting output. */
    interface SourceStartedListener { void onSourceStarted(); }

    private final ExecutorService commands = Executors.newSingleThreadExecutor(r ->
            new Thread(r, "tunefold-playback-commands"));
    private final AudioTrackOutput output;
    private final Observer observer;
    private final AtomicLong operation = new AtomicLong();
    private volatile long engine;
    private volatile int state = IDLE;
    private volatile String error = "";
    private volatile String diagnostics = "";
    private volatile boolean released;
    private volatile TrackFinishedListener trackFinishedListener;
    private volatile SourceStartedListener sourceStartedListener;

    void setTrackFinishedListener(TrackFinishedListener value) {
        trackFinishedListener = value;
    }

    PlaybackController(Observer observer) {
        this.observer = observer;
        output = new AudioTrackOutput(this);
        commands.execute(() -> {
            try {
                engine = TunefoldBridge.createEngine();
                if (engine == 0) fail("Rust engine initialization failed");
            } catch (Throwable failure) {
                fail("JNI initialization failed: " + failure);
            }
            notifyChanged();
        });
    }

    void play(String url) { play(new PlayableSource(url, "[]")); }

    void play(PlayableSource source) { play(source, null); }

    void play(PlayableSource source, PlaybackTrace trace) {
        startPlaybackSource(source, trace, operation.incrementAndGet(), null, false);
    }

    /**
     * Starts a resolved source, reporting when the engine has accepted it.
     *
     * <p>{@code onStarted} fires once output has actually begun, which is what
     * lets the session distinguish "still buffering" from "playing" without
     * guessing from a timer.
     */
    void play(PlayableSource source, PlaybackTrace trace, Runnable onStarted) {
        play(source, trace, onStarted, false);
    }

    void play(PlayableSource source, PlaybackTrace trace, Runnable onStarted,
              boolean preserveTail) {
        startPlaybackSource(source, trace, operation.incrementAndGet(), onStarted,
                preserveTail);
    }

    private void startPlaybackSource(PlayableSource source, PlaybackTrace trace, long requestId,
                                     Runnable onStarted, boolean preserveTail) {
        state = LOADING;
        // Delivered on the main thread. The session that owns this callback is
        // main-thread only and notifies its observers — which touch views — the moment
        // it runs. Firing it on the audio worker raised
        // CalledFromWrongThreadException inside that worker, which the worker then
        // reported as an audio error, so a perfectly healthy playback surfaced to the
        // user as "Error".
        startedCallback = onStarted == null ? null : () -> MainThread.run(onStarted);
        error = "";
        notifyChanged();
        commands.execute(() -> {
            if (operation.get() != requestId) return;
            long handle = engine;
            if (released || handle == 0) { fail("Rust engine is unavailable"); return; }
            if (preserveTail
                    && TunefoldBridge.isDecoderFinished(handle)
                    && TunefoldBridge.getPlaybackState(handle) == PLAYING
                    && output.isRunning()) {
                long deadline = System.nanoTime() + 5_000_000_000L;
                while (operation.get() == requestId && output.isRunning()
                        && System.nanoTime() < deadline) {
                    try {
                        Thread.sleep(20);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                }
                if (operation.get() != requestId) return;
            }
            output.requestStop();
            output.awaitStopped();
            TunefoldBridge.stopAudio(handle);
            if (operation.get() != requestId) return;
            state = LOADING;
            notifyChanged();
            currentSource = source;
            currentTrace = trace;
            if (trace != null) {
                trace.attachEngine(handle);
                trace.mark(PlaybackTrace.PLAYABLE_SOURCE_AVAILABLE,
                        source.url.startsWith("file:") ? "kind=local_media" : "kind=http");
            }
            // The engine anchors its own timeline to this offset so every Rust
            // event (HTTP, probe, decode) lands on the same Play-tap origin.
            long tapToDecoderUs = trace == null ? 0L : trace.elapsedUs();
            if (!TunefoldBridge.playStream(handle, source.url, source.headersJson, tapToDecoderUs)) {
                fail(readError(handle, "Could not start stream"));
                return;
            }
            output.start(handle, trace, startedCallback);
            startedCallback = null;
            refresh();
        });
    }

    /**
     * Set for the play currently starting; consumed once output actually begins.
     *
     * <p>This is the only signal that the engine is playing <em>this</em> source:
     * until it fires, the engine's position still belongs to whatever played
     * before, so the session must not report it.
     */
    private volatile Runnable startedCallback;

    void playTrack(MediaTrack track, ProviderRegistry providers, PlaybackTrace trace,
                   TrackCallback callback) {
        long requestId = operation.incrementAndGet();
        if (trace != null) trace.mark(PlaybackTrace.CONTROLLER_RECEIVED_PLAY);
        state = LOADING;
        error = "";
        notifyChanged();
        providers.playableSource(track, trace, (source, failure) -> {
            if (operation.get() != requestId) return;
            if (failure != null) {
                fail(failure);
                if (callback != null) callback.onTrack(track, failure);
                return;
            }
            if (callback != null) callback.onTrack(track, null);
            startPlaybackSource(source, trace, requestId, null, false);
        });
    }

    void playUrl(String url, ProviderRegistry providers, PlaybackTrace trace,
                 TrackCallback callback) {
        long requestId = operation.incrementAndGet();
        if (trace != null) trace.mark(PlaybackTrace.CONTROLLER_RECEIVED_PLAY);
        state = LOADING;
        error = "";
        notifyChanged();
        providers.resolve(url, trace, (track, failure) -> {
            if (operation.get() != requestId) return;
            if (failure != null) {
                fail(failure);
                if (callback != null) callback.onTrack(null, failure);
                return;
            }
            if (callback != null) callback.onTrack(track, null);
            providers.playableSource(track, trace, (source, sourceFailure) -> {
                if (operation.get() != requestId) return;
                if (sourceFailure != null) {
                    fail(sourceFailure);
                    return;
                }
                startPlaybackSource(source, trace, requestId, null, false);
            });
        });
    }

    void pause() {
        commands.execute(() -> {
            long handle = engine;
            if (handle == 0 || state != PLAYING && state != LOADING) return;
            TunefoldBridge.pauseAudio(handle);
            output.pause();
            state = PAUSED;
            notifyChanged();
        });
    }

    void resume() {
        commands.execute(() -> {
            long handle = engine;
            if (handle == 0 || state != PAUSED) return;
            TunefoldBridge.resumeAudio(handle);
            state = LOADING;
            notifyChanged();
        });
    }

    void togglePause() { if (state == PAUSED) resume(); else pause(); }

    void stop() {
        operation.incrementAndGet();
        commands.execute(() -> {
            long handle = engine;
            output.requestStop();
            output.awaitStopped();
            // The engine is stopped, not destroyed: see {@link #engineHandle()}.
            if (handle != 0) TunefoldBridge.stopAudio(handle);
            state = STOPPED;
            notifyChanged();
        });
    }

    /**
     * Restarts the current track from the beginning.
     *
     * <p>Used by Previous when the track has been playing long enough that the
     * user means "start again" rather than "go back".
     */
    void restartCurrent() { restartCurrent(null); }

    /**
     * Replays the current source from the beginning.
     *
     * <p>There is no seek in the Android pipeline: the honest implementation is
     * to replay the same source, which is what a fresh play of the track is.
     * {@code onRestarted} fires when output begins again, so the caller can drop
     * the old position instead of showing it during the restart.
     */
    void restartCurrent(Runnable onRestarted) {
        if (currentSource == null) {
            // Nothing to replay: report immediately so the caller is not left
            // waiting for a signal that can never arrive.
            if (onRestarted != null) onRestarted.run();
            return;
        }
        startPlaybackSource(currentSource, currentTrace,
                operation.incrementAndGet(), onRestarted, false);
    }

    private volatile PlayableSource currentSource;

    /** Trace of the play in progress, reused when Previous restarts it. */
    private volatile PlaybackTrace currentTrace;

    /**
     * Whether the pipeline can start playback at a position the user chose.
     *
     * <p>False today, and deliberately: the engine counts frames it has decoded, so
     * its position is real but a jump cannot be performed. {@code seekAudio} only
     * clears the PCM ring and writes the requested number into that counter, which
     * is not a seek — it moves the <em>display</em> to a place the audio never went,
     * and from then on every reported position is offset by exactly the amount the
     * user dragged. That is the {@code engine position != session position} bug in
     * its other direction, so the waveform is not offered as a scrubber while this
     * is false.
     *
     * <p>The capability is read by the UI to decide whether the waveform accepts a
     * drag, which is why it is a question rather than a silent limitation.
     */
    boolean supportsSeek() { return false; }

    /**
     * Whether {@link #seekTo} would actually carry out {@code positionMs} right now.
     *
     * <p>The session asks this <em>before</em> it opens a new playback generation,
     * because opening one and then failing to seek would leave the current track
     * with an expired clock: its position frozen at zero and its end-of-track
     * refused. Refusing first costs nothing and cannot strand anything.
     */
    boolean canSeek(long positionMs) {
        return supportsSeek() && currentSource != null && positionMs > 0L;
    }

    /**
     * Starts playback at {@code positionMs}.
     *
     * <p>Must only be called after {@link #canSeek} said yes: everything it needs
     * is checked there, and a refusal at this point would be a caller bug rather
     * than a condition to handle.
     *
     * @return {@code true} when a new attempt was started for {@code positionMs}
     */
    boolean seekTo(long positionMs) {
        if (!canSeek(positionMs)) return false;
        long attempt = operation.incrementAndGet();
        startedCallback = null;
        startPlaybackSource(currentSource, currentTrace, attempt, null, false);
        return true;
    }

    void refresh() {
        commands.execute(this::refreshOnCommands);
    }

    private void refreshOnCommands() {
        long handle = engine;
        if (handle == 0 || released) return;

        // End-of-track is a distinct signal from a user stop; it is consumed
        // here so the queue/autoplay policy sees each EOF exactly once.
        if (TunefoldBridge.takeTrackFinished(handle)) {
            TrackFinishedListener listener = trackFinishedListener;
            // The listener owns the transition: it either advances the queue or
            // stops. Adopting the engine's STOPPED afterwards would clobber
            // whatever it just decided and briefly show "Stopped" mid-playback.
            if (listener != null) {
                long attempt = operation.get();
                // ON THE MAIN THREAD. This runs on the commands thread, and what it
                // starts is a chain that ends in views: an end of track advances the
                // queue, the session tells its observers, and a row changes its
                // activation state. A drawable state change off the main thread is
                // an `AndroidRuntimeException`, and with a queue that advances by
                // itself every track hit it.
                MainThread.run(() -> listener.onTrackFinished(attempt));
                return;
            }
        }

        int nativeState = TunefoldBridge.getPlaybackState(handle);
        if (nativeState == ERROR) {
            String nextError = readError(handle, "Playback failed");
            // Steady error, already reported: re-reading diagnostics and
            // re-notifying twice a second would rebuild the notification and
            // re-render the surface for no new information.
            if (state == ERROR && nextError.equals(error)) return;
            error = nextError;
            diagnostics = TunefoldBridge.getRuntimeDiagnostics(handle);
            output.requestStop();
            output.awaitStopped();
            TunefoldBridge.stopAudio(handle);
            state = ERROR;
            notifyChanged();
        } else if (nativeState == STOPPED && state != STOPPED) {
            diagnostics = TunefoldBridge.getRuntimeDiagnostics(handle);
            output.requestStop();
            output.awaitStopped();
            TunefoldBridge.stopAudio(handle);
            state = STOPPED;
            notifyChanged();
        } else if (nativeState != state) {
            diagnostics = TunefoldBridge.getRuntimeDiagnostics(handle);
            state = nativeState;
            notifyChanged();
        }
        // Steady state: no diagnostics re-read, no notify, no session churn.
        // Position keeps moving, but position is read through the cheap path
        // (session.readPosition), never through a snapshot.
    }

    int state() { return state; }

    /**
     * Id of the most recently requested play.
     *
     * <p>Doubles as the identity of the attempt that currently owns the engine,
     * which is what the session matches end-of-track signals against.
     */
    long attempt() { return operation.get(); }

    /**
     * Native engine handle, or 0 before the engine exists.
     *
     * <p>The handle is stable for the whole life of this controller: the engine is
     * created once and reused, and freed only by {@link #release()}.
     *
     * <p>It used to be destroyed on every stop, error and end-of-track, which had two
     * consequences that made downloads unusable. A {@code long} handed out earlier
     * became a dangling pointer, so the next {@code startDownload} dereferenced freed
     * memory; and because the engine is created on this controller's worker thread,
     * anything that read the handle during startup could read a cached {@code 0} and
     * keep it forever. Every JNI caller now resolves the handle at call time, and the
     * handle itself no longer moves.
     */
    long engineHandle() { return engine; }

    /** Playback position in milliseconds as tracked by the decoder. */
    long positionMs() {
        long handle = engine;
        return handle == 0 ? 0L : TunefoldBridge.getPositionMs(handle);
    }
    String error() { return error; }
    String diagnostics() { return diagnostics; }

    void release() {
        if (released) return;
        released = true;
        operation.incrementAndGet();
        commands.execute(() -> {
            long handle = engine;
            output.requestStop();
            output.awaitStopped();
            if (handle != 0) {
                TunefoldBridge.stopAudio(handle);
                destroyEngine(handle);
            }
            commands.shutdown();
        });
    }

    @Override public void onOutputMessage(String message) {
        if (message != null && (message.contains("failed") || message.contains("Exception"))) {
            error = message;
            state = ERROR;
        }
        notifyChanged();
    }

    private void fail(String message) { error = message; state = ERROR; notifyChanged(); }
    private void destroyEngine(long handle) {
        if (handle == 0) return;
        TunefoldBridge.destroyEngine(handle);
        if (engine == handle) engine = 0;
    }
    private void notifyChanged() { if (observer != null) observer.onPlaybackChanged(); }
    private static String readError(long handle, String fallback) {
        String value = TunefoldBridge.getLastError(handle);
        return value == null || value.isEmpty() ? fallback : value;
    }
}
