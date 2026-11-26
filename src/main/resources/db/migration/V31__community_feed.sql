-- Community feed: social posts with photos/videos, reviews, threaded replies and @mentions
-- of businesses and individual providers.

ALTER TABLE community_posts ALTER COLUMN community_id DROP NOT NULL;
ALTER TABLE community_posts ALTER COLUMN title DROP NOT NULL;
ALTER TABLE community_posts ADD COLUMN IF NOT EXISTS post_type VARCHAR(16) NOT NULL DEFAULT 'POST';
ALTER TABLE community_posts ADD COLUMN IF NOT EXISTS rating SMALLINT;
ALTER TABLE community_posts ADD COLUMN IF NOT EXISTS media JSONB NOT NULL DEFAULT '[]'::jsonb;
ALTER TABLE community_posts ADD COLUMN IF NOT EXISTS mentions JSONB NOT NULL DEFAULT '[]'::jsonb;

ALTER TABLE community_posts DROP CONSTRAINT IF EXISTS community_posts_rating_check;
ALTER TABLE community_posts ADD CONSTRAINT community_posts_rating_check
    CHECK (rating IS NULL OR rating BETWEEN 1 AND 5);

CREATE INDEX IF NOT EXISTS idx_community_posts_feed
    ON community_posts (created_at DESC) WHERE deleted_at IS NULL;
CREATE INDEX IF NOT EXISTS idx_community_posts_mentions
    ON community_posts USING GIN (mentions);

ALTER TABLE community_comments ADD COLUMN IF NOT EXISTS parent_comment_id BIGINT
    REFERENCES community_comments(id) ON DELETE CASCADE;
ALTER TABLE community_comments ADD COLUMN IF NOT EXISTS mentions JSONB NOT NULL DEFAULT '[]'::jsonb;

INSERT INTO communities (name, slug, description, country_code, city, status) VALUES
  ('Karachi', 'karachi', 'Recommendations, questions and reviews from Karachi.', 'PK', 'Karachi', 'ACTIVE'),
  ('Lahore', 'lahore', 'Recommendations, questions and reviews from Lahore.', 'PK', 'Lahore', 'ACTIVE'),
  ('Islamabad', 'islamabad', 'Recommendations, questions and reviews from Islamabad and Rawalpindi.', 'PK', 'Islamabad', 'ACTIVE')
ON CONFLICT (slug) DO NOTHING;
