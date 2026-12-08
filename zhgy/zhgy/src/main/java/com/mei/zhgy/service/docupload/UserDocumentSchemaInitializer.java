package com.mei.zhgy.service.docupload;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.Statement;
import java.util.List;

/**
 * Idempotent runtime schema bridge for V5.7.1 user document upload, outbox,
 * multimodal media alignment, and Overlay KG tables.
 */
@Component
public class UserDocumentSchemaInitializer {
    private static final Logger log = LoggerFactory.getLogger(UserDocumentSchemaInitializer.class);

    private static final List<String> DDL = List.of(
            """
            CREATE TABLE IF NOT EXISTS user_documents (
                doc_id VARCHAR(96) NOT NULL,
                owner_user_id BIGINT NOT NULL,
                session_id VARCHAR(128) NULL,
                file_name VARCHAR(255) NOT NULL,
                content_type VARCHAR(128) NOT NULL,
                file_size BIGINT NOT NULL,
                sha256 CHAR(64) NOT NULL,
                track VARCHAR(24) NOT NULL,
                requested_mode VARCHAR(24) NOT NULL DEFAULT 'AUTO',
                domain_classification VARCHAR(32) NULL,
                crop_scope VARCHAR(32) NOT NULL DEFAULT 'none',
                classification_confidence DOUBLE NULL,
                classification_reason VARCHAR(255) NULL,
                cos_prefix VARCHAR(512) NOT NULL,
                cos_raw_key VARCHAR(512) NOT NULL,
                cos_upload_id VARCHAR(255) NULL,
                status VARCHAR(32) NOT NULL,
                fast_ready_at TIMESTAMP(3) NULL,
                deep_ready_at TIMESTAMP(3) NULL,
                page_count INT NOT NULL DEFAULT 0,
                chunk_count INT NOT NULL DEFAULT 0,
                media_count INT NOT NULL DEFAULT 0,
                is_scanned BOOLEAN NOT NULL DEFAULT FALSE,
                error_message VARCHAR(512) NULL,
                version BIGINT NOT NULL DEFAULT 0,
                created_at TIMESTAMP(3) NOT NULL,
                updated_at TIMESTAMP(3) NOT NULL,
                PRIMARY KEY (doc_id),
                INDEX idx_user_docs_owner_status (owner_user_id, status),
                INDEX idx_user_docs_owner_sha_track (owner_user_id, sha256, track),
                INDEX idx_user_docs_owner_session (owner_user_id, session_id, status),
                INDEX idx_user_docs_track_updated (track, status, updated_at)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci
            """,
            """
            CREATE TABLE IF NOT EXISTS doc_ingest_jobs (
                job_id VARCHAR(96) NOT NULL,
                doc_id VARCHAR(96) NOT NULL,
                owner_user_id BIGINT NOT NULL,
                queue_name VARCHAR(32) NOT NULL,
                job_type VARCHAR(32) NOT NULL,
                status VARCHAR(32) NOT NULL,
                progress_pct INT NOT NULL DEFAULT 0,
                stage_message VARCHAR(255) NULL,
                attempts INT NOT NULL DEFAULT 0,
                max_attempts INT NOT NULL DEFAULT 3,
                next_run_at TIMESTAMP(3) NOT NULL,
                locked_until TIMESTAMP(3) NULL,
                error_message VARCHAR(512) NULL,
                version BIGINT NOT NULL DEFAULT 0,
                created_at TIMESTAMP(3) NOT NULL,
                updated_at TIMESTAMP(3) NOT NULL,
                PRIMARY KEY (job_id),
                INDEX idx_doc_jobs_doc (doc_id),
                INDEX idx_doc_jobs_poll (status, queue_name, next_run_at),
                INDEX idx_doc_jobs_owner (owner_user_id, status)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci
            """,
            """
            CREATE TABLE IF NOT EXISTS doc_outbox_events (
                event_id VARCHAR(96) NOT NULL,
                doc_id VARCHAR(96) NOT NULL,
                owner_user_id BIGINT NOT NULL,
                event_type VARCHAR(48) NOT NULL,
                payload_json LONGTEXT NOT NULL,
                priority INT NOT NULL DEFAULT 50,
                status VARCHAR(24) NOT NULL,
                attempts INT NOT NULL DEFAULT 0,
                next_retry_at TIMESTAMP(3) NOT NULL,
                last_error VARCHAR(512) NULL,
                created_at TIMESTAMP(3) NOT NULL,
                updated_at TIMESTAMP(3) NOT NULL,
                PRIMARY KEY (event_id),
                INDEX idx_doc_outbox_poll (status, priority, next_retry_at),
                INDEX idx_doc_outbox_doc (doc_id)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci
            """,
            """
            CREATE TABLE IF NOT EXISTS user_doc_chunks (
                chunk_id VARCHAR(160) NOT NULL,
                doc_id VARCHAR(96) NOT NULL,
                owner_user_id BIGINT NOT NULL,
                scope VARCHAR(24) NOT NULL,
                session_id VARCHAR(128) NULL,
                crop_scope VARCHAR(32) NOT NULL DEFAULT 'none',
                unit_type VARCHAR(24) NOT NULL DEFAULT 'TEXT',
                media_id VARCHAR(96) NULL,
                chunk_index INT NOT NULL,
                page_num INT NOT NULL DEFAULT 1,
                content LONGTEXT NOT NULL,
                content_hash CHAR(64) NOT NULL,
                is_fast_lane BOOLEAN NOT NULL DEFAULT FALSE,
                created_at TIMESTAMP(3) NOT NULL,
                PRIMARY KEY (chunk_id),
                INDEX idx_user_doc_chunks_doc (doc_id, owner_user_id),
                INDEX idx_user_doc_chunks_owner_scope (owner_user_id, scope, crop_scope),
                INDEX idx_user_doc_chunks_session (owner_user_id, session_id, scope)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci
            """,
            """
            CREATE TABLE IF NOT EXISTS doc_media_units (
                media_id VARCHAR(96) NOT NULL,
                doc_id VARCHAR(96) NOT NULL,
                owner_user_id BIGINT NOT NULL,
                scope VARCHAR(24) NOT NULL,
                session_id VARCHAR(128) NULL,
                crop_scope VARCHAR(32) NOT NULL DEFAULT 'none',
                media_type VARCHAR(24) NOT NULL,
                page_num INT NOT NULL DEFAULT 1,
                bbox_json VARCHAR(255) NULL,
                caption_text TEXT NULL,
                detailed_description LONGTEXT NULL,
                structured_data_json LONGTEXT NULL,
                cos_key VARCHAR(512) NULL,
                width INT NULL,
                height INT NULL,
                created_at TIMESTAMP(3) NOT NULL,
                PRIMARY KEY (media_id),
                INDEX idx_doc_media_doc (doc_id, owner_user_id),
                INDEX idx_doc_media_owner_scope (owner_user_id, scope, session_id),
                INDEX idx_doc_media_type (owner_user_id, media_type)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci
            """,
            """
            CREATE TABLE IF NOT EXISTS doc_chunk_media_links (
                link_id VARCHAR(128) NOT NULL,
                doc_id VARCHAR(96) NOT NULL,
                owner_user_id BIGINT NOT NULL,
                chunk_id VARCHAR(160) NOT NULL,
                media_id VARCHAR(96) NOT NULL,
                link_type VARCHAR(32) NOT NULL,
                created_at TIMESTAMP(3) NOT NULL,
                PRIMARY KEY (link_id),
                UNIQUE KEY uk_chunk_media_link (chunk_id, media_id),
                INDEX idx_chunk_media_doc (doc_id, owner_user_id),
                INDEX idx_chunk_media_by_media (media_id, owner_user_id),
                INDEX idx_chunk_media_by_chunk (chunk_id, owner_user_id)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci
            """,
            """
            CREATE TABLE IF NOT EXISTS kg_entities (
                row_id VARCHAR(160) NOT NULL,
                entity_id VARCHAR(128) NOT NULL,
                scope VARCHAR(24) NOT NULL,
                owner_user_id BIGINT NOT NULL DEFAULT 0,
                canonical_name VARCHAR(255) NOT NULL,
                category VARCHAR(32) NOT NULL,
                aliases_json TEXT NULL,
                summary TEXT NULL,
                excerpt TEXT NULL,
                chunk_count INT NOT NULL DEFAULT 0,
                doc_count INT NOT NULL DEFAULT 0,
                source_docs_json TEXT NULL,
                invalid_at TIMESTAMP(3) NULL,
                created_at TIMESTAMP(3) NOT NULL,
                updated_at TIMESTAMP(3) NOT NULL,
                PRIMARY KEY (row_id),
                UNIQUE KEY uk_kg_entity_scope_owner (scope, owner_user_id, entity_id),
                INDEX idx_kg_entities_lookup (scope, owner_user_id, invalid_at)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci
            """,
            """
            CREATE TABLE IF NOT EXISTS kg_edges (
                edge_id VARCHAR(160) NOT NULL,
                scope VARCHAR(24) NOT NULL,
                owner_user_id BIGINT NOT NULL DEFAULT 0,
                source_entity_id VARCHAR(128) NOT NULL,
                target_entity_id VARCHAR(128) NOT NULL,
                relation_label VARCHAR(64) NOT NULL,
                weight INT NOT NULL DEFAULT 1,
                invalid_at TIMESTAMP(3) NULL,
                created_at TIMESTAMP(3) NOT NULL,
                updated_at TIMESTAMP(3) NOT NULL,
                PRIMARY KEY (edge_id),
                UNIQUE KEY uk_kg_edge_scope_owner (scope, owner_user_id, source_entity_id, target_entity_id, relation_label),
                INDEX idx_kg_edges_lookup (scope, owner_user_id, invalid_at),
                INDEX idx_kg_edges_src (source_entity_id),
                INDEX idx_kg_edges_tgt (target_entity_id)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci
            """,
            """
            CREATE TABLE IF NOT EXISTS kg_entity_chunk_attr (
                attr_id VARCHAR(160) NOT NULL,
                owner_user_id BIGINT NOT NULL,
                scope VARCHAR(24) NOT NULL,
                entity_id VARCHAR(128) NOT NULL,
                doc_id VARCHAR(96) NOT NULL,
                chunk_id VARCHAR(160) NOT NULL,
                doc_title VARCHAR(255) NULL,
                excerpt TEXT NULL,
                created_at TIMESTAMP(3) NOT NULL,
                PRIMARY KEY (attr_id),
                INDEX idx_kg_ent_attr_doc (doc_id, owner_user_id, scope),
                INDEX idx_kg_ent_attr_entity (entity_id, owner_user_id, scope)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci
            """,
            """
            CREATE TABLE IF NOT EXISTS kg_edge_chunk_attr (
                attr_id VARCHAR(160) NOT NULL,
                owner_user_id BIGINT NOT NULL,
                scope VARCHAR(24) NOT NULL,
                edge_id VARCHAR(160) NOT NULL,
                doc_id VARCHAR(96) NOT NULL,
                chunk_id VARCHAR(160) NOT NULL,
                created_at TIMESTAMP(3) NOT NULL,
                PRIMARY KEY (attr_id),
                INDEX idx_kg_edge_attr_doc (doc_id, owner_user_id, scope),
                INDEX idx_kg_edge_attr_edge (edge_id, owner_user_id, scope)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci
            """,
            """
            CREATE TABLE IF NOT EXISTS kg_entity_media_links (
                link_id VARCHAR(160) NOT NULL,
                owner_user_id BIGINT NOT NULL,
                scope VARCHAR(24) NOT NULL,
                entity_id VARCHAR(128) NOT NULL,
                doc_id VARCHAR(96) NOT NULL,
                media_id VARCHAR(96) NOT NULL,
                relation_note VARCHAR(255) NULL,
                created_at TIMESTAMP(3) NOT NULL,
                PRIMARY KEY (link_id),
                UNIQUE KEY uk_kg_entity_media (owner_user_id, scope, entity_id, media_id),
                INDEX idx_kg_ent_media_doc (doc_id, owner_user_id, scope),
                INDEX idx_kg_ent_media_entity (entity_id, owner_user_id, scope)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci
            """
    );

    private final DataSource dataSource;
    private volatile boolean initialized;

    public UserDocumentSchemaInitializer(@Autowired(required = false) DataSource dataSource) {
        this.dataSource = dataSource;
    }

    public void ensureSchema() {
        if (initialized || dataSource == null) return;
        synchronized (this) {
            if (initialized) return;
            try (Connection conn = dataSource.getConnection(); Statement st = conn.createStatement()) {
                boolean mysql = isMysql(conn);
                for (String sql : DDL) {
                    st.execute(mysql ? sql : adaptForH2(sql));
                }
                initialized = true;
            } catch (Exception ex) {
                log.warn("UserDocumentSchemaInitializer failed: {}", ex.getMessage());
            }
        }
    }

    private boolean isMysql(Connection conn) {
        try {
            String prod = conn.getMetaData().getDatabaseProductName();
            return prod != null && prod.toLowerCase().contains("mysql");
        } catch (Exception ex) {
            return true;
        }
    }

    private String adaptForH2(String mysqlDdl) {
        // Strip MySQL-specific ENGINE/CHARSET and inline INDEX clauses cleanly for H2 tests
        String out = mysqlDdl
                .replaceAll("ENGINE=InnoDB[^;]*", "")
                .replaceAll(",\\s*INDEX\\s+\\w+\\s*\\([^)]+\\)", "")
                .replaceAll("UNIQUE KEY\\s+\\w+\\s*", "UNIQUE ");
        return out;
    }
}
