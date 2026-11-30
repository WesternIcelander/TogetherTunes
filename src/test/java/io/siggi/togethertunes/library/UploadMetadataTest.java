package io.siggi.togethertunes.library;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.siggi.togethertunes.TestClock;
import io.siggi.togethertunes.http.HttpError;
import io.siggi.togethertunes.ingest.MediaProbe;
import io.siggi.togethertunes.ingest.Tools;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class UploadMetadataTest {
    private static MediaProbe probe(Map<String, String> tags) {
        return new MediaProbe("mp3", 0, 1_000_000, new MediaProbe.Stream(0, "mp3", 0, 1_000_000), null, null, tags);
    }

    @Test
    void tagsThenFileName() {
        UploadMetadata m = UploadMetadata.of(probe(Map.of("title", "Song", "artist", "Band", "album", "Record")),
                "file.mp3", null, null);
        assertEquals(new UploadMetadata("Song", "Band", "Record"), m);

        m = UploadMetadata.of(probe(Map.of()), "/home/me/Some_Track.v2.flac", null, null);
        assertEquals(new UploadMetadata("Some Track.v2", null, null), m);
        assertEquals("Track", UploadMetadata.of(probe(Map.of()), "C:\\Music\\Track.mp3", null, null).title());
        assertEquals(".mp3", UploadMetadata.of(probe(Map.of()), ".mp3", null, null).title());
        assertEquals("Untitled", UploadMetadata.of(probe(Map.of("title", "  ")), " ", null, null).title());
    }

    @Test
    void artistFallsBackToAlbumArtist() {
        assertEquals("Various", UploadMetadata.of(probe(Map.of("album_artist", "Various")), "a.mp3", null, null).artist());
        assertEquals("Band", UploadMetadata.of(probe(Map.of("album_artist", "Various", "artist", "Band")), "a.mp3",
                null, null).artist());
    }

    @Test
    void uploaderWins() {
        UploadMetadata m = UploadMetadata.of(probe(Map.of("title", "Song", "artist", "Band", "album", "Record")),
                "file.mp3", "Mine", "Me");
        assertEquals(new UploadMetadata("Mine", "Me", "Record"), m);
        // a blank override falls back
        assertEquals("Song", UploadMetadata.of(probe(Map.of("title", "Song")), "f.mp3", " \n", null).title());
    }

    private static SongDetails details(Map<String, String> tags) {
        return UploadMetadata.of(probe(tags), "a.mp3", null, null).details();
    }

    /** docs/library-and-ingest.md#song-details: what each tag becomes, and what is dropped. */
    @Test
    void songDetailsFromTags() {
        assertEquals(SongDetails.EMPTY, details(Map.of("title", "x")));
        assertEquals(new SongDetails(List.of("A", "B C"), "AA", 1, 2, 3, 4, "JPVI02201530", "2022-06-29", "Pop",
                        "\u2117 2010 X", "Lab", "4573556731873"),
                details(Map.ofEntries(Map.entry("artists", " A ;B\tC;;A"), Map.entry("album_artist", "AA"),
                        Map.entry("track", "1/2"), Map.entry("disc", " 3 / 4 "), Map.entry("isrc", "jpvi02201530"),
                        Map.entry("date", "2022-06-29"), Map.entry("genre", "Pop"), Map.entry("copyright", "\u2117 2010 X"),
                        Map.entry("label", "Lab"), Map.entry("barcode", "4573556731873"))));
        // other names for the same tags
        assertEquals(new SongDetails(null, "AA", 5, 9, 2, 3, "USS1Z9900001", "1999", null, null, "Pub", "012345678905"),
                details(Map.of("albumartist", "AA", "track", "05", "tracktotal", "9", "disc", "2", "totaldiscs", "3",
                        "tsrc", "US-S1Z-99-00001", "year", "1999", "publisher", "Pub", "upc", "012345678905")));
        assertEquals(new SongDetails(null, null, null, 12, null, 2, null, "2022-06", null, null, "Org", "12345678"),
                details(Map.of("totaltracks", "12", "disctotal", "2", "date", "2022-06", "organization", "Org",
                        "ean", "12345678")));
        // n/total wins over a separate total; a bad part is dropped, not guessed
        assertEquals(new SongDetails(null, null, 1, 2, null, null, null, null, null, null, null, null),
                details(Map.of("track", "1/2", "tracktotal", "7")));
        for (Map<String, String> bad : List.of(Map.of("track", "0"), Map.of("track", "1/2;3"), Map.of("track", "A1"),
                Map.of("track", "10000"), Map.of("disc", "-1"), Map.of("tracktotal", "x"), Map.of("isrc", "JPVI0220153"),
                Map.of("isrc", "12VI02201530"), Map.of("date", "2022-13-01"), Map.of("date", "2023-02-29"),
                Map.of("date", "June 2022"), Map.of("year", "99"), Map.of("barcode", "1234567"),
                Map.of("barcode", "123456789012345"), Map.of("barcode", "12345678x"), Map.of("artists", "Solo"),
                Map.of("genre", " \u0000 "))) {
            assertEquals(SongDetails.EMPTY, details(bad), bad.toString());
        }
        assertEquals(new SongDetails(null, null, 1, null, null, null, null, null, null, null, null, null),
                details(Map.of("track", "1/0")), "a bad total alone is dropped");
        assertEquals("2022-06-29", details(Map.of("date", "2022-06-29T00:00:00Z")).date(), "the date of a timestamp");
        assertEquals("2001", details(Map.of("date", "bad", "year", "2001")).date());
    }

    /** The artist: the tag, else the ARTISTS names joined, else the album artist; the uploader's replaces the list. */
    @Test
    void artistAndArtists() {
        UploadMetadata m = UploadMetadata.of(probe(Map.of("artists", "A;B")), "a.mp3", null, null);
        assertEquals("A, B", m.artist());
        assertEquals(List.of("A", "B"), m.details().artists());
        m = UploadMetadata.of(probe(Map.of("artists", "A;B", "artist", "A feat. B")), "a.mp3", null, null);
        assertEquals("A feat. B", m.artist(), "both kept");
        assertEquals(List.of("A", "B"), m.details().artists());
        m = UploadMetadata.of(probe(Map.of("artists", "A;B")), "a.mp3", null, "Me");
        assertEquals("Me", m.artist());
        assertNull(m.details().artists());
        m = UploadMetadata.of(probe(Map.of("artists", "A;B")), "a.mp3", null, "A, B");
        assertEquals(List.of("A", "B"), m.details().artists(), "the uploader typed the same names");
    }

    @Test
    void cleaning() {
        assertEquals("a b c", UploadMetadata.clean(" a\n\tb\u0000\u2028  c "));
        assertNull(UploadMetadata.clean("\u200b\ufeff "));
        assertEquals("\uD83D\uDC69\u200D\uD83D\uDCBB x", UploadMetadata.clean("\ufeff\uD83D\uDC69\u200D\uD83D\uDCBB x"),
                "zero-width joiner kept, BOM dropped");
        String longText = "\uD83C\uDFB5".repeat(UploadMetadata.MAX_CHARS + 10);
        String cut = UploadMetadata.clean(longText);
        assertEquals(UploadMetadata.MAX_CHARS, cut.codePointCount(0, cut.length()), "cut by code points, no split pairs");
    }

    @Test
    void extensions() {
        assertEquals("mp3", UploadMetadata.extension("Song.MP3"));
        assertEquals("webm", UploadMetadata.extension("dir.x/clip.webm"));
        assertNull(UploadMetadata.extension("noext"));
        assertNull(UploadMetadata.extension("trailing."));
        assertNull(UploadMetadata.extension("bad.ex-t"));
        assertNull(UploadMetadata.extension("long.abcdefghijk"));
        assertNull(UploadMetadata.extension("dir.x/noext"));
    }

    @Test
    void probeTagsAreLowerCasedContainerFirst() throws Exception {
        String json = """
                {"format": {"format_name": "ogg", "duration": "1.0", "tags": {"TITLE": "Container", "Genre": "x"}},
                 "streams": [{"index": 0, "codec_type": "audio", "codec_name": "opus",
                              "tags": {"title": "Stream", "ARTIST": "Stream Artist"}}]}
                """;
        var parse = MediaProbe.class.getDeclaredMethod("parse", String.class);
        parse.setAccessible(true);
        MediaProbe p = (MediaProbe) parse.invoke(null, json);
        assertEquals(Map.of("title", "Container", "genre", "x", "artist", "Stream Artist"), p.tags());
        assertEquals("Stream Artist", p.tag("artist"));
    }

    @Test
    void contentRange() {
        assertEquals(new Uploads.ChunkRange(0, 99), Uploads.parseRange("bytes 0-99/1000", 1000));
        assertEquals(new Uploads.ChunkRange(900, 999), Uploads.parseRange("Bytes 900-999/*", 1000));
        assertEquals(100, Uploads.parseRange(" bytes 0-99/1000 ", 1000).length());
        for (String bad : new String[] {null, "", "bytes */1000", "bytes 0-99/999", "bytes 5-4/1000", "bytes 0-1000/1000",
                "bytes -5/1000", "bytes 0-99"}) {
            HttpError e = assertThrows(HttpError.class, () -> Uploads.parseRange(bad, 1000), String.valueOf(bad));
            assertEquals("invalid_content_range", e.code());
        }
    }

    // ------------------------------------------------------------------ TrackSplitter's reading

    static final Path TRACKSPLITTER = Path.of(System.getProperty("user.dir"))
            .resolve("../../TrackSplitter/target/release/tracksplitter").normalize();
    private static final String UA = "TogetherTunes/test ( https://tunes.example )";

    @TempDir
    Path dir;

    private static MetadataLookup.Track read(String title, String artist, String album, SongDetails details) {
        return new MetadataLookup.Track(title, artist, album, details, null, null, null, false);
    }

    /** TrackSplitter's values where it has them, ffprobe's for the rest; the uploader's still win. */
    @Test
    void trackSplitterTagsFirst() {
        MediaProbe p = probe(Map.of("title", "FF Title", "artist", "A", "album", "FF Album", "genre", "Rock",
                "track", "3", "artists", "A"));
        SongDetails tsDetails = SongDetails.EMPTY.with("artists", List.of("A", "B")).with("genre", "Pop");
        UploadMetadata m = UploadMetadata.of(p, read(null, "A, B", null, tsDetails), "f.m4a", null, null);
        assertEquals("FF Title", m.title(), "TrackSplitter has no title: ffprobe's");
        assertEquals("A, B", m.artist());
        assertEquals("FF Album", m.album());
        assertEquals(new SongDetails(List.of("A", "B"), null, 3, null, null, null, null, null, "Pop", null, null, null),
                m.details());

        m = UploadMetadata.of(p, read("TS Title", null, "TS Album", SongDetails.EMPTY), "f.m4a", null, null);
        assertEquals(new UploadMetadata("TS Title", "A", "TS Album",
                SongDetails.EMPTY.with("genre", "Rock").with("track", 3)), m);

        // the uploader's title and artist win; their own artist drops TrackSplitter's list
        m = UploadMetadata.of(p, read("TS Title", "A, B", null, tsDetails), "f.m4a", "Mine", "Me");
        assertEquals("Mine", m.title());
        assertEquals("Me", m.artist());
        assertNull(m.details().artists());
        m = UploadMetadata.of(p, read("TS Title", "A, B", null, tsDetails), "f.m4a", null, "A, B");
        assertEquals(List.of("A", "B"), m.details().artists(), "the uploader typed the same names");

        // without TrackSplitter's reading: as before
        assertEquals(UploadMetadata.of(p, "f.m4a", null, null), UploadMetadata.of(p, null, "f.m4a", null, null));
    }

    @Test
    void tagFormats() {
        MediaProbe.Stream audio = new MediaProbe.Stream(0, "aac", 0, 1_000_000);
        MediaProbe.Stream video = new MediaProbe.Stream(1, "h264", 0, 1_000_000);
        assertEquals("m4a", MetadataLookup.tagFormat(new MediaProbe("mov,mp4,m4a,3gp,3g2,mj2", 0, 1, audio, null, null)));
        assertEquals("mp3", MetadataLookup.tagFormat(new MediaProbe("mp3", 0, 1, audio, null, null)));
        assertEquals("flac", MetadataLookup.tagFormat(new MediaProbe("flac", 0, 1, audio, null, null)));
        assertNull(MetadataLookup.tagFormat(new MediaProbe("mov,mp4,m4a,3gp,3g2,mj2", 0, 1, audio, video, null)),
                "a video");
        for (String other : List.of("ogg", "wav", "matroska,webm", "aiff")) {
            assertNull(MetadataLookup.tagFormat(new MediaProbe(other, 0, 1, audio, null, null)), other);
        }
    }

    private static MediaProbe m4aProbe(Map<String, String> tags) {
        return new MediaProbe("mov,mp4,m4a,3gp,3g2,mj2", 0, 1_000_000, new MediaProbe.Stream(0, "aac", 0, 1_000_000),
                null, null, tags);
    }

    /** The upload as TrackSplitter's input: a part file without an extension. */
    private Path partFile() throws Exception {
        Path uploadsDir = Files.createDirectories(dir.resolve("uploads"));
        return Files.write(uploadsDir.resolve("0190a4b2-0000-7000-8000-000000000000.part"), new byte[] {1, 2, 3});
    }

    /** Only the part file is left (the link and its directory are removed). */
    private void onlyThePartIsLeft(Path part) throws Exception {
        try (Stream<Path> files = Files.list(part.getParent())) {
            assertEquals(List.of(part.getFileName()), files.map(Path::getFileName).toList());
        }
    }

    /** With a fake TrackSplitter: the arguments, its JSON parsed, and every failure falls back to ffprobe. */
    @Test
    void readTagsWithAFake() throws Exception {
        FakeTrackSplitter fake = new FakeTrackSplitter(dir.resolve("ts"));
        MetadataLookup ts = new MetadataLookup(fake.script.toString(), fake.cacheDir, UA, "/usr/bin/ffmpeg",
                new TestClock(1_800_000_000_000L));
        Path part = partFile();
        MediaProbe probe = m4aProbe(Map.of("title", "FF", "artist", "Neko Hacker"));
        fake.respondToReads("""
                {"tracks": [{"path": "x", "tags": {"title": "Song", "artist": "Neko Hacker, Rika",
                 "artists": ["Neko Hacker", "Rika"], "album": "Alb", "track": 2, "isrc": "jpvi02201530"},
                 "written": false, "warnings": ["album not identified (not in the cache)"]}], "notices": []}
                """, 0);
        MetadataLookup.Track t = ts.readTags(part, probe);
        List<String> args = fake.lastArgs();
        assertEquals(List.of("metadata", "--no-lookup", "--json", "--no-decode-check", "--no-artwork", "--cache-dir",
                fake.cacheDir.toString(), "--"), args.subList(0, args.size() - 1), "offline, no cache, writes nothing");
        assertTrue(args.get(args.size() - 1).endsWith("/upload.m4a"), args.toString());
        onlyThePartIsLeft(part);
        UploadMetadata m = UploadMetadata.of(probe, t, "x.m4a", null, null);
        assertEquals(new UploadMetadata("Song", "Neko Hacker, Rika", "Alb", SongDetails.EMPTY
                .with("artists", List.of("Neko Hacker", "Rika")).with("track", 2).with("isrc", "JPVI02201530")), m);

        // failures: ffprobe's tags (null), never an exception
        List<String> failures = new ArrayList<>();
        for (Object[] c : new Object[][] {{"{\"tracks\":[],\"notices\":[]}", 0}, {"not json", 0},
                {"{\"tracks\":[{\"path\":\"x\",\"error\":\"cannot read tags\"}],\"notices\":[]}", 1},
                {"{\"tracks\":[{\"path\":\"x\",\"tags\":{\"title\":\"S\"}}],\"notices\":[]}", 1},
                {"", 2}}) {
            fake.respondToReads((String) c[0], (Integer) c[1]);
            if (ts.readTags(part, probe) != null) {
                failures.add(c[0] + " / " + c[1]);
            }
            onlyThePartIsLeft(part);
        }
        assertEquals(List.of(), failures);
        // too slow: its own short timeout
        fake.respondToReads("{\"tracks\":[{\"path\":\"x\",\"tags\":{\"title\":\"S\"}}],\"notices\":[]}", 0);
        fake.sleep(5);
        ts.readTimeout(Duration.ofMillis(300));
        long start = System.nanoTime();
        assertNull(ts.readTags(part, probe));
        assertTrue(System.nanoTime() - start < 4_000_000_000L, "not waited for");
        onlyThePartIsLeft(part);
        fake.sleep(0);
        assertEquals(new UploadMetadata("FF", "Neko Hacker", null), UploadMetadata.of(probe, null, "x.m4a", null, null));

        // a format it doesn't read, or a video: not run at all
        int calls = fake.calls();
        MediaProbe.Stream audio = new MediaProbe.Stream(0, "opus", 0, 1_000_000);
        assertNull(ts.readTags(part, new MediaProbe("ogg", 0, 1_000_000, audio, null, null)));
        assertNull(ts.readTags(part, new MediaProbe("mov,mp4,m4a,3gp,3g2,mj2", 0, 1_000_000, audio,
                new MediaProbe.Stream(1, "h264", 0, 1_000_000), null)));
        assertEquals(calls, fake.calls());
        // not installed: ffprobe only
        assertNull(new MetadataLookup(null, fake.cacheDir, UA, null, new TestClock(0)).readTags(part, probe));
        assertNull(new MetadataLookup(dir.resolve("missing").toString(), fake.cacheDir, UA, null, new TestClock(0))
                .readTags(part, probe), "configured but missing");
        onlyThePartIsLeft(part);
    }

    /**
     * The real TrackSplitter (skipped where it isn't built) on a generated .m4a whose ARTISTS atom has
     * two names: ffprobe reports one, TrackSplitter both.
     */
    @Test
    void realTrackSplitterReadsBothNames() throws Exception {
        assumeTrue(Files.isExecutable(TRACKSPLITTER), "TrackSplitter isn't built at " + TRACKSPLITTER);
        String ffmpeg = UploadsContract.onPath("ffmpeg");
        String ffprobe = UploadsContract.onPath("ffprobe");
        assumeTrue(ffmpeg != null && ffprobe != null, "ffmpeg/ffprobe not on PATH");
        Tools tools = new Tools(ffmpeg, ffprobe);
        Path m4a = dir.resolve("two.m4a");
        tools.ffmpeg("-v", "error", "-y", "-f", "lavfi", "-i", "sine=f=440:d=1", "-c:a", "aac",
                "-metadata", "title=Two Names", "-metadata", "artist=Neko Hacker, Rika", "-metadata", "album=Alb",
                "-metadata", "genre=Pop", m4a.toString()).run();
        TagFixtures.mp4Freeform(m4a, Map.of("ARTISTS", List.of("Neko Hacker", "Rika"), "ISRC", List.of("JPVI02201530")));
        // as an upload: a part file without an extension
        Path part = Files.createDirectories(dir.resolve("uploads")).resolve("0190a4b2-0000-7000-8000-000000000001.part");
        Files.move(m4a, part);
        MediaProbe probe = MediaProbe.probe(tools, part, null);
        assertEquals("Neko Hacker", probe.tag("artists"), "ffprobe keeps only the first name");
        assertNull(UploadMetadata.of(probe, "two.m4a", null, null).details().artists());

        MetadataLookup ts = new MetadataLookup(TRACKSPLITTER.toString(), Files.createDirectories(dir.resolve("cache")),
                UA, ffmpeg, new TestClock(1_800_000_000_000L));
        byte[] before = Files.readAllBytes(part);
        MetadataLookup.Track t = ts.readTags(part, probe);
        assertTrue(t != null, "read");
        UploadMetadata m = UploadMetadata.of(probe, t, "two.m4a", null, null);
        assertEquals(new UploadMetadata("Two Names", "Neko Hacker, Rika", "Alb", SongDetails.EMPTY
                .with("artists", List.of("Neko Hacker", "Rika")).with("genre", "Pop").with("isrc", "JPVI02201530")), m);
        assertTrue(java.util.Arrays.equals(before, Files.readAllBytes(part)), "the file isn't changed");
        onlyThePartIsLeft(part);
    }
}
