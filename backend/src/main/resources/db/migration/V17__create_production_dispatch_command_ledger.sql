-- Internal engineering transaction ledger only. No routes, policy activation,
-- qualification seeds, historical backfill, or changes to the V1-V16 proofs.
CREATE TABLE logistics.tms_production_dispatch_command (
 id uuid PRIMARY KEY,
 company_scope varchar(64) NOT NULL CHECK(company_scope='SINGLE_COMPANY'),
 actor_id uuid NOT NULL REFERENCES logistics.upms_account(id),
 http_method varchar(8) NOT NULL CHECK(http_method='POST'),
 canonical_path varchar(200) NOT NULL,
 idempotency_key varchar(128) NOT NULL CHECK(length(idempotency_key)>0),
 request_hash varchar(64) NOT NULL CHECK(request_hash~'^[0-9a-f]{64}$'),
 action varchar(16) NOT NULL CHECK(action IN('ASSIGN','REASSIGN','REVOKE')),
 task_id uuid NOT NULL REFERENCES logistics.tms_task_dispatch(task_id),
 source_order_version bigint NOT NULL CHECK(source_order_version BETWEEN 0 AND 9007199254740991),
 from_generation bigint NOT NULL CHECK(from_generation BETWEEN 0 AND 9007199254740990),
 to_generation bigint NOT NULL CHECK(to_generation=from_generation+1),
 old_assignment_id uuid UNIQUE REFERENCES logistics.tms_assignment(id) DEFERRABLE INITIALLY DEFERRED,
 new_assignment_id uuid UNIQUE REFERENCES logistics.tms_assignment(id) DEFERRABLE INITIALLY DEFERRED,
 policy_version varchar(100) NOT NULL CHECK(btrim(policy_version)<>''),
 policy_digest varchar(64) NOT NULL CHECK(policy_digest~'^[0-9a-f]{64}$'),
 driver_id uuid NOT NULL REFERENCES logistics.fms_driver(id),
 main_vehicle_id uuid NOT NULL REFERENCES logistics.fms_vehicle(id),
 trailer_id uuid REFERENCES logistics.fms_vehicle(id),
 approval_id uuid UNIQUE REFERENCES logistics.tms_exception_approval(id),
 event_id uuid NOT NULL UNIQUE REFERENCES logistics.tms_dispatch_event(id) DEFERRABLE INITIALLY DEFERRED,
 occurred_at timestamptz(6) NOT NULL,
 original_status integer NOT NULL CHECK(original_status=200),
 original_data json NOT NULL,
 original_data_sha256 varchar(64) NOT NULL CHECK(original_data_sha256~'^[0-9a-f]{64}$'),
 source_snapshot_sha256 varchar(64) NOT NULL CHECK(source_snapshot_sha256~'^[0-9a-f]{64}$'),
 driver_snapshot_sha256 varchar(64) NOT NULL CHECK(driver_snapshot_sha256~'^[0-9a-f]{64}$'),
 main_vehicle_snapshot_sha256 varchar(64) NOT NULL CHECK(main_vehicle_snapshot_sha256~'^[0-9a-f]{64}$'),
 trailer_snapshot_sha256 varchar(64) CHECK(trailer_snapshot_sha256~'^[0-9a-f]{64}$'),
 old_source_snapshot_sha256 varchar(64) CHECK(old_source_snapshot_sha256~'^[0-9a-f]{64}$'),
 old_driver_snapshot_sha256 varchar(64) CHECK(old_driver_snapshot_sha256~'^[0-9a-f]{64}$'),
 old_main_vehicle_snapshot_sha256 varchar(64) CHECK(old_main_vehicle_snapshot_sha256~'^[0-9a-f]{64}$'),
 old_trailer_snapshot_sha256 varchar(64) CHECK(old_trailer_snapshot_sha256~'^[0-9a-f]{64}$'),
 UNIQUE(company_scope,actor_id,http_method,canonical_path,idempotency_key),
 UNIQUE(task_id,to_generation),
 CHECK(trailer_id IS NULL OR trailer_id<>main_vehicle_id),
 CHECK((trailer_id IS NULL)=(trailer_snapshot_sha256 IS NULL)),
 CHECK((old_assignment_id IS NULL)=(old_source_snapshot_sha256 IS NULL)),
 CHECK((old_assignment_id IS NULL)=(old_driver_snapshot_sha256 IS NULL)),
 CHECK((old_assignment_id IS NULL)=(old_main_vehicle_snapshot_sha256 IS NULL)),
 CHECK(old_assignment_id IS NOT NULL OR old_trailer_snapshot_sha256 IS NULL),
 CHECK((action='ASSIGN' AND old_assignment_id IS NULL AND new_assignment_id IS NOT NULL)
    OR(action='REASSIGN' AND old_assignment_id IS NOT NULL AND new_assignment_id IS NOT NULL AND old_assignment_id<>new_assignment_id)
    OR(action='REVOKE' AND old_assignment_id IS NOT NULL AND new_assignment_id IS NULL AND approval_id IS NULL)),
 CHECK(canonical_path=CASE action
  WHEN 'ASSIGN' THEN '/api/v2/tms/tasks/'||task_id::text||'/dispatch-confirmations'
  WHEN 'REASSIGN' THEN '/api/v2/tms/dispatches/'||old_assignment_id::text||'/reassign'
  ELSE '/api/v2/tms/dispatches/'||old_assignment_id::text||'/revoke' END)
);
CREATE INDEX tms_production_dispatch_command_task_idx ON logistics.tms_production_dispatch_command(task_id,to_generation,id);

CREATE TABLE logistics.tms_reassignment_approval_binding (
 approval_id uuid PRIMARY KEY REFERENCES logistics.tms_exception_approval(id),
 old_assignment_id uuid NOT NULL REFERENCES logistics.tms_assignment(id),
 task_id uuid NOT NULL REFERENCES logistics.tms_task_dispatch(task_id),
 expected_generation bigint NOT NULL CHECK(expected_generation BETWEEN 1 AND 9007199254740990),
 old_assignment_version bigint NOT NULL CHECK(old_assignment_version=0),
 prepared_by uuid NOT NULL REFERENCES logistics.upms_account(id),
 prepared_at timestamptz(6) NOT NULL
);
CREATE INDEX tms_reassignment_approval_binding_old_idx ON logistics.tms_reassignment_approval_binding(old_assignment_id,approval_id);

CREATE FUNCTION logistics.protect_production_dispatch_history() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN RAISE EXCEPTION 'Production dispatch commands and replacement approval bindings are immutable' USING ERRCODE='23503'; END; $$;
CREATE TRIGGER tms_production_dispatch_command_immutable BEFORE UPDATE OR DELETE ON logistics.tms_production_dispatch_command
 FOR EACH ROW EXECUTE FUNCTION logistics.protect_production_dispatch_history();
CREATE TRIGGER tms_reassignment_approval_binding_immutable BEFORE UPDATE OR DELETE ON logistics.tms_reassignment_approval_binding
 FOR EACH ROW EXECUTE FUNCTION logistics.protect_production_dispatch_history();

-- Hash complete stored textual JSON bytes. Never decode TOM strings or reconstruct
-- an old snapshot with a mapper: escaped NUL and original spelling are valid data.
CREATE FUNCTION logistics.production_dispatch_text_sha256(value text) RETURNS text LANGUAGE sql IMMUTABLE STRICT AS $$
 SELECT encode(sha256(convert_to(value,'UTF8')),'hex')
$$;

-- Run only for a newly inserted command. No mutable generation/status FK can make
-- a committed historical receipt invalid when a later authorized command occurs.
CREATE FUNCTION logistics.validate_production_dispatch_command(command_uuid uuid) RETURNS void LANGUAGE plpgsql AS $$
DECLARE c logistics.tms_production_dispatch_command%ROWTYPE; t logistics.tms_task_dispatch%ROWTYPE;
 old_a logistics.tms_assignment%ROWTYPE; new_a logistics.tms_assignment%ROWTYPE; selected_a logistics.tms_assignment%ROWTYPE;
 e logistics.tms_dispatch_event%ROWTYPE; p logistics.tms_exception_approval%ROWTYPE;
 used logistics.tms_exception_approval_consumption%ROWTYPE; binding logistics.tms_reassignment_approval_binding%ROWTYPE;
 current_xid bigint:=(pg_current_xact_id()::text::numeric %4294967296)::bigint; n integer;
BEGIN
 SELECT * INTO c FROM logistics.tms_production_dispatch_command WHERE id=command_uuid AND xmin::text::bigint=current_xid;
 IF c.id IS NULL THEN RAISE EXCEPTION 'A new same-transaction production command is required' USING ERRCODE='23503'; END IF;
 SELECT * INTO t FROM logistics.tms_task_dispatch WHERE task_id=c.task_id AND xmin::text::bigint=current_xid;
 SELECT * INTO e FROM logistics.tms_dispatch_event WHERE id=c.event_id AND xmin::text::bigint=current_xid;
 IF t.task_id IS NULL OR t.company_scope<>c.company_scope OR t.source_order_version<>c.source_order_version OR t.generation<>c.to_generation
  OR e.id IS NULL OR e.task_id<>c.task_id OR e.assignment_id<>coalesce(c.new_assignment_id,c.old_assignment_id)
  OR e.previous_assignment_id IS DISTINCT FROM (CASE WHEN c.action='REASSIGN' THEN c.old_assignment_id ELSE NULL::uuid END)
  OR e.action<>(CASE c.action WHEN 'ASSIGN' THEN 'ASSIGNED' WHEN 'REASSIGN' THEN 'REASSIGNED' ELSE 'REVOKED' END)
  OR e.from_generation<>c.from_generation OR e.to_generation<>c.to_generation OR e.actor_id<>c.actor_id OR e.occurred_at<>c.occurred_at
  OR e.snapshot::text IS DISTINCT FROM c.original_data::text
  OR logistics.production_dispatch_text_sha256(c.original_data::text) IS DISTINCT FROM c.original_data_sha256
 THEN RAISE EXCEPTION 'Production command requires its exact new task, event and original receipt bytes' USING ERRCODE='23503'; END IF;

 IF c.old_assignment_id IS NOT NULL THEN
  SELECT * INTO old_a FROM logistics.tms_assignment WHERE id=c.old_assignment_id AND xmin::text::bigint=current_xid;
  IF old_a.id IS NULL OR old_a.task_id<>c.task_id OR old_a.order_id<>t.order_id OR old_a.assigned_generation<>c.from_generation
   OR old_a.status<>(CASE WHEN c.action='REVOKE' THEN 'REVOKED' ELSE 'SUPERSEDED' END)
   OR old_a.version<>1 OR old_a.ended_generation<>c.to_generation OR old_a.ended_by<>c.actor_id
   OR old_a.ended_at>c.occurred_at OR old_a.ended_at<old_a.assigned_at
   OR (c.action='REVOKE' AND old_a.ended_at<>c.occurred_at)
   OR old_a.end_reason IS DISTINCT FROM e.reason
   OR EXISTS(SELECT 1 FROM logistics.tms_execution WHERE assignment_id=old_a.id)
   OR logistics.production_dispatch_text_sha256(old_a.source_snapshot::text) IS DISTINCT FROM c.old_source_snapshot_sha256
   OR logistics.production_dispatch_text_sha256(old_a.driver_snapshot::text) IS DISTINCT FROM c.old_driver_snapshot_sha256
   OR logistics.production_dispatch_text_sha256(old_a.main_vehicle_snapshot::text) IS DISTINCT FROM c.old_main_vehicle_snapshot_sha256
   OR logistics.production_dispatch_text_sha256(old_a.trailer_snapshot::text) IS DISTINCT FROM c.old_trailer_snapshot_sha256
  THEN RAISE EXCEPTION 'Production command requires the exact old same-transaction terminal assignment' USING ERRCODE='23503'; END IF;
  SELECT count(*) INTO n FROM logistics.tms_resource_reservation WHERE assignment_id=old_a.id;
  IF n<>(CASE WHEN old_a.trailer_id IS NULL THEN 2 ELSE 3 END) OR EXISTS(
   SELECT 1 FROM logistics.tms_resource_reservation r WHERE r.assignment_id=old_a.id AND
    (r.xmin::text::bigint<>current_xid OR r.released_at IS DISTINCT FROM old_a.ended_at OR r.release_reason IS DISTINCT FROM old_a.end_reason
     OR r.completion_id IS NOT NULL OR NOT
     ((r.position='DRIVER' AND r.driver_id=old_a.driver_id AND r.vehicle_id IS NULL)
      OR(r.position='MAIN' AND r.vehicle_id=old_a.main_vehicle_id AND r.driver_id IS NULL)
      OR(r.position='TRAILER' AND old_a.trailer_id IS NOT NULL AND r.vehicle_id=old_a.trailer_id AND r.driver_id IS NULL))))
  THEN RAISE EXCEPTION 'Production command requires the complete old same-transaction resource release' USING ERRCODE='23503'; END IF;
 END IF;

 IF c.new_assignment_id IS NOT NULL THEN
  SELECT * INTO new_a FROM logistics.tms_assignment WHERE id=c.new_assignment_id AND xmin::text::bigint=current_xid;
  IF new_a.id IS NULL OR new_a.task_id<>c.task_id OR new_a.order_id<>t.order_id OR new_a.status<>'ASSIGNED' OR new_a.version<>0
   OR new_a.policy_mode<>'SYNTHETIC_TEST_ONLY'
   OR new_a.assigned_generation<>c.to_generation OR new_a.assigned_by<>c.actor_id OR new_a.assigned_at<>c.occurred_at
   OR new_a.previous_assignment_id IS DISTINCT FROM c.old_assignment_id OR new_a.assignment_reason IS DISTINCT FROM e.reason
   OR (c.action='REASSIGN' AND ROW(new_a.driver_id,new_a.main_vehicle_id,new_a.trailer_id)
    IS NOT DISTINCT FROM ROW(old_a.driver_id,old_a.main_vehicle_id,old_a.trailer_id))
  THEN RAISE EXCEPTION 'Production command requires its exact new same-transaction assignment' USING ERRCODE='23503'; END IF;
  SELECT count(*) INTO n FROM logistics.tms_resource_reservation WHERE assignment_id=new_a.id;
  IF n<>(CASE WHEN new_a.trailer_id IS NULL THEN 2 ELSE 3 END) OR EXISTS(
   SELECT 1 FROM logistics.tms_resource_reservation r WHERE r.assignment_id=new_a.id AND
    (r.xmin::text::bigint<>current_xid OR r.acquired_at<>c.occurred_at OR r.released_at IS NOT NULL OR r.release_reason IS NOT NULL
     OR r.completion_id IS NOT NULL OR NOT
     ((r.position='DRIVER' AND r.driver_id=new_a.driver_id AND r.vehicle_id IS NULL)
      OR(r.position='MAIN' AND r.vehicle_id=new_a.main_vehicle_id AND r.driver_id IS NULL)
      OR(r.position='TRAILER' AND new_a.trailer_id IS NOT NULL AND r.vehicle_id=new_a.trailer_id AND r.driver_id IS NULL))))
  THEN RAISE EXCEPTION 'Production command requires the complete new same-transaction active resource set' USING ERRCODE='23503'; END IF;
  selected_a:=new_a;
 ELSE
  selected_a:=old_a;
  IF EXISTS(SELECT 1 FROM logistics.tms_assignment WHERE task_id=c.task_id AND status='ASSIGNED')
  THEN RAISE EXCEPTION 'Revocation cannot leave a current assignment' USING ERRCODE='23503'; END IF;
 END IF;
 IF selected_a.driver_id<>c.driver_id OR selected_a.main_vehicle_id<>c.main_vehicle_id OR selected_a.trailer_id IS DISTINCT FROM c.trailer_id
  OR logistics.production_dispatch_text_sha256(selected_a.source_snapshot::text) IS DISTINCT FROM c.source_snapshot_sha256
  OR logistics.production_dispatch_text_sha256(selected_a.driver_snapshot::text) IS DISTINCT FROM c.driver_snapshot_sha256
  OR logistics.production_dispatch_text_sha256(selected_a.main_vehicle_snapshot::text) IS DISTINCT FROM c.main_vehicle_snapshot_sha256
  OR logistics.production_dispatch_text_sha256(selected_a.trailer_snapshot::text) IS DISTINCT FROM c.trailer_snapshot_sha256
 THEN RAISE EXCEPTION 'Production command must fingerprint the complete selected source and resource snapshots' USING ERRCODE='23503'; END IF;

 SELECT * INTO used FROM logistics.tms_exception_approval_consumption WHERE assignment_id=c.new_assignment_id;
 IF used.approval_id IS DISTINCT FROM c.approval_id THEN
  RAISE EXCEPTION 'Production command must name its exact approval consumption' USING ERRCODE='23503';
 END IF;
 IF c.approval_id IS NOT NULL THEN
  SELECT * INTO used FROM logistics.tms_exception_approval_consumption WHERE approval_id=c.approval_id AND xmin::text::bigint=current_xid;
  SELECT * INTO p FROM logistics.tms_exception_approval WHERE id=c.approval_id;
  SELECT * INTO binding FROM logistics.tms_reassignment_approval_binding WHERE approval_id=c.approval_id;
  IF used.approval_id IS NULL OR used.assignment_id<>c.new_assignment_id OR used.actor_id<>c.actor_id OR used.consumed_at<>c.occurred_at
   OR used.source_snapshot_sha256 IS DISTINCT FROM c.source_snapshot_sha256
   OR p.id IS NULL OR p.company_scope<>c.company_scope OR p.task_id<>c.task_id OR p.expected_generation<>c.from_generation
   OR p.source_order_version<>c.source_order_version OR p.driver_id<>c.driver_id OR p.main_vehicle_id<>c.main_vehicle_id
   OR p.trailer_id IS DISTINCT FROM c.trailer_id OR p.policy_version<>c.policy_version OR p.policy_digest<>c.policy_digest
   OR (c.action='REASSIGN' AND (binding.approval_id IS NULL OR binding.old_assignment_id<>c.old_assignment_id
    OR binding.task_id<>c.task_id OR binding.expected_generation<>c.from_generation))
   OR (c.action='ASSIGN' AND binding.approval_id IS NOT NULL)
  THEN RAISE EXCEPTION 'Production command requires its exact new same-transaction scoped approval consumption' USING ERRCODE='23503'; END IF;
 END IF;
END; $$;
CREATE FUNCTION logistics.seal_production_dispatch_command() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN PERFORM logistics.validate_production_dispatch_command(NEW.id); RETURN NULL; END; $$;
CREATE CONSTRAINT TRIGGER tms_production_dispatch_command_proof AFTER INSERT ON logistics.tms_production_dispatch_command
 DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION logistics.seal_production_dispatch_command();

-- Once a task has a production command, every later manual mutation requires a
-- NEW receipt in the current transaction. Old successful v1 replays do no DML.
-- Execution and the V13 completion witness/release path keep their own proofs.
CREATE FUNCTION logistics.seal_production_dispatch_mutation() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE target_task uuid; command_uuid uuid; current_xid bigint:=(pg_current_xact_id()::text::numeric %4294967296)::bigint;
BEGIN
 IF TG_TABLE_NAME='tms_task_dispatch' THEN
  IF NEW.generation IS NOT DISTINCT FROM OLD.generation THEN RETURN NULL; END IF;
  target_task:=NEW.task_id;
 ELSIF TG_TABLE_NAME='tms_assignment' THEN target_task:=NEW.task_id;
 ELSIF TG_TABLE_NAME='tms_dispatch_event' THEN target_task:=NEW.task_id;
 ELSE
  IF TG_OP='UPDATE' AND NEW.released_at IS NULL THEN RETURN NULL; END IF;
  SELECT task_id INTO target_task FROM logistics.tms_assignment WHERE id=NEW.assignment_id;
 END IF;
 IF NOT EXISTS(SELECT 1 FROM logistics.tms_production_dispatch_command WHERE task_id=target_task) THEN RETURN NULL; END IF;
 IF TG_TABLE_NAME='tms_task_dispatch' THEN
  SELECT id INTO command_uuid FROM logistics.tms_production_dispatch_command
   WHERE task_id=target_task AND from_generation=OLD.generation AND to_generation=NEW.generation AND xmin::text::bigint=current_xid;
 ELSIF TG_TABLE_NAME='tms_assignment' THEN
  IF TG_OP='INSERT' THEN
   SELECT id INTO command_uuid FROM logistics.tms_production_dispatch_command WHERE task_id=target_task AND new_assignment_id=NEW.id AND xmin::text::bigint=current_xid;
  ELSE
   SELECT id INTO command_uuid FROM logistics.tms_production_dispatch_command WHERE task_id=target_task AND old_assignment_id=NEW.id AND xmin::text::bigint=current_xid;
  END IF;
 ELSIF TG_TABLE_NAME='tms_dispatch_event' THEN
  SELECT id INTO command_uuid FROM logistics.tms_production_dispatch_command WHERE task_id=target_task AND event_id=NEW.id AND xmin::text::bigint=current_xid;
 ELSE
  SELECT id INTO command_uuid FROM logistics.tms_production_dispatch_command WHERE task_id=target_task AND xmin::text::bigint=current_xid
   AND ((TG_OP='INSERT' AND new_assignment_id=NEW.assignment_id) OR(TG_OP='UPDATE' AND old_assignment_id=NEW.assignment_id));
 END IF;
 IF command_uuid IS NULL THEN RAISE EXCEPTION 'Protected task mutation requires a new same-transaction production command' USING ERRCODE='23503'; END IF;
 RETURN NULL;
END; $$;
CREATE CONSTRAINT TRIGGER tms_production_task_generation_proof AFTER UPDATE ON logistics.tms_task_dispatch
 DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION logistics.seal_production_dispatch_mutation();
CREATE CONSTRAINT TRIGGER tms_production_assignment_proof AFTER INSERT OR UPDATE ON logistics.tms_assignment
 DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION logistics.seal_production_dispatch_mutation();
CREATE CONSTRAINT TRIGGER tms_production_event_proof AFTER INSERT ON logistics.tms_dispatch_event
 DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION logistics.seal_production_dispatch_mutation();
CREATE CONSTRAINT TRIGGER tms_production_reservation_insert_proof AFTER INSERT ON logistics.tms_resource_reservation
 DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION logistics.seal_production_dispatch_mutation();
CREATE CONSTRAINT TRIGGER tms_production_reservation_release_proof AFTER UPDATE ON logistics.tms_resource_reservation
 DEFERRABLE INITIALLY DEFERRED FOR EACH ROW WHEN (OLD.released_at IS NULL AND NEW.released_at IS NOT NULL)
 EXECUTE FUNCTION logistics.seal_production_dispatch_mutation();

CREATE FUNCTION logistics.seal_reassignment_approval_consumption() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE b logistics.tms_reassignment_approval_binding%ROWTYPE; c logistics.tms_production_dispatch_command%ROWTYPE;
 current_xid bigint:=(pg_current_xact_id()::text::numeric %4294967296)::bigint;
BEGIN
 SELECT * INTO b FROM logistics.tms_reassignment_approval_binding WHERE approval_id=NEW.approval_id;
 IF b.approval_id IS NULL THEN RETURN NULL; END IF;
 SELECT * INTO c FROM logistics.tms_production_dispatch_command WHERE approval_id=NEW.approval_id AND xmin::text::bigint=current_xid;
 IF c.id IS NULL OR c.action<>'REASSIGN' OR c.old_assignment_id<>b.old_assignment_id OR c.new_assignment_id<>NEW.assignment_id
  OR c.task_id<>b.task_id OR c.from_generation<>b.expected_generation OR c.actor_id<>NEW.actor_id OR c.occurred_at<>NEW.consumed_at
 THEN RAISE EXCEPTION 'Replacement approval requires its new same-transaction reassignment command' USING ERRCODE='23503'; END IF;
 PERFORM logistics.validate_production_dispatch_command(c.id);
 RETURN NULL;
END; $$;
CREATE CONSTRAINT TRIGGER tms_reassignment_approval_consumption_proof AFTER INSERT ON logistics.tms_exception_approval_consumption
 DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION logistics.seal_reassignment_approval_consumption();

CREATE FUNCTION logistics.seal_reassignment_approval_binding() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE p logistics.tms_exception_approval%ROWTYPE; a logistics.tms_assignment%ROWTYPE; t logistics.tms_task_dispatch%ROWTYPE;
 used logistics.tms_exception_approval_consumption%ROWTYPE; c logistics.tms_production_dispatch_command%ROWTYPE;
 current_xid bigint:=(pg_current_xact_id()::text::numeric %4294967296)::bigint; n integer;
BEGIN
 SELECT * INTO p FROM logistics.tms_exception_approval WHERE id=NEW.approval_id AND xmin::text::bigint=current_xid;
 SELECT * INTO a FROM logistics.tms_assignment WHERE id=NEW.old_assignment_id;
 SELECT * INTO t FROM logistics.tms_task_dispatch WHERE task_id=NEW.task_id;
 IF p.id IS NULL OR a.id IS NULL OR t.task_id IS NULL OR p.company_scope<>t.company_scope OR p.task_id<>NEW.task_id
  OR p.expected_generation<>NEW.expected_generation OR p.source_order_version<>t.source_order_version
  OR a.task_id<>NEW.task_id OR a.order_id<>t.order_id OR a.assigned_generation<>NEW.expected_generation
  OR NEW.prepared_by<>p.approver_id OR NEW.prepared_at<>p.approved_at OR NEW.prepared_at<a.assigned_at
 THEN RAISE EXCEPTION 'Replacement binding requires its exact new approval and old allocation scope' USING ERRCODE='23503'; END IF;
 SELECT * INTO used FROM logistics.tms_exception_approval_consumption WHERE approval_id=NEW.approval_id;
 IF used.approval_id IS NOT NULL THEN
  SELECT * INTO c FROM logistics.tms_production_dispatch_command WHERE approval_id=NEW.approval_id AND xmin::text::bigint=current_xid;
  IF c.id IS NULL OR c.action<>'REASSIGN' OR c.old_assignment_id<>NEW.old_assignment_id OR c.new_assignment_id<>used.assignment_id
   OR c.task_id<>NEW.task_id OR c.from_generation<>NEW.expected_generation
  THEN RAISE EXCEPTION 'Same-transaction binding consumption requires its new reassignment command' USING ERRCODE='23503'; END IF;
  PERFORM logistics.validate_production_dispatch_command(c.id);
  RETURN NULL;
 END IF;
 IF a.status<>'ASSIGNED' OR a.version<>NEW.old_assignment_version OR t.generation<>NEW.expected_generation
  OR EXISTS(SELECT 1 FROM logistics.tms_execution WHERE assignment_id=a.id)
 THEN RAISE EXCEPTION 'Replacement approval must bind the exact current unstarted assignment' USING ERRCODE='23503'; END IF;
 SELECT count(*) INTO n FROM logistics.tms_resource_reservation WHERE assignment_id=a.id;
 IF n<>(CASE WHEN a.trailer_id IS NULL THEN 2 ELSE 3 END) OR EXISTS(
  SELECT 1 FROM logistics.tms_resource_reservation r WHERE r.assignment_id=a.id AND
   (r.released_at IS NOT NULL OR r.release_reason IS NOT NULL OR r.completion_id IS NOT NULL OR NOT
    ((r.position='DRIVER' AND r.driver_id=a.driver_id AND r.vehicle_id IS NULL)
     OR(r.position='MAIN' AND r.vehicle_id=a.main_vehicle_id AND r.driver_id IS NULL)
     OR(r.position='TRAILER' AND a.trailer_id IS NOT NULL AND r.vehicle_id=a.trailer_id AND r.driver_id IS NULL))))
 THEN RAISE EXCEPTION 'Replacement approval requires the complete effective old reservation set' USING ERRCODE='23503'; END IF;
 IF EXISTS(SELECT 1 FROM logistics.tms_resource_reservation r WHERE r.released_at IS NULL AND r.completion_id IS NULL
  AND r.assignment_id<>a.id AND ((r.resource_kind='DRIVER' AND r.resource_id=p.driver_id)
   OR(r.resource_kind='VEHICLE' AND (r.resource_id=p.main_vehicle_id OR r.resource_id=p.trailer_id))))
 THEN RAISE EXCEPTION 'Replacement approval cannot waive external resource occupation' USING ERRCODE='23503'; END IF;
 RETURN NULL;
END; $$;
CREATE CONSTRAINT TRIGGER tms_reassignment_approval_binding_proof AFTER INSERT ON logistics.tms_reassignment_approval_binding
 DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION logistics.seal_reassignment_approval_binding();
