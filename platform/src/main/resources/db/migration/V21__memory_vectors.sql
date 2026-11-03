ALTER TABLE memory_items
    ADD COLUMN embedding_model_id VARCHAR(64) NOT NULL DEFAULT '',
    ADD COLUMN embedding JSONB;
