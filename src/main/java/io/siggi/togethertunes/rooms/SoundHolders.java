package io.siggi.togethertunes.rooms;

import io.siggi.togethertunes.auth.Actor;
import io.siggi.togethertunes.http.HttpError;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * Which of a person's windows play the room's sound: one window with sound per person, or one per
 * device with "Play on several devices at once" ({@code docs/ui.md}, "One window with sound per
 * person" and "Play on several devices"; {@code docs/api.md#websocket}, {@code sound} /
 * {@code sound.claim} / {@code sound.released} / {@code sound.mute} / {@code sound.muted} /
 * {@code devices} / {@code sound.activate} / {@code sound.deactivate} / {@code sound.multi} /
 * {@code sound.focus}).
 *
 * <p>Per person (a user, or a guest; never an anonymous visitor) the registry knows the open
 * <b>windows</b> (named by the random window id the page keeps in its {@code sessionStorage} and
 * sends with {@code join}; a window may have several sockets, which all count as that window) and
 * the <b>device</b> each belongs to (the {@code deviceId} of the {@code join}, kept per browser
 * profile or app install; a window without one is its own device). Some windows are <b>active</b>:
 * they play. At most one window per device is active.
 *
 * <ul>
 *   <li><b>{@code multiOutput} off</b> (the default): at most one active window, the <i>holder</i>.
 *       A window that opens while nothing is active and no other window of the person is open
 *       becomes active; one that opens otherwise is muted. {@code sound.claim} makes the sender's
 *       window the holder and every other window gets {@code sound.released};
 *       {@code sound.activate} does the same for a device (its most recently focused or joined
 *       window; the sender's own window when it is the sender's device).</li>
 *   <li><b>{@code multiOutput} on</b>: several devices may be active at once, one window each.
 *       {@code sound.activate} adds a device, {@code sound.deactivate} removes one (never the last),
 *       {@code sound.claim} makes the sender's window its device's active window (adding the device).
 *       A window that opens later doesn't start playing by itself (the same first-window rule as
 *       with the option off). Only windows that stop playing get {@code sound.released}.</li>
 *   <li>Turning {@code multiOutput} off keeps one device: the sender's when it is active, else the
 *       most recently activated one; the others are released.</li>
 *   <li>When an active window's last socket closes, it stays active for a grace period (a reload or
 *       reconnect of the same window); after it the window is gone and its device is no longer
 *       active. Every window, active or not, stays in the device list for the same grace period, so
 *       a device doesn't drop out of the list on a reload.</li>
 *   <li>{@code sound.mute} from any window of the person is relayed to every active window's
 *       sockets. Each active window reports its listener mute ({@code sound.muted}); the inactive
 *       windows get the combined mute with their {@code sound} message (and a fresh one on each
 *       change): {@code true} when every active window reported muted, {@code false} when any
 *       reported unmuted, unknown otherwise (no active window, or one hasn't reported yet).</li>
 *   <li>Every window gets the person's {@code devices} list after its {@code sound} message and
 *       again whenever the list changes (a device appears or goes after the grace period, which
 *       devices are active, a name, {@code multiOutput}, the room a device is in).</li>
 * </ul>
 *
 * <p>In memory only ({@code multiOutput} of users is stored by the caller in {@code user_settings}
 * and handed in with {@link Open#multiOutput}; a guest's is remembered here). Thread-safe; the
 * windows' callbacks must not block (the room socket's outbox).
 */
public final class SoundHolders {
    /** How long a window that lost its last socket stays (active, and in the device list) (ms). */
    public static final long DEFAULT_GRACE_MS = 10_000;

    /** {@code deviceKind} values; anything else is {@link #KIND_WEB}. */
    public static final String KIND_WEB = "web";
    public static final List<String> KINDS = List.of(KIND_WEB, "ios", "android", "desktop");

    /** Guests' {@code multiOutput} (and users' as a fallback) remembered while they have no window. */
    private static final int REMEMBERED_MULTI = 10_000;

    private static final Pattern WINDOW_ID = Pattern.compile("[A-Za-z0-9_-]{8,64}");

    /** A socket of a window: told whether its window plays, and the person's devices. */
    public interface Window {
        /**
         * {@code holder}: this window plays (is active), else it doesn't; {@code released}: it just
         * stopped playing because another window or device took over ({@code sound.released}).
         * Called under the registry's lock: must not block. {@code muted}: for a window that
         * doesn't play, the active windows' combined listener mute, {@code null} when unknown
         * (always {@code null} for an active window and with {@code released}).
         */
        void sound(boolean holder, boolean released, Boolean muted);

        /**
         * Another window of the same person asks this (active) window to mute or unmute
         * ({@code sound.mute}). Called under the registry's lock: must not block.
         */
        void mute(boolean muted);

        /**
         * The person's devices as this window sees them ({@code devices}). Called under the
         * registry's lock: must not block.
         */
        default void devices(boolean multiOutput, List<DeviceView> items) {
        }
    }

    /**
     * One device in a window's {@code devices} list.
     *
     * @param name       the name the user gave it, else the app's own device name; {@code null}:
     *                   the client's default ("Web Browser" for the web)
     * @param active     the device plays (one of its windows is active)
     * @param thisDevice it is the receiving window's device
     * @param thisWindow the receiving window is the device's active window
     * @param room       the name of the room the device is in, when that isn't the receiving
     *                   window's room and isn't the person's own alone room; else {@code null}
     * @param alone      the device is in the person's alone room (and the receiving window isn't)
     */
    public record DeviceView(String deviceId, String kind, String name, boolean active, boolean thisDevice,
                             boolean thisWindow, String room, boolean alone) {
    }

    /**
     * What a socket brings when it opens: its device ({@code null}: the window is its own device),
     * the device's kind and the app's own name for it, the user's saved name for it
     * ({@code savedNameKnown}: whether {@code savedName} was looked up), the room it is in
     * ({@code null}: none), and the person's stored {@code multiOutput} ({@code null}: unknown).
     */
    public record Open(String deviceId, String kind, String clientName, boolean savedNameKnown, String savedName,
                       String roomId, String roomName, boolean alone, Boolean multiOutput) {
        public static final Open NONE = new Open(null, KIND_WEB, null, false, null, null, null, false, null);
    }

    private static final class Win {
        String deviceId;
        /** Its sockets, in the order they opened, with the room each is in. */
        final LinkedHashMap<Window, Room> sockets = new LinkedHashMap<>();
        /** When it was last focused or joined (a counter). */
        long seen;
        /** The removal after its last socket closed. */
        ScheduledFuture<?> expiry;

        Room room() {
            Room last = null;
            for (Room r : sockets.values()) {
                if (r != null) {
                    last = r;
                }
            }
            return last;
        }
    }

    private record Room(String id, String name, boolean alone) {
    }

    private static final class Device {
        String kind = KIND_WEB;
        String clientName;
        String savedName;
        /** The room of its last window to leave, while only closing windows remain. */
        Room lastRoom;

        String name() {
            return savedName != null ? savedName : clientName;
        }
    }

    private static final class Person {
        final Map<String, Win> windows = new LinkedHashMap<>();
        final Map<String, Device> devices = new LinkedHashMap<>();
        /** Device id → its active window id, in activation order. */
        final LinkedHashMap<String, String> active = new LinkedHashMap<>();
        /** Active window id → its reported listener mute. */
        final Map<String, Boolean> muted = new HashMap<>();
        boolean multi;
        /** The combined mute the inactive windows were last told. */
        Boolean told;
        /** What the windows' device lists were last built from. */
        String listKey;
    }

    private final Object lock = new Object();
    private final Map<String, Person> people = new HashMap<>();
    private final LinkedHashMap<String, Boolean> rememberedMulti = new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
            return size() > REMEMBERED_MULTI;
        }
    };
    private long counter;
    /** One daemon thread for every registry's grace timers. */
    private static final ScheduledExecutorService TIMER = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "sound-holders");
        t.setDaemon(true);
        return t;
    });

    private final long graceMs;

    public SoundHolders() {
        this(DEFAULT_GRACE_MS);
    }

    public SoundHolders(long graceMs) {
        this.graceMs = graceMs;
    }

    /** Whether {@code id} is a well-formed window or device id (8 to 64 of {@code A-Z a-z 0-9 _ -}). */
    public static boolean validWindowId(String id) {
        return id != null && WINDOW_ID.matcher(id).matches();
    }

    /** The device kind as kept: one of {@link #KINDS}, anything else {@link #KIND_WEB}. */
    public static String kind(String kind) {
        return kind != null && KINDS.contains(kind) ? kind : KIND_WEB;
    }

    /** The key sound holding is kept under: the user or the guest; {@code null} for anonymous. */
    public static String keyOf(Actor actor) {
        return switch (actor) {
            case Actor.User u -> "u:" + u.userId();
            case Actor.Guest g -> "g:" + g.guestId();
            case Actor.Anonymous ignored -> null;
        };
    }

    /** {@link #open(String, String, Window, Open)} without a device (the window is its own device). */
    public void open(String key, String windowId, Window socket) {
        open(key, windowId, socket, Open.NONE);
    }

    /**
     * A socket of window {@code windowId} of {@code key} opened (or joined another room, or the
     * socket's actor became this one). Tells it at once whether its window plays, then the devices.
     */
    public void open(String key, String windowId, Window socket, Open info) {
        Objects.requireNonNull(key);
        Objects.requireNonNull(windowId);
        Objects.requireNonNull(socket);
        Objects.requireNonNull(info);
        synchronized (lock) {
            Person p = people.get(key);
            if (p == null) {
                p = new Person();
                Boolean remembered = rememberedMulti.remove(key);
                p.multi = info.multiOutput() != null ? info.multiOutput() : remembered != null && remembered;
                people.put(key, p);
            }
            String deviceId = info.deviceId() != null ? info.deviceId() : windowId;
            Win w = p.windows.get(windowId);
            if (w == null) {
                w = new Win();
                p.windows.put(windowId, w);
            }
            if (w.expiry != null) {
                // Back within the grace period (a reload or reconnect).
                w.expiry.cancel(false);
                w.expiry = null;
            }
            if (w.deviceId != null && !w.deviceId.equals(deviceId)) {
                // The window says it is another device now (shouldn't happen): it stops playing.
                String old = w.deviceId;
                if (windowId.equals(p.active.get(old))) {
                    p.active.remove(old);
                    p.muted.remove(windowId);
                }
                w.deviceId = deviceId;
                dropUnusedDevices(p);
            }
            w.deviceId = deviceId;
            Device d = p.devices.computeIfAbsent(deviceId, k -> new Device());
            d.kind = kind(info.kind());
            if (info.clientName() != null) {
                d.clientName = info.clientName();
            }
            if (info.savedNameKnown()) {
                d.savedName = info.savedName();
            }
            if (p.active.isEmpty() && !othersOpen(p, windowId)) {
                p.active.put(deviceId, windowId);
            }
            w.sockets.remove(socket);
            w.sockets.put(socket, info.roomId() == null ? null
                    : new Room(info.roomId(), info.roomName(), info.alone()));
            w.seen = ++counter;
            boolean holds = windowId.equals(p.active.get(deviceId));
            // Told under the lock, so a concurrent change's message can't overtake this one.
            socket.sound(holds, false, holds ? null : combinedMute(p));
            if (!sendListIfChanged(p)) {
                socket.devices(p.multi, list(p, windowId));
            }
        }
    }

    private static boolean othersOpen(Person p, String windowId) {
        for (Map.Entry<String, Win> e : p.windows.entrySet()) {
            if (!e.getKey().equals(windowId) && !e.getValue().sockets.isEmpty()) {
                return true;
            }
        }
        return false;
    }

    /** A socket of window {@code windowId} of {@code key} closed (or its actor changed). */
    public void close(String key, String windowId, Window socket) {
        synchronized (lock) {
            Person p = people.get(key);
            if (p == null) {
                return;
            }
            Win w = p.windows.get(windowId);
            if (w == null || !w.sockets.containsKey(socket)) {
                return;
            }
            Room room = w.room();
            w.sockets.remove(socket);
            if (!w.sockets.isEmpty()) {
                sendListIfChanged(p);
                return;
            }
            Device d = p.devices.get(w.deviceId);
            if (d != null && room != null) {
                d.lastRoom = room;
            }
            Person person = p;
            Win win = w;
            w.expiry = TIMER.schedule(() -> expire(key, person, windowId, win), graceMs, TimeUnit.MILLISECONDS);
            sendListIfChanged(p);
        }
    }

    /** The grace period of a window that closed ended: it is gone (and no longer plays). */
    private void expire(String key, Person p, String windowId, Win w) {
        synchronized (lock) {
            if (people.get(key) != p || p.windows.get(windowId) != w || !w.sockets.isEmpty()) {
                return;
            }
            p.windows.remove(windowId);
            if (windowId.equals(p.active.get(w.deviceId))) {
                p.active.remove(w.deviceId);
                p.muted.remove(windowId);
            }
            dropUnusedDevices(p);
            if (p.windows.isEmpty()) {
                people.remove(key);
                if (p.multi) {
                    rememberedMulti.put(key, true);
                }
                return;
            }
            tellCombinedMute(p, Set.of());
            sendListIfChanged(p);
        }
    }

    private static void dropUnusedDevices(Person p) {
        Set<String> used = new HashSet<>();
        for (Win w : p.windows.values()) {
            used.add(w.deviceId);
        }
        p.devices.keySet().removeIf(id -> !used.contains(id));
    }

    /**
     * {@code sound.claim}: window {@code windowId} of {@code key} plays. With {@code multiOutput} off
     * every other window gets {@code sound.released}; on, only its device's window that played.
     */
    public void claim(String key, String windowId) {
        synchronized (lock) {
            Person p = people.get(key);
            Win w = p == null ? null : p.windows.get(windowId);
            if (w == null || w.sockets.isEmpty()) {
                return; // not open (closed meanwhile)
            }
            activate(p, w.deviceId, windowId);
        }
    }

    /**
     * {@code sound.activate}: device {@code deviceId} plays: with {@code multiOutput} off instead of
     * the one that played, on in addition. Its window is the sender's ({@code windowId}) when it is
     * the sender's device, else the device's most recently focused or joined open window; an
     * already active device keeps its window.
     *
     * @throws HttpError {@code 409 no_window} (the sender isn't open), {@code 404 device_not_found}
     *                   (no open window of that device)
     */
    public void activate(String key, String windowId, String deviceId) {
        synchronized (lock) {
            Person p = requireOpen(key, windowId);
            Win sender = p.windows.get(windowId);
            String target;
            if (deviceId.equals(sender.deviceId)) {
                target = windowId;
            } else if (p.active.containsKey(deviceId) && hasSockets(p, p.active.get(deviceId))) {
                target = p.active.get(deviceId);
            } else {
                target = null;
                long best = -1;
                for (Map.Entry<String, Win> e : p.windows.entrySet()) {
                    Win w = e.getValue();
                    if (deviceId.equals(w.deviceId) && !w.sockets.isEmpty() && w.seen > best) {
                        best = w.seen;
                        target = e.getKey();
                    }
                }
                if (target == null) {
                    throw new HttpError(404, "device_not_found", "That device has no open window");
                }
            }
            activate(p, deviceId, target);
        }
    }

    private static boolean hasSockets(Person p, String windowId) {
        Win w = p.windows.get(windowId);
        return w != null && !w.sockets.isEmpty();
    }

    /** Makes {@code windowId} its device's active window and tells everyone. Holds the lock. */
    private void activate(Person p, String deviceId, String windowId) {
        Set<String> before = new HashSet<>(p.active.values());
        if (!p.multi) {
            p.active.clear();
        } else {
            p.active.remove(deviceId);
        }
        p.active.put(deviceId, windowId);
        p.muted.keySet().retainAll(p.active.values());
        p.muted.remove(windowId); // unknown until it reports
        Set<String> released = new HashSet<>();
        for (Map.Entry<String, Win> e : p.windows.entrySet()) {
            String id = e.getKey();
            boolean now = id.equals(windowId);
            // Off: every other window is released (as with one window with sound); on: only those that stop.
            boolean release = !now && (!p.multi || before.contains(id) && !p.active.containsValue(id));
            if (release) {
                released.add(id);
            }
            for (Window s : e.getValue().sockets.keySet()) {
                if (now) {
                    s.sound(true, false, null);
                } else if (release) {
                    s.sound(false, true, null);
                }
            }
        }
        tellCombinedMute(p, released);
        sendListIfChanged(p);
    }

    /**
     * {@code sound.deactivate}: device {@code deviceId} stops playing; only with
     * {@code multiOutput} on and another device still playing.
     *
     * @throws HttpError {@code 409 no_window}, {@code 409 cannot_deactivate}
     */
    public void deactivate(String key, String windowId, String deviceId) {
        synchronized (lock) {
            Person p = requireOpen(key, windowId);
            if (!p.multi || p.active.size() < 2 || !p.active.containsKey(deviceId)) {
                throw new HttpError(409, "cannot_deactivate",
                        "Only one of several playing devices can be stopped, with several devices on");
            }
            String stopped = p.active.remove(deviceId);
            p.muted.remove(stopped);
            Win w = p.windows.get(stopped);
            if (w != null) {
                for (Window s : w.sockets.keySet()) {
                    s.sound(false, true, null);
                }
            }
            tellCombinedMute(p, Set.of(stopped));
            sendListIfChanged(p);
        }
    }

    /**
     * {@code sound.multi}: turns "Play on several devices at once" on or off. Off keeps the
     * sender's device when it plays, else the most recently activated one.
     *
     * @return whether it changed
     * @throws HttpError {@code 409 no_window}
     */
    public boolean multi(String key, String windowId, boolean enabled) {
        synchronized (lock) {
            Person p = requireOpen(key, windowId);
            if (p.multi == enabled) {
                return false;
            }
            p.multi = enabled;
            if (!enabled && p.active.size() > 1) {
                String senderDevice = p.windows.get(windowId).deviceId;
                String keep = p.active.containsKey(senderDevice) ? senderDevice : null;
                if (keep == null) {
                    for (String id : p.active.keySet()) {
                        keep = id; // the last one: the most recently activated
                    }
                }
                Set<String> released = new HashSet<>();
                for (Map.Entry<String, String> e : new ArrayList<>(p.active.entrySet())) {
                    if (!e.getKey().equals(keep)) {
                        p.active.remove(e.getKey());
                        p.muted.remove(e.getValue());
                        released.add(e.getValue());
                        Win w = p.windows.get(e.getValue());
                        if (w != null) {
                            for (Window s : w.sockets.keySet()) {
                                s.sound(false, true, null);
                            }
                        }
                    }
                }
                tellCombinedMute(p, released);
            }
            sendListIfChanged(p);
            return true;
        }
    }

    /** {@code sound.focus}: window {@code windowId} was focused (it is its device's most recent). */
    public void focus(String key, String windowId) {
        synchronized (lock) {
            Person p = requireOpen(key, windowId);
            p.windows.get(windowId).seen = ++counter;
        }
    }

    /**
     * The user renamed device {@code deviceId} ({@code PUT /api/me/devices/{deviceId}};
     * {@code null}: the name was reset). Every window of the person gets the new list.
     */
    public void renamed(String key, String deviceId, String name) {
        synchronized (lock) {
            Person p = people.get(key);
            Device d = p == null ? null : p.devices.get(deviceId);
            if (d == null) {
                return;
            }
            d.savedName = name;
            sendListIfChanged(p);
        }
    }

    private Person requireOpen(String key, String windowId) {
        Person p = people.get(key);
        Win w = p == null ? null : p.windows.get(windowId);
        if (w == null || w.sockets.isEmpty()) {
            throw new HttpError(409, "no_window", "Join a room with a windowId first");
        }
        return p;
    }

    /**
     * {@code sound.mute}: window {@code windowId} of {@code key} asks the active windows to mute or
     * unmute. Relayed to their open sockets; nothing when none plays (or only in its grace period),
     * or when the sender's window isn't open.
     */
    public void mute(String key, String windowId, boolean muted) {
        synchronized (lock) {
            Person p = people.get(key);
            if (p == null || !hasSockets(p, windowId)) {
                return;
            }
            for (String active : p.active.values()) {
                Win w = p.windows.get(active);
                if (w != null) {
                    for (Window s : w.sockets.keySet()) {
                        s.mute(muted);
                    }
                }
            }
        }
    }

    /**
     * {@code sound.muted}: window {@code windowId} of {@code key} reports its listener mute. Kept when
     * it is active (ignored otherwise); when the combined mute changes, every inactive window's
     * sockets get a fresh {@code sound} message with it.
     */
    public void reportMuted(String key, String windowId, boolean muted) {
        synchronized (lock) {
            Person p = people.get(key);
            if (p == null || !p.active.containsValue(windowId)) {
                return;
            }
            p.muted.put(windowId, muted);
            tellCombinedMute(p, Set.of());
        }
    }

    /** {@code true}: every active window reported muted; {@code false}: one reported unmuted; else unknown. */
    private static Boolean combinedMute(Person p) {
        if (p.active.isEmpty()) {
            return null;
        }
        boolean all = true;
        for (String w : p.active.values()) {
            Boolean m = p.muted.get(w);
            if (Boolean.FALSE.equals(m)) {
                return false;
            }
            if (m == null) {
                all = false;
            }
        }
        return all ? Boolean.TRUE : null;
    }

    /**
     * Tells the inactive windows the combined mute when it changed; {@code justReleased} windows
     * (told {@code sound.released}, which carries none) get it when it is known.
     */
    private static void tellCombinedMute(Person p, Set<String> justReleased) {
        Boolean now = combinedMute(p);
        boolean changed = !Objects.equals(now, p.told);
        p.told = now;
        for (Map.Entry<String, Win> e : p.windows.entrySet()) {
            if (p.active.containsValue(e.getKey())) {
                continue;
            }
            boolean released = justReleased.contains(e.getKey());
            if (released ? now != null : changed) {
                for (Window s : e.getValue().sockets.keySet()) {
                    s.sound(false, false, now);
                }
            }
        }
    }

    /**
     * Sends every window its device list when what the lists are built from changed.
     *
     * @return whether they were sent
     */
    private static boolean sendListIfChanged(Person p) {
        StringBuilder key = new StringBuilder().append(p.multi).append('|');
        for (Map.Entry<String, Device> e : p.devices.entrySet()) {
            Device d = e.getValue();
            Room r = deviceRoom(p, e.getKey());
            key.append(e.getKey()).append(',').append(d.kind).append(',').append(d.name()).append(',')
                    .append(p.active.get(e.getKey())).append(',').append(r).append(';');
        }
        key.append('|');
        for (Map.Entry<String, Win> e : p.windows.entrySet()) {
            if (!e.getValue().sockets.isEmpty()) {
                key.append(e.getKey()).append('=').append(e.getValue().room()).append(';');
            }
        }
        String k = key.toString();
        if (k.equals(p.listKey)) {
            return false;
        }
        p.listKey = k;
        for (Map.Entry<String, Win> e : p.windows.entrySet()) {
            if (e.getValue().sockets.isEmpty()) {
                continue;
            }
            List<DeviceView> items = list(p, e.getKey());
            for (Window s : e.getValue().sockets.keySet()) {
                s.devices(p.multi, items);
            }
        }
        return true;
    }

    /** The room a device is in: its active window's, else its most recently focused or joined window's. */
    private static Room deviceRoom(Person p, String deviceId) {
        String active = p.active.get(deviceId);
        if (active != null && p.windows.get(active) != null && p.windows.get(active).room() != null) {
            return p.windows.get(active).room();
        }
        Room room = null;
        long best = -1;
        for (Win w : p.windows.values()) {
            if (deviceId.equals(w.deviceId) && !w.sockets.isEmpty() && w.seen > best && w.room() != null) {
                best = w.seen;
                room = w.room();
            }
        }
        if (room == null) {
            Device d = p.devices.get(deviceId);
            room = d == null ? null : d.lastRoom;
        }
        return room;
    }

    /** The device list as window {@code windowId} sees it. */
    private static List<DeviceView> list(Person p, String windowId) {
        Win me = p.windows.get(windowId);
        Room mine = me == null ? null : me.room();
        List<DeviceView> out = new ArrayList<>();
        for (Map.Entry<String, Device> e : p.devices.entrySet()) {
            String id = e.getKey();
            Device d = e.getValue();
            String active = p.active.get(id);
            Room r = deviceRoom(p, id);
            boolean differs = r != null && (mine == null || !r.id().equals(mine.id()));
            out.add(new DeviceView(id, d.kind, d.name(), active != null, me != null && id.equals(me.deviceId),
                    windowId.equals(active), differs && !r.alone() ? r.name() : null, differs && r.alone()));
        }
        return out;
    }

    /** The only (or first) active window of {@code key}, or {@code null} (tests). */
    String holder(String key) {
        synchronized (lock) {
            Person p = people.get(key);
            return p == null || p.active.isEmpty() ? null : p.active.values().iterator().next();
        }
    }

    /** The active windows of {@code key} in activation order (tests). */
    List<String> activeWindows(String key) {
        synchronized (lock) {
            Person p = people.get(key);
            return p == null ? List.of() : List.copyOf(p.active.values());
        }
    }

    /** The combined mute for {@code key}, or {@code null} (tests). */
    Boolean muted(String key) {
        synchronized (lock) {
            Person p = people.get(key);
            return p == null ? null : combinedMute(p);
        }
    }

    /** Whether {@code multiOutput} is on for {@code key} (tests). */
    boolean multi(String key) {
        synchronized (lock) {
            Person p = people.get(key);
            if (p != null) {
                return p.multi;
            }
            Boolean r = rememberedMulti.get(key);
            return r != null && r;
        }
    }

    /** How many people are tracked (tests: nothing is kept for people with no windows). */
    int size() {
        synchronized (lock) {
            return people.size();
        }
    }
}
