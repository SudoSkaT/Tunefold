package com.tunefold.app;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.concurrent.atomic.AtomicLong;

final class AudioTrackOutput {
    interface Listener {
        void onOutputMessage(String message);
    }

    private static final int CHUNK_FRAMES = 1024;
    private final Listener listener;
    private final AtomicLong writeCalls = new AtomicLong();
    private final AtomicLong writtenFramesTotal = new AtomicLong();
    private final AtomicLong zeroWrites = new AtomicLong();
    private final AtomicLong audioUnderruns = new AtomicLong();
    private final AtomicLong maxWriteMs = new AtomicLong();
    private volatile boolean running;
    private volatile AudioTrack track;
    private volatile Thread worker;

    AudioTrackOutput(Listener listener) {
        this.listener = listener;
    }

    void start(long engine) {
        start(engine, null, null);
    }

    /**
     * Starts pumping, reporting once when audio actually reaches the output.
     *
     * <p>{@code onOutputBegan} fires on the first positive write, which is the
     * earliest moment the engine can be said to be playing <em>this</em> source.
     * {@link #start} joins the previous worker before returning, so the callback
     * can never arrive for a source that has already been superseded.
     */
    void start(long engine, PlaybackTrace trace, Runnable onOutputBegan) {
        requestStop();
        joinWorker(0);
        synchronized (this) {
            running = true;
            worker = new Thread(() -> pump(engine, trace, onOutputBegan), "tunefold-audio-output");
            worker.start();
        }
    }

    void pause() {
        AudioTrack current = track;
        if (current != null && current.getPlayState() == AudioTrack.PLAYSTATE_PLAYING) {
            current.pause();
        }
    }

    void requestStop() {
        running = false;
        Thread currentWorker = worker;
        if (currentWorker != null) {
            currentWorker.interrupt();
        }
        AudioTrack currentTrack = track;
        if (currentTrack != null) {
            try {
                currentTrack.pause();
                currentTrack.flush();
                currentTrack.stop();
            } catch (IllegalStateException ignored) {
                // The output thread releases a track that failed to initialize.
            }
        }
    }

    void awaitStopped() {
        joinWorker(0);
    }

    boolean isRunning() {
        return running;
    }

    /** Low-cost diagnostic snapshot of output behaviour. */
    String metrics() {
        return "writes=" + writeCalls.get()
                + " frames=" + writtenFramesTotal.get()
                + " zeroWrites=" + zeroWrites.get()
                + " underruns=" + audioUnderruns.get()
                + " maxWriteMs=" + maxWriteMs.get();
    }

    private void joinWorker(long timeoutMs) {
        Thread current = worker;
        if (current == null || current == Thread.currentThread()) return;
        try {
            if (timeoutMs == 0) current.join();
            else current.join(timeoutMs);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
        if (!current.isAlive()) worker = null;
    }

    private void pump(long engine, PlaybackTrace trace, Runnable onOutputBegan) {
        AudioTrack localTrack = null;
        boolean trackPlaying = false;
        long writtenFramesThisTrack = 0;
        int lastUnderruns = 0;
        // Held in a local so firing it needs no locking; cleared after the call.
        Runnable began = onOutputBegan;
        // Sample rate is fixed for a source: re-reading it from JNI on every
        // 8ms iteration tripled the per-tick JNI cost (state + rate + frames).
        // Read once per track creation instead.
        int cachedRate = 0;
        ByteBuffer pcm = ByteBuffer.allocateDirect(CHUNK_FRAMES * 2 * Float.BYTES)
                .order(ByteOrder.nativeOrder());
        short[] pcm16 = new short[CHUNK_FRAMES * 2];
        try {
            while (running) {
                int state = TunefoldBridge.getPlaybackState(engine);
                if (state == PlaybackController.ERROR) {
                    message(TunefoldBridge.getLastError(engine));
                    return;
                }

                if (state == PlaybackController.PAUSED) {
                    // Paused: nothing can become writable until resume. Polling
                    // at the active 8ms cadence woke the CPU ~125 times a
                    // second for the whole pause; 50ms answers a resume
                    // within a frame and costs a twentieth of the wakeups.
                    sleepMillis(50);
                    continue;
                }
                int sampleRate = cachedRate;
                if (localTrack == null && sampleRate <= 0) {
                    sampleRate = TunefoldBridge.getSampleRate(engine);
                    cachedRate = sampleRate;
                }
                int available = TunefoldBridge.getAvailableFrames(engine);
                if (sampleRate <= 0 || available <= 0) {
                    if (TunefoldBridge.isDecoderFinished(engine)) {
                        if (state == PlaybackController.LOADING) {
                            message(nonEmptyError(engine, "Decoder finished before audio output started"));
                        } else {
                            drainToEnd(localTrack, trackPlaying, writtenFramesThisTrack);
                            TunefoldBridge.setOutputState(engine, PlaybackController.STOPPED);
                        }
                        return;
                    }
                    sleepMillis(20);
                    continue;
                }

                if (localTrack == null) {
                    localTrack = createTrack(sampleRate);
                    track = localTrack;
                    try { lastUnderruns = localTrack.getUnderrunCount(); }
                    catch (RuntimeException ignored) { lastUnderruns = 0; }
                }

                state = TunefoldBridge.getPlaybackState(engine);
                if (state == PlaybackController.PAUSED) {
                    if (localTrack.getPlayState() == AudioTrack.PLAYSTATE_PLAYING) {
                        localTrack.pause();
                    }
                    sleepMillis(50);
                    continue;
                }
                if (state == PlaybackController.LOADING && trackPlaying
                        && localTrack.getPlayState() != AudioTrack.PLAYSTATE_PLAYING) {
                    localTrack.play();
                    TunefoldBridge.setOutputState(engine, PlaybackController.PLAYING);
                }

                if (localTrack != null) {
                    try {
                        int currentUnderruns = localTrack.getUnderrunCount();
                        if (currentUnderruns > lastUnderruns) {
                            audioUnderruns.addAndGet(currentUnderruns - lastUnderruns);
                            lastUnderruns = currentUnderruns;
                        }
                    } catch (RuntimeException ignored) {
                    }
                }
                pcm.clear();
                int frames = TunefoldBridge.readPcm(engine, pcm, Math.min(CHUNK_FRAMES, available));
                if (frames <= 0) {
                    sleepMillis(20);
                    continue;
                }
                int samples = frames * 2;
                pcm.position(0);
                pcm.limit(frames * 2 * Float.BYTES);
                FloatBuffer floats = pcm.asFloatBuffer();
                for (int i = 0; i < samples; i++) {
                    float value = Math.max(-1.0f, Math.min(1.0f, floats.get(i)));
                    pcm16[i] = (short) Math.round(value * 32767.0f);
                }
                int writtenBytes = 0;
                int offset = 0;
                while (running && offset < samples) {
                    long writeStarted = System.nanoTime();
                    int written = localTrack.write(
                            pcm16, offset, samples - offset, AudioTrack.WRITE_BLOCKING);
                    long writeMs = (System.nanoTime() - writeStarted) / 1_000_000L;
                    if (writeMs > maxWriteMs.get()) maxWriteMs.set(writeMs);
                    writeCalls.incrementAndGet();
                    if (written < 0) {
                        throw new IllegalStateException("AudioTrack.write failed: " + written);
                    }
                    if (written == 0) {
                        zeroWrites.incrementAndGet();
                        sleepMillis(2);
                        continue;
                    }
                    writtenFramesTotal.addAndGet(written);
                    writtenFramesThisTrack += written / 2;
                    offset += written;
                    writtenBytes += written * 2;
                }
                // Start only once the track has data: an empty streaming track
                // can underrun before the mixer wakes, and the decoder then fills
                // the ring while the UI clock keeps advancing.
                if (!trackPlaying && writtenBytes > 0) {
                    trackPlaying = true;
                    localTrack.play();
                    TunefoldBridge.setOutputState(engine, PlaybackController.PLAYING);
                    if (trace != null) {
                        trace.mark(PlaybackTrace.AUDIOTRACK_START,
                                "sample_rate=" + sampleRate);
                        trace.markFirstPositiveWrite(writtenBytes);
                    }
                    message("AudioTrack started at " + sampleRate + " Hz");
                    if (began != null) {
                        began.run();
                        began = null;
                    }
                }
            }
        } catch (Exception error) {
            if (running) {
                TunefoldBridge.reportAudioError(engine, error.toString());
                message(error.toString());
            }
        } finally {
            track = null;
            if (localTrack != null) {
                try {
                    if (localTrack.getPlayState() == AudioTrack.PLAYSTATE_PLAYING) {
                        localTrack.stop();
                    }
                } catch (IllegalStateException ignored) {
                    // Release is still required after a failed output transition.
                }
                localTrack.release();
            }
            running = false;
            synchronized (this) {
                if (worker == Thread.currentThread()) worker = null;
                notifyAll();
            }
        }
    }

    private void drainToEnd(AudioTrack localTrack, boolean trackPlaying, long writtenFrames) {
        if (localTrack == null || !trackPlaying || writtenFrames <= 0) return;
        long deadline = System.nanoTime() + 2_000_000_000L;
        while (running && System.nanoTime() < deadline) {
            int played;
            try {
                played = localTrack.getPlaybackHeadPosition();
            } catch (IllegalStateException released) {
                return;
            }
            if ((long) played >= writtenFrames) return;
            sleepMillis(10);
        }
    }

    private static AudioTrack createTrack(int sampleRate) {
        int minBytes = AudioTrack.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_OUT_STEREO,
                AudioFormat.ENCODING_PCM_16BIT);
        if (minBytes <= 0) {
            throw new IllegalStateException("Unsupported AudioTrack format at " + sampleRate + " Hz");
        }
        // A deep-buffer normal track is the configuration this HAL consumes
        // reliably; the fast/low-latency path stays silent on this device even
        // though AudioFlinger marks it active.
        int requestedBytes = Math.max(minBytes, sampleRate * 2 * 2 / 2);
        AudioFormat format = new AudioFormat.Builder()
                .setSampleRate(sampleRate)
                .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .build();
        AudioAttributes attributes = new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build();
        AudioTrack result = new AudioTrack.Builder()
                .setAudioAttributes(attributes)
                .setAudioFormat(format)
                .setBufferSizeInBytes(requestedBytes)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build();
        if (result.getState() != AudioTrack.STATE_INITIALIZED) {
            result.release();
            throw new IllegalStateException("AudioTrack initialization failed");
        }
        return result;
    }

    private void message(String text) {
        if (listener != null && text != null && !text.isEmpty()) listener.onOutputMessage(text);
    }

    private static String nonEmptyError(long engine, String fallback) {
        String error = TunefoldBridge.getLastError(engine);
        return error == null || error.isEmpty() ? fallback : error;
    }

    private static void sleepMillis(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private static void sleepBriefly() {
        sleepMillis(8);
    }
}
