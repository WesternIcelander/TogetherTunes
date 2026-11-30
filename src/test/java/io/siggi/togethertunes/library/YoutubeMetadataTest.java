package io.siggi.togethertunes.library;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/** Title/artist rules and the live/duration fields of {@code yt-dlp -J}. */
class YoutubeMetadataTest {
    private static YoutubeMetadata parse(String json) {
        return YoutubeMetadata.parse(json, "dQw4w9WgXcQ");
    }

    @Test
    void trackAndArtistWinOverTitleAndUploader() {
        YoutubeMetadata m = parse("{\"id\":\"dQw4w9WgXcQ\",\"title\":\"Rick Astley - Never Gonna Give You Up (Official Video)\","
                + "\"uploader\":\"Rick Astley\",\"track\":\"Never Gonna Give You Up\",\"artist\":\"Rick Astley\","
                + "\"album\":\"Whenever You Need Somebody\",\"duration\":212,\"live_status\":\"not_live\",\"is_live\":false}");
        assertEquals("dQw4w9WgXcQ", m.id());
        assertEquals("Never Gonna Give You Up", m.title());
        assertEquals("Rick Astley", m.artist());
        assertEquals("Whenever You Need Somebody", m.album());
        assertEquals(212_000L, m.durationMs());
        assertFalse(m.live());
    }

    @Test
    void titleAndUploaderOtherwise() {
        YoutubeMetadata m = parse("{\"id\":\"abcdefghijk\",\"title\":\"  My\\tvideo\\n title \",\"uploader\":\"Some Channel\","
                + "\"channel\":\"Other\",\"duration\":12.345}");
        assertEquals("abcdefghijk", m.id());
        assertEquals("My video title", m.title());
        assertEquals("Some Channel", m.artist());
        assertNull(m.album());
        assertEquals(12_345L, m.durationMs());
        // channel when there is no uploader
        assertEquals("Other", parse("{\"title\":\"t\",\"channel\":\"Other\"}").artist());
        // blank values count as missing
        assertEquals("t", parse("{\"title\":\"t\",\"track\":\"  \",\"artist\":\"\",\"uploader\":\"U\"}").title());
        assertEquals("U", parse("{\"title\":\"t\",\"track\":\"  \",\"artist\":\"\",\"uploader\":\"U\"}").artist());
    }

    @Test
    void artistsListAndTopicChannels() {
        assertEquals("A, B", parse("{\"title\":\"t\",\"artists\":[\"A\",\" B \",\"\"],\"uploader\":\"U\"}").artist());
        YoutubeMetadata topic = parse("{\"title\":\"Song\",\"uploader\":\"Some Band - Topic\"}");
        assertEquals("Some Band", topic.artist());
        assertEquals("Some Band - Topic", topic.uploader(), "the raw uploader is kept");
        assertEquals(" - Topic", YoutubeMetadata.withoutTopic(" - Topic"));
    }

    /** Two or more names in {@code artists} are kept as the list, the artist their joined names. */
    @Test
    void separateArtistNames() {
        YoutubeMetadata two = parse("{\"title\":\"t\",\"artists\":[\"A\",\"B\"],\"uploader\":\"U\"}");
        assertEquals(java.util.List.of("A", "B"), two.artists());
        assertEquals("A, B", two.artist());
        assertEquals("A, B", two.musicArtist());
        assertEquals("A, B", two.toItemMetadata().getAsJsonObject("youtube").get("artist").getAsString());

        // one name: no list, the artist as before
        YoutubeMetadata one = parse("{\"title\":\"t\",\"artists\":[\"A\"],\"uploader\":\"U\"}");
        assertNull(one.artists());
        assertEquals("A", one.artist());

        // an artist string with the array: the array's names win when there are two or more
        YoutubeMetadata both = parse("{\"title\":\"t\",\"artist\":\"A feat. B\",\"artists\":[\"A\",\"B\"]}");
        assertEquals(java.util.List.of("A", "B"), both.artists());
        assertEquals("A, B", both.artist());
        YoutubeMetadata stringWithOne = parse("{\"title\":\"t\",\"artist\":\"A feat. B\",\"artists\":[\"A\"]}");
        assertNull(stringWithOne.artists());
        assertEquals("A feat. B", stringWithOne.artist());

        // no array: the artist string, else the uploader without " - Topic" (never a list)
        YoutubeMetadata none = parse("{\"title\":\"t\",\"artist\":\"A, B\",\"uploader\":\"U\"}");
        assertNull(none.artists());
        assertEquals("A, B", none.artist());
        YoutubeMetadata topic = parse("{\"title\":\"t\",\"uploader\":\"A, B - Topic\",\"channel\":\"C\"}");
        assertNull(topic.artists());
        assertEquals("A, B", topic.artist());
        assertNull(topic.musicArtist());

        // blanks and repeats dropped, names cleaned; what's left decides
        YoutubeMetadata messy = parse("{\"title\":\"t\",\"artists\":[\" A \",\"\",\"A\",null,\"B\\tC\",\"  \",\"A\"]}");
        assertEquals(java.util.List.of("A", "B C"), messy.artists());
        assertEquals("A, B C", messy.artist());
        YoutubeMetadata repeats = parse("{\"title\":\"t\",\"artists\":[\"A\",\" A\",\"\"],\"uploader\":\"U\"}");
        assertNull(repeats.artists());
        assertEquals("A", repeats.artist());
        assertNull(parse("{\"title\":\"t\",\"artists\":\"A\"}").artists(), "not an array");

        // at most MAX_ARTISTS names
        StringBuilder many = new StringBuilder("{\"title\":\"t\",\"artists\":[");
        for (int i = 0; i < SongDetails.MAX_ARTISTS + 5; i++) {
            many.append(i == 0 ? "" : ",").append("\"").append(i).append("\"");
        }
        YoutubeMetadata capped = parse(many.append("]}").toString());
        assertEquals(SongDetails.MAX_ARTISTS, capped.artists().size());
        assertEquals(SongDetails.joinNames(capped.artists()), capped.artist());
    }

    @Test
    void missingTitleFallsBackToTheId() {
        YoutubeMetadata m = parse("{}");
        assertEquals("dQw4w9WgXcQ", m.id());
        assertEquals("dQw4w9WgXcQ", m.title());
        assertNull(m.artist());
        assertNull(m.durationMs());
        assertTrue(m.durationSec() < 0);
    }

    @Test
    void longValuesAreCut() {
        YoutubeMetadata m = parse("{\"title\":\"" + "x".repeat(1000) + "\"}");
        assertEquals(UploadMetadata.MAX_CHARS, m.title().length());
    }

    @Test
    void liveStreams() {
        assertTrue(parse("{\"title\":\"t\",\"is_live\":true}").live());
        assertTrue(parse("{\"title\":\"t\",\"live_status\":\"is_live\"}").live());
        assertTrue(parse("{\"title\":\"t\",\"live_status\":\"is_upcoming\"}").live());
        assertTrue(parse("{\"title\":\"t\",\"live_status\":\"post_live\"}").live());
        assertFalse(parse("{\"title\":\"t\",\"live_status\":\"was_live\",\"is_live\":false}").live());
        assertFalse(parse("{\"title\":\"t\",\"live_status\":\"not_live\"}").live());
        assertFalse(parse("{\"title\":\"t\",\"is_live\":null}").live());
    }

    @Test
    void oddDurationsAreUnknown() {
        assertNull(parse("{\"duration\":null}").durationMs());
        assertNull(parse("{\"duration\":\"12\"}").durationMs());
        assertNull(parse("{\"duration\":-3}").durationMs());
    }

    @Test
    void itemMetadataJson() {
        assertEquals("{\"youtube\":{\"id\":\"dQw4w9WgXcQ\",\"uploader\":\"U - Topic\",\"durationSec\":3.5}}",
                parse("{\"id\":\"dQw4w9WgXcQ\",\"uploader\":\"U - Topic\",\"duration\":3.5}").toItemMetadata().toString());
    }

    @Test
    void notJson() {
        assertThrows(IllegalArgumentException.class, () -> parse("ERROR: nope"));
        assertThrows(IllegalArgumentException.class, () -> parse("[1,2]"));
        assertThrows(IllegalArgumentException.class, () -> parse(""));
    }

    /** What the classify suggestion reads is kept in metadata_json (docs/media-types.md#media-types). */
    @Test
    void showAndMusicFieldsAreKept() {
        YoutubeMetadata m = parse("{\"id\":\"dQw4w9WgXcQ\",\"title\":\"Ep\",\"series\":\" The Show \","
                + "\"season_number\":2,\"episode_number\":\"3\",\"track\":\"Song\",\"artists\":[\"A\",\"B\"]}");
        assertEquals("The Show", m.series());
        assertEquals(2, m.seasonNumber());
        assertEquals(3, m.episodeNumber());
        assertEquals("Song", m.track());
        assertEquals("A, B", m.musicArtist());
        com.google.gson.JsonObject yt = m.toItemMetadata().getAsJsonObject("youtube");
        assertEquals("The Show", yt.get("series").getAsString());
        assertEquals(2, yt.get("seasonNumber").getAsInt());
        assertEquals(3, yt.get("episodeNumber").getAsInt());
        assertEquals("Song", yt.get("track").getAsString());
        assertEquals("A, B", yt.get("artist").getAsString());
        YoutubeMetadata plain = parse("{\"id\":\"dQw4w9WgXcQ\",\"uploader\":\"U - Topic\",\"season_number\":-1,"
                + "\"episode_number\":1.5}");
        assertEquals(null, plain.musicArtist(), "the uploader isn't music metadata");
        assertEquals(null, plain.seasonNumber());
        assertEquals(null, plain.episodeNumber());
    }
}
