ALTER TABLE chapter ADD COLUMN kind TEXT NOT NULL DEFAULT 'vacation' CHECK (kind IN ('home', 'vacation'));

UPDATE chapter SET kind = 'home' WHERE name = 'Home';

CREATE UNIQUE INDEX one_home_per_album ON chapter (album_id) WHERE kind = 'home';
