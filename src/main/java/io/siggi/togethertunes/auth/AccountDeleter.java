package io.siggi.togethertunes.auth;

/**
 * Deletes an account ({@code docs/auth.md#deleting-an-account}); the service is
 * {@code rooms.AccountDeletion}, which also deletes the rooms the user owns. The caller checked who
 * may do it and the confirmation.
 */
@FunctionalInterface
public interface AccountDeleter {
    /** Audit action of a deleted account (actor: the admin or the user; target: the user id). */
    String AUDIT_DELETED = "user.deleted";

    /**
     * Deletes user {@code userId}.
     *
     * @param actorUserId the admin, or the user themselves
     * @param clientIp    for the audit row only
     * @throws io.siggi.togethertunes.http.HttpError {@code 404 user_not_found}, {@code 409 last_admin}
     */
    void delete(String userId, String actorUserId, String clientIp) throws Exception;
}
