package io.siggi.togethertunes.ingest;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Semaphore;

/**
 * Cover thumbnails ({@code docs/library-and-ingest.md#cover-thumbnails}): next to a media version's
 * {@code cover.jpg} (up to {@value IngestPipeline#COVER_MAX} px a side) a small
 * {@value #FILE}, at most {@value #MAX} px on its longest side (never upscaled), for covers shown
 * small (list rows, the queue, the player bar). It belongs to its version like the cover: undo
 * hard-links it along with the version's other files, and version clean-up, purge and delete record
 * remove it with them.
 *
 * <p>Ingest makes it in the work directory before a version with a cover is published
 * ({@link #make}). A version published before thumbnails existed gets one the first time it is
 * asked for ({@link #ensure}, from {@code GET /media/…/cover-thumb.jpg}), so there is no backfill
 * pass. The input is only ever the version's own {@code cover.jpg}, which ingest wrote itself. At
 * most {@value #CONCURRENCY} are made at once (a list asks for many at a time); concurrent requests
 * for one version share one ffmpeg run, and a cover that couldn't be made into a thumbnail isn't
 * tried again until the next restart. Nothing here ever fails a job: without a thumbnail, the
 * full cover is served instead.
 */
public final class CoverThumbs {
    private static final System.Logger LOG = System.getLogger(CoverThumbs.class.getName());

    /** The thumbnail's file name in a version directory. */
    public static final String FILE = "cover-thumb.jpg";
    /** Longest side of a thumbnail, in pixels (sharp at ~48 CSS px on 3x screens). */
    public static final int MAX = 200;
    /** How many thumbnails are made at once on demand. */
    static final int CONCURRENCY = 2;
    /** Limit of one ffmpeg run (a 1200 px JPEG takes a few dozen ms). */
    static final Duration TIMEOUT = Duration.ofSeconds(30);

    private final Tools tools;
    private final Semaphore slots = new Semaphore(CONCURRENCY);
    private final ConcurrentHashMap<Path, CompletableFuture<Boolean>> running = new ConcurrentHashMap<>();
    private final Set<Path> failed = ConcurrentHashMap.newKeySet();

    /** @param tools ffmpeg; without it no thumbnails are made (the full covers are served) */
    public CoverThumbs(Tools tools) {
        this.tools = tools;
    }

    /** ffmpeg arguments that write {@code out} from {@code cover}. */
    static List<String> args(Path cover, Path out) {
        return List.of("-y", "-i", cover.toString(), "-map", "0:v:0", "-frames:v", "1",
                "-vf", "scale=w='min(" + MAX + ",iw)':h='min(" + MAX + ",ih)'"
                        + ":force_original_aspect_ratio=decrease:flags=lanczos",
                "-q:v", "5", "-update", "1", "-f", "image2", out.toString());
    }

    /**
     * Writes {@code dir/}{@value #FILE} from {@code dir/cover.jpg} (through a temporary file, so the
     * thumbnail appears whole or not at all). Does nothing if there is no cover.
     *
     * @return whether the thumbnail is there afterwards
     */
    public boolean make(Path dir, JobLog log) throws InterruptedException {
        Path cover = dir.resolve(IngestPipeline.COVER);
        Path thumb = dir.resolve(FILE);
        if (!Files.isRegularFile(cover, LinkOption.NOFOLLOW_LINKS)) {
            return false;
        }
        if (tools == null || !tools.hasFfmpeg()) {
            return false;
        }
        Path tmp = dir.resolve(".cover-thumb-" + UUID.randomUUID() + ".jpg");
        try {
            ToolCall call = tools.ffmpeg(args(cover, tmp)).timeout(TIMEOUT);
            if (log != null) {
                call.log(log);
            }
            call.run();
            if (!Files.isRegularFile(tmp) || Files.size(tmp) == 0) {
                throw new IOException("ffmpeg wrote no thumbnail");
            }
            try {
                Files.move(tmp, thumb, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, thumb, StandardCopyOption.REPLACE_EXISTING);
            }
            return true;
        } catch (ToolException | IOException e) {
            if (log != null) {
                log.append("[ingest] no cover thumbnail: " + e.getMessage());
            }
            LOG.log(System.Logger.Level.WARNING, "Could not make the cover thumbnail in " + dir + ": " + e.getMessage());
            return false;
        } finally {
            try {
                Files.deleteIfExists(tmp);
            } catch (IOException ignored) {
                // a leftover dot file; harmless
            }
        }
    }

    /**
     * Makes the thumbnail of a published version directory if it has a cover and no thumbnail yet
     * (on demand: see the class comment).
     *
     * @return whether the thumbnail is there now
     */
    public boolean ensure(Path dir) throws InterruptedException {
        Path thumb = dir.resolve(FILE);
        if (Files.isRegularFile(thumb, LinkOption.NOFOLLOW_LINKS)) {
            return true;
        }
        if (!Files.isRegularFile(dir.resolve(IngestPipeline.COVER), LinkOption.NOFOLLOW_LINKS)
                || failed.contains(dir) || tools == null || !tools.hasFfmpeg()) {
            return false;
        }
        CompletableFuture<Boolean> mine = new CompletableFuture<>();
        CompletableFuture<Boolean> theirs = running.putIfAbsent(dir, mine);
        if (theirs != null) {
            try {
                return theirs.get();
            } catch (ExecutionException e) {
                return false;
            }
        }
        boolean ok = false;
        try {
            if (Files.isRegularFile(thumb, LinkOption.NOFOLLOW_LINKS)) {
                ok = true;
                return true;
            }
            slots.acquire();
            try {
                ok = make(dir, null);
            } finally {
                slots.release();
            }
            if (!ok) {
                failed.add(dir);
            }
            return ok;
        } finally {
            running.remove(dir, mine);
            mine.complete(ok);
        }
    }
}
