package com.tunefold.app;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Persistent user library: L1K3D membership and a short recently-played memory.
 *
 * <p><b>L1K3D</b> is membership of identities, never audio. Adding a track to
 * L1K3D and downloading it are independent dimensions: a track can be liked
 * without a file, downloaded without being liked, or both — and there is still
 * exactly one file per track.
 *
 * <p>Persistence is a small JSON document written atomically. A library of
 * hundreds of tracks is far below the point where a database would help, and
 * staying on plain files keeps the storage semantics identical to the rest of
 * the app (see {@code FileLocalMediaStore}).
 *
 * <p>All writes happen off the UI thread: callers hand in a directory and this
 * class performs its I/O on its own single executor, publishing the resulting
 * state back on the main thread.
 */
final class Library {
    /** How many tracks are remembered as recently played. */
    private static final int RECENT_LIMIT = 20;
    private static final String FILE_NAME = "library.json";
    /**
     * Field separator inside a persisted record.
     *
     * <p>Deliberately a printable character that can never appear in a provider
     * or a provider track id. A control character (U+001F and friends) would be
     * silently eaten by {@code String.trim()}, corrupting every record.
     */
    private static final char SEPARATOR = '|';

    interface Observer { void onLibraryChanged(); }

    private final File file;
    private final Object lock = new Object();
    /** Insertion-ordered so listings are deterministic. */
    private final LinkedHashSet<TrackKey> liked = new LinkedHashSet<>();
    private final LinkedHashSet<TrackKey> recent = new LinkedHashSet<>();
    /**
     * Whole albums and playlists the user kept.
     *
     * <p>Insertion-ordered for the same reason as {@link #liked}: a list the
     * user saved is a position in their library, not a set to be re-sorted.
     */
    private final java.util.LinkedHashMap<String, SavedCollection> collections =
            new java.util.LinkedHashMap<>();
    private volatile Observer observer;
    private volatile boolean loaded;
    /** Bumped by every change to membership or labels; see {@link #revision()}. */
    private volatile int revision;

    Library(File directory) {
        this.file = new File(directory, FILE_NAME);
    }

    void setObserver(Observer observer) { this.observer = observer; }

    // ------------------------------------------------------------ membership

    boolean isLiked(TrackKey key) {
        if (key == null) return false;
        synchronized (lock) { return liked.contains(key); }
    }

    boolean isLiked(MediaTrack track) { return isLiked(TrackKey.of(track)); }

    /**
     * Adds or removes L1K3D membership for a track.
     *
     * @return {@code true} when the track is liked afterwards.
     */
    boolean setLiked(MediaTrack track, boolean value) {
        TrackKey key = TrackKey.of(track);
        if (key == null) return false;
        boolean changed;
        synchronized (lock) {
            changed = value ? liked.add(key) : liked.remove(key);
            // Same bookkeeping as toggleLiked, or a programmatic like would lose
            // everything L1K3D needs to render the member after a restart.
            if (changed && value) {
                remember(key, track);
            } else if (changed) {
                forget(key);
            }
        }
        if (changed) {
            // Durable: this is an explicit user action and must survive the process.
            persistNow();
            notifyChanged();
        }
        return value;
    }

    /** Toggles L1K3D membership, returning the resulting state. */
    boolean toggleLiked(MediaTrack track) {
        TrackKey key = TrackKey.of(track);
        if (key == null) return false;
        boolean nowLiked;
        synchronized (lock) {
            nowLiked = !liked.contains(key);
            if (nowLiked) {
                liked.add(key);
                remember(key, track);
            } else {
                liked.remove(key);
                forget(key);
            }
        }
        // Durable, unlike {@link #markPlayed}: a like is a decision the user made, and
        // an asynchronous write loses it whenever the process dies before the writer
        // thread runs — which is exactly what happens when the user likes a track and
        // immediately swipes the app away.
        persistNow();
        notifyChanged();
        return nowLiked;
    }

    /**
     * Keeps what L1K3D needs to render a member that nothing else knows about.
     *
     * <p>Membership is an identity, and an identity has no cover, no title and no
     * playable source. After a restart the only real track objects left are the ones in
     * the queue, so every member that is not playing is a row synthesised from the
     * library alone — and a row with no remembered cover asks for nothing and shows the
     * placeholder for ever. What is kept here is therefore exactly what a row cannot
     * derive from the key: a label to read, a cover to ask for, a URL to play from.
     *
     * <p>Blank values are not stored, so "unknown" stays unknown instead of becoming an
     * empty string that is then asked for and never resolves.
     */
    private boolean remember(TrackKey key, MediaTrack track) {
        if (track == null) return false;
        boolean changed = false;
        if (track.title != null && !track.title.trim().isEmpty()) {
            String previous = labels.put(key, track.title);
            if (!track.title.equals(previous)) changed = true;
        }
        if (track.thumbnail != null && !track.thumbnail.trim().isEmpty()) {
            String previous = thumbnails.put(key, track.thumbnail.trim());
            if (!track.thumbnail.trim().equals(previous)) changed = true;
        }
        if (track.providerUrl != null && !track.providerUrl.trim().isEmpty()) {
            String previous = sources.put(key, track.providerUrl.trim());
            if (!track.providerUrl.trim().equals(previous)) changed = true;
        }
        // La duración también es de las cosas que una fila no puede sacar de la
        // clave. Sin esto sólo vivía en memoria, mientras el proveedor la traía, y
        // al reiniciar el proceso una descargada volvía a ser una identidad sin
        // duración: el total del reproductor caía a "desconocido" y la barra se
        // quedaba quieta en una canción que sí estaba sonando. Es el mismo motivo
        // que la portada, y por eso se guarda igual que la portada.
        if (track.durationMs > 0L) {
            Long previous = durations.put(key, track.durationMs);
            if (previous == null || previous.longValue() != track.durationMs) changed = true;
        }
        // El artista es lo mismo que la portada y la duración: una fila
        // reconstruida a partir de la identidad no puede sacarlo de ningún sitio,
        // y sin él la lista vuelve sin nombre de artista después de un reinicio.
        String rememberedArtist = (track.artist == null || track.artist.trim().isEmpty())
                ? (track.channel == null ? "" : track.channel.trim())
                : track.artist.trim();
        if (!rememberedArtist.isEmpty()) {
            String previous = artists.put(key, rememberedArtist);
            if (!rememberedArtist.equals(previous)) changed = true;
        }
        String rememberedAlbum = track.album == null ? "" : track.album.trim();
        if (!rememberedAlbum.isEmpty()) {
            String previous = albums.put(key, rememberedAlbum);
            if (!rememberedAlbum.equals(previous)) changed = true;
        }
        return changed;
    }

    /**
     * Keeps what the provider has just taught us about a member.
     *
     * <p>Asynchronous on purpose, unlike a like: this is learnable data about a
     * decision the user already made, not the decision itself, so losing the last few
     * writes costs one more provider round trip and nothing else.
     *
     * @return whether there was anything to learn
     */
    boolean learnMetadata(TrackKey key, MediaTrack track) {
        if (key == null || track == null || !isLiked(key)) return false;
        boolean changed;
        synchronized (lock) {
            changed = remember(key, track);
            if (changed) revision++;
        }
        if (changed) persistAsync();
        return true;
    }

    /** Drops everything remembered about an identity that is no longer a member. */
    private void forget(TrackKey key) {
        labels.remove(key);
        thumbnails.remove(key);
        sources.remove(key);
        durations.remove(key);
        artists.remove(key);
        albums.remove(key);
    }

    /** Number of L1K3D members. */
    int likedCount() {
        synchronized (lock) { return liked.size(); }
    }

    /** Whether L1K3D holds any track. */
    boolean isEmpty() {
        synchronized (lock) { return liked.isEmpty(); }
    }

    /** Every liked identity, in insertion order. */
    List<TrackKey> likedKeys() {
        synchronized (lock) { return new ArrayList<>(liked); }
    }

    /**
     * How many times L1K3D has changed.
     *
     * <p>A number, not an event, because the question a screen asks is "is what I am
     * showing still true?" and not "did something happen?": a revision lets a screen
     * that re-renders on a timer skip the work that would rebuild the same list twice
     * a second. It is the same trick {@link PlaybackSession#downloadsRevision()} plays
     * for downloads.
     */
    int revision() { return revision; }

    // --------------------------------------------------------- collections

    /** Whether this whole album or playlist is currently kept in L1K3D. */
    boolean isCollectionSaved(SavedCollection collection) {
        if (collection == null || collection.id.isEmpty()) return false;
        synchronized (lock) { return collections.containsKey(collection.key()); }
    }

    /** Every kept album and playlist, in the order they were saved. */
    List<SavedCollection> savedCollections() {
        synchronized (lock) { return new ArrayList<>(collections.values()); }
    }

    /**
     * Adds, updates or removes a whole-list membership.
     *
     * <p>Unlike a track like, this is metadata the user can improve by opening
     * the list: the provider may return a better title or cover than the search
     * result carried. Updating an already-saved list is therefore allowed, but
     * only a real change is persisted and announced.
     *
     * @return {@code true} when the library actually changed
     */
    boolean setCollectionSaved(SavedCollection collection, boolean saved) {
        if (collection == null || collection.id.isEmpty()) return false;
        boolean changed;
        synchronized (lock) {
            if (saved) {
                SavedCollection previous = collections.get(collection.key());
                changed = !collection.equals(previous);
                if (changed) collections.put(collection.key(), collection);
            } else {
                changed = collections.remove(collection.key()) != null;
            }
        }
        if (changed) {
            persistNow();
            notifyChanged();
        }
        return changed;
    }

    // -------------------------------------------------------------- recents

    /** Records that a track was played, most recent first. */
    void markPlayed(TrackKey key) {
        if (key == null) return;
        synchronized (lock) {
            recent.remove(key);
            recent.add(key);
            while (recent.size() > RECENT_LIMIT) {
                TrackKey oldest = recent.iterator().next();
                recent.remove(oldest);
            }
        }
        persistAsync();
    }

    boolean wasPlayedRecently(TrackKey key) {
        if (key == null) return false;
        synchronized (lock) { return recent.contains(key); }
    }

    /**
     * Recently played identities, newest first.
     *
     * <p>{@code recent} is insertion-ordered so eviction can drop the oldest
     * cheaply; the caller-facing view is reversed because "what did I just hear"
     * reads newest-first.
     */
    List<TrackKey> recentlyPlayed() {
        synchronized (lock) {
            List<TrackKey> newestFirst = new ArrayList<>(recent);
            java.util.Collections.reverse(newestFirst);
            return newestFirst;
        }
    }

    /**
     * Every remembered identity: L1K3D plus recents.
     *
     * <p>Used to keep a recommendation from replaying something the user just
     * heard or already owns.
     */
    Set<TrackKey> knownIdentities() {
        synchronized (lock) {
            Set<TrackKey> all = new LinkedHashSet<>(liked);
            all.addAll(recent);
            return all;
        }
    }

    // ----------------------------------------------------------- persistence

    /** Reads the library from disk. Safe to call more than once. */
    void load() {
        boolean changed = false;
        synchronized (lock) {
            if (loaded) return;
            loaded = true;
            try {
                if (file.isFile()) parse(readAll(file));
            } catch (Exception unreadable) {
                // A corrupt library must not break the app: start empty rather
                // than crash. The next write repairs the file.
                android.util.Log.w("Tunefold", "library unreadable: " + unreadable);
            }
            changed = !liked.isEmpty() || !labels.isEmpty() || !collections.isEmpty();
        }
        // Membership arrived from disk after the screen had already drawn an empty
        // L1K3D; without this the revision would still read "never changed" and the
        // first render of the real library would be skipped.
        if (changed) revision++;
    }

    /**
     * Parses the on-disk representation into the in-memory sets.
     *
     * <p>Format: one record per line, {@code <kind>|<provider>|<id>|<value…>}, where
     * the leading letter says what the record is:
     *
     * <ul>
     *   <li>{@code l} — L1K3D membership, with an optional label running to the end
     *       of the line;</li>
     *   <li>{@code t} — the cover URL remembered for a member;</li>
     *   <li>{@code u} — the provider URL remembered for a member;</li>
     *   <li>{@code d} — the duration in ms remembered for a member;</li>
     *   <li>{@code r} — a recently-played entry.</li>
     * </ul>
     *
     * <p>{@code t} and {@code u} are separate records rather than extra fields on
     * {@code l} precisely because the label owns the rest of its line: a title may
     * contain the separator, so anything appended after it would be indistinguishable
     * from part of the title in a file written before these records existed.
     *
     * <p>Unparseable lines are ignored rather than fatal, so one bad record cannot cost
     * the user their whole library.
     */
    private void parse(String text) {
        java.util.LinkedHashMap<String, CollectionDraft> drafts =
                new java.util.LinkedHashMap<>();
        for (String line : text.split("\n")) {
            // No trim(): the separator and the id must survive verbatim.
            if (line.length() < 4 || line.charAt(1) != SEPARATOR) continue;
            char kind = line.charAt(0);
            String rest = line.substring(2);
            int separator = rest.indexOf(SEPARATOR);
            if (separator <= 0 || separator == rest.length() - 1) continue;
            // Fields are: provider, id, then an optional label that runs to the end
            // of the line. The id must be bounded by the next separator, otherwise a
            // label silently becomes part of the identity.
            String provider = rest.substring(0, separator);
            int idEnd = rest.indexOf(SEPARATOR, separator + 1);
            String id = idEnd < 0 ? rest.substring(separator + 1)
                    : rest.substring(separator + 1, idEnd);
            if (provider.isEmpty() || id.isEmpty()) continue;
            TrackKey key = TrackKey.of(provider, id);
            if (key == null) continue;
            String value = idEnd < 0 || idEnd == rest.length() - 1
                    ? "" : rest.substring(idEnd + 1);
            if (kind == 'l') {
                liked.add(key);
                if (!value.isEmpty()) labels.put(key, value);
            } else if (kind == 't') {
                if (!value.isEmpty()) thumbnails.put(key, value);
            } else if (kind == 'u') {
                if (!value.isEmpty()) sources.put(key, value);
            } else if (kind == 'd') {
                // Un número, no un texto: cualquier cosa que no sea un entero
                // positivo se considera desconocido en lugar de convertirse en 0,
                // porque un 0 es un total que la app afirmaría y no sabe.
                if (!value.isEmpty()) {
                    try {
                        long ms = Long.parseLong(value.trim());
                        if (ms > 0L) durations.put(key, ms);
                    } catch (NumberFormatException notANumber) {
                        // Registro ilegible: se ignora, como cualquier otro.
                    }
                }
            } else if (kind == 'a') {
                if (!value.isEmpty()) artists.put(key, value.trim());
            } else if (kind == 'b') {
                if (!value.isEmpty()) albums.put(key, value.trim());
            } else if (kind == 'r') {
                recent.add(key);
            } else if (kind == 's' || kind == 'n' || kind == 'o'
                    || kind == 'p' || kind == 'c') {
                String collectionKey = provider + SEPARATOR + id;
                CollectionDraft draft = drafts.get(collectionKey);
                if (draft == null) {
                    draft = new CollectionDraft();
                    drafts.put(collectionKey, draft);
                }
                if (kind == 's') {
                    // The membership record is what makes the following fields
                    // matter; fields are tolerated in any order because a save
                    // rewrites the whole block and older files may not agree.
                    draft.saved = true;
                } else if (!value.isEmpty()) {
                    if (kind == 'n') draft.title = value;
                    else if (kind == 'o') draft.owner = value;
                    else if (kind == 'p') draft.thumbnail = value;
                    else {
                        try {
                            int count = Integer.parseInt(value.trim());
                            if (count > 0) draft.trackCount = count;
                        } catch (NumberFormatException notANumber) {
                            // A list without a known length is still a list.
                        }
                    }
                }
            }
        }
        for (java.util.Map.Entry<String, CollectionDraft> entry : drafts.entrySet()) {
            CollectionDraft draft = entry.getValue();
            if (!draft.saved) continue;
            String collectionKey = entry.getKey();
            int split = collectionKey.indexOf(SEPARATOR);
            if (split <= 0) continue;
            String provider = collectionKey.substring(0, split);
            String id = collectionKey.substring(split + 1);
            SavedCollection.Kind collectionKind = "Playlist".equals(provider)
                    ? SavedCollection.Kind.PLAYLIST : SavedCollection.Kind.ALBUM;
            collections.put(collectionKey, new SavedCollection(collectionKind, id,
                    draft.title, draft.owner, draft.thumbnail, draft.trackCount));
        }
        // Cover and source records describe members, and only members are ever
        // described. Dropping the orphans after the fact — rather than while parsing —
        // keeps the rule independent of the order the records happen to be written in.
        dropUnremembered(thumbnails);
        dropUnremembered(sources);
        durations.keySet().removeIf(key -> !liked.contains(key));
        dropUnremembered(artists);
        dropUnremembered(albums);
    }

    /** Fields collected for one saved list, in any record order. */
    private static final class CollectionDraft {
        boolean saved;
        String title;
        String owner;
        String thumbnail;
        int trackCount = -1;
    }

    /** Forgets a remembered field whose identity is not a member any more. */
    private void dropUnremembered(java.util.Map<TrackKey, String> fields) {
        fields.keySet().removeIf(key -> !liked.contains(key));
    }

    private void persist() { writeAtomically(serialize()); }

    /**
     * Persists off the UI thread, for high-frequency bookkeeping.
     *
     * <p>Used by {@link #markPlayed}, which fires on every track change. Losing the
     * last few recents costs the user nothing, so this stays asynchronous and
     * coalescing rather than blocking a track change for a disk write.
     */
    private void persistAsync() {
        final String text = serialize();
        WRITES.execute(() -> writeAtomically(text));
    }

    /**
     * Persists before returning, for user decisions.
     *
     * <p>The document is one short line per track, so the write is a few hundred bytes
     * plus an {@code fsync} — cheap enough to sit behind a tap, and the only way a
     * like is guaranteed to still be there after the process dies.
     *
     * <p>Runs on the caller's thread on purpose: callers are the main thread, and the
     * whole library is far too small for the latency to be worth the risk of losing
     * the write.
     */
    private void persistNow() { persist(); }

    /**
     * Test hook: blocks until every queued write has reached the disk.
     *
     * <p>Writes are asynchronous by design so a like never blocks the UI, which
     * means a test cannot assert on the file immediately after toggling. The
     * wait is submitted to the same single-threaded executor, so it can only run
     * after all previously queued writes.
     */
    void awaitWritesForTest() {
        final java.util.concurrent.CountDownLatch done =
                new java.util.concurrent.CountDownLatch(1);
        WRITES.execute(done::countDown);
        try {
            done.await(10, java.util.concurrent.TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private static final java.util.concurrent.ExecutorService WRITES =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                Thread thread = new Thread(r, "tunefold-library");
                thread.setDaemon(true);
                return thread;
            });

    /** Writes via a temporary file and a rename so a crash cannot truncate it. */
    private void writeAtomically(String text) {
        File parent = file.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs()) return;
        File temporary = new File(parent, file.getName() + ".part");
        try {
            try (FileOutputStream output = new FileOutputStream(temporary)) {
                output.write(text.getBytes(StandardCharsets.UTF_8));
                output.getFD().sync();
            }
            if (!temporary.renameTo(file)) {
                // renameTo will not overwrite on some filesystems.
                file.delete();
                if (!temporary.renameTo(file)) return;
            }
        } catch (Exception failure) {
            android.util.Log.w("Tunefold", "library save failed: " + failure);
            temporary.delete();
        }
    }

    private static String readAll(File source) throws IOException {
        byte[] bytes = new byte[(int) Math.min(source.length(), 4L * 1024 * 1024)];
        try (FileInputStream input = new FileInputStream(source)) {
            int offset = 0;
            while (offset < bytes.length) {
                int count = input.read(bytes, offset, bytes.length - offset);
                if (count < 0) break;
                offset += count;
            }
            return new String(bytes, 0, offset, StandardCharsets.UTF_8);
        }
    }

    private void notifyChanged() {
        revision++;
        Observer current = observer;
        if (current == null) return;
        MAIN.post(current::onLibraryChanged);
    }

    private static final android.os.Handler MAIN =
            new android.os.Handler(android.os.Looper.getMainLooper());

    /** Test hook: replaces the in-memory state. */
    void restoreForTest(List<TrackKey> likedKeys, List<TrackKey> recentKeys) {
        synchronized (lock) {
            liked.clear();
            recent.clear();
            labels.clear();
            thumbnails.clear();
            sources.clear();
            durations.clear();
            artists.clear();
            albums.clear();
            collections.clear();
            liked.addAll(likedKeys);
            recent.addAll(recentKeys);
            loaded = true;
        }
        revision++;
    }

    /** The persisted representation; the single writer and parser agree on it. */
    /** Display label per liked identity; empty for files written before this. */
    private final java.util.Map<TrackKey, String> labels = new java.util.HashMap<>();
    /** Cover URL per liked identity, so a member that is not playing still has a cover. */
    private final java.util.Map<TrackKey, String> thumbnails = new java.util.HashMap<>();
    /** Provider URL per liked identity, so a member that is not playing is still playable. */
    private final java.util.Map<TrackKey, String> sources = new java.util.HashMap<>();

    /**
     * Duración en ms recordada por identidad, o la ausencia de ella.
     *
     * <p>Un mapa de {@code Long} y no de {@code String} porque el valor es un número,
     * y un número guardado como texto acaba impreso como un {@code 0} el día que
     * quien lo lee lo parsee mal.
     */
    private final java.util.Map<TrackKey, Long> durations = new java.util.HashMap<>();
    /** Artist (or channel) remembered per liked identity. */
    private final java.util.Map<TrackKey, String> artists = new java.util.HashMap<>();
    private final java.util.Map<TrackKey, String> albums = new java.util.HashMap<>();

    /**
     * One-line title.
     *
     * <p>Records are newline-delimited, so a line break in a title would forge a
     * second record. Separators need no escaping: the label is the last field and
     * is read to the end of the line.
     */
    private static String oneLine(String value) {
        return value.replace("\r\n", " ").replace('\n', ' ').replace('\r', ' ');
    }

    /**
     * Duración recordada para una identidad, en ms, o {@code -1} si no se sabe.
     *
     * <p>Es lo que permite que una descargada siga con su tiempo después de un
     * reinicio, cuando ya no queda ningún objeto de pista en memoria y la única
     * identidad que sobrevive es la clave.
     */
    long durationFor(TrackKey key) {
        if (key == null) return -1L;
        synchronized (lock) {
            Long known = durations.get(key);
            return known == null ? -1L : known;
        }
    }

    /** Label remembered for a liked identity, or {@code null} when unknown. */
    String labelFor(TrackKey key) {
        if (key == null) return null;
        synchronized (lock) { return labels.get(key); }
    }

    /**
     * Cover URL remembered for a liked identity, or {@code null} when unknown.
     *
     * <p>This is what turns an L1K3D row from a grey square into a cover after a
     * restart: identity alone cannot be drawn, and the session has no track object for
     * a member that is not playing.
     */
    String thumbnailFor(TrackKey key) {
        if (key == null) return null;
        synchronized (lock) { return thumbnails.get(key); }
    }

    /**
     * Provider URL remembered for a liked identity, or {@code null} when unknown.
     *
     * <p>What makes a member that nothing else knows about playable: resolution needs
     * provider metadata, and the only thing that survives the process is what this
     * library kept.
     */
    String sourceFor(TrackKey key) {
        if (key == null) return null;
        synchronized (lock) { return sources.get(key); }
    }

    /** Artist remembered for a liked identity, or {@code null} when unknown. */
    String artistFor(TrackKey key) {
        if (key == null) return null;
        synchronized (lock) { return artists.get(key); }
    }

    /** Album remembered for a liked identity, or {@code null} when unknown. */
    String albumFor(TrackKey key) {
        if (key == null) return null;
        synchronized (lock) { return albums.get(key); }
    }

    String serialize() {
        StringBuilder text = new StringBuilder();
        synchronized (lock) {
            for (TrackKey key : liked) {
                text.append('l').append(SEPARATOR).append(key.provider()).append(SEPARATOR)
                        .append(key.providerTrackId());
                String label = labels.get(key);
                // Escaped, so a separator or newline in a title cannot corrupt
                // the record. Files written before this simply have no field.
                if (label != null && !label.isEmpty()) {
                    text.append(SEPARATOR).append(oneLine(label));
                }
                text.append('\n');
                // Written as their own records, in membership order, so the document
                // stays deterministic and so a file written before they existed keeps
                // parsing exactly as it did.
                appendField(text, 't', key, thumbnails.get(key));
                appendField(text, 'u', key, sources.get(key));
                Long duration = durations.get(key);
                if (duration != null && duration > 0L) {
                    text.append('d').append(SEPARATOR).append(key.provider())
                            .append(SEPARATOR).append(key.providerTrackId())
                            .append(SEPARATOR).append(duration).append('\n');
                }
                appendField(text, 'a', key, artists.get(key));
                appendField(text, 'b', key, albums.get(key));
            }
            for (SavedCollection collection : collections.values()) {
                text.append('s').append(SEPARATOR).append(collection.storageProvider())
                        .append(SEPARATOR).append(collection.id).append('\n');
                appendCollectionField(text, 'n', collection, collection.title);
                appendCollectionField(text, 'o', collection, collection.owner);
                appendCollectionField(text, 'p', collection, collection.thumbnail);
                if (collection.trackCount > 0) {
                    text.append('c').append(SEPARATOR).append(collection.storageProvider())
                            .append(SEPARATOR).append(collection.id).append(SEPARATOR)
                            .append(collection.trackCount).append('\n');
                }
            }
            for (TrackKey key : recent) {
                text.append('r').append(SEPARATOR).append(key.provider()).append(SEPARATOR)
                        .append(key.providerTrackId()).append('\n');
            }
        }
        return text.toString();
    }

    /** One whole-line record, or nothing at all when the value is unknown. */
    private static void appendField(StringBuilder text, char kind, TrackKey key, String value) {
        if (value == null || value.isEmpty()) return;
        text.append(kind).append(SEPARATOR).append(key.provider()).append(SEPARATOR)
                .append(key.providerTrackId()).append(SEPARATOR)
                .append(oneLine(value)).append('\n');
    }

    private static void appendCollectionField(StringBuilder text, char kind,
            SavedCollection collection, String value) {
        if (value == null || value.isEmpty()) return;
        text.append(kind).append(SEPARATOR).append(collection.storageProvider())
                .append(SEPARATOR).append(collection.id).append(SEPARATOR)
                .append(oneLine(value)).append('\n');
    }

    /** Test hook: parses a serialized representation into a fresh library. */
    void loadFromForTest(String text) {
        synchronized (lock) {
            liked.clear();
            recent.clear();
            labels.clear();
            thumbnails.clear();
            sources.clear();
            durations.clear();
            artists.clear();
            albums.clear();
            collections.clear();
            loaded = true;
            // Delegates to the one parser so tests cannot drift from disk.
            parse(text);
        }
    }

}