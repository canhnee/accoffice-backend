-- Reuse V16/V17 propagation for file permissions, account changes and BHXH.
CREATE INDEX idx_ai_citation_ref ON ai_message_sources(source_type, source_ref);

CREATE FUNCTION ai_invalidate_reference() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    UPDATE ai_messages m SET knowledge_invalidated=true, knowledge_invalidated_at=now()
    FROM ai_message_sources ms
    WHERE ms.assistant_message_id=m.id AND ms.source_type=TG_ARGV[0]
      AND ms.source_ref=OLD.id::text AND NOT m.knowledge_invalidated;
    RETURN OLD;
END $$;

CREATE TRIGGER ai_file_changed AFTER UPDATE ON files
FOR EACH ROW WHEN (
    (OLD.is_internal,OLD.scope,OLD.status,OLD.deleted_at,OLD.current_version,OLD.minio_key)
    IS DISTINCT FROM
    (NEW.is_internal,NEW.scope,NEW.status,NEW.deleted_at,NEW.current_version,NEW.minio_key)
) EXECUTE FUNCTION ai_invalidate_reference('FILE');
CREATE TRIGGER ai_file_deleted AFTER DELETE ON files
FOR EACH ROW EXECUTE FUNCTION ai_invalidate_reference('FILE');
CREATE TRIGGER ai_bhxh_changed AFTER UPDATE OR DELETE ON bhxh
FOR EACH ROW EXECUTE FUNCTION ai_invalidate_reference('BHXH');

CREATE FUNCTION ai_recheck_file_access() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    UPDATE ai_messages m SET knowledge_invalidated=true, knowledge_invalidated_at=now()
    FROM ai_conversations c, ai_message_sources ms
    WHERE m.conversation_id=c.id AND c.user_id=OLD.id AND ms.assistant_message_id=m.id
      AND ms.source_type='FILE' AND NOT m.knowledge_invalidated
      AND NOT EXISTS (SELECT 1 FROM files f WHERE f.id::text=ms.source_ref
                      AND f.scope='SHARED' AND NOT f.is_internal AND NEW.active);
    RETURN NEW;
END $$;
CREATE TRIGGER ai_user_access_changed AFTER UPDATE OF role,active ON users
FOR EACH ROW WHEN ((OLD.role='ADMIN' AND NEW.role<>'ADMIN') OR (OLD.active AND NOT NEW.active))
EXECUTE FUNCTION ai_recheck_file_access();

UPDATE ai_messages m SET knowledge_invalidated=true, knowledge_invalidated_at=now()
FROM ai_conversations c JOIN users u ON u.id=c.user_id, ai_message_sources ms
WHERE m.conversation_id=c.id AND ms.assistant_message_id=m.id AND ms.source_type='FILE'
  AND NOT m.knowledge_invalidated AND NOT EXISTS (
    SELECT 1 FROM files f WHERE f.id::text=ms.source_ref AND f.status='READY'
      AND f.deleted_at IS NULL AND f.scope IN ('SHARED','INTERNAL') AND u.active
      AND (u.role='ADMIN' OR (f.scope='SHARED' AND NOT f.is_internal))
  );
