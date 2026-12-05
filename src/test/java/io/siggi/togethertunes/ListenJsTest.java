package io.siggi.togethertunes;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Listen mode (docs/rooms.md#listen-mode): runs the unit tests of the sync decisions
 * ({@code src/test/resources/web-tests/listensync.test.mjs}) against the compiled
 * {@code web/js/listensync.js}, and checks that the player and the room page use what the design asks
 * for (the element's GainNode, pitch kept, the autoplay overlay, the video / audio-only crossfade), and
 * that the sync loop records its decisions for the "Send diagnostics" report
 * ({@code diagnostics.test.mjs} tests the rings).
 */
class ListenJsTest {
    private static String read(String path) throws Exception {
        return Files.readString(NodeTests.resource(path), StandardCharsets.UTF_8);
    }

    @Test
    void listenSyncUnitTestsPass() throws Exception {
        NodeTests.run("listensync.test.mjs", Map.of("LISTENSYNC_JS", "web/js/listensync.js"));
    }

    @Test
    void diagnosticsUnitTestsPass() throws Exception {
        NodeTests.run("diagnostics.test.mjs", Map.of("DIAGNOSTICS_JS", "web/js/diagnostics.js"));
    }

    /**
     * The muted fallback while the browser blocks sound ({@code listenplayer.test.mjs}, the player
     * with fake media elements): a refused video plays muted and in sync behind the overlay, the
     * click unmutes without a seek, the listener's own mute is kept, the next video and a switch's
     * incoming one start muted, audio items and a refused muted play wait for the click as before.
     */
    @Test
    void blockedVideoPlaysMutedUntilTheClick() throws Exception {
        NodeTests.run("listenplayer.test.mjs", Map.of("LISTEN_JS", "web/js/listen.js"));
        String player = read("web/js/listen.js");
        for (String s : List.of("\"muted-fallback\"", "\"muted-refused\"", "\"muted-stalled\"")) {
            assertTrue(player.contains(s), s);
        }
    }

    /**
     * One window with sound per person (docs/ui.md): the rules ({@code soundwindow.test.mjs}: which
     * state the window is in, which button shows, what the click does). The player loading no media
     * while another window plays and "Move player here" are tested in {@code listenplayer.test.mjs};
     * here the wiring: the room socket joins with the window id kept in sessionStorage, hands
     * {@code identity} / {@code sound} / {@code sound.released} to the player, the overlay's click
     * sends {@code sound.claim}, a relayed {@code sound.mute} mutes the listener as the mute button does,
     * and the holder reports its mute ({@code sound.muted}).
     */
    @Test
    void anotherWindowsSoundIsWiredToTheRoomSocket() throws Exception {
        NodeTests.run("soundwindow.test.mjs", Map.of("SOUNDWINDOW_JS", "web/js/soundwindow.js"));
        String client = read("web/js/roomclient.js");
        for (String s : List.of("sessionStorage", "\"tt.windowId\"", "windowId", "\"sound.claim\"", "\"sound.released\"",
                "\"sound.mute\"", "\"sound.muted\"", "getRandomValues")) {
            assertTrue(client.contains(s), s);
        }
        String room = read("web/js/room.js");
        for (String s : List.of("soundWindowId()", "claimSound: () => conn.claimSound()", "setSoundHolder(", "initialSoundHolder(",
                "soundHolderOnIdentity(", "soundHolderOnMessage(",
                "muteReport.sound(", "muteReport.muted(", "conn.reportMuted(", "shell?.setMuted(")) {
            assertTrue(room.contains(s), s);
        }
        String player = read("web/js/listen.js");
        for (String s : List.of("\"sound-holder\"", "claimSound", "loadsMedia(", "overlayPlan(", "overlayClickPlan(")) {
            assertTrue(player.contains(s), s);
        }
    }

    /**
     * Play on several devices (docs/ui.md): the list's rules ({@code devices.test.mjs}: rows, names,
     * check and dash, what a click sends), and the wiring: the join carries the browser's device id
     * (localStorage {@code tt.deviceId}) and {@code deviceKind}, {@code devices} is kept and redraws the
     * frame, focus sends {@code sound.focus}, the frame's button and list (left of the mute button, and in
     * the mobile Now Playing controls), this browser's row takes the sound as "Move player here" does, and
     * Settings → This device saves the name.
     */
    @Test
    void playOnSeveralDevicesRulesAndWiring() throws Exception {
        NodeTests.run("devices.test.mjs", Map.of("DEVICES_JS", "web/js/devices.js"));
        String client = read("web/js/roomclient.js");
        for (String s : List.of("localStorage", "\"tt.deviceId\"", "m[\"deviceId\"]", "m[\"deviceKind\"] = \"web\"",
                "case \"devices\"", "parseDevices(msg)", "\"sound.focus\"")) {
            assertTrue(client.contains(s), s);
        }
        String room = read("web/js/room.js");
        for (String s : List.of("soundDeviceId()", "devices: () => conn.devices", "player?.takeSound()",
                "conn.focusWindow()", "webkitShowPlaybackTargetPicker()", "remote.prompt()", "playbackTarget(")) {
            assertTrue(room.contains(s), s);
        }
        String player = read("web/js/listen.js");
        assertTrue(player.contains("takeSound()"));
        assertTrue(player.contains("get playingElement()"));
        String frame = read("web/js/frame.js");
        for (String s : List.of("deviceRows(list)", "deviceClick(list, id)", "room.takeSound?.()", "multiMessage(",
                "\"aria-checked\"", "role: \"checkbox\"")) {
            assertTrue(frame.contains(s), s);
        }
        String index = read("web/index.html");
        int devices = index.indexOf("id=\"pb-devices\"");
        assertTrue(devices > 0 && devices < index.indexOf("id=\"pb-mute\""), "the devices button is left of the mute button");
        int npDevices = index.indexOf("id=\"np-devices\"");
        assertTrue(npDevices > index.indexOf("id=\"np-next\""), "right of the Now Playing controls");
        assertTrue(index.contains("ic-device-selector"));
        assertTrue(index.contains("Play on several devices at once"));
        assertTrue(index.contains("Play on a speaker or TV…"));
        assertTrue(NodeTests.view("view-account").contains("id=\"device-name\""));
        String account = read("web/js/account.js");
        assertTrue(account.contains("\"/api/me/devices/\" + encodeURIComponent(soundDeviceId())"));
    }

    @Test
    void audioHealthUnitTestsPass() throws Exception {
        NodeTests.run("audiohealth.test.mjs", Map.of("AUDIOHEALTH_JS", "web/js/audiohealth.js"));
    }

    /**
     * The iOS stutter / mute (report dfh3l7): the output level is measured after each GainNode and
     * recorded once a second, a silent Web Audio path offers "Tap to restore sound" (rebuild without
     * Web Audio), {@code ?webaudio=0} starts without it, and a stuck seek on a routed element hands
     * the entry to the other element instead of reloading it.
     */
    @Test
    void playerMeasuresItsOutputAndCanPlayWithoutWebAudio() throws Exception {
        String player = read("web/js/listen.js");
        for (String s : List.of("from \"./audiohealth.js\"", "createAnalyser(", "getFloatTimeDomainData(", "recordHealth(",
                "new MuteDetector(", "\"webaudio-mute\"", "Tap to restore sound", "\"restore\"", "\"handoff\"",
                "getVideoPlaybackQuality", "webkitAudioDecodedByteCount", "visibilitychange", "pagehide", "\"resume\"",
                "sampleRate")) {
            assertTrue(player.contains(s), s);
        }
        String room = read("web/js/room.js");
        for (String s : List.of("webAudioOverride(", "get(\"webaudio\")", "webAudioOverride", "\"health\"")) {
            assertTrue(room.contains(s), s);
        }
    }

    /**
     * The iOS sample-rate mismatch (report uhmxlu): the player checks the Web Audio path
     * (WebAudioCheck), rebuilds the context at the implied rate on fresh elements, falls back to the
     * direct path in Auto, and the room page has the per-device "Web Audio" setting (Auto / On / Off)
     * with Auto's memory in localStorage and the note when the sound plays direct.
     */
    @Test
    void playerChecksTheWebAudioPathAndTheRoomHasTheSetting() throws Exception {
        String player = read("web/js/listen.js");
        for (String s : List.of("new WebAudioCheck(", "\"webaudio-check\"", "\"rebuild\"", "sampleRate }", "impliedRate",
                "\"rate-fix-start\"", "setWebAudioPlan(", "#fillReserve(", "remember")) {
            assertTrue(player.contains(s), s);
        }
        String room = read("web/js/room.js");
        // The setting is the user's Web Audio preference (user settings), applied when it loads or changes.
        for (String s : List.of("webAudioPlan(", "parseWebAudioMemory(", "\"togethertunes.webAudio\"",
                "\"togethertunes.webAudioAuto\"", "Sound: direct (no volume control)", "setWebAudioPlan(",
                "from \"./prefsclient.js\"", "prefs.subscribe(", "prefs.get()")) {
            assertTrue(room.contains(s), s);
        }
        assertTrue(NodeTests.view("view-room").contains("id=\"room-webaudio-note\""));
        String settings = NodeTests.view("view-account");
        for (String s : List.of("id=\"pref-webAudio\"", "crossfade")) {
            assertTrue(settings.contains(s), s);
        }
    }

    /**
     * Mac Safari's Web Audio path plays the sound 0.5–1 s late (report arqrbq): Auto plays straight
     * from the elements wherever the page can set their volume (checked at runtime, volumeSettable),
     * and on that path an original needing a positive gain plays audio.m4a (DIRECT_MAX_GAIN_DB).
     */
    @Test
    void autoPlaysDirectWhereTheVolumeCanBeSet() throws Exception {
        String player = read("web/js/listen.js");
        for (String s : List.of("DIRECT_MAX_GAIN_DB", "originalSkippedGainDb", "el.volume = ")) {
            assertTrue(player.contains(s), s);
        }
        String room = read("web/js/room.js");
        for (String s : List.of("volumeSettable(document.createElement(\"audio\"))", "canSetVolume())", "volumeSettable:")) {
            assertTrue(room.contains(s), s);
        }
    }

    @Test
    void syncLoopRecordsDiagnosticsAndTheRoomPageSendsThem() throws Exception {
        String player = read("web/js/listen.js");
        for (String s : List.of("from \"./diagnostics.js\"", "recordDecision(", "recordError(\"tick\"",
                "new DriftController(", "new SeekLead(", "\"playing\"", "\"seeked\"", "landed(")) {
            assertTrue(player.contains(s), s);
        }
        String room = read("web/js/room.js");
        for (String s : List.of("captureErrors(window", "setReportSource(diagnosticsReport)", "syncModeFor(engineHints()",
                "maxTouchPoints", "mozPreservesPitch", "togetherTunesClock")) {
            assertTrue(room.contains(s), s);
        }
        // Debug mode's button at the top of the page sends it (frame.ts).
        String frame = read("web/js/frame.js");
        for (String s : List.of("\"/api/diagnostics\"", "buildReport(", "app-diagnostics")) {
            assertTrue(frame.contains(s), s);
        }
        String index = read("web/index.html");
        assertTrue(index.contains("id=\"app-diagnostics\""), index);
        assertTrue(index.contains("Send diagnostics"), index);
    }

    @Test
    void playerUsesGainNodesKeepsPitchAndChecksCanPlayType() throws Exception {
        String player = read("web/js/listen.js");
        for (String s : List.of("from \"./listensync.js\"", "createMediaElementSource(", "createGain(",
                "preservesPitch", "canPlayType(", "NotAllowedError", "playsinline", ".resume()",
                "linearRampToValueAtTime(", "SwitchGate(", "CROSSFADE_MS", "removeAttribute(\"src\")")) {
            assertTrue(player.contains(s), s);
        }
        // The end of an item: no seeks in the last second (inEndGuard); a seek that never finishes
        // reloads the element instead of seeking again (the iPod touch 7 report f552z8).
        for (String s : List.of("inEndGuard(", "\"ending\"", "\"seek-stuck\"", "\"reload\"")) {
            assertTrue(player.contains(s), s);
        }
        assertTrue(!player.contains("\"stuck\""), "a stuck seek is no longer redone as a seek");
        // A delayed start (docs/rooms.md#room-state): silent at 0 until the timeline's start time.
        assertTrue(player.contains("msUntilStart("), "the player waits for a delayed start");
        String room = read("web/js/room.js");
        assertTrue(room.contains("from \"./listen.js\""), room);
        assertTrue(room.contains("new ListenPlayer("), room);
        assertTrue(room.contains("setAudioOnly("), room);
        String html = NodeTests.view("view-room");
        // The videos play in the frame's video panel (the room view moves it into its video area),
        // and "Click to enable sound" lies over that panel only.
        assertTrue(!html.contains("id=\"room-player\""), html);
        assertTrue(!html.contains("id=\"room-listen-overlay\""), html);
        assertTrue(html.contains("id=\"rv-video-slot\""), html);
        String index = read("web/index.html");
        assertTrue(index.contains("<div id=\"room-player\" class=\"room-player\" hidden></div>"));
        int video = index.indexOf("id=\"app-video\"");
        int overlay = index.indexOf("id=\"room-listen-overlay\"");
        assertTrue(video > 0 && overlay > video && overlay < index.indexOf("</section>", video), index);
        assertTrue(index.contains("Click to enable sound"), index);
        String sound = read("web/js/soundwindow.js");
        assertTrue(sound.contains("\"Click to enable sound\""), "the overlay's text");
        assertTrue(sound.contains("\"Move player here\""), "the overlay's text while another window plays");
        // The video / audio-only switch is in the player bar's menu (the room view's old checkbox is gone).
        assertTrue(index.contains("id=\"pb-audio-only\""), index);
        assertTrue(!html.contains("id=\"room-audio-only\""), html);
    }
}
