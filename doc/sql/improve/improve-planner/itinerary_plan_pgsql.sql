ALTER TABLE user_episodic_memory
    ADD COLUMN polarity VARCHAR(16) NOT NULL DEFAULT 'NEUTRAL',
    ADD CONSTRAINT ck_episodic_polarity CHECK (polarity IN ('AVOID', 'PREFER', 'NEUTRAL'));