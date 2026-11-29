-- Account deletion (docs/auth.md#deleting-an-account, docs/data-model.md#users): a deleted account
-- stays as a tombstone row so history keeps pointing at it. deleted_at is when it was deleted (epoch
-- ms; NULL = a live account). Its personal fields are wiped at deletion (username 'deleted:<id>',
-- display name 'Deleted user', no email or picture, disabled) and its personal rows removed.
ALTER TABLE users ADD COLUMN deleted_at BIGINT NULL;
