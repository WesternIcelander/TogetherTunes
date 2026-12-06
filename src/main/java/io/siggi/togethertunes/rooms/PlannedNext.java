package io.siggi.togethertunes.rooms;

import java.util.Objects;

/**
 * The entry a playing room plans to play next, and when ({@code docs/rooms.md#planned-next}): sent
 * as {@code timeline.next} so clients can preload it and start it themselves at
 * {@code startsAtServerMs} without waiting for the server's message. Worked out by
 * {@link Playback#updateNext} after every mutation.
 *
 * @param entryId          the queued entry that plays next
 * @param startsAtServerMs when it starts (server time, epoch ms): the current entry's end on the
 *                         timeline plus the room's transition gap
 * @param committed        the current entry has {@link Playback#COMMIT_BEFORE_END_MS} or less left:
 *                         only people who may reorder the queue can still change it
 */
public record PlannedNext(String entryId, long startsAtServerMs, boolean committed) {
    public PlannedNext {
        Objects.requireNonNull(entryId, "entryId");
    }
}
