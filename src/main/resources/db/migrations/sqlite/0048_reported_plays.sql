-- Plays an app reports (POST /api/me/plays, docs/api.md, docs/apps.md#offline-plays): played with
-- no connection ('offline') or in the app's local alone mode ('app'). source: NULL for rows the
-- server wrote itself (a song starting in a room or the alone room). client_id: the app's UUIDv7
-- for the play, unique per user so a resent play is ignored (NULL for the server's own rows; NULLs
-- don't collide).
ALTER TABLE play_history ADD COLUMN source TEXT NULL;
ALTER TABLE play_history ADD COLUMN client_id TEXT NULL;
CREATE UNIQUE INDEX play_history_user_id_client_id ON play_history (user_id, client_id);
