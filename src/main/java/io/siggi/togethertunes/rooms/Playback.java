package io.siggi.togethertunes.rooms;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.function.Consumer;

/**
 * The room timeline's state machine ({@code docs/rooms.md#room-state}): play, pause, seek,
 * advancing to the next entry, and resuming after a restart. Every change re-anchors the
 * {@link Timeline} through {@link RoomTx#timeline}, and the executor then reschedules the advance
 * task ({@link #advanceDelayMs}) for the new anchor.
 *
 * <p>These are the primitives only: they run inside a {@link RoomMutation} on the room's
 * executor and check no permissions (the queue operations do that). Entries whose item isn't
 * ready ({@link QueueEntry#ready()}) stay in the queue and are skipped over when choosing the
 * next entry; they become eligible as soon as their item is ready.
 *
 * <p>Every switch on {@link PlaybackState} is exhaustive with no {@code default}: a new state
 * must say what each operation means for it.
 */
public final class Playback {
    private Playback() {
    }

    /**
     * Manual play order ({@code owner} and {@code open} modes): by queue position, then time
     * added. The pinned flag doesn't count here (pins are a {@code vote} mode thing).
     */
    static final Comparator<QueueEntry> MANUAL_ORDER = Comparator
            .comparingDouble(QueueEntry::position)
            .thenComparingLong(QueueEntry::addedAt)
            .thenComparing(QueueEntry::id);

    /** Order of the suggestions: oldest first. */
    static final Comparator<QueueEntry> SUGGESTION_ORDER = Comparator
            .comparingLong(QueueEntry::addedAt)
            .thenComparing(QueueEntry::id);

    /**
     * Play order in {@code vote} mode: pinned entries first (in the order they were pinned, kept
     * in their positions), then by votes, descending, ties broken by time added.
     */
    static Comparator<QueueEntry> voteOrder(RoomState state) {
        return Comparator
                .comparing((QueueEntry e) -> !e.pinned())
                .thenComparingDouble(e -> e.pinned() ? e.position() : 0)
                .thenComparingInt(e -> e.pinned() ? 0 : -state.voteTotal(e.id()))
                .thenComparingLong(QueueEntry::addedAt)
                .thenComparingDouble(QueueEntry::position)
                .thenComparing(QueueEntry::id);
    }

    /** The order the room's control mode plays the queue in ({@code docs/rooms.md#control-modes}). */
    static Comparator<QueueEntry> order(RoomState state) {
        return switch (state.controlMode()) {
            case OWNER, REQUEST, OPEN -> MANUAL_ORDER;
            case VOTE -> voteOrder(state);
        };
    }

    /**
     * The queued entries in the order they will play (a new list): the manually added section in
     * the control mode's order ({@link #order}) and the autoplay section by position, combined by
     * the room setting {@code autoplay.requestsFirst} ({@code docs/rooms.md#autoplay}):
     * {@code first} plays every manual entry before the autoplay ones; {@code alternate} takes
     * turns, one from each section, starting with the section the current entry isn't from (a
     * manual entry first when nothing plays or an autoplay entry plays), and once one section runs
     * out the rest of the other follows.
     */
    public static List<QueueEntry> playOrder(RoomState state) {
        List<QueueEntry> manual = sectionOrder(state, QueueEntry.Section.MANUAL);
        List<QueueEntry> autoplay = sectionOrder(state, QueueEntry.Section.AUTOPLAY);
        if (autoplay.isEmpty()) {
            return manual;
        }
        List<QueueEntry> out = new ArrayList<>(manual.size() + autoplay.size());
        if (manual.isEmpty() || !state.settings().autoplayAlternate()) {
            out.addAll(manual);
            out.addAll(autoplay);
            return out;
        }
        QueueEntry current = state.current();
        boolean autoplayNext = current != null && !current.autoplay();
        int m = 0;
        int a = 0;
        while (m < manual.size() || a < autoplay.size()) {
            if (autoplayNext ? a < autoplay.size() : m >= manual.size()) {
                out.add(autoplay.get(a++));
            } else {
                out.add(manual.get(m++));
            }
            autoplayNext = !autoplayNext;
        }
        return out;
    }

    /**
     * The queued entries of one section in their order (a new list): the manual section in the
     * control mode's order ({@link #order}), the autoplay section by position.
     */
    public static List<QueueEntry> sectionOrder(RoomState state, QueueEntry.Section section) {
        List<QueueEntry> out = new ArrayList<>();
        for (QueueEntry e : state.queue()) {
            if (e.section() == section) {
                out.add(e);
            }
        }
        out.sort(section == QueueEntry.Section.MANUAL ? order(state) : MANUAL_ORDER);
        return out;
    }

    /** The suggestions, oldest first (a new list). */
    public static List<QueueEntry> suggestionOrder(RoomState state) {
        List<QueueEntry> out = new ArrayList<>(state.suggestions());
        out.sort(SUGGESTION_ORDER);
        return out;
    }

    /**
     * The current entry has this long (ms) or less left: the planned next entry is committed
     * ({@code docs/rooms.md#planned-next}).
     */
    public static final long COMMIT_BEFORE_END_MS = 5000;
    /**
     * A natural end more than this late (ms; the advance task ran late, or the entry's duration
     * shrank) starts the next entry now instead of at its planned time.
     */
    static final long MAX_LATE_START_MS = 2000;

    /** The first queued entry that is ready to play, or {@code null}. Not-ready entries are skipped over. */
    public static QueueEntry nextEligible(RoomState state) {
        for (QueueEntry e : playOrder(state)) {
            if (e.ready()) {
                return e;
            }
        }
        return null;
    }

    /**
     * The entry that plays when the current one ends (or is skipped): the committed next entry
     * ({@link RoomState#committedNextId()}) while it is still queued and ready, otherwise the first
     * eligible one ({@link #nextEligible}). {@code null} if nothing would play.
     */
    public static QueueEntry nextToPlay(RoomState state) {
        String committed = state.committedNextId();
        if (committed != null) {
            for (QueueEntry e : state.queue()) {
                if (e.id().equals(committed)) {
                    if (e.ready()) {
                        return e;
                    }
                    break;
                }
            }
        }
        return nextEligible(state);
    }

    /**
     * Works out the planned next entry ({@code timeline.next}, {@code docs/rooms.md#planned-next})
     * after a mutation, and announces it ({@link RoomEvent.NextChanged}) when it changed. While the
     * timeline plays an entry of known duration, it is {@link #nextToPlay} starting at the entry's
     * end plus the transition gap; with {@link #COMMIT_BEFORE_END_MS} or less left it is committed:
     * votes, new requests, autoplay and other entries' readiness no longer change it, only people
     * who may reorder the queue do ({@link ControlPolicy#mayReorder}). Paused, idle, a seek that
     * leaves more than that, or a new current entry un-commit it.
     */
    static void updateNext(RoomTx tx) {
        RoomState s = tx.state();
        PlannedNext next = planNext(s, tx.now());
        if (!java.util.Objects.equals(next, s.next())) {
            s.next(next);
            tx.event(new RoomEvent.NextChanged());
        }
    }

    /** {@link #updateNext} without announcing it: when the room is loaded, before anyone joined. */
    static void initNext(RoomTx tx) {
        tx.state().next(planNext(tx.state(), tx.now()));
    }

    private static PlannedNext planNext(RoomState s, long now) {
        QueueEntry current = s.current();
        Timeline t = s.timeline();
        OptionalLong end = current == null || current.lengthMs() == null ? OptionalLong.empty()
                : t.endsAtServerMs(current.lengthMs());
        QueueEntry next = end.isEmpty() ? null : nextToPlay(s);
        if (next == null) {
            s.committedNextId(null);
            return null;
        }
        boolean commit = end.getAsLong() - now <= COMMIT_BEFORE_END_MS;
        s.committedNextId(commit ? next.id() : null);
        return new PlannedNext(next.id(), end.getAsLong() + s.settings().transitionGapMs(), commit);
    }

    /**
     * Milliseconds from {@code nowMs} until the planned next entry is to be committed ({@code 0}
     * if due), or empty if there is nothing to commit (no planned next entry, or already committed).
     */
    static OptionalLong commitDelayMs(RoomState state, long nowMs) {
        PlannedNext next = state.next();
        QueueEntry current = state.current();
        if (next == null || next.committed() || current == null || current.lengthMs() == null) {
            return OptionalLong.empty();
        }
        OptionalLong end = state.timeline().endsAtServerMs(current.lengthMs());
        return end.isEmpty() ? OptionalLong.empty()
                : OptionalLong.of(Math.max(0, end.getAsLong() - COMMIT_BEFORE_END_MS - nowMs));
    }

    /**
     * Ends the current entry (if any) as {@code endedAs} ({@link QueueEntry.State#PLAYED} at its
     * natural end, {@link QueueEntry.State#SKIPPED} when skipped) and starts the next eligible
     * entry at position 0, or goes idle when there is none. Item statuses are read again first,
     * so entries whose ingest finished in the meantime are eligible. A skip is an abrupt start
     * ({@link #advance(RoomTx, QueueEntry.State, boolean)}); a natural end isn't.
     *
     * @return the entry now playing, or {@code null} if the room is idle
     */
    public static QueueEntry advance(RoomTx tx, QueueEntry.State endedAs) throws SQLException {
        return advance(tx, endedAs, endedAs == QueueEntry.State.SKIPPED);
    }

    /**
     * {@link #advance(RoomTx, QueueEntry.State)}; with {@code abrupt} (a skip, a start from idle:
     * anything but the natural end of the previous entry) the next entry starts at
     * {@link RoomTx#abruptStartAt()}, which is in the future while the room's program output
     * runs, so the stream plays it from 0:00 too ({@code docs/rooms.md#room-state}). At a natural
     * end the next entry starts after the room's transition gap
     * ({@link RoomSettings#transitionGapMs()}, {@code docs/rooms.md#transitions}), at once without one.
     */
    public static QueueEntry advance(RoomTx tx, QueueEntry.State endedAs, boolean abrupt) throws SQLException {
        if (endedAs != QueueEntry.State.PLAYED && endedAs != QueueEntry.State.SKIPPED) {
            throw new IllegalArgumentException("an entry ends as played or skipped, not " + endedAs);
        }
        RoomState s = tx.state();
        s.refreshItems(tx.store().itemInfo(s));
        QueueEntry next = nextToPlay(s);
        String roomId = s.id();
        long now = tx.now();
        QueueEntry ended = s.current();
        // where the ended entry ends on the timeline: the planned start of the next one
        // (docs/rooms.md#planned-next), so clients that started it themselves stay in sync
        OptionalLong endedAt = ended == null || ended.lengthMs() == null ? OptionalLong.empty()
                : s.timeline().endsAtServerMs(ended.lengthMs());
        if (ended != null) {
            String id = ended.id();
            tx.persist(c -> {
                RoomStore.setEntryState(c, roomId, id, endedAs, null, now);
                return null;
            });
            tx.event(new RoomEvent.EntryStateChanged(id, endedAs));
        }
        if (next == null) {
            s.current(null);
            tx.timeline(Timeline.IDLE);
            return null;
        }
        QueueEntry playing = next.withState(QueueEntry.State.PLAYING, now);
        tx.persist(c -> {
            RoomStore.setEntryState(c, roomId, playing.id(), QueueEntry.State.PLAYING, now, now);
            return null;
        });
        tx.event(new RoomEvent.EntryStateChanged(playing.id(), QueueEntry.State.PLAYING));
        PlayHistory.started(tx, playing);
        s.forget(playing.id());
        s.current(playing);
        int gap = s.settings().transitionGapMs();
        if (abrupt) {
            tx.timeline(Timeline.startingAt(playing.id(), tx.abruptStartAt()));
        } else if (ended != null) {
            // at its planned time (docs/rooms.md#planned-next): the ended entry's end on the
            // timeline (not when this task happens to run) plus the transition gap
            // (docs/rooms.md#transitions); until then it is silent at 0, like a delayed start
            long endMs = endedAt.isPresent() && endedAt.getAsLong() >= now - MAX_LATE_START_MS
                    ? Math.min(endedAt.getAsLong(), now) : now;
            tx.timeline(Timeline.startingAt(playing.id(), endMs + gap));
        } else {
            tx.timeline(Timeline.playing(playing.id(), now, 0));
        }
        return playing;
    }

    /**
     * Starts the next eligible entry if the room is idle (for example after something was added
     * to an empty queue, or an item became ready). An abrupt start: it may begin a moment later
     * while the program output runs ({@link #advance(RoomTx, QueueEntry.State, boolean)}).
     *
     * @return whether it started something
     */
    public static boolean startIfIdle(RoomTx tx) throws SQLException {
        return switch (tx.state().timeline().state()) {
            case IDLE -> {
                RoomState s = tx.state();
                s.refreshItems(tx.store().itemInfo(s));
                yield nextEligible(s) != null && advance(tx, QueueEntry.State.PLAYED, true) != null;
            }
            case PLAYING, PAUSED -> false;
        };
    }

    /**
     * Some item changed status ({@code docs/rooms.md#room-state}: an entry becomes eligible as
     * soon as its item is ready). Reads the status and duration of the items of the current,
     * queued and suggested entries again; the entries that changed are announced
     * ({@link RoomEvent.EntryItemsChanged}, so clients see e.g. {@code processing -> ready} or
     * {@code failed}). Then a current entry whose item can never play now ({@code failed},
     * {@code purged}) is skipped, and an idle room starts the next eligible entry. A room that is
     * playing or paused keeps going; the entry that turned ready is picked up when the timeline
     * advances. Failed entries stay in the queue (shown as failed) and are skipped over.
     *
     * @return whether anything changed
     */
    public static boolean itemsChanged(RoomTx tx) throws SQLException {
        RoomState s = tx.state();
        Map<String, QueueEntry> before = new HashMap<>();
        if (s.current() != null) {
            before.put(s.current().id(), s.current());
        }
        for (QueueEntry e : s.queue()) {
            before.put(e.id(), e);
        }
        for (QueueEntry e : s.suggestions()) {
            before.put(e.id(), e);
        }
        s.refreshItems(tx.store().itemInfo(s));
        List<String> changed = new ArrayList<>();
        Consumer<QueueEntry> check = e -> {
            QueueEntry old = before.get(e.id());
            if (old != null && !old.equals(e)) {
                changed.add(e.id());
            }
        };
        if (s.current() != null) {
            check.accept(s.current());
        }
        s.queue().forEach(check);
        s.suggestions().forEach(check);
        if (!changed.isEmpty()) {
            tx.event(new RoomEvent.EntryItemsChanged(changed));
        }
        QueueEntry current = s.current();
        if (current != null && ("failed".equals(current.itemStatus()) || "purged".equals(current.itemStatus()))) {
            advance(tx, QueueEntry.State.SKIPPED);
            return true;
        }
        if (current != null && changed.contains(current.id())) {
            tx.rescheduleAdvance(); // its duration may have changed
        }
        return startIfIdle(tx) || !changed.isEmpty();
    }

    /**
     * What the pages show of an item changed besides its status (an edited title, artist or album; a
     * new cover or card, {@link io.siggi.togethertunes.ingest.ItemStatusListener#itemDetailsChanged}):
     * if the current entry or a waiting one plays it, {@link RoomEvent.ItemDetailsChanged} makes the
     * room send its state again (with the item's new title and cover URL).
     *
     * @return whether the room has the item
     */
    public static boolean itemDetailsChanged(RoomTx tx, String itemId) {
        RoomState s = tx.state();
        boolean has = s.current() != null && itemId.equals(s.current().itemId());
        for (QueueEntry e : s.queue()) {
            has |= itemId.equals(e.itemId());
        }
        for (QueueEntry e : s.suggestions()) {
            has |= itemId.equals(e.itemId());
        }
        if (has) {
            tx.event(new RoomEvent.ItemDetailsChanged(itemId));
        }
        return has;
    }

    /**
     * Resumes a paused timeline from its position; when idle, starts the next eligible entry.
     *
     * @return whether the timeline changed
     */
    public static boolean play(RoomTx tx) throws SQLException {
        Timeline t = tx.state().timeline();
        return switch (t.state()) {
            case PAUSED -> {
                tx.timeline(Timeline.playing(t.entryId(), tx.now(), clamp(tx.state(), t.anchorPositionMs())));
                yield true;
            }
            case IDLE -> startIfIdle(tx);
            case PLAYING -> false;
        };
    }

    /**
     * Pauses a playing timeline at its current position.
     *
     * @return whether the timeline changed
     */
    public static boolean pause(RoomTx tx) {
        Timeline t = tx.state().timeline();
        return switch (t.state()) {
            case PLAYING -> {
                tx.timeline(Timeline.paused(t.entryId(), tx.now(), clamp(tx.state(), t.positionAt(tx.now()))));
                yield true;
            }
            case PAUSED, IDLE -> false;
        };
    }

    /**
     * Moves the position in the current entry to {@code positionMs} (clamped to the entry), in the
     * same state. A seek to the end of a playing entry advances right away (the advance task is
     * due).
     *
     * @return whether the timeline changed ({@code false} when idle)
     */
    public static boolean seek(RoomTx tx, long positionMs) {
        Timeline t = tx.state().timeline();
        long pos = clamp(tx.state(), positionMs);
        return switch (t.state()) {
            case PLAYING -> {
                tx.timeline(Timeline.playing(t.entryId(), tx.now(), pos));
                yield true;
            }
            case PAUSED -> {
                tx.timeline(Timeline.paused(t.entryId(), tx.now(), pos));
                yield true;
            }
            case IDLE -> false;
        };
    }

    /**
     * Milliseconds from {@code nowMs} until the current entry ends and the advance task must run
     * ({@code 0} if overdue), or empty if the timeline doesn't move towards an end: idle, paused,
     * or an entry whose duration isn't known.
     */
    static OptionalLong advanceDelayMs(RoomState state, long nowMs) {
        QueueEntry current = state.current();
        if (current == null || current.lengthMs() == null) {
            return OptionalLong.empty();
        }
        OptionalLong end = state.timeline().endsAtServerMs(current.lengthMs());
        return end.isPresent() ? OptionalLong.of(Math.max(0, end.getAsLong() - nowMs)) : OptionalLong.empty();
    }

    /**
     * The advance task: if the current entry has reached its end, ends it as played and moves on
     * ({@link #advance}). If it ran early (or the timeline moved since), asks for a reschedule.
     */
    static void advanceIfDue(RoomTx tx) throws SQLException {
        OptionalLong delay = advanceDelayMs(tx.state(), tx.now());
        if (delay.isEmpty()) {
            return;
        }
        if (delay.getAsLong() > 0) {
            tx.rescheduleAdvance();
            return;
        }
        advance(tx, QueueEntry.State.PLAYED);
    }

    /**
     * Run once when a room's executor starts (at server start for every playing room): a playing
     * room resumes from its computed position, or from the start of the entry if the server was
     * down for longer than the entry's remaining time. A current entry whose item can't be played
     * any more (its item isn't {@code ready}, e.g. purged) is skipped. Paused and idle rooms stay
     * as they are. If the timeline is kept, nothing is written. The advance task is scheduled
     * afterwards.
     */
    static void resume(RoomTx tx) throws SQLException {
        RoomState s = tx.state();
        Timeline t = s.timeline();
        switch (t.state()) {
            case PLAYING -> {
                s.refreshItems(tx.store().itemInfo(s));
                QueueEntry current = s.current();
                if (!"ready".equals(current.itemStatus())) {
                    advance(tx, QueueEntry.State.SKIPPED);
                } else if (current.lengthMs() != null && t.positionAt(tx.now()) >= current.lengthMs()) {
                    tx.timeline(Timeline.playing(current.id(), tx.now(), 0));
                }
            }
            case PAUSED, IDLE -> {
            }
        }
        tx.rescheduleAdvance();
    }

    /** {@code positionMs} clamped to {@code [0, duration of the current entry]} (or just {@code >= 0}). */
    private static long clamp(RoomState state, long positionMs) {
        QueueEntry current = state.current();
        long pos = Math.max(0, positionMs);
        return current == null || current.lengthMs() == null ? pos : Math.min(pos, current.lengthMs());
    }
}
