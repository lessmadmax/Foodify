-- Vessels a member scanned empty: measured inner depth and rim diameter, rim-ring colour histogram.
CREATE TABLE user_vessels (
 id VARCHAR(36) PRIMARY KEY, member_id VARCHAR(36) NOT NULL,
 name VARCHAR(40) NOT NULL, depth_mm DOUBLE PRECISION NOT NULL, diameter_mm DOUBLE PRECISION NOT NULL,
 appearance VARCHAR(4000), evidence TEXT NOT NULL, created_at BIGINT NOT NULL,
 FOREIGN KEY(member_id) REFERENCES members(id) ON DELETE CASCADE
);
CREATE INDEX user_vessels_member ON user_vessels(member_id,created_at);
