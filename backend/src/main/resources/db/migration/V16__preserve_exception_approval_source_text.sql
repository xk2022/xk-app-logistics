-- Preserve the original textual TOM source, including valid escaped NUL, Unicode,
-- decimal spelling and offsets. PostgreSQL JSON field extraction de-escapes even
-- unrelated values and cannot process NUL; compare the trusted writer's full bytes.
-- V1-V15 stay immutable. Old consumption rows retain NULL without backfill.
ALTER TABLE logistics.tms_exception_approval_consumption
 ADD COLUMN source_snapshot_sha256 varchar(64)
 CONSTRAINT tms_exception_approval_source_digest_valid
 CHECK(source_snapshot_sha256 IS NULL OR source_snapshot_sha256~'^[0-9a-f]{64}$');

CREATE FUNCTION logistics.require_exception_approval_source_digest() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
 IF NEW.source_snapshot_sha256 IS NULL OR NEW.source_snapshot_sha256!~'^[0-9a-f]{64}$'
 THEN RAISE EXCEPTION 'New exception consumption requires its trusted source fingerprint' USING ERRCODE='23514'; END IF;
 RETURN NEW;
END; $$;
CREATE TRIGGER tms_exception_approval_source_digest_required BEFORE INSERT ON logistics.tms_exception_approval_consumption
 FOR EACH ROW EXECUTE FUNCTION logistics.require_exception_approval_source_digest();

-- All prior generation, identity, resource, actor, clock and transaction witnesses
-- remain enforced. Only the three unsafe source projections are replaced by a
-- digest of the complete trusted source serialized by the actual TMS writer.
CREATE OR REPLACE FUNCTION logistics.seal_exception_approval_consumption() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE p logistics.tms_exception_approval%ROWTYPE; a logistics.tms_assignment%ROWTYPE;
 t logistics.tms_task_dispatch%ROWTYPE; n integer; assignment_xid bigint;
BEGIN
 SELECT * INTO p FROM logistics.tms_exception_approval WHERE id=NEW.approval_id;
 SELECT * INTO a FROM logistics.tms_assignment WHERE id=NEW.assignment_id;
 SELECT * INTO t FROM logistics.tms_task_dispatch WHERE task_id=p.task_id;
 SELECT xmin::text::bigint INTO assignment_xid FROM logistics.tms_assignment WHERE id=NEW.assignment_id;
 IF p.id IS NULL OR a.id IS NULL OR t.task_id IS NULL
  OR assignment_xid IS DISTINCT FROM (pg_current_xact_id()::text::numeric %4294967296)::bigint
  OR a.status<>'ASSIGNED' OR a.version<>0 OR a.task_id<>p.task_id OR a.order_id<>t.order_id
  OR t.company_scope<>p.company_scope OR t.source_order_version<>p.source_order_version
  OR t.generation<>p.expected_generation+1 OR a.assigned_generation<>p.expected_generation+1
  OR a.driver_id<>p.driver_id OR a.main_vehicle_id<>p.main_vehicle_id OR a.trailer_id IS DISTINCT FROM p.trailer_id
  OR a.driver_snapshot->>'id' IS DISTINCT FROM p.driver_id::text
  OR a.driver_snapshot->>'version' IS DISTINCT FROM p.driver_version::text
  OR a.main_vehicle_snapshot->>'id' IS DISTINCT FROM p.main_vehicle_id::text
  OR a.main_vehicle_snapshot->>'version' IS DISTINCT FROM p.main_vehicle_version::text
  OR (p.trailer_id IS NULL AND a.trailer_snapshot IS NOT NULL)
  OR (p.trailer_id IS NOT NULL AND (a.trailer_snapshot->>'id' IS DISTINCT FROM p.trailer_id::text
    OR a.trailer_snapshot->>'version' IS DISTINCT FROM p.trailer_version::text))
  OR NEW.source_snapshot_sha256 IS NULL
  OR encode(sha256(convert_to(a.source_snapshot::text,'UTF8')),'hex') IS DISTINCT FROM NEW.source_snapshot_sha256
  OR a.assigned_by<>NEW.actor_id OR a.assigned_at<>NEW.consumed_at
  OR NEW.consumed_at<p.approved_at OR NEW.consumed_at>=p.expires_at
 THEN RAISE EXCEPTION 'Exception approval requires its exact new same-transaction assignment' USING ERRCODE='23503'; END IF;
 SELECT count(*) INTO n FROM logistics.tms_resource_reservation WHERE assignment_id=a.id;
 IF n<>(CASE WHEN p.trailer_id IS NULL THEN 2 ELSE 3 END) OR EXISTS(
  SELECT 1 FROM logistics.tms_resource_reservation r WHERE r.assignment_id=a.id AND
   (r.released_at IS NOT NULL OR r.completion_id IS NOT NULL OR r.release_reason IS NOT NULL
    OR r.acquired_at<>NEW.consumed_at OR NOT
    ((r.position='DRIVER' AND r.driver_id=p.driver_id AND r.vehicle_id IS NULL)
     OR(r.position='MAIN' AND r.vehicle_id=p.main_vehicle_id AND r.driver_id IS NULL)
     OR(r.position='TRAILER' AND p.trailer_id IS NOT NULL AND r.vehicle_id=p.trailer_id AND r.driver_id IS NULL))))
 THEN RAISE EXCEPTION 'Exception approval requires the complete active typed resource reservation set' USING ERRCODE='23503'; END IF;
 IF NOT EXISTS(SELECT 1 FROM logistics.tms_dispatch_event e WHERE e.assignment_id=a.id AND e.task_id=p.task_id
  AND e.action IN('ASSIGNED','REASSIGNED') AND e.from_generation=p.expected_generation
  AND e.to_generation=p.expected_generation+1 AND e.actor_id=NEW.actor_id AND e.occurred_at=NEW.consumed_at)
 THEN RAISE EXCEPTION 'Exception approval requires the same-transaction dispatch event' USING ERRCODE='23503'; END IF;
 RETURN NULL;
END; $$;
