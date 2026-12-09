-- =============================================================================
-- V5.7.2: Idempotent upgrade for copilot_conversations (custom_title, pinned)
-- and copilot_turns (response_metadata) on historical MySQL/MariaDB restores.
-- Safe to run repeatedly on both legacy backups and fresh databases.
-- =============================================================================

CREATE TABLE IF NOT EXISTS copilot_conversations (
    conversation_id VARCHAR(96) PRIMARY KEY,
    user_id BIGINT NOT NULL,
    status VARCHAR(16) NOT NULL,
    custom_title VARCHAR(255) NULL,
    pinned TINYINT(1) NOT NULL DEFAULT 0,
    active_farm_id VARCHAR(128),
    active_field_id VARCHAR(128),
    active_diagnosis_id VARCHAR(128),
    active_recommendation_id VARCHAR(128),
    active_run_id VARCHAR(128),
    active_action_id VARCHAR(128),
    active_task_id VARCHAR(128),
    active_outcome_id VARCHAR(128),
    last_intent VARCHAR(64),
    summary_json LONGTEXT,
    summary_version INT NOT NULL DEFAULT 0,
    turn_count INT NOT NULL DEFAULT 0,
    version BIGINT NOT NULL DEFAULT 0,
    pending_type VARCHAR(64),
    pending_question TEXT,
    pending_created_turn INT,
    pending_expires_after_turn INT,
    created_at TIMESTAMP(3) NULL,
    updated_at TIMESTAMP(3) NULL,
    expires_at TIMESTAMP(3) NULL,
    INDEX idx_copilot_conversations_user_updated (user_id, updated_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

SET @col_custom_title := (
    SELECT COUNT(*) FROM information_schema.COLUMNS
    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'copilot_conversations' AND COLUMN_NAME = 'custom_title'
);
SET @sql_custom_title := IF(
    @col_custom_title = 0,
    'ALTER TABLE copilot_conversations ADD COLUMN custom_title VARCHAR(255) NULL AFTER status',
    'SELECT 1'
);
PREPARE stmt_ct FROM @sql_custom_title;
EXECUTE stmt_ct;
DEALLOCATE PREPARE stmt_ct;

SET @col_pinned := (
    SELECT COUNT(*) FROM information_schema.COLUMNS
    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'copilot_conversations' AND COLUMN_NAME = 'pinned'
);
SET @sql_pinned := IF(
    @col_pinned = 0,
    'ALTER TABLE copilot_conversations ADD COLUMN pinned TINYINT(1) NOT NULL DEFAULT 0 AFTER custom_title',
    'SELECT 1'
);
PREPARE stmt_pin FROM @sql_pinned;
EXECUTE stmt_pin;
DEALLOCATE PREPARE stmt_pin;

SET @col_resp_meta := (
    SELECT COUNT(*) FROM information_schema.COLUMNS
    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'copilot_turns' AND COLUMN_NAME = 'response_metadata'
);
SET @sql_resp_meta := IF(
    @col_resp_meta = 0,
    'ALTER TABLE copilot_turns ADD COLUMN response_metadata LONGTEXT NULL AFTER result_json',
    'SELECT 1'
);
PREPARE stmt_rm FROM @sql_resp_meta;
EXECUTE stmt_rm;
DEALLOCATE PREPARE stmt_rm;
