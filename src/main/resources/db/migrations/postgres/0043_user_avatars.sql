-- Profile pictures (docs/data-model.md#users): the version of the user's picture, epoch ms of its
-- last change, which the served URL carries (/avatars/<id>.jpg?v=<version>); NULL = no picture.
-- The file itself is <data>/avatars/<userId>.jpg (256x256 JPEG, re-encoded by the server).
ALTER TABLE users ADD COLUMN avatar_version BIGINT NULL;
