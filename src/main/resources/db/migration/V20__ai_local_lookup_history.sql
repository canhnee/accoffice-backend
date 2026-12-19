-- Keep private registry turns visible to their owner but out of future Gateway requests.
ALTER TABLE ai_messages ADD COLUMN local_only boolean NOT NULL DEFAULT false;
