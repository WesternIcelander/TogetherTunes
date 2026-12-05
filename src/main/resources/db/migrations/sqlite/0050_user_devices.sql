-- The names users give their devices (docs/data-model.md, docs/ui.md "Play on several devices",
-- docs/api.md: PUT /api/me/devices/{deviceId}). A device is a browser profile or an app install,
-- named by the random device id it sends with the WebSocket join. Only named devices have a row
-- (resetting the name deletes it); last_seen_at moves when the device joins (at most once a day),
-- and rows unseen for 180 days are swept. No IP address or user agent.
CREATE TABLE user_devices (
    user_id      TEXT   NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    device_id    TEXT   NOT NULL,
    name         TEXT   NOT NULL,
    updated_at   BIGINT NOT NULL,
    last_seen_at BIGINT NOT NULL,
    PRIMARY KEY (user_id, device_id)
);
CREATE INDEX user_devices_last_seen ON user_devices (last_seen_at);
