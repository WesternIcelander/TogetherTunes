package io.siggi.togethertunes.ingest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.awt.Color;
import java.awt.image.BufferedImage;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Cover thumbnails ({@link CoverThumbs}): at most 200 px, never upscaled, made once, never fatal. */
class CoverThumbsTest {
    @TempDir
    Path dir;

    private static void cover(Path versionDir, int w, int h, Color color) throws Exception {
        Files.createDirectories(versionDir);
        BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        java.awt.Graphics2D g = img.createGraphics();
        g.setColor(color);
        g.fillRect(0, 0, w, h);
        g.dispose();
        assertTrue(ImageIO.write(img, "jpg", versionDir.resolve(IngestPipeline.COVER).toFile()));
    }

    private static BufferedImage thumb(Path versionDir) throws Exception {
        return ImageIO.read(versionDir.resolve(CoverThumbs.FILE).toFile());
    }

    private static List<String> dotFiles(Path d) throws Exception {
        try (var s = Files.list(d)) {
            return s.map(p -> p.getFileName().toString()).filter(n -> n.startsWith(".")).toList();
        }
    }

    @Test
    void scaledToAtMost200OnTheLongestSide() throws Exception {
        CoverThumbs thumbs = new CoverThumbs(CardEncoderTest.tools());
        Path wide = dir.resolve("wide");
        cover(wide, 1200, 600, Color.RED);
        assertTrue(thumbs.make(wide, new JobLog()));
        BufferedImage t = thumb(wide);
        assertEquals(200, t.getWidth());
        assertEquals(100, t.getHeight());
        int rgb = t.getRGB(100, 50);
        assertTrue(((rgb >> 16) & 0xFF) > 200 && ((rgb >> 8) & 0xFF) < 60, Integer.toHexString(rgb));
        assertTrue(Files.size(wide.resolve(CoverThumbs.FILE)) < Files.size(wide.resolve(IngestPipeline.COVER)));

        Path tall = dir.resolve("tall");
        cover(tall, 300, 1200, Color.BLUE);
        assertTrue(thumbs.make(tall, null));
        assertEquals(50, thumb(tall).getWidth());
        assertEquals(200, thumb(tall).getHeight());

        // never upscaled
        Path small = dir.resolve("small");
        cover(small, 120, 90, Color.GREEN);
        assertTrue(thumbs.make(small, null));
        assertEquals(120, thumb(small).getWidth());
        assertEquals(90, thumb(small).getHeight());
        for (Path d : List.of(wide, tall, small)) {
            assertEquals(List.of(), dotFiles(d), "no temporary files left");
        }
    }

    @Test
    void ensureMakesAMissingOneOnceAndLeavesAnExistingOne() throws Exception {
        CoverThumbs thumbs = new CoverThumbs(CardEncoderTest.tools());
        Path v = dir.resolve("v1");
        cover(v, 800, 800, Color.RED);
        // many requests at once share one ffmpeg run
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<Boolean>> all = new ArrayList<>();
            for (int i = 0; i < 8; i++) {
                all.add(pool.submit(() -> thumbs.ensure(v)));
            }
            for (Future<Boolean> f : all) {
                assertTrue(f.get());
            }
        }
        assertEquals(200, thumb(v).getWidth());
        FileTime made = Files.getLastModifiedTime(v.resolve(CoverThumbs.FILE));
        Files.setLastModifiedTime(v.resolve(CoverThumbs.FILE), FileTime.fromMillis(made.toMillis() - 60_000));
        FileTime old = Files.getLastModifiedTime(v.resolve(CoverThumbs.FILE));
        assertTrue(thumbs.ensure(v));
        assertEquals(old, Files.getLastModifiedTime(v.resolve(CoverThumbs.FILE)), "an existing one is kept");
        assertEquals(List.of(), dotFiles(v));
    }

    @Test
    void failuresAreNeverFatal() throws Exception {
        CoverThumbs thumbs = new CoverThumbs(CardEncoderTest.tools());
        // no cover: nothing to make
        Path none = dir.resolve("none");
        Files.createDirectories(none);
        assertFalse(thumbs.ensure(none));
        assertFalse(thumbs.make(none, new JobLog()));
        assertFalse(Files.exists(none.resolve(CoverThumbs.FILE)));

        // a cover ffmpeg can't read: false, logged, not tried again
        Path broken = dir.resolve("broken");
        Files.createDirectories(broken);
        Files.writeString(broken.resolve(IngestPipeline.COVER), "not a picture");
        JobLog log = new JobLog();
        assertFalse(thumbs.make(broken, log));
        assertTrue(log.tail().contains("no cover thumbnail"), log.tail());
        assertFalse(thumbs.ensure(broken));
        cover(broken, 400, 400, Color.RED); // fixed meanwhile: still remembered as failed until a restart
        assertFalse(thumbs.ensure(broken));
        assertTrue(new CoverThumbs(CardEncoderTest.tools()).ensure(broken), "after a restart");
        assertEquals(List.of(), dotFiles(broken));

        // without ffmpeg: none
        Path v = dir.resolve("v");
        cover(v, 400, 400, Color.RED);
        assertFalse(new CoverThumbs(null).ensure(v));
        assertFalse(new CoverThumbs(new Tools(null, null)).ensure(v));
        assertFalse(Files.exists(v.resolve(CoverThumbs.FILE)));
    }
}
