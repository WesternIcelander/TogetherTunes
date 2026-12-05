package io.siggi.togethertunes.rooms;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.siggi.togethertunes.auth.Actor;
import io.siggi.togethertunes.http.HttpError;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** One window with sound per person ({@link SoundHolders}), without sockets. */
class SoundHoldersTest {
    private static final String ALICE = "u:alice";
    private static final String BOB = "u:bob";

    /**
     * A socket that records what it was told: "holder", "muted" (another window holds it; with the
     * holder's mute "muted:true" / "muted:false"), "released", or a relayed "mute:true" / "mute:false".
     */
    private static final class Sock implements SoundHolders.Window {
        final List<String> told = new ArrayList<>();

        @Override
        public synchronized void sound(boolean holder, boolean released, Boolean muted) {
            told.add(released ? "released" : holder ? "holder" : muted == null ? "muted" : "muted:" + muted);
        }

        @Override
        public synchronized void mute(boolean muted) {
            told.add("mute:" + muted);
        }

        synchronized String last() {
            return told.isEmpty() ? null : told.get(told.size() - 1);
        }

        /** The device lists it got, newest last, and the multiOutput flag of the newest. */
        final List<List<SoundHolders.DeviceView>> lists = new ArrayList<>();
        boolean multi;

        @Override
        public synchronized void devices(boolean multiOutput, List<SoundHolders.DeviceView> items) {
            multi = multiOutput;
            lists.add(List.copyOf(items));
        }

        synchronized List<SoundHolders.DeviceView> list() {
            return lists.isEmpty() ? null : lists.get(lists.size() - 1);
        }

        /** The newest list's entry for {@code deviceId}, or null. */
        synchronized SoundHolders.DeviceView device(String deviceId) {
            for (SoundHolders.DeviceView d : list()) {
                if (d.deviceId().equals(deviceId)) {
                    return d;
                }
            }
            return null;
        }
    }

    /** What a web window on {@code device} in room {@code room} brings. */
    private static SoundHolders.Open on(String device, String room) {
        return new SoundHolders.Open(device, "web", null, false, null, room, "Room " + room, false, null);
    }

    private static void awaitTrue(java.util.function.BooleanSupplier c) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5000;
        while (!c.getAsBoolean() && System.currentTimeMillis() < deadline) {
            Thread.sleep(10);
        }
        assertTrue(c.getAsBoolean());
    }

    @Test
    void firstWindowHoldsLaterOnesAreMutedAndAClaimMovesIt() {
        SoundHolders s = new SoundHolders(10_000);
        Sock w1 = new Sock();
        Sock w2 = new Sock();
        Sock w3 = new Sock();
        s.open(ALICE, "window-1", w1);
        s.open(ALICE, "window-2", w2);
        s.open(ALICE, "window-3", w3);
        assertEquals(List.of("holder"), w1.told);
        assertEquals(List.of("muted"), w2.told);
        assertEquals(List.of("muted"), w3.told);
        s.claim(ALICE, "window-2");
        assertEquals("window-2", s.holder(ALICE));
        assertEquals("released", w1.last(), "the old holder is told");
        assertEquals("holder", w2.last());
        assertEquals("released", w3.last());
        // a claim from a window that isn't open changes nothing
        s.claim(ALICE, "window-9");
        assertEquals("window-2", s.holder(ALICE));
    }

    @Test
    void twoActorsAreIndependentAndAnonymousIsNotKept() {
        SoundHolders s = new SoundHolders(10_000);
        Sock a = new Sock();
        Sock b = new Sock();
        s.open(ALICE, "window-a", a);
        s.open(BOB, "window-b", b);
        assertEquals("holder", a.last());
        assertEquals("holder", b.last());
        Sock a2 = new Sock();
        s.open(ALICE, "window-a2", a2);
        s.claim(ALICE, "window-a2");
        assertEquals("released", a.last());
        assertEquals(List.of("holder"), b.told, "bob's window isn't touched");
        assertNull(SoundHolders.keyOf(new Actor.Anonymous()));
        assertEquals("g:g1", SoundHolders.keyOf(new Actor.Guest("g1", io.siggi.togethertunes.settings.GuestIdentity.COOKIE, false)));
    }

    @Test
    void severalSocketsOfOneWindowAndAReconnectKeepTheSound() {
        SoundHolders s = new SoundHolders(10_000);
        Sock first = new Sock();
        s.open(ALICE, "window-1", first);
        Sock other = new Sock();
        s.open(ALICE, "window-2", other);
        // the holder window reloads: its socket closes, the new one comes with the same id
        s.close(ALICE, "window-1", first);
        assertEquals("window-1", s.holder(ALICE), "kept during the grace period");
        Sock again = new Sock();
        s.open(ALICE, "window-1", again);
        assertEquals(List.of("holder"), again.told);
        // a second socket of the same window holds too, and a claim tells both
        Sock twin = new Sock();
        s.open(ALICE, "window-1", twin);
        assertEquals("holder", twin.last());
        s.claim(ALICE, "window-2");
        assertEquals("released", again.last());
        assertEquals("released", twin.last());
    }

    @Test
    void holderGoneOthersStayMutedUntilOneClaims() throws Exception {
        SoundHolders s = new SoundHolders(50);
        Sock w1 = new Sock();
        Sock w2 = new Sock();
        s.open(ALICE, "window-1", w1);
        s.open(ALICE, "window-2", w2);
        s.close(ALICE, "window-1", w1);
        long deadline = System.currentTimeMillis() + 5000;
        while (s.holder(ALICE) != null && System.currentTimeMillis() < deadline) {
            Thread.sleep(10);
        }
        assertNull(s.holder(ALICE), "nobody holds it after the grace period");
        assertEquals(List.of("muted"), w2.told, "the other window isn't unmuted");
        // a new window while another is open: muted too
        Sock w3 = new Sock();
        s.open(ALICE, "window-3", w3);
        assertEquals(List.of("muted"), w3.told);
        // the old holder comes back late: muted as well
        Sock back = new Sock();
        s.open(ALICE, "window-1", back);
        assertEquals(List.of("muted"), back.told);
        s.claim(ALICE, "window-3");
        assertEquals("holder", w3.last());
        // everything closes: nothing is kept, and the next window takes the sound
        s.close(ALICE, "window-1", back);
        s.close(ALICE, "window-2", w2);
        s.close(ALICE, "window-3", w3);
        deadline = System.currentTimeMillis() + 5000;
        while (s.size() > 0 && System.currentTimeMillis() < deadline) {
            Thread.sleep(10);
        }
        assertEquals(0, s.size());
        Sock fresh = new Sock();
        s.open(ALICE, "window-4", fresh);
        assertEquals(List.of("holder"), fresh.told);
    }

    /**
     * {@code sound.mute} reaches only the holder window's sockets; the holder's reported mute reaches
     * the other windows (with their {@code sound} message and on each change), and is forgotten when
     * the sound moves or the holder goes.
     */
    @Test
    void muteIsRelayedToTheHolderAndItsMuteToTheOthers() throws Exception {
        SoundHolders s = new SoundHolders(50);
        Sock holder = new Sock();
        Sock holderTwin = new Sock();
        Sock other = new Sock();
        Sock bobs = new Sock();
        s.open(ALICE, "window-1", holder);
        s.open(ALICE, "window-1", holderTwin);
        s.open(ALICE, "window-2", other);
        s.open(BOB, "window-b", bobs);

        // a mute from the other window reaches both sockets of the holder window, nobody else
        s.mute(ALICE, "window-2", true);
        assertEquals("mute:true", holder.last());
        assertEquals("mute:true", holderTwin.last());
        assertEquals(List.of("muted"), other.told, "the sender isn't told");
        assertEquals(List.of("holder"), bobs.told, "another person isn't told");
        // from a window that isn't open: nothing
        s.mute(ALICE, "window-9", false);
        assertEquals("mute:true", holder.last());

        // the holder reports: kept, the other window gets a fresh sound message; same again: nothing
        assertNull(s.muted(ALICE));
        s.reportMuted(ALICE, "window-1", true);
        assertEquals(Boolean.TRUE, s.muted(ALICE));
        assertEquals("muted:true", other.last());
        assertEquals("mute:true", holder.last(), "the holder isn't told its own mute");
        int before = other.told.size();
        s.reportMuted(ALICE, "window-1", true);
        assertEquals(before, other.told.size());
        // a report from a window that doesn't hold the sound is ignored
        s.reportMuted(ALICE, "window-2", false);
        assertEquals(Boolean.TRUE, s.muted(ALICE));
        // a window that opens now learns the holder's mute
        Sock late = new Sock();
        s.open(ALICE, "window-3", late);
        assertEquals(List.of("muted:true"), late.told);
        s.reportMuted(ALICE, "window-1", false);
        assertEquals("muted:false", other.last());
        assertEquals("muted:false", late.last());

        // the sound moves: unknown until the new holder reports
        s.claim(ALICE, "window-2");
        assertNull(s.muted(ALICE));
        assertEquals("released", late.last());
        s.mute(ALICE, "window-3", true);
        assertEquals("mute:true", other.last(), "now the new holder gets it");
        assertEquals("released", holder.last());
        s.reportMuted(ALICE, "window-2", true);
        assertEquals("muted:true", holder.last());
        assertEquals("muted:true", late.last());

        // the holder goes: during the grace period a mute goes nowhere, after it the mute is forgotten
        s.close(ALICE, "window-2", other);
        s.mute(ALICE, "window-3", false);
        long deadline = System.currentTimeMillis() + 5000;
        while (s.holder(ALICE) != null && System.currentTimeMillis() < deadline) {
            Thread.sleep(10);
        }
        assertNull(s.holder(ALICE));
        assertNull(s.muted(ALICE));
        assertEquals("muted", late.last(), "a fresh sound message without the mute");
        assertEquals("muted", holder.last());
        // nobody holds it: a mute is a no-op
        int n = late.told.size();
        s.mute(ALICE, "window-3", true);
        assertEquals(n, late.told.size());
    }

    /**
     * Devices: windows are grouped by device; each window's list marks its own device and whether
     * it is the device's active window (the dash), names the room of a device in another room, and
     * a window without a device id is a device of its own.
     */
    @Test
    void windowsAreGroupedIntoDevicesAndEachWindowSeesTheList() {
        SoundHolders s = new SoundHolders(10_000);
        Sock a1 = new Sock();
        Sock a2 = new Sock();
        Sock phone = new Sock();
        Sock old = new Sock();
        s.open(ALICE, "laptop-win-1", a1, on("laptop-device", "r1"));
        s.open(ALICE, "laptop-win-2", a2, on("laptop-device", "r1"));
        s.open(ALICE, "phone-win-1", phone, new SoundHolders.Open("phone-device", "ios", "Alice's iPhone", false, null,
                "r2", "Party", false, null));
        s.open(ALICE, "old-client-win", old, on(null, "r1"));
        assertEquals("holder", a1.last());
        assertEquals("muted", a2.last());
        assertEquals(3, a1.list().size(), "laptop, phone, and the old client's window as its own device");
        SoundHolders.DeviceView mine = a2.device("laptop-device");
        assertTrue(mine.thisDevice() && mine.active() && !mine.thisWindow(), "a2 sees the dash: " + mine);
        assertTrue(a1.device("laptop-device").thisWindow());
        SoundHolders.DeviceView p = a1.device("phone-device");
        assertEquals("ios", p.kind());
        assertEquals("Alice's iPhone", p.name());
        assertEquals("Party", p.room(), "another room is named");
        assertFalse(p.active() || p.thisDevice());
        assertNull(a1.device("laptop-device").room(), "the same room isn't");
        assertNull(a1.device("laptop-device").name(), "no name: the client's default");
        assertEquals("Room r1", phone.device("laptop-device").room());
        assertTrue(old.device("old-client-win").thisDevice());
        assertFalse(a1.multi, "off by default");
        // a rename reaches every window
        s.renamed(ALICE, "laptop-device", "Desk");
        assertEquals("Desk", phone.device("laptop-device").name());
        assertEquals("Desk", a2.device("laptop-device").name());
        s.renamed(ALICE, "laptop-device", null);
        assertNull(phone.device("laptop-device").name());
        // the user's saved name wins over the app's own
        Sock phone2 = new Sock();
        s.open(ALICE, "phone-win-2", phone2, new SoundHolders.Open("phone-device", "ios", "Alice's iPhone", true,
                "Pocket", "r2", "Party", false, null));
        assertEquals("Pocket", a1.device("phone-device").name());
        // another person's windows never see these
        Sock bobs = new Sock();
        s.open(BOB, "bob-win-1", bobs, on("bob-device", "r1"));
        assertEquals(1, bobs.list().size());
        assertEquals(3, a1.list().size());
    }

    /**
     * With several devices off, {@code sound.activate} moves the sound to another device (its most
     * recently focused window) or to the sender's own window on its own device.
     */
    @Test
    void activateMovesTheSoundToADeviceWithMultiOff() {
        SoundHolders s = new SoundHolders(10_000);
        Sock l1 = new Sock();
        Sock l2 = new Sock();
        Sock ph = new Sock();
        s.open(ALICE, "laptop-win-1", l1, on("laptop-device", "r1"));
        s.open(ALICE, "laptop-win-2", l2, on("laptop-device", "r1"));
        s.open(ALICE, "phone-win-1", ph, on("phone-device", "r1"));
        s.activate(ALICE, "laptop-win-1", "phone-device");
        assertEquals(List.of("phone-win-1"), s.activeWindows(ALICE));
        assertEquals("holder", ph.last());
        assertEquals("released", l1.last());
        assertEquals("released", l2.last());
        assertTrue(l1.device("phone-device").active());
        assertFalse(l1.device("laptop-device").active());
        // back to the laptop from the phone: its most recently focused window
        s.focus(ALICE, "laptop-win-1");
        s.activate(ALICE, "phone-win-1", "laptop-device");
        assertEquals(List.of("laptop-win-1"), s.activeWindows(ALICE));
        assertEquals("released", ph.last());
        // the dash: laptop-win-2 clicks its own device: the sound moves to that window
        s.activate(ALICE, "laptop-win-2", "laptop-device");
        assertEquals(List.of("laptop-win-2"), s.activeWindows(ALICE));
        assertEquals("released", l1.last());
        // errors
        assertEquals("device_not_found", assertThrows(HttpError.class,
                () -> s.activate(ALICE, "laptop-win-1", "nope-device")).code());
        assertEquals("no_window", assertThrows(HttpError.class,
                () -> s.activate(ALICE, "closed-window", "phone-device")).code());
        assertEquals("cannot_deactivate", assertThrows(HttpError.class,
                () -> s.deactivate(ALICE, "laptop-win-1", "laptop-device")).code(), "only with several devices on");
    }

    /**
     * Several devices on: activate adds a device, claim replaces only its device's window,
     * deactivate removes one (never the last), a device opened later doesn't start by itself,
     * and turning it off keeps the sender's device (or the most recently activated one).
     */
    @Test
    void severalDevicesPlayAtOnce() {
        SoundHolders s = new SoundHolders(10_000);
        Sock l1 = new Sock();
        Sock l2 = new Sock();
        Sock ph = new Sock();
        s.open(ALICE, "laptop-win-1", l1, on("laptop-device", "r1"));
        s.open(ALICE, "laptop-win-2", l2, on("laptop-device", "r1"));
        s.open(ALICE, "phone-win-1", ph, on("phone-device", "r1"));
        assertTrue(s.multi(ALICE, "phone-win-1", true));
        assertTrue(l1.multi && ph.multi, "every window learns it");
        assertFalse(s.multi(ALICE, "phone-win-1", true), "no change");
        int laptopTold = l1.told.size();
        s.activate(ALICE, "phone-win-1", "phone-device");
        assertEquals(List.of("laptop-win-1", "phone-win-1"), s.activeWindows(ALICE));
        assertEquals("holder", ph.last());
        assertEquals(laptopTold, l1.told.size(), "the laptop keeps playing, untold");
        assertTrue(ph.device("laptop-device").active() && ph.device("phone-device").thisWindow());
        // claim on the laptop's other window: only laptop-win-1 stops
        int phoneTold = ph.told.size();
        s.claim(ALICE, "laptop-win-2");
        assertEquals(List.of("phone-win-1", "laptop-win-2"), s.activeWindows(ALICE));
        assertEquals("released", l1.last());
        assertEquals("holder", l2.last());
        assertEquals(phoneTold, ph.told.size());
        // a device opened later doesn't start playing
        Sock tv = new Sock();
        s.open(ALICE, "tv-win-1", tv, on("tv-device", "r1"));
        assertEquals("muted", tv.last());
        // deactivate one; the last can't be
        s.deactivate(ALICE, "tv-win-1", "phone-device");
        assertEquals("released", ph.last());
        assertEquals(List.of("laptop-win-2"), s.activeWindows(ALICE));
        assertEquals("cannot_deactivate", assertThrows(HttpError.class,
                () -> s.deactivate(ALICE, "tv-win-1", "laptop-device")).code());
        // three on, then off from the phone (not playing): the most recently activated stays
        s.activate(ALICE, "tv-win-1", "phone-device");
        s.activate(ALICE, "laptop-win-1", "tv-device");
        assertEquals(List.of("laptop-win-2", "phone-win-1", "tv-win-1"), s.activeWindows(ALICE));
        s.deactivate(ALICE, "laptop-win-1", "phone-device");
        assertTrue(s.multi(ALICE, "phone-win-1", false));
        assertEquals(List.of("tv-win-1"), s.activeWindows(ALICE));
        assertEquals("released", l2.last());
        assertEquals("holder", tv.last());
        assertFalse(tv.multi);
        // on again with two, off from a playing device: it stays
        s.multi(ALICE, "tv-win-1", true);
        s.activate(ALICE, "tv-win-1", "laptop-device");
        assertEquals(List.of("tv-win-1", "laptop-win-2"), s.activeWindows(ALICE), "the laptop's latest window");
        s.multi(ALICE, "tv-win-1", false);
        assertEquals(List.of("tv-win-1"), s.activeWindows(ALICE));
        assertEquals("released", l2.last());
    }

    /**
     * Several active windows: a mute reaches all of them; the others get the combined mute (true
     * only when every active window reported muted).
     */
    @Test
    void muteReachesEveryActiveWindowAndTheCombinedMuteTheOthers() {
        SoundHolders s = new SoundHolders(10_000);
        Sock l = new Sock();
        Sock p = new Sock();
        Sock other = new Sock();
        s.open(ALICE, "laptop-win-1", l, on("laptop-device", "r1"));
        s.open(ALICE, "phone-win-1", p, on("phone-device", "r1"));
        s.open(ALICE, "laptop-win-2", other, on("laptop-device", "r1"));
        s.multi(ALICE, "laptop-win-1", true);
        s.activate(ALICE, "laptop-win-1", "phone-device");
        s.mute(ALICE, "laptop-win-2", true);
        assertEquals("mute:true", l.last());
        assertEquals("mute:true", p.last());
        s.reportMuted(ALICE, "laptop-win-1", true);
        assertNull(s.muted(ALICE), "the phone hasn't reported");
        assertEquals("muted", other.last());
        s.reportMuted(ALICE, "phone-win-1", true);
        assertEquals(Boolean.TRUE, s.muted(ALICE));
        assertEquals("muted:true", other.last());
        s.reportMuted(ALICE, "phone-win-1", false);
        assertEquals("muted:false", other.last(), "one plays aloud");
    }

    /**
     * A device stays in the list for the grace period after its last window closed (a reload), and
     * goes after it; a guest's several-devices setting is remembered while it has no window.
     */
    @Test
    void devicesGoAfterTheGracePeriodAndAGuestsSettingIsRemembered() throws Exception {
        SoundHolders s = new SoundHolders(50);
        Sock l = new Sock();
        Sock p = new Sock();
        s.open(ALICE, "laptop-win-1", l, on("laptop-device", "r1"));
        s.open(ALICE, "phone-win-1", p, on("phone-device", "r1"));
        s.close(ALICE, "phone-win-1", p);
        assertEquals(2, l.list().size(), "kept during the grace period");
        awaitTrue(() -> l.list().size() == 1);
        assertEquals("laptop-device", l.list().get(0).deviceId());

        String guest = "g:guest-1";
        Sock g = new Sock();
        s.open(guest, "guest-win-1", g, on("guest-device", "r1"));
        s.multi(guest, "guest-win-1", true);
        s.close(guest, "guest-win-1", g);
        awaitTrue(() -> s.size() == 1);
        assertTrue(s.multi(guest), "remembered in memory");
        Sock g2 = new Sock();
        s.open(guest, "guest-win-2", g2, on("guest-device", "r1"));
        assertTrue(g2.multi);
        // a user's stored setting comes with the open
        s.close(ALICE, "laptop-win-1", l);
        awaitTrue(() -> s.size() == 1);
        Sock u = new Sock();
        s.open(ALICE, "laptop-win-3", u, new SoundHolders.Open("laptop-device", "web", null, false, null, "r1", "R",
                false, true));
        assertTrue(u.multi);
    }

    @Test
    void deviceKinds() {
        assertEquals("ios", SoundHolders.kind("ios"));
        assertEquals("desktop", SoundHolders.kind("desktop"));
        assertEquals("web", SoundHolders.kind("toaster"));
        assertEquals("web", SoundHolders.kind(null));
    }

    @Test
    void windowIds() {
        assertTrue(SoundHolders.validWindowId("0123456789abcdef0123456789abcdef"));
        assertTrue(SoundHolders.validWindowId("window-1"));
        assertFalse(SoundHolders.validWindowId("short"));
        assertFalse(SoundHolders.validWindowId("has space in it"));
        assertFalse(SoundHolders.validWindowId("x".repeat(65)));
        assertFalse(SoundHolders.validWindowId(null));
    }
}
