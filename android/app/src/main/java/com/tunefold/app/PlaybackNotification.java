package com.tunefold.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.MediaMetadata;
import android.media.session.MediaSession;
import android.os.Build;
import android.os.Bundle;

/**
 * System media controls for the foreground playback service (§17).
 *
 * <p>Publishes one {@link MediaSession} so the notification, the lock screen and
 * Bluetooth/headset controls all reflect the same playback. Every command those
 * surfaces send is forwarded to the one {@link PlaybackController} the UI also
 * uses, so there is no second player and no second source of truth — the system
 * simply drives the same object.
 */
final class PlaybackNotification {
    private static final String CHANNEL_ID = "tunefold-playback";
    private static final int NOTIFICATION_ID = 41;

    /** Command actions understood by the notification and system controls. */
    static final String ACTION_TOGGLE = "com.tunefold.app.TOGGLE";
    static final String ACTION_PLAY = "com.tunefold.app.PLAY";
    static final String ACTION_PAUSE = "com.tunefold.app.PAUSE";
    static final String ACTION_NEXT = "com.tunefold.app.NEXT";
    static final String ACTION_PREVIOUS = "com.tunefold.app.PREVIOUS";
    static final String ACTION_STOP = "com.tunefold.app.STOP";
    /** Toggles L1K3D membership of the session's current track. */
    static final String ACTION_LIKE = "com.tunefold.app.LIKE";
    /**
     * Advances the session's current track download by one step: start, cancel
     * or retry, decided from live state at action time — never from a track
     * captured when the notification was built.
     */
    static final String ACTION_DOWNLOAD = "com.tunefold.app.DOWNLOAD";
    /**
     * Track identity the notification was built for, carried for staleness
     * detection only. The action always applies to the session's current
     * track; when this differs, the notification was stale and the service
     * re-publishes after acting.
     */
    static final String EXTRA_TRACK_KEY = "com.tunefold.app.TRACK_KEY";

    /** Action indices in {@link #build}; keep in sync with addAction order. */
    private static final int INDEX_PREVIOUS = 0;
    private static final int INDEX_TOGGLE = 1;
    private static final int INDEX_LIKE = 2;
    private static final int INDEX_NEXT = 3;
    private static final int INDEX_DOWNLOAD = 4;

    /** The three actions visible when the notification is collapsed. */
    static int[] compactActionIndices() {
        return new int[] { INDEX_PREVIOUS, INDEX_TOGGLE, INDEX_LIKE };
    }

    /** Typed as the concrete service so commands reach the session directly. */
    private final ForegroundPlaybackService service;
    private final MediaSession session;
    private final java.util.concurrent.ExecutorService artworkWorker =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                Thread thread = new Thread(r, "tunefold-notification-artwork");
                thread.setDaemon(true);
                return thread;
            });
    private volatile Bitmap cachedArtwork;
    private volatile String cachedArtworkPath = "";
    private volatile boolean artworkPending;
    private final NotificationManager notifications;
    private final android.os.Handler mainHandler =
            new android.os.Handler(android.os.Looper.getMainLooper());

    PlaybackNotification(ForegroundPlaybackService service) {
        this.service = service;
        this.notifications = service.getSystemService(NotificationManager.class);
        createChannel();
        this.session = new MediaSession(service, "TunefoldPlayback");
        session.setCallback(new MediaSession.Callback() {
            // Explicit states, not a toggle: the system knows which one it wants.
            @Override public void onPlay() { command(ACTION_PLAY); }
            @Override public void onPause() { command(ACTION_PAUSE); }
            @Override public void onSkipToNext() { command(ACTION_NEXT); }
            @Override public void onSkipToPrevious() { command(ACTION_PREVIOUS); }
            @Override public void onStop() { command(ACTION_STOP); }
            // Like, Next and Download are custom actions: Android 13+ builds
            // the compact media controls from PlaybackState custom actions,
            // not from Notification.Action.
            @Override public void onCustomAction(String action, Bundle extras) {
                command(action);
            }
        });
    }

    /**
     * Handles a transport command from the MediaSession callback.
     *
     * <p>Dispatched straight onto the owning service instead of through an
     * intent: a callback arrives while the app is in the background, where
     * {@code startService} is refused, and an implicit intent has no receiver
     * because the service declares no intent-filter. Both failures were silent,
     * so lock-screen and headset controls did nothing at all.
     */
    private void command(String action) {
        service.dispatchCommand(action);
    }

    /** True while audio is or soon will be playing, so the service stays foreground. */
    boolean shouldBeForeground(PlaybackState state) {
        return ForegroundState.wantsForeground(state);
    }

    /** Publishes the current track and state to the system. */
    void publish(PlaybackSession.Snapshot snapshot, String diagnostics) {
        // The key describes everything the notification draws, so checking it
        // first skips the metadata, action and bitmap builders entirely for the
        // download-progress notifications that arrive several times a second.
        String key = contentKey(snapshot);
        long position = snapshot.currentTrack == null ? 0 : Math.max(0L, snapshot.positionMs);
        if (key.equals(lastContentKey)) {
            // Content did not change, but a seek or a late engine tick still has
            // to move the lock-screen playhead. The poll already does this while
            // playing; this keeps paused seeks honest too.
            if (position != lastPublishedPosition) refreshPosition(snapshot);
            return;
        }
        lastContentKey = key;
        lastPublishedPosition = position;
        lastPublishedSnapshot = snapshot;

        applySessionState(snapshot, position);
        if (notifications != null) notifications.notify(NOTIFICATION_ID, build(snapshot, diagnostics));
    }

    /** The system-facing half of publish: metadata, transport state and liveness. */
    private void applySessionState(PlaybackSession.Snapshot snapshot, long position) {
        MediaMetadata metadata = new MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE,
                        snapshot.currentTrack == null ? "Tunefold" : snapshot.currentTrack.title)
                .putString(MediaMetadata.METADATA_KEY_ARTIST,
                        snapshot.currentTrack == null
                                ? "" : attribution(snapshot.currentTrack))
                .putString(MediaMetadata.METADATA_KEY_ALBUM, "Tunefold")
                .putLong(MediaMetadata.METADATA_KEY_DURATION,
                        snapshot.currentTrack == null || snapshot.currentTrack.durationMs <= 0
                                ? 0L : snapshot.currentTrack.durationMs)
                .build();
        session.setMetadata(metadata);
        session.setPlaybackState(playbackState(snapshot, position));
        session.setActive(ForegroundState.wantsForeground(snapshot.state));
    }

    /**
     * Position-only tick between publishes: moves the lock-screen playhead
     * without rebuilding or re-notifying anything.
     *
     * <p>Called at the service cadence while audio is advancing; paused and
     * stopped positions are static and were already published with the state
     * change that made them so.
     */
    void refreshPosition(PlaybackSession.Snapshot snapshot) {
        long position = Math.max(0L, snapshot.positionMs);
        lastPublishedPosition = position;
        session.setPlaybackState(playbackState(snapshot, position));
        session.setActive(ForegroundState.wantsForeground(snapshot.state));
    }

    /**
     * One PlaybackState for every surface. The custom actions are what Android
     * 13+ turns into the media buttons: Like is first, so it takes the compact
     * slot that would otherwise be Next; Next and Download remain expanded.
     */
    private android.media.session.PlaybackState playbackState(
            PlaybackSession.Snapshot snapshot, long position) {
        boolean retryable = snapshot.error != null && snapshot.error.retryable;
        android.media.session.PlaybackState.Builder builder =
                new android.media.session.PlaybackState.Builder()
                        .setActions(platformActions(snapshot.state, retryable))
                        .setState(toSystemStatus(snapshot.state), position, 1f);
        if (snapshot.currentTrack != null) {
            // Order matters: SystemUI lays the first custom action in the
            // compact slot that standard Next would take. Putting Next first
            // and Like second yields Like, Previous, Play/Pause, Next, Download
            // on Android 13+; the like icon still reflects membership.
            builder.addCustomAction(customAction(ACTION_NEXT, "Next",
                    R.drawable.ic_notification_next));
            builder.addCustomAction(customAction(ACTION_LIKE,
                    snapshot.liked ? "Unlike" : "Like",
                    snapshot.liked ? R.drawable.ic_notification_like_filled
                            : R.drawable.ic_notification_like));
            builder.addCustomAction(customAction(ACTION_DOWNLOAD,
                    downloadTitleFor(downloadPhaseOf(snapshot)),
                    R.drawable.ic_notification_download));
        }
        return builder.build();
    }

    private static android.media.session.PlaybackState.CustomAction customAction(
            String action, CharSequence name, int icon) {
        return new android.media.session.PlaybackState.CustomAction.Builder(
                action, name, icon).build();
    }

    /**
     * Identity of everything {@link #build} can show, for the notify throttle.
     *
     * <p>Download percent is deliberately excluded: the notification shows the
     * download as a state (active/retryable/done), never as a number, so a
     * 200ms progress tick must not re-notify.
     */
    static String contentKey(PlaybackSession.Snapshot snapshot) {
        DownloadState.Phase downloadPhase = snapshot.download == null
                ? DownloadState.Phase.IDLE : snapshot.download.phase;
        MediaTrack track = snapshot.currentTrack;
        return (snapshot.currentKey == null ? "-" : snapshot.currentKey.toString())
                + "|" + snapshot.state
                + "|liked=" + snapshot.liked
                + "|dl=" + downloadPhase
                // Metadata can be completed after the identity is already playing
                // (duration, cover, a repaired artist); without these fields the
                // early return would keep the system copy frozen at the first answer.
                + "|title=" + (track == null ? "" : track.title)
                + "|artist=" + (track == null ? "" : attribution(track))
                + "|duration=" + (track == null ? -1L : track.durationMs)
                + "|artwork=" + (track == null ? "" : track.artworkCachePath);
    }

    /** Last content actually notified; reset when the notification goes away. */
    private String lastContentKey = "";
    private long lastPublishedPosition = -1L;
    private PlaybackSession.Snapshot lastPublishedSnapshot;

    private static String attribution(MediaTrack track) {
        return track.artist.isEmpty() ? track.channel : track.artist;
    }

    private static int toSystemStatus(PlaybackState state) {
        switch (state) {
            case PLAYING: return android.media.session.PlaybackState.STATE_PLAYING;
            case PAUSED: return android.media.session.PlaybackState.STATE_PAUSED;
            case BUFFERING:
            case RESOLVING_SOURCE:
            case RESOLVING_METADATA:
                return android.media.session.PlaybackState.STATE_BUFFERING;
            case ERROR: return android.media.session.PlaybackState.STATE_ERROR;
            default: return android.media.session.PlaybackState.STATE_STOPPED;
        }
    }

    static long platformActions(PlaybackState state, boolean retryable) {
        // Next is a custom action (see playbackState): keeping the standard
        // ACTION_SKIP_TO_NEXT would fill the compact slot that Like needs.
        long actions = android.media.session.PlaybackState.ACTION_SKIP_TO_PREVIOUS
                | android.media.session.PlaybackState.ACTION_STOP;
        boolean canPlay = state == PlaybackState.PLAYING
                || state == PlaybackState.PAUSED
                || state == PlaybackState.STOPPED
                || (state == PlaybackState.ERROR && retryable);
        if (canPlay) {
            actions |= android.media.session.PlaybackState.ACTION_PLAY
                    | android.media.session.PlaybackState.ACTION_PAUSE
                    | android.media.session.PlaybackState.ACTION_PLAY_PAUSE;
        }
        return actions;
    }

    private Notification build(PlaybackSession.Snapshot snapshot, String diagnostics) {
        MediaTrack track = snapshot.currentTrack;
        String title = track == null ? "Tunefold" : track.title;
        String artist = track == null ? "" : attribution(track);
        boolean paused = snapshot.state == PlaybackState.PAUSED;

        Notification.Builder builder = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(service, CHANNEL_ID)
                : new Notification.Builder(service);
        builder.setSmallIcon(smallIcon())
                .setContentTitle(title)
                // El estado va en su propia línea, no pegado al artista con un punto:
                // el sistema reserva ese renglón para "en pausa" y para lo que el
                // comando de voz o el relojongo tengan que decir, y mezclado con el
                // nombre del artista quedaba ilegible en la pantalla de bloqueo.
                .setContentText(artist)
                .setSubText(buildSubText(snapshot))
                .setCategory(Notification.CATEGORY_TRANSPORT)
                // Sin esto la notificación se oculta en la pantalla de bloqueo y el
                // sistema la expone como una más: los controles de medios disappears
                // con ella, que es justo donde se usan.
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setOngoing(snapshot.state == PlaybackState.PLAYING)
                .setOnlyAlertOnce(true)
                .setShowWhen(false);

        Bitmap icon = notificationArtwork(snapshot);
        if (icon != null) builder.setLargeIcon(icon);
        // El acento en la barra de estado y en el LED: la notificación de una pista
        // con portada azul no puede ser el mismo gris de todas las demás.
        builder.setColor(accentColor);

        builder.setContentIntent(contentIntent());
        // Swipe-away on a paused notification stops the service: without a delete
        // intent the swipe is swallowed and the service stays foreground with
        // nothing playing.
        builder.setDeleteIntent(actionIntent(ACTION_STOP, 9, trackKeyOf(snapshot)));

        // The collapsed notification keeps Previous, Play/Pause and the L1K3D
        // toggle: liking the current track is the one thing worth reaching
        // without expanding. Next and Download stay in the expanded view.
        String trackKey = trackKeyOf(snapshot);
        builder.addAction(action(notificationIcon(Icon.PREVIOUS), "Previous",
                actionIntent(ACTION_PREVIOUS, 1, trackKey)));
        builder.addAction(action(notificationIcon(paused ? Icon.PLAY : Icon.PAUSE),
                paused ? "Play" : "Pause", actionIntent(ACTION_TOGGLE, 2, trackKey)));
        builder.addAction(action(notificationIcon(likeIconFor(snapshot.liked)),
                snapshot.liked ? "Unlike" : "Like",
                actionIntent(ACTION_LIKE, 3, trackKey)));
        builder.addAction(action(notificationIcon(Icon.NEXT), "Next",
                actionIntent(ACTION_NEXT, 4, trackKey)));
        builder.addAction(action(notificationIcon(downloadIconFor(downloadPhaseOf(snapshot))),
                downloadTitleFor(downloadPhaseOf(snapshot)),
                actionIntent(ACTION_DOWNLOAD, 5, trackKey)));
        // INDEX_* above document this exact order; an action inserted before
        // these calls must update both the constants and the compact view.

        // MediaStyle es lo que convierte esto en una notificación de medios: la
        // que dibuja el sistema en la pantalla de bloqueo, en el panel rápido, en
        // el coche y en los auriculares. Con addAction a secas era una notificación
        // normal con tres botones y no aparecía en ninguno de esos sitios.
        // NOTE: the dedicated "Controls" (REMOTE) action was removed to make room
        // for Like/Download: tapping the notification body already routes to the
        // lock-screen controls when locked and to the app when interactive
        // (see contentIntent), so the button duplicated the tap.
        builder.setStyle(new Notification.MediaStyle()
                .setMediaSession(session.getSessionToken())
                // Compact: Previous, Play/Pause, Like. Expanded adds Next and
                // Download. The like icon is filled when the track is in L1K3D.
                .setShowActionsInCompactView(compactActionIndices()));

        return builder.build();
    }

    /** The session's current snapshot, or the last published one if it is gone. */
    private PlaybackSession.Snapshot latestSnapshot() {
        if (service.session() != null) {
            PlaybackSession.Snapshot current = service.session().snapshot();
            if (current != null) return current;
        }
        return lastPublishedSnapshot;
    }

    /** Cover path the snapshot points at, or "" when there is none. */
    private static String artworkPathOf(PlaybackSession.Snapshot snapshot) {
        return snapshot == null || snapshot.currentTrack == null
                ? "" : snapshot.currentTrack.artworkCachePath;
    }

    /** Track identity the snapshot was built for, or "" when there is none. */
    private static String trackKeyOf(PlaybackSession.Snapshot snapshot) {
        return snapshot.currentKey == null ? "" : snapshot.currentKey.toString();
    }

    /** Download phase the snapshot reports, or IDLE when there is none. */
    static DownloadState.Phase downloadPhaseOf(PlaybackSession.Snapshot snapshot) {
        return snapshot.download == null
                ? DownloadState.Phase.IDLE : snapshot.download.phase;
    }
    private static boolean isDownloadedSnapshot(PlaybackSession.Snapshot snapshot) {
        DownloadState.Phase phase = downloadPhaseOf(snapshot);
        return phase == DownloadState.Phase.COMPLETED
                || phase == DownloadState.Phase.ALREADY_DOWNLOADED;
    }
    private static String buildSubText(PlaybackSession.Snapshot snapshot) {
        java.util.List<String> parts = new java.util.ArrayList<>();
        if (snapshot.liked) parts.add("Liked");
        if (isDownloadedSnapshot(snapshot)) parts.add("Downloaded");
        if (snapshot.state.label() != null && !snapshot.state.label().isEmpty())
            parts.add(snapshot.state.label());
        return android.text.TextUtils.join(" · ", parts);
    }

    /** Like glyph for the notification: filled when the track is liked. */
    static Icon likeIconFor(boolean liked) { return liked ? Icon.HEART_FILLED : Icon.HEART; }

    /**
     * Download glyph for a phase: cancel while active, retry when retryable,
     * done when stored, plain download otherwise.
     */
    static Icon downloadIconFor(DownloadState.Phase phase) {
        if (phase == DownloadState.Phase.QUEUED
                || phase == DownloadState.Phase.RESOLVING_SOURCE
                || phase == DownloadState.Phase.DOWNLOADING) return Icon.CLOSE;
        if (phase == DownloadState.Phase.FAILED
                || phase == DownloadState.Phase.CANCELLED) return Icon.RETRY;
        if (phase == DownloadState.Phase.COMPLETED
                || phase == DownloadState.Phase.ALREADY_DOWNLOADED) return Icon.DOWNLOADED;
        return Icon.DOWNLOAD;
    }

    /** Download action title for a phase, mirroring the in-app control. */
    static String downloadTitleFor(DownloadState.Phase phase) {
        if (phase == DownloadState.Phase.QUEUED
                || phase == DownloadState.Phase.RESOLVING_SOURCE
                || phase == DownloadState.Phase.DOWNLOADING) return "Cancel download";
        if (phase == DownloadState.Phase.FAILED
                || phase == DownloadState.Phase.CANCELLED) return "Retry download";
        if (phase == DownloadState.Phase.COMPLETED
                || phase == DownloadState.Phase.ALREADY_DOWNLOADED) return "Downloaded";
        return "Download";
    }

    /**
     * Qué abre la tarjeta de medios.
     *
     * <p>Con la pantalla encendida, la app: quien toca la notificación quiere el
     * reproductor y todo lo que hay alrededor. Con la pantalla apagada, los controles
     * sobre el candado: esa tarjeta es lo único que se puede tocar sin desbloquear, y
     * abrir la app entera obligaría a autenticarse para cambiar de canción — que es
     * justo lo que una pantalla de bloqueo no debería obligar a hacer.
     *
     * <p>Se decide al publicar, no al tocar: el sistema arma el intent cuando recibe
     * la notificación y no vuelve a preguntarle.
     */
    private PendingIntent contentIntent() {
        boolean interactive = service.getSystemService(android.os.PowerManager.class) != null
                && service.getSystemService(android.os.PowerManager.class).isInteractive();
        Intent target = interactive
                ? new Intent(service, MainActivity.class)
                        .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
                : new Intent(service, LockScreenControlsActivity.class);
        return PendingIntent.getActivity(service, interactive ? 0 : 1, target,
                pendingIntentFlags());
    }

    /**
     * Una acción con glifo propio.
     *
     * <p>El atajo {@code Notification.Builder.addAction(Icon, …)} no existe en el
     * {@code android.jar} con el que compila este proyecto, y el camino que sí existe
     * —un id de recurso— obligaría a crear la carpeta {@code res/} que la app no
     * tiene. El constructor de {@code Action} acepta el icono dibujado, que es
     * justo lo que hace falta para que el botón de la notificación tenga el mismo
     * glifo que el reproductor.
     */
    private static Notification.Action action(android.graphics.drawable.Icon icon,
            CharSequence title, PendingIntent intent) {
        return new Notification.Action.Builder(icon, title, intent).build();
    }

    /**
     * El icono pequeño, dibujado una vez.
     *
     * <p>El del framework era un triángulo del tema del sistema: al lado de una
     * portada en color parecía una notificación de otra aplicación. El sistema exige
     * que sea una silueta blanca, así que va el glifo de barras en blanco y plano,
     * con la misma traza que el reproductor.
     */
    private android.graphics.drawable.Icon smallIcon() {
        if (smallIcon == null) {
            IconDrawable drawable = new IconDrawable(Icon.DIAGNOSTICS);
            drawable.setColor(android.graphics.Color.WHITE);
            int side = DesignTokens.dp(DesignTokens.ICON_SIZE_SMALL);
            android.graphics.Bitmap bitmap = android.graphics.Bitmap.createBitmap(side, side,
                    android.graphics.Bitmap.Config.ARGB_8888);
            drawable.setBounds(0, 0, side, side);
            drawable.draw(new android.graphics.Canvas(bitmap));
            smallIcon = android.graphics.drawable.Icon.createWithBitmap(bitmap);
        }
        return smallIcon;
    }

    private android.graphics.drawable.Icon smallIcon;

    /**
     * El acento de la barra de estado.
     *
     * <p>El de la app y no el del sistema: el servicio no ve la portada —la Activity
     * es quien la decodifica— y cruzar ese dato para pintar un píxel del color de la
     * barra de estado no compensa una dependencia nueva entre las dos mitades.
     */
    private final int accentColor = DesignTokens.Palette.ACCENT;

    /** Caché por icono: el mismo glifo se pide en cada reconstrucción. */
    private final java.util.EnumMap<Icon, android.graphics.drawable.Icon> actionIcons =
            new java.util.EnumMap<>(Icon.class);

    /**
     * Los iconos de la notificación son los de la app.
     *
     * <p>Los del framework dibujaban triángulos amarillos de otra época al lado de
     * una portada en color, y en la pantalla de bloqueo esa mezcla se leía como dos
     * cosas distintas. El mismo glifo que en el reproductor, con el mismo trazo.
     *
     * <p>Se rasterizan una vez por icono y se recordan: la notificación se reconstruye
     * en cada tick del servicio, y dibujar un icono nuevo en cada una sería una
     * asignación por tick para siempre.
     */
    private android.graphics.drawable.Icon notificationIcon(Icon icon) {
        android.graphics.drawable.Icon cached = actionIcons.get(icon);
        if (cached != null) return cached;
        int side = DesignTokens.dp(DesignTokens.ICON_SIZE_MEDIUM);
        IconDrawable drawable = new IconDrawable(icon);
        drawable.setColor(android.graphics.Color.WHITE);
        android.graphics.Bitmap bitmap = android.graphics.Bitmap.createBitmap(side, side,
                android.graphics.Bitmap.Config.ARGB_8888);
        drawable.setBounds(0, 0, side, side);
        drawable.draw(new android.graphics.Canvas(bitmap));
        android.graphics.drawable.Icon made =
                android.graphics.drawable.Icon.createWithBitmap(bitmap);
        actionIcons.put(icon, made);
        return made;
    }

    /**
     * Large icon for the current track, decoded off the calling thread.
     *
     * <p>The notification is rebuilt from the service's polling loop, so decoding
     * here would put a file read and a bitmap allocation on the main thread every
     * few hundred milliseconds (§27). One bitmap is cached and reused; while a new
     * path is being decoded the previous one is shown instead of blocking.
     */
    private Bitmap notificationArtwork(PlaybackSession.Snapshot snapshot) {
        MediaTrack track = snapshot.currentTrack;
        String path = track == null ? "" : track.artworkCachePath;
        if (path.isEmpty()) {
            cachedArtworkPath = "";
            cachedArtwork = null;
            return null;
        }
        if (path.equals(cachedArtworkPath)) return cachedArtwork;
        if (!artworkPending) {
            artworkPending = true;
            artworkWorker.execute(() -> {
                Bitmap decoded = null;
                try {
                    decoded = decodeSampled(path);
                } catch (Throwable unavailable) {
                    decoded = null;
                }
                final Bitmap result = decoded;
                mainHandler.post(() -> {
                    artworkPending = false;
                    // Read the live snapshot, not the one that started the
                    // decode: its position is stale and would move the lock
                    // screen playhead backwards.
                    PlaybackSession.Snapshot latest = latestSnapshot();
                    String current = artworkPathOf(latest);
                    if (!path.equals(current)) {
                        // The pending decode belonged to the previous track. Let
                        // the current track schedule its own decode now that the
                        // worker is free.
                        lastContentKey = "";
                        if (latest != null) publish(latest, null);
                        return;
                    }
                    cachedArtworkPath = path;
                    cachedArtwork = result;
                    // The notification was built while the bitmap was still
                    // decoding; rebuild it now that the cover is available.
                    lastContentKey = "";
                    if (latest != null) publish(latest, null);
                });
            });
        }
        return cachedArtwork;
    }

    /** Decodes to at most 256px on the long edge, which is all a status icon shows. */
    private static Bitmap decodeSampled(String path) {
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(path, bounds);
        int sample = 1;
        while (bounds.outWidth / sample > 256 || bounds.outHeight / sample > 256) sample *= 2;
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inSampleSize = sample;
        return BitmapFactory.decodeFile(path, options);
    }

    private PendingIntent actionIntent(String action, int requestCode, String trackKey) {
        // Explicit component: the service declares no intent-filter, so an implicit
        // intent could never be delivered to it. Distinct request codes keep the
        // six actions distinct; the track key is staleness metadata only — the
        // service always acts on its session's current track.
        android.content.Intent intent =
                new Intent(service, ForegroundPlaybackService.class).setAction(action);
        if (trackKey != null && !trackKey.isEmpty()) {
            intent.putExtra(EXTRA_TRACK_KEY, trackKey);
        }
        return PendingIntent.getService(service, requestCode, intent,
                pendingIntentFlags());
    }

    private static int pendingIntentFlags() {
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
        return flags;
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT < 26 || notifications == null) return;
        NotificationChannel channel = new NotificationChannel(CHANNEL_ID, "Playback",
                NotificationManager.IMPORTANCE_LOW);
        channel.setDescription("Tunefold audio playback");
        channel.setShowBadge(false);
        // Sin sonido ni vibración: el canal de reproducción no es un aviso, es la
        // línea de estado de lo que ya se está oyendo. Con sonido, cambiar de pista
        // —que pasa cada tres minutos— hacía sonar el móvil con el volumen al alto.
        channel.setSound(null, null);
        channel.enableVibration(false);
        notifications.createNotificationChannel(channel);
    }

    /** Enters the foreground, which playback requires on modern Android. */
    void startForeground(PlaybackSession.Snapshot snapshot) {
        Notification notification = build(snapshot, null);
        if (Build.VERSION.SDK_INT >= 29) {
            service.startForeground(NOTIFICATION_ID, notification,
                    android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
        } else {
            service.startForeground(NOTIFICATION_ID, notification);
        }
        // Only after the system accepted it: if the call is refused, publish()
        // must still be able to post the notification normally. The session
        // state is applied here too, because publish() now skips all of it when
        // the content key matches the notification startForeground just posted.
        long position = snapshot.currentTrack == null
                ? 0 : Math.max(0L, snapshot.positionMs);
        applySessionState(snapshot, position);
        lastContentKey = contentKey(snapshot);
        lastPublishedPosition = position;
        lastPublishedSnapshot = snapshot;
    }

    void stopForeground() {
        lastContentKey = "";
        deactivate();
        if (Build.VERSION.SDK_INT >= 24) {
            service.stopForeground(Service.STOP_FOREGROUND_REMOVE);
        } else {
            service.stopForeground(true);
        }
    }

    /** Leaves the system controls without a live session to drive. */
    void deactivate() {
        if (session != null) session.setActive(false);
    }

    void release() {
        if (session != null) {
            session.setActive(false);
            session.release();
        }
    }
}
