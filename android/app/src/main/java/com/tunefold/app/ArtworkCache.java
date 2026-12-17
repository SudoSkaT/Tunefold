package com.tunefold.app;

import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.Map;

/** Bounded image-only cache. Runs on ProviderRegistry's artwork executor, never the decoder. */
final class ArtworkCache {
    private static final long MAX_BYTES = 128L * 1024L * 1024L;
    private static final long MAX_IMAGE_BYTES = 10L * 1024L * 1024L;
    private static final long TTL_MS = 30L * 24L * 60L * 60L * 1000L;
    /**
     * Decoded covers kept in memory.
     *
     * <p>Two, not more: a decoded cover is the largest bitmap in the app (~1.6 MB
     * at the Now Playing size), and the case this exists for is a recreated
     * Activity or a rotation re-reading the same file, where one entry would
     * already cover it.
     */
    private static final int MEMORY_SLOTS = 2;
    /**
     * Bytes of decoded <b>thumbnails</b> kept in memory.
     *
     * <p>A list row draws at 48dp, which on a 3x screen is a 144² bitmap: about
     * 83 KB. A screenful is eight of them, and a flick through a list is dozens, so a
     * two-slot cache sized for the player's 640² cover would decode every row again
     * on every pass — the same file, over and over, from disk.
     *
     * <p>4 MB is about fifty thumbnails, which is several screens of scrolling plus
     * the rows the user is likely to come back to, and it is a byte budget rather
     * than a count so the bound holds on any density: at 1x a thumbnail is nine
     * times smaller and the cache simply holds more of them.
     */
    private static final long MEMORY_THUMB_BYTES = 4L * 1024L * 1024L;
    /** Side at or above which a cover is "the big one" and gets its own slots. */
    private static final int BIG_SIDE_PX = 256;
    /** Source dimensions remembered so a source-limited cover still counts as a hit. */
    private static final int SOURCE_SIDE_LIMIT = 512;

    private final File directory;
    /** The player's covers: few, large, and re-read after every rotation. */
    private final DecodedMemory big = new DecodedMemory(MEMORY_SLOTS, Long.MAX_VALUE);
    /** List covers: many, small, bounded by bytes rather than by count. */
    private final DecodedMemory thumbs = new DecodedMemory(0, MEMORY_THUMB_BYTES);
    private final LinkedHashMap<String, Integer> sourceSides =
            new LinkedHashMap<>(16, 0.75f, true);

    /**
     * Decoded bitmaps, insertion-ordered, trimmed by whichever bound applies.
     *
     * <p>Never {@code recycle()}s what it drops: a view may still be drawing the
     * bitmap it was handed, and a recycled bitmap drawn later is a hard crash. The
     * garbage collector is the thing that reclaims them.
     */
    private static final class DecodedMemory {
        private final int slots;
        private final long bytes;
        private long used;
        private final LinkedHashMap<String, android.graphics.Bitmap> entries =
                new LinkedHashMap<String, android.graphics.Bitmap>(16, 0.75f, true);

        DecodedMemory(int slots, long bytes) {
            this.slots = slots;
            this.bytes = bytes;
        }

        synchronized android.graphics.Bitmap get(String identity) {
            return identity == null ? null : entries.get(identity);
        }

        synchronized void put(String identity, android.graphics.Bitmap bitmap) {
            if (identity == null || bitmap == null) return;
            android.graphics.Bitmap previous = entries.put(identity, bitmap);
            if (previous != null) used -= byteSize(previous);
            used += byteSize(bitmap);
            trim();
        }

        synchronized void clear() {
            entries.clear();
            used = 0;
        }

        synchronized int size() { return entries.size(); }

        private void trim() {
            java.util.Iterator<Map.Entry<String, android.graphics.Bitmap>> it =
                    entries.entrySet().iterator();
            // `slots == 0` means "unbounded by count, bounded by bytes": the
            // count check only applies when slots were configured. The previous
            // condition (`size > 0` when slots == 0) evicted every thumbnail
            // on every insert, so the thumbnail cache never held anything and
            // every row decoded from disk on every pass.
            while (it.hasNext()
                    && ((slots > 0 && entries.size() > slots) || used > bytes)) {
                Map.Entry<String, android.graphics.Bitmap> eldest = it.next();
                used -= byteSize(eldest.getValue());
                it.remove();
            }
        }

        private static long byteSize(android.graphics.Bitmap bitmap) {
            return (long) bitmap.getWidth() * bitmap.getHeight() * 4L;
        }
    }

    ArtworkCache(File directory) {
        this.directory = directory;
    }

    /** A decoded cover already in memory for {@code identity}, or {@code null}. */
    android.graphics.Bitmap memoryHit(String identity) {
        android.graphics.Bitmap hit = big.get(identity);
        return hit != null ? hit : thumbs.get(identity);
    }

    /** Longest side of the original image for {@code identity}, or zero if unknown. */
    synchronized int sourceSide(String identity) {
        Integer side = sourceSides.get(identity);
        return side == null ? 0 : side;
    }

    /**
     * Remembers {@code bitmap} for {@code identity}, evicting by whichever bound fits
     * its size.
     *
     * <p>Classified by the bitmap itself rather than by who asked for it, so a cover
     * decoded small and a cover decoded large cannot end up fighting over the same
     * slots and evicting each other.
     */
    synchronized void rememberDecoded(String identity, android.graphics.Bitmap bitmap,
                                      int sourceSide) {
        if (identity == null || bitmap == null) return;
        if (Math.max(bitmap.getWidth(), bitmap.getHeight()) >= BIG_SIDE_PX) {
            big.put(identity, bitmap);
        } else {
            thumbs.put(identity, bitmap);
        }
        if (sourceSide > 0) {
            sourceSides.put(identity, sourceSide);
            while (sourceSides.size() > SOURCE_SIDE_LIMIT) {
                java.util.Iterator<String> oldest = sourceSides.keySet().iterator();
                if (!oldest.hasNext()) break;
                oldest.next();
                oldest.remove();
            }
        }
    }

    /** Decoded thumbnails currently held, for the memory assertions. */
    int thumbnailCount() { return thumbs.size(); }

    /** Decoded player covers currently held. */
    int coverCount() { return big.size(); }

    /** Drops every decoded bitmap; called when the screen goes away. */
    synchronized void forgetDecoded() {
        big.clear();
        thumbs.clear();
        sourceSides.clear();
    }

    File getOrDownload(String reference) {
        if (reference == null || !(reference.startsWith("https://") || reference.startsWith("http://"))) {
            return null;
        }
        File target = new File(directory, digest(reference) + ".image");
        if (target.isFile() && target.length() > 0 && target.length() <= MAX_IMAGE_BYTES
                && System.currentTimeMillis() - target.lastModified() <= TTL_MS) {
            android.util.Log.d("TunefoldPerf", "event=artwork_disk_hit");
            // Touch the file at most once an hour: updating mtime on every hit
            // turned a cache lookup into a disk write on every scroll.
            if (System.currentTimeMillis() - target.lastModified() >= 3_600_000L) {
                target.setLastModified(System.currentTimeMillis());
            }
            return target;
        }
        target.delete();
        for (int attempt = 0; attempt < 2; attempt++) {
            HttpURLConnection connection = null;
            File temporary = new File(directory, target.getName() + ".part");
            try {
                if (!directory.isDirectory() && !directory.mkdirs()) return null;
                connection = (HttpURLConnection) new URL(reference).openConnection();
                connection.setConnectTimeout(10_000);
                connection.setReadTimeout(10_000);
                connection.setInstanceFollowRedirects(true);
                connection.setRequestProperty("User-Agent", "Tunefold/0.1 artwork-cache");
                int status = connection.getResponseCode();
                String type = connection.getContentType();
                if (status < 200 || status >= 300 || type == null || !type.toLowerCase().startsWith("image/")) {
                    return null;
                }
                long declaredLength = connection.getContentLengthLong();
                if (declaredLength > MAX_IMAGE_BYTES) return null;
                long total = 0;
                try (InputStream input = connection.getInputStream();
                     FileOutputStream output = new FileOutputStream(temporary)) {
                    byte[] buffer = new byte[16 * 1024];
                    int count;
                    while ((count = input.read(buffer)) != -1) {
                        total += count;
                        if (total > MAX_IMAGE_BYTES) return null;
                        output.write(buffer, 0, count);
                    }
                    output.getFD().sync();
                }
                if (total == 0 || !temporary.renameTo(target)) return null;
                evictOldFiles();
                android.util.Log.d("TunefoldPerf", "event=artwork_download_ok attempt=" + (attempt + 1));
                return target;
            } catch (Exception failure) {
                Log.d("TunefoldCache", "Artwork fetch failed: " + failure.getClass().getSimpleName());
                if (attempt == 1) return null;
            } finally {
                if (connection != null) connection.disconnect();
                temporary.delete();
            }
        }
        return null;
    }

    private void evictOldFiles() {
        File[] files = directory.listFiles(file -> file.isFile() && file.getName().endsWith(".image"));
        if (files == null) return;
        Arrays.sort(files, Comparator.comparingLong(File::lastModified));
        long total = 0;
        for (File file : files) total += file.length();
        for (File file : files) {
            if (total <= MAX_BYTES) break;
            total -= file.length();
            file.delete();
        }
    }

    private static final char[] HEX = "0123456789abcdef".toCharArray();

    private static String digest(String value) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            char[] result = new char[hash.length * 2];
            for (int i = 0; i < hash.length; i++) {
                int b = hash[i] & 0xff;
                result[i * 2] = HEX[b >>> 4];
                result[i * 2 + 1] = HEX[b & 0x0f];
            }
            return new String(result);
        } catch (Exception impossible) {
            throw new IllegalStateException("SHA-256 unavailable", impossible);
        }
    }
}
