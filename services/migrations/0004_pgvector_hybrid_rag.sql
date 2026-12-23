-- RecapStudio Migration 0004: Multi-Tenant pgvector Hybrid RAG (HNSW + pg_trgm RRF)
-- Expand-only zero-downtime migration with strict tenant_id + allowed_roles pre-filtering.

CREATE EXTENSION IF NOT EXISTS vector;
CREATE EXTENSION IF NOT EXISTS pg_trgm;

CREATE TABLE IF NOT EXISTS knowledge_chunks (
    id            UUID PRIMARY KEY,
    tenant_id     UUID NOT NULL,
    allowed_roles TEXT[] NOT NULL DEFAULT ARRAY['user', 'admin'],
    domain        TEXT NOT NULL,
    source_id     TEXT NOT NULL,
    title         TEXT NOT NULL,
    content       TEXT NOT NULL,
    content_hash  TEXT NOT NULL,
    embedding     vector(768) NOT NULL,
    created_at    TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at    TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    UNIQUE (tenant_id, source_id, content_hash)
);

-- Tenant + Domain B-Tree pre-filter index
CREATE INDEX IF NOT EXISTS idx_knowledge_chunks_tenant_domain
    ON knowledge_chunks (tenant_id, domain);

-- RBAC array pre-filter index
CREATE INDEX IF NOT EXISTS idx_knowledge_chunks_roles_gin
    ON knowledge_chunks USING GIN (allowed_roles);

-- Lexical trigram index (supports Myanmar Unicode & English substring/fuzzy search)
CREATE INDEX IF NOT EXISTS idx_knowledge_chunks_content_trgm
    ON knowledge_chunks USING GIN (content gin_trgm_ops);

-- Dense vector HNSW cosine index for fast Top-K semantic retrieval
CREATE INDEX IF NOT EXISTS idx_knowledge_chunks_embedding_hnsw
    ON knowledge_chunks USING hnsw (embedding vector_cosine_ops);
