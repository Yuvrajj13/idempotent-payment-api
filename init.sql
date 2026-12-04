CREATE SCHEMA IF NOT EXISTS projects;

CREATE TABLE IF NOT EXISTS projects.payment_sessions (
    id SERIAL PRIMARY KEY,
    payment_session_id VARCHAR(39) UNIQUE NOT NULL,
    status VARCHAR(12) NOT NULL,
    created_at TIMESTAMP
);

CREATE TABLE IF NOT EXISTS projects.payments (
    id SERIAL PRIMARY KEY,
    transaction_id VARCHAR(36),
    receiver VARCHAR(20),
    amount NUMERIC(12, 2),
    payment_session_id VARCHAR(39)
);
