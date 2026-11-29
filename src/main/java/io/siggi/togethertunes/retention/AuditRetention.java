package io.siggi.togethertunes.retention;

import io.siggi.togethertunes.db.Database;
import io.siggi.togethertunes.db.EpochMs;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Clock;
import java.util.Objects;

/**
 * Audit log retention ({@code docs/auth.md#audit-log}), run by the {@link RetentionSweeper} after
 * each sweep: deletes the audit rows older than {@code retention.auditDays} (read at each run;
 * {@code 0} keeps the log forever), i.e. those with {@code at < now - days}, in bounded batches
 * (one transaction each). A row exactly {@code days} old stays until the next run.
 */
public final class AuditRetention {
    static final int BATCH = 1000;
    private static final long DAY_MS = 24L * 60 * 60 * 1000;

    private final Database db;
    private final RetentionSweeper.Days days;
    private final Clock clock;
    private int batch = BATCH;

    public AuditRetention(Database db, RetentionSweeper.Days days, Clock clock) {
        this.db = Objects.requireNonNull(db);
        this.days = Objects.requireNonNull(days);
        this.clock = Objects.requireNonNull(clock);
    }

    /** Rows deleted per transaction (default {@value #BATCH}). */
    public AuditRetention batchSize(int rows) {
        if (rows < 1) {
            throw new IllegalArgumentException("batch size must be at least 1");
        }
        this.batch = rows;
        return this;
    }

    /** One run: @return how many audit rows were deleted. */
    public int sweep() throws SQLException {
        int d = days.get();
        if (d <= 0) {
            return 0;
        }
        long cutoff = EpochMs.now(clock) - d * DAY_MS;
        int total = 0;
        while (!Thread.currentThread().isInterrupted()) {
            int n = db.write(c -> {
                try (PreparedStatement ps = c.prepareStatement("DELETE FROM audit_log WHERE id IN"
                        + " (SELECT id FROM audit_log WHERE at < ? ORDER BY at LIMIT ?)")) {
                    ps.setLong(1, cutoff);
                    ps.setInt(2, batch);
                    return ps.executeUpdate();
                }
            });
            total += n;
            if (n < batch) {
                break;
            }
        }
        return total;
    }
}
