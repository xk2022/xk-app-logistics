-- Independent driver execution protocol. Existing V1--V17 facts/contracts stay intact.
-- Ownership discovery is technical migration provenance, never a fabricated driver event.
CREATE TABLE logistics.tms_execution_protocol (
 assignment_id uuid PRIMARY KEY REFERENCES logistics.tms_assignment(id),
 protocol varchar(16) NOT NULL CHECK(protocol IN('LEGACY_V1','DRIVER_005')),
 claimed_at timestamptz(6) NOT NULL DEFAULT transaction_timestamp(),
 cause varchar(32) NOT NULL DEFAULT 'FIRST_WRITE' CHECK(cause IN('FIRST_WRITE','MIGRATED_EXISTING_FACT'))
);
INSERT INTO logistics.tms_execution_protocol(assignment_id,protocol,cause)
 SELECT assignment_id,'LEGACY_V1','MIGRATED_EXISTING_FACT' FROM logistics.tms_execution
 UNION SELECT assignment_id,'LEGACY_V1','MIGRATED_EXISTING_FACT' FROM logistics.tms_exception;
CREATE FUNCTION logistics.protect_execution_protocol() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
 IF TG_OP='DELETE' OR ROW(NEW.assignment_id,NEW.protocol,NEW.claimed_at,NEW.cause)
  IS DISTINCT FROM ROW(OLD.assignment_id,OLD.protocol,OLD.claimed_at,OLD.cause)
 THEN RAISE EXCEPTION 'Execution protocol ownership is immutable' USING ERRCODE='23503'; END IF;
 RETURN NEW;
END; $$;
CREATE TRIGGER execution_protocol_immutable BEFORE UPDATE OR DELETE ON logistics.tms_execution_protocol
 FOR EACH ROW EXECUTE FUNCTION logistics.protect_execution_protocol();
-- A lock row exists for every assignment, including assignments with no execution.
-- Updating this technical row makes a stale RR cancellation fail even if a new
-- DRIVER_005 claim/run itself was invisible to that transaction's snapshot.
CREATE TABLE logistics.tms_driver_scope_lock (
 assignment_id uuid PRIMARY KEY REFERENCES logistics.tms_assignment(id)
);
INSERT INTO logistics.tms_driver_scope_lock(assignment_id) SELECT id FROM logistics.tms_assignment;
CREATE FUNCTION logistics.protect_driver_scope_lock() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
 IF TG_OP='DELETE' OR NEW.assignment_id IS DISTINCT FROM OLD.assignment_id THEN
  RAISE EXCEPTION 'Assignment concurrency anchors cannot be removed' USING ERRCODE='23503';
 END IF;
 RETURN NEW;
END; $$;
CREATE TRIGGER tms_driver_scope_lock_immutable BEFORE UPDATE OR DELETE ON logistics.tms_driver_scope_lock
 FOR EACH ROW EXECUTE FUNCTION logistics.protect_driver_scope_lock();
CREATE FUNCTION logistics.touch_driver_scope(target uuid) RETURNS void LANGUAGE plpgsql AS $$
BEGIN
 INSERT INTO logistics.tms_driver_scope_lock(assignment_id) VALUES(target)
 ON CONFLICT(assignment_id) DO UPDATE SET assignment_id=EXCLUDED.assignment_id;
END; $$;
CREATE FUNCTION logistics.create_driver_scope_lock() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN INSERT INTO logistics.tms_driver_scope_lock(assignment_id) VALUES(NEW.id); RETURN NEW; END; $$;
CREATE TRIGGER tms_driver_scope_lock_created AFTER INSERT ON logistics.tms_assignment
 FOR EACH ROW EXECUTE FUNCTION logistics.create_driver_scope_lock();
CREATE FUNCTION logistics.claim_execution_protocol(target uuid,requested text) RETURNS void LANGUAGE plpgsql AS $$
DECLARE actual text;
BEGIN
 IF requested NOT IN('LEGACY_V1','DRIVER_005') THEN RAISE EXCEPTION 'Unsupported execution protocol' USING ERRCODE='23503'; END IF;
 PERFORM id FROM logistics.tms_assignment WHERE id=target FOR UPDATE;
 IF NOT FOUND THEN RAISE EXCEPTION 'Assignment identity required' USING ERRCODE='23503'; END IF;
 PERFORM logistics.touch_driver_scope(target);
 -- The physical no-op update is deliberate: a stale RR snapshot serializes or
 -- fails instead of treating a concurrent, invisible ownership claim as absent.
 INSERT INTO logistics.tms_execution_protocol(assignment_id,protocol) VALUES(target,requested)
 ON CONFLICT(assignment_id) DO UPDATE SET assignment_id=EXCLUDED.assignment_id RETURNING protocol INTO actual;
 IF actual<>requested THEN RAISE EXCEPTION 'Execution protocols cannot be mixed' USING ERRCODE='23503'; END IF;
END; $$;

CREATE TABLE logistics.tms_driver_run (
 assignment_id uuid PRIMARY KEY REFERENCES logistics.tms_assignment(id), task_id uuid NOT NULL,
 driver_id uuid NOT NULL, generation bigint NOT NULL CHECK(generation BETWEEN 1 AND 9007199254740991),
 phase varchar(32) NOT NULL CHECK(phase IN('WAITING','DEPARTED','IN_PROGRESS','AWAITING_COMPLETION')),
 version bigint NOT NULL CHECK(version BETWEEN 0 AND 3),
 actor_id uuid NOT NULL REFERENCES logistics.upms_account(id),
 accepted_at timestamptz(6) NOT NULL, departed_at timestamptz(6), updated_at timestamptz(6) NOT NULL,
 policy_version varchar(64) NOT NULL CHECK(policy_version~'^[A-Za-z0-9._-]{1,64}$'),
 policy_digest varchar(64) NOT NULL CHECK(policy_digest~'^[0-9a-f]{64}$'),
 policy_mode varchar(32) NOT NULL DEFAULT 'SYNTHETIC_TEST_ONLY' CHECK(policy_mode='SYNTHETIC_TEST_ONLY'),
 last_event_id uuid NOT NULL,
 FOREIGN KEY(assignment_id,task_id,driver_id) REFERENCES logistics.tms_assignment(id,task_id,driver_id),
 UNIQUE(assignment_id,task_id,driver_id,generation),
 CHECK((phase='WAITING' AND version=0 AND departed_at IS NULL)
  OR(phase='DEPARTED' AND version=1 AND departed_at IS NOT NULL)
  OR(phase='IN_PROGRESS' AND version=2 AND departed_at IS NOT NULL)
  OR(phase='AWAITING_COMPLETION' AND version=3 AND departed_at IS NOT NULL)),
 CHECK(updated_at>=accepted_at AND (departed_at IS NULL OR departed_at>=accepted_at AND updated_at>=departed_at))
);
CREATE TABLE logistics.tms_driver_command (
 id uuid PRIMARY KEY, company_scope varchar(64) NOT NULL DEFAULT 'SINGLE_COMPANY' CHECK(company_scope='SINGLE_COMPANY'),
 actor_id uuid NOT NULL REFERENCES logistics.upms_account(id), driver_id uuid NOT NULL,
 assignment_id uuid NOT NULL, task_id uuid NOT NULL, generation bigint NOT NULL,
 http_method varchar(8) NOT NULL DEFAULT 'POST' CHECK(http_method='POST'), canonical_path varchar(300) NOT NULL,
 idempotency_key varchar(128) NOT NULL CHECK(length(idempotency_key) BETWEEN 1 AND 128),
 request_hash varchar(64) NOT NULL CHECK(request_hash~'^[0-9a-f]{64}$'),
 action varchar(32) NOT NULL CHECK(action IN('ACK','DEPART','PROGRESS','ARRIVE','SUBMIT','UPLOAD_PHOTO','REPORT_EXCEPTION','SUPPLEMENT')),
 original_status integer NOT NULL DEFAULT 200 CHECK(original_status=200), original_data json NOT NULL,
 created_at timestamptz(6) NOT NULL,
 FOREIGN KEY(assignment_id,task_id,driver_id,generation) REFERENCES logistics.tms_driver_run(assignment_id,task_id,driver_id,generation) DEFERRABLE INITIALLY DEFERRED,
 UNIQUE(company_scope,actor_id,http_method,canonical_path,idempotency_key),
 UNIQUE(id,assignment_id,generation)
);
CREATE TABLE logistics.tms_driver_event (
 id uuid PRIMARY KEY, assignment_id uuid NOT NULL, generation bigint NOT NULL,
 action varchar(32) NOT NULL CHECK(action IN('ACK','DEPART','PROGRESS','ARRIVE','SUBMIT','UPLOAD_PHOTO','REPORT_EXCEPTION','SUPPLEMENT')),
 from_phase varchar(32) NOT NULL CHECK(from_phase IN('WAITING','DEPARTED','IN_PROGRESS','AWAITING_COMPLETION')),
 to_phase varchar(32) NOT NULL CHECK(to_phase IN('WAITING','DEPARTED','IN_PROGRESS','AWAITING_COMPLETION')),
 from_version bigint NOT NULL CHECK(from_version BETWEEN 0 AND 3), to_version bigint NOT NULL CHECK(to_version BETWEEN 0 AND 3),
 actor_id uuid NOT NULL REFERENCES logistics.upms_account(id), occurred_at timestamptz(6) NOT NULL,
 parent_event_id uuid UNIQUE, receipt_id uuid NOT NULL UNIQUE, snapshot json NOT NULL,
 FOREIGN KEY(assignment_id) REFERENCES logistics.tms_driver_run(assignment_id) DEFERRABLE INITIALLY DEFERRED,
 FOREIGN KEY(parent_event_id) REFERENCES logistics.tms_driver_event(id) DEFERRABLE INITIALLY DEFERRED,
 FOREIGN KEY(receipt_id,assignment_id,generation) REFERENCES logistics.tms_driver_command(id,assignment_id,generation) DEFERRABLE INITIALLY DEFERRED,
 UNIQUE(id,assignment_id,generation),
 CHECK((action='ACK' AND parent_event_id IS NULL AND from_phase='WAITING' AND to_phase='WAITING' AND from_version=0 AND to_version=0)
 OR(action='DEPART' AND parent_event_id IS NOT NULL AND from_phase='WAITING' AND to_phase='DEPARTED' AND from_version=0 AND to_version=1)
 OR(action='PROGRESS' AND parent_event_id IS NOT NULL AND from_phase='DEPARTED' AND to_phase='IN_PROGRESS' AND from_version=1 AND to_version=2)
 OR(action='ARRIVE' AND parent_event_id IS NOT NULL AND from_phase='IN_PROGRESS' AND to_phase='AWAITING_COMPLETION' AND from_version=2 AND to_version=3)
 OR(action='SUBMIT' AND parent_event_id IS NOT NULL AND from_phase='AWAITING_COMPLETION' AND to_phase='AWAITING_COMPLETION' AND from_version=3 AND to_version=3)
 OR(action IN('UPLOAD_PHOTO','REPORT_EXCEPTION','SUPPLEMENT') AND parent_event_id IS NOT NULL AND from_phase=to_phase AND from_version=to_version))
);
CREATE UNIQUE INDEX tms_driver_single_movement ON logistics.tms_driver_event(assignment_id,action)
 WHERE action IN('ACK','DEPART','PROGRESS','ARRIVE','SUBMIT');
ALTER TABLE logistics.tms_driver_run ADD CONSTRAINT tms_driver_run_head_fk FOREIGN KEY(last_event_id,assignment_id,generation)
 REFERENCES logistics.tms_driver_event(id,assignment_id,generation) DEFERRABLE INITIALLY DEFERRED;

CREATE TABLE logistics.tms_driver_exception (
 id uuid PRIMARY KEY, assignment_id uuid NOT NULL, task_id uuid NOT NULL, driver_id uuid NOT NULL, generation bigint NOT NULL,
 execution_version bigint NOT NULL CHECK(execution_version BETWEEN 0 AND 3),
 reason text NOT NULL CHECK(length(reason) BETWEEN 1 AND 2000), reported_at timestamptz(6) NOT NULL,
 actor_id uuid NOT NULL REFERENCES logistics.upms_account(id),
 status varchar(24) NOT NULL CHECK(status IN('OPEN','NEEDS_SUPPLEMENT','RESOLVED')),
 version bigint NOT NULL CHECK(version BETWEEN 0 AND 9007199254740991), active_request_id uuid,
 FOREIGN KEY(assignment_id,task_id,driver_id,generation) REFERENCES logistics.tms_driver_run(assignment_id,task_id,driver_id,generation),
 UNIQUE(id,assignment_id,generation), CHECK((status='NEEDS_SUPPLEMENT')=(active_request_id IS NOT NULL))
);
CREATE TABLE logistics.tms_driver_exception_request (
 id uuid PRIMARY KEY, exception_id uuid NOT NULL, assignment_id uuid NOT NULL, generation bigint NOT NULL,
 case_version bigint NOT NULL CHECK(case_version BETWEEN 1 AND 9007199254740990),
 requested_by uuid NOT NULL REFERENCES logistics.upms_account(id), requested_at timestamptz(6) NOT NULL,
 reason text NOT NULL CHECK(length(reason) BETWEEN 1 AND 2000),
 origin varchar(40) NOT NULL DEFAULT 'SYNTHETIC_DEPENDENCY_FIXTURE' CHECK(origin='SYNTHETIC_DEPENDENCY_FIXTURE'),
 FOREIGN KEY(exception_id,assignment_id,generation) REFERENCES logistics.tms_driver_exception(id,assignment_id,generation),
 UNIQUE(id,exception_id,assignment_id,generation), UNIQUE(exception_id,case_version)
);
ALTER TABLE logistics.tms_driver_exception ADD CONSTRAINT tms_driver_exception_request_fk
 FOREIGN KEY(active_request_id,id,assignment_id,generation) REFERENCES logistics.tms_driver_exception_request(id,exception_id,assignment_id,generation) DEFERRABLE INITIALLY DEFERRED;
CREATE TABLE logistics.tms_driver_photo (
 id uuid PRIMARY KEY, assignment_id uuid NOT NULL, task_id uuid NOT NULL, driver_id uuid NOT NULL, generation bigint NOT NULL,
 execution_version bigint NOT NULL CHECK(execution_version BETWEEN 0 AND 3),
 purpose varchar(16) NOT NULL CHECK(purpose IN('DEPARTURE','ARRIVAL','EXCEPTION')),
 object_id uuid NOT NULL UNIQUE, sha256 varchar(64) NOT NULL CHECK(sha256~'^[0-9a-f]{64}$'),
 content_type varchar(16) NOT NULL CHECK(content_type IN('image/jpeg','image/png')),
 byte_size bigint NOT NULL CHECK(byte_size BETWEEN 1 AND 5242880),
 width integer NOT NULL CHECK(width BETWEEN 1 AND 4096), height integer NOT NULL CHECK(height BETWEEN 1 AND 4096),
 verified_at timestamptz(6) NOT NULL, exception_id uuid, request_id uuid, case_version bigint,
 FOREIGN KEY(assignment_id,task_id,driver_id,generation) REFERENCES logistics.tms_driver_run(assignment_id,task_id,driver_id,generation),
 FOREIGN KEY(request_id,exception_id,assignment_id,generation) REFERENCES logistics.tms_driver_exception_request(id,exception_id,assignment_id,generation),
 CHECK((exception_id IS NULL AND request_id IS NULL AND case_version IS NULL)
    OR(purpose='EXCEPTION' AND exception_id IS NOT NULL AND request_id IS NOT NULL AND case_version IS NOT NULL)),
 CHECK((purpose='DEPARTURE' AND execution_version=0) OR(purpose='ARRIVAL' AND execution_version=2) OR purpose='EXCEPTION'),
 UNIQUE(id,assignment_id,generation)
);
CREATE INDEX tms_driver_photo_assignment_idx ON logistics.tms_driver_photo(assignment_id,purpose,verified_at,id);
CREATE TABLE logistics.tms_driver_event_photo (
 event_id uuid NOT NULL, photo_id uuid NOT NULL, input_position integer NOT NULL CHECK(input_position BETWEEN 0 AND 4),
 link_kind varchar(8) NOT NULL CHECK(link_kind IN('UPLOAD','SELECTED')),
 PRIMARY KEY(event_id,photo_id,link_kind), UNIQUE(event_id,input_position,link_kind),
 FOREIGN KEY(event_id) REFERENCES logistics.tms_driver_event(id) DEFERRABLE INITIALLY DEFERRED,
 FOREIGN KEY(photo_id) REFERENCES logistics.tms_driver_photo(id) DEFERRABLE INITIALLY DEFERRED
);
CREATE UNIQUE INDEX tms_driver_photo_upload_once ON logistics.tms_driver_event_photo(photo_id) WHERE link_kind='UPLOAD';
CREATE UNIQUE INDEX tms_driver_photo_selection_once ON logistics.tms_driver_event_photo(photo_id) WHERE link_kind='SELECTED';
CREATE TABLE logistics.tms_driver_exception_event (
 id uuid PRIMARY KEY REFERENCES logistics.tms_driver_event(id) DEFERRABLE INITIALLY DEFERRED,
 exception_id uuid NOT NULL REFERENCES logistics.tms_driver_exception(id),
 from_version bigint NOT NULL CHECK(from_version BETWEEN 0 AND 9007199254740991),
 to_version bigint NOT NULL CHECK(to_version BETWEEN 0 AND 9007199254740991),
 request_id uuid REFERENCES logistics.tms_driver_exception_request(id),
 reason text NOT NULL CHECK(length(reason) BETWEEN 1 AND 2000),
 UNIQUE(exception_id,to_version)
);
CREATE TABLE logistics.tms_driver_submission (
 id uuid PRIMARY KEY, assignment_id uuid NOT NULL UNIQUE, generation bigint NOT NULL,
 execution_version bigint NOT NULL CHECK(execution_version=3), actor_id uuid NOT NULL REFERENCES logistics.upms_account(id),
 submitted_at timestamptz(6) NOT NULL, source_arrival_event_id uuid NOT NULL,
 receipt_id uuid NOT NULL UNIQUE,
 FOREIGN KEY(assignment_id) REFERENCES logistics.tms_driver_run(assignment_id),
 FOREIGN KEY(source_arrival_event_id,assignment_id,generation) REFERENCES logistics.tms_driver_event(id,assignment_id,generation),
 FOREIGN KEY(receipt_id,assignment_id,generation) REFERENCES logistics.tms_driver_command(id,assignment_id,generation) DEFERRABLE INITIALLY DEFERRED
);

CREATE FUNCTION logistics.reject_driver_history_mutation() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN RAISE EXCEPTION 'Driver execution evidence and audit facts are immutable' USING ERRCODE='23503'; END; $$;
DO $$ DECLARE n text; BEGIN
 FOREACH n IN ARRAY ARRAY['tms_driver_command','tms_driver_event','tms_driver_photo','tms_driver_event_photo',
  'tms_driver_exception_request','tms_driver_exception_event','tms_driver_submission'] LOOP
  EXECUTE format('CREATE TRIGGER %I BEFORE UPDATE OR DELETE ON logistics.%I FOR EACH ROW EXECUTE FUNCTION logistics.reject_driver_history_mutation()',n||'_immutable',n);
 END LOOP;
END; $$;

CREATE FUNCTION logistics.require_driver_assignment(target uuid,expected_generation bigint) RETURNS void LANGUAGE plpgsql AS $$
DECLARE a logistics.tms_assignment%ROWTYPE; t logistics.tms_task_dispatch%ROWTYPE; n integer;
BEGIN
 SELECT * INTO a FROM logistics.tms_assignment WHERE id=target FOR UPDATE;
 SELECT * INTO t FROM logistics.tms_task_dispatch WHERE task_id=a.task_id;
 IF a.id IS NULL OR t.task_id IS NULL OR t.company_scope<>'SINGLE_COMPANY' OR a.status<>'ASSIGNED' OR a.version<>0
  OR a.assigned_generation<>expected_generation OR t.generation<>expected_generation
  OR a.order_id<>t.order_id OR a.source_snapshot->>'orderVersion' IS DISTINCT FROM t.source_order_version::text
 THEN RAISE EXCEPTION 'Current assignment generation is required' USING ERRCODE='23503'; END IF;
 SELECT count(*) INTO n FROM logistics.tms_resource_reservation WHERE assignment_id=a.id;
 IF n<>(CASE WHEN a.trailer_id IS NULL THEN 2 ELSE 3 END) OR EXISTS(
  SELECT 1 FROM logistics.tms_resource_reservation r WHERE r.assignment_id=a.id AND
  (r.released_at IS NOT NULL OR r.release_reason IS NOT NULL OR r.completion_id IS NOT NULL OR NOT
   ((r.position='DRIVER' AND r.driver_id=a.driver_id AND r.vehicle_id IS NULL)
    OR(r.position='MAIN' AND r.vehicle_id=a.main_vehicle_id AND r.driver_id IS NULL)
    OR(r.position='TRAILER' AND a.trailer_id IS NOT NULL AND r.vehicle_id=a.trailer_id AND r.driver_id IS NULL))))
 THEN RAISE EXCEPTION 'Complete effective resources are required' USING ERRCODE='23503'; END IF;
END; $$;
CREATE FUNCTION logistics.protect_driver_run() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
 IF TG_OP='DELETE' THEN RAISE EXCEPTION 'Driver acceptance and movement cannot be deleted' USING ERRCODE='23503'; END IF;
 PERFORM logistics.claim_execution_protocol(NEW.assignment_id,'DRIVER_005');
 PERFORM logistics.require_driver_assignment(NEW.assignment_id,NEW.generation);
 IF TG_OP='INSERT' THEN
  IF NEW.phase<>'WAITING' OR NEW.version<>0 OR NEW.departed_at IS NOT NULL OR NEW.updated_at<>NEW.accepted_at
   OR NOT EXISTS(SELECT 1 FROM logistics.tms_assignment a WHERE a.id=NEW.assignment_id AND a.task_id=NEW.task_id
     AND a.driver_id=NEW.driver_id AND a.assigned_generation=NEW.generation AND NEW.accepted_at>=a.assigned_at)
   OR EXISTS(SELECT 1 FROM logistics.tms_execution WHERE assignment_id=NEW.assignment_id)
   OR EXISTS(SELECT 1 FROM logistics.tms_exception WHERE assignment_id=NEW.assignment_id)
   OR NOT EXISTS(SELECT 1 FROM logistics.upms_account u JOIN logistics.fms_driver d ON d.account_id=u.id
     WHERE u.id=NEW.actor_id AND u.role='DRIVER' AND u.enabled AND NOT u.must_change_password AND d.id=NEW.driver_id AND d.employment_status='ACTIVE')
  THEN RAISE EXCEPTION 'Driver run begins with a fresh acknowledgement' USING ERRCODE='23503'; END IF;
 ELSE
  IF ROW(NEW.assignment_id,NEW.task_id,NEW.driver_id,NEW.generation,NEW.actor_id,NEW.accepted_at,NEW.policy_version,NEW.policy_digest,NEW.policy_mode)
   IS DISTINCT FROM ROW(OLD.assignment_id,OLD.task_id,OLD.driver_id,OLD.generation,OLD.actor_id,OLD.accepted_at,OLD.policy_version,OLD.policy_digest,OLD.policy_mode)
   OR NEW.last_event_id=OLD.last_event_id OR NEW.updated_at<OLD.updated_at
   OR NOT ((NEW.phase=OLD.phase AND NEW.version=OLD.version AND NEW.departed_at IS NOT DISTINCT FROM OLD.departed_at)
    OR(OLD.phase='WAITING' AND NEW.phase='DEPARTED' AND OLD.version=0 AND NEW.version=1 AND NEW.departed_at=NEW.updated_at)
    OR(OLD.phase='DEPARTED' AND NEW.phase='IN_PROGRESS' AND OLD.version=1 AND NEW.version=2 AND NEW.departed_at=OLD.departed_at)
    OR(OLD.phase='IN_PROGRESS' AND NEW.phase='AWAITING_COMPLETION' AND OLD.version=2 AND NEW.version=3 AND NEW.departed_at=OLD.departed_at))
  THEN RAISE EXCEPTION 'Driver run transitions and provenance are protected' USING ERRCODE='23503'; END IF;
 END IF;
 RETURN NEW;
END; $$;
CREATE TRIGGER tms_driver_run_protected BEFORE INSERT OR UPDATE OR DELETE ON logistics.tms_driver_run
 FOR EACH ROW EXECUTE FUNCTION logistics.protect_driver_run();
CREATE FUNCTION logistics.require_current_driver_event_actor() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE r logistics.tms_driver_run%ROWTYPE;
BEGIN
 SELECT * INTO r FROM logistics.tms_driver_run WHERE assignment_id=NEW.assignment_id;
 IF r.assignment_id IS NULL OR r.generation<>NEW.generation OR NOT EXISTS(
  SELECT 1 FROM logistics.upms_account u JOIN logistics.fms_driver d ON d.account_id=u.id
   WHERE u.id=NEW.actor_id AND u.role='DRIVER' AND u.enabled AND NOT u.must_change_password
    AND d.id=r.driver_id AND d.employment_status='ACTIVE')
 THEN RAISE EXCEPTION 'Fresh bound driver identity required' USING ERRCODE='23503'; END IF;
 RETURN NEW;
END; $$;
CREATE TRIGGER tms_driver_event_actor BEFORE INSERT ON logistics.tms_driver_event FOR EACH ROW EXECUTE FUNCTION logistics.require_current_driver_event_actor();

CREATE FUNCTION logistics.guard_legacy_execution_protocol() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
 PERFORM logistics.claim_execution_protocol(NEW.assignment_id,'LEGACY_V1');
 RETURN NEW;
END; $$;
DO $$ DECLARE n text; BEGIN
 FOREACH n IN ARRAY ARRAY['tms_execution','tms_execution_event','tms_execution_command','tms_execution_evidence',
 'tms_execution_evidence_command','tms_execution_event_evidence','tms_exception','tms_exception_supplement_request',
 'tms_exception_event','tms_exception_command','tms_exception_supplement_evidence','tms_exception_event_evidence',
 'tms_completion','tms_completion_command','tms_completion_confirmation'] LOOP
  EXECUTE format('CREATE TRIGGER %I BEFORE INSERT OR UPDATE ON logistics.%I FOR EACH ROW EXECUTE FUNCTION logistics.guard_legacy_execution_protocol()',
   'a_driver_protocol_'||n,n);
 END LOOP;
END; $$;
CREATE FUNCTION logistics.protect_driver_dispatch_release() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE r logistics.tms_driver_run%ROWTYPE;
BEGIN
 PERFORM id FROM logistics.tms_assignment WHERE id=OLD.assignment_id FOR UPDATE;
 PERFORM logistics.touch_driver_scope(OLD.assignment_id);
 SELECT * INTO r FROM logistics.tms_driver_run WHERE assignment_id=OLD.assignment_id;
 IF r.assignment_id IS NOT NULL AND (NEW.completion_id IS NOT NULL OR r.phase<>'WAITING') THEN
  RAISE EXCEPTION 'Driver submission does not authorize resource release' USING ERRCODE='23503';
 END IF;
 RETURN NEW;
END; $$;
CREATE TRIGGER a_driver_no_release BEFORE UPDATE ON logistics.tms_resource_reservation FOR EACH ROW EXECUTE FUNCTION logistics.protect_driver_dispatch_release();
CREATE FUNCTION logistics.protect_started_driver_assignment() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
 PERFORM logistics.touch_driver_scope(OLD.id);
 IF EXISTS(SELECT 1 FROM logistics.tms_driver_run WHERE assignment_id=OLD.id AND phase<>'WAITING') THEN
  RAISE EXCEPTION 'Started driver execution cannot be revoked or reassigned' USING ERRCODE='23503';
 END IF;
 RETURN NEW;
END; $$;
CREATE TRIGGER a_driver_started_assignment BEFORE UPDATE ON logistics.tms_assignment FOR EACH ROW EXECUTE FUNCTION logistics.protect_started_driver_assignment();

CREATE FUNCTION logistics.protect_driver_photo_creation() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE r logistics.tms_driver_run%ROWTYPE; q logistics.tms_driver_exception_request%ROWTYPE; c logistics.tms_driver_exception%ROWTYPE; n integer;
BEGIN
 SELECT * INTO r FROM logistics.tms_driver_run WHERE assignment_id=NEW.assignment_id FOR UPDATE;
 PERFORM logistics.require_driver_assignment(NEW.assignment_id,NEW.generation);
 IF r.assignment_id IS NULL OR r.task_id<>NEW.task_id OR r.driver_id<>NEW.driver_id OR r.generation<>NEW.generation
  OR r.version<>NEW.execution_version OR NEW.verified_at<r.updated_at
  OR NEW.purpose='DEPARTURE' AND r.phase<>'WAITING' OR NEW.purpose='ARRIVAL' AND r.phase<>'IN_PROGRESS'
 THEN RAISE EXCEPTION 'Photo current execution scope is required' USING ERRCODE='23503'; END IF;
 IF NEW.request_id IS NOT NULL THEN
  SELECT * INTO q FROM logistics.tms_driver_exception_request WHERE id=NEW.request_id;
  SELECT * INTO c FROM logistics.tms_driver_exception WHERE id=NEW.exception_id FOR UPDATE;
  IF q.id IS NULL OR c.id IS NULL OR q.exception_id<>c.id OR q.assignment_id<>r.assignment_id OR q.generation<>r.generation
   OR q.case_version<>NEW.case_version OR c.version<>NEW.case_version OR c.status<>'NEEDS_SUPPLEMENT' OR c.active_request_id<>q.id
   OR NEW.verified_at<q.requested_at
  THEN RAISE EXCEPTION 'Photo supplement context is required' USING ERRCODE='23503'; END IF;
 END IF;
 SELECT count(*) INTO n FROM logistics.tms_driver_photo p WHERE p.assignment_id=NEW.assignment_id AND p.generation=NEW.generation AND p.purpose=NEW.purpose
  AND (NEW.purpose<>'EXCEPTION' OR(p.execution_version=NEW.execution_version AND p.request_id IS NOT DISTINCT FROM NEW.request_id));
 IF n>=5 THEN RAISE EXCEPTION 'Photo count exceeds the bounded milestone' USING ERRCODE='23503'; END IF;
 RETURN NEW;
END; $$;
CREATE TRIGGER tms_driver_photo_creation BEFORE INSERT ON logistics.tms_driver_photo FOR EACH ROW EXECUTE FUNCTION logistics.protect_driver_photo_creation();
CREATE FUNCTION logistics.seal_driver_event_photo_set() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE e logistics.tms_driver_event%ROWTYPE; inserted_xid bigint;
BEGIN
 SELECT * INTO e FROM logistics.tms_driver_event WHERE id=NEW.event_id;
 SELECT xmin::text::bigint INTO inserted_xid FROM logistics.tms_driver_event WHERE id=NEW.event_id;
 IF e.id IS NOT NULL AND inserted_xid<>(pg_current_xact_id()::text::bigint % 4294967296) THEN
  RAISE EXCEPTION 'Committed driver event photo sets are sealed' USING ERRCODE='23503';
 END IF;
 RETURN NEW;
END; $$;
CREATE TRIGGER tms_driver_event_photo_sealed BEFORE INSERT ON logistics.tms_driver_event_photo FOR EACH ROW EXECUTE FUNCTION logistics.seal_driver_event_photo_set();

CREATE FUNCTION logistics.protect_driver_exception_state() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE r logistics.tms_driver_run%ROWTYPE; q logistics.tms_driver_exception_request%ROWTYPE;
BEGIN
 IF TG_OP='DELETE' THEN RAISE EXCEPTION 'Driver exception reports cannot be deleted' USING ERRCODE='23503'; END IF;
 SELECT * INTO r FROM logistics.tms_driver_run WHERE assignment_id=NEW.assignment_id FOR UPDATE;
 PERFORM logistics.claim_execution_protocol(NEW.assignment_id,'DRIVER_005');
 IF r.assignment_id IS NULL OR r.task_id<>NEW.task_id OR r.driver_id<>NEW.driver_id OR r.generation<>NEW.generation THEN
  RAISE EXCEPTION 'Exception driver scope is required' USING ERRCODE='23503';
 END IF;
 IF TG_OP='INSERT' THEN
  PERFORM logistics.require_driver_assignment(NEW.assignment_id,NEW.generation);
  IF NEW.status<>'OPEN' OR NEW.version<>0 OR NEW.active_request_id IS NOT NULL
   OR NEW.execution_version<>r.version OR NEW.reported_at<r.updated_at
  THEN RAISE EXCEPTION 'Exceptions begin with the immutable current report' USING ERRCODE='23503'; END IF;
 ELSE
  IF ROW(NEW.id,NEW.assignment_id,NEW.task_id,NEW.driver_id,NEW.generation,NEW.execution_version,NEW.reason,NEW.reported_at,NEW.actor_id)
    IS DISTINCT FROM ROW(OLD.id,OLD.assignment_id,OLD.task_id,OLD.driver_id,OLD.generation,OLD.execution_version,OLD.reason,OLD.reported_at,OLD.actor_id)
   OR NEW.version<>OLD.version+1
   OR NOT ((OLD.status='OPEN' AND NEW.status='NEEDS_SUPPLEMENT' AND OLD.active_request_id IS NULL AND NEW.active_request_id IS NOT NULL)
    OR(OLD.status='NEEDS_SUPPLEMENT' AND NEW.status='OPEN' AND OLD.active_request_id IS NOT NULL AND NEW.active_request_id IS NULL))
  THEN RAISE EXCEPTION 'Exception changes need their immutable report/request/supplement proof' USING ERRCODE='23503'; END IF;
  IF NEW.status='NEEDS_SUPPLEMENT' THEN
   SELECT * INTO q FROM logistics.tms_driver_exception_request WHERE id=NEW.active_request_id;
   IF q.id IS NULL OR q.exception_id<>NEW.id OR q.assignment_id<>NEW.assignment_id OR q.generation<>NEW.generation OR q.case_version<>NEW.version THEN
    RAISE EXCEPTION 'An exact supplement request is required' USING ERRCODE='23503';
   END IF;
  END IF;
 END IF;
 RETURN NEW;
END; $$;
CREATE TRIGGER tms_driver_exception_protected BEFORE INSERT OR UPDATE OR DELETE ON logistics.tms_driver_exception
 FOR EACH ROW EXECUTE FUNCTION logistics.protect_driver_exception_state();
CREATE FUNCTION logistics.protect_driver_dependency_request() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE c logistics.tms_driver_exception%ROWTYPE;
BEGIN
 SELECT * INTO c FROM logistics.tms_driver_exception WHERE id=NEW.exception_id FOR UPDATE;
 PERFORM logistics.claim_execution_protocol(NEW.assignment_id,'DRIVER_005');
 IF c.id IS NULL OR c.assignment_id<>NEW.assignment_id OR c.generation<>NEW.generation
  OR c.status<>'OPEN' OR c.active_request_id IS NOT NULL OR NEW.case_version<>c.version+1 OR NEW.requested_at<c.reported_at
  OR NOT EXISTS(SELECT 1 FROM logistics.upms_account WHERE id=NEW.requested_by AND role='ADMIN' AND enabled AND NOT must_change_password)
 THEN RAISE EXCEPTION 'Supplement request fixture identity is required; no formal manager writer exists' USING ERRCODE='23503'; END IF;
 RETURN NEW;
END; $$;
CREATE TRIGGER tms_driver_dependency_request BEFORE INSERT ON logistics.tms_driver_exception_request
 FOR EACH ROW EXECUTE FUNCTION logistics.protect_driver_dependency_request();

CREATE FUNCTION logistics.validate_driver_event(event_uuid uuid) RETURNS void LANGUAGE plpgsql AS $$
DECLARE e logistics.tms_driver_event%ROWTYPE; p logistics.tms_driver_event%ROWTYPE; c logistics.tms_driver_command%ROWTYPE;
 r logistics.tms_driver_run%ROWTYPE; item logistics.tms_driver_photo%ROWTYPE; ce logistics.tms_driver_exception_event%ROWTYPE;
 exception_row logistics.tms_driver_exception%ROWTYPE; req logistics.tms_driver_exception_request%ROWTYPE;
 selected text[]; recorded text[]; n integer; kind text; history_item json;
BEGIN
 SELECT * INTO e FROM logistics.tms_driver_event WHERE id=event_uuid;
 SELECT * INTO c FROM logistics.tms_driver_command WHERE id=e.receipt_id;
 SELECT * INTO r FROM logistics.tms_driver_run WHERE assignment_id=e.assignment_id;
 IF e.id IS NULL OR c.id IS NULL OR r.assignment_id IS NULL
  OR c.assignment_id<>e.assignment_id OR c.task_id<>r.task_id OR c.driver_id<>r.driver_id OR c.generation<>e.generation OR r.generation<>e.generation
  OR c.actor_id<>e.actor_id OR c.action<>e.action OR c.created_at<>e.occurred_at OR c.original_data::text IS DISTINCT FROM e.snapshot::text
  OR c.canonical_path NOT LIKE '/api/v2/tms/driver/tasks/'||e.assignment_id::text||'/%'
  OR c.original_data->>'assignmentId' IS DISTINCT FROM e.assignment_id::text
  OR c.original_data->>'taskId' IS DISTINCT FROM r.task_id::text OR c.original_data->>'generation' IS DISTINCT FROM e.generation::text
  OR c.original_data->'execution'->>'phase' IS DISTINCT FROM e.to_phase OR c.original_data->'execution'->>'version' IS DISTINCT FROM e.to_version::text
  OR c.original_data->'event'->>'id' IS DISTINCT FROM e.id::text OR c.original_data->'event'->>'action' IS DISTINCT FROM e.action
  OR c.original_data->'event'->>'fromPhase' IS DISTINCT FROM e.from_phase OR c.original_data->'event'->>'toPhase' IS DISTINCT FROM e.to_phase
  OR c.original_data->'event'->>'fromVersion' IS DISTINCT FROM e.from_version::text OR c.original_data->'event'->>'toVersion' IS DISTINCT FROM e.to_version::text
  OR json_typeof(c.original_data->'event'->'photoIds') IS DISTINCT FROM 'array'
  OR (c.original_data->'event'->>'occurredAt')::timestamptz IS DISTINCT FROM e.occurred_at
  OR (c.original_data->'execution'->>'acceptedAt')::timestamptz IS DISTINCT FROM r.accepted_at
 THEN RAISE EXCEPTION 'Exact immutable driver command/event receipt is required' USING ERRCODE='23503'; END IF;
 IF e.action='ACK' THEN
  IF e.actor_id<>r.actor_id OR e.occurred_at<>r.accepted_at THEN RAISE EXCEPTION 'Original acknowledgement proof is required' USING ERRCODE='23503'; END IF;
 ELSE
  SELECT * INTO p FROM logistics.tms_driver_event WHERE id=e.parent_event_id;
  IF p.id IS NULL OR p.assignment_id<>e.assignment_id OR p.generation<>e.generation OR p.to_phase<>e.from_phase OR p.to_version<>e.from_version
   OR e.occurred_at<p.occurred_at THEN RAISE EXCEPTION 'Driver history has one ordered parent chain' USING ERRCODE='23503'; END IF;
 END IF;
 IF e.to_version=0 THEN
  IF c.original_data->'execution'->>'departedAt' IS NOT NULL THEN RAISE EXCEPTION 'Acknowledgement cannot invent departure' USING ERRCODE='23503'; END IF;
 ELSE
  IF (c.original_data->'execution'->>'departedAt')::timestamptz IS DISTINCT FROM r.departed_at THEN
   RAISE EXCEPTION 'Original server departure time is protected' USING ERRCODE='23503'; END IF;
 END IF;
 kind:=CASE WHEN e.action='UPLOAD_PHOTO' THEN 'UPLOAD' ELSE 'SELECTED' END;
 SELECT array_agg(photo_id::text ORDER BY input_position),count(*) INTO selected,n FROM logistics.tms_driver_event_photo WHERE event_id=e.id AND link_kind=kind;
 selected:=coalesce(selected,ARRAY[]::text[]);
 SELECT coalesce(array_agg(value ORDER BY ordinal),ARRAY[]::text[]) INTO recorded
  FROM json_array_elements_text(c.original_data->'event'->'photoIds') WITH ORDINALITY AS ids(value,ordinal);
 IF selected IS DISTINCT FROM recorded OR EXISTS(SELECT 1 FROM logistics.tms_driver_event_photo WHERE event_id=e.id AND link_kind<>kind)
  OR n>5 OR(n>0 AND(SELECT min(input_position)<>0 OR max(input_position)<>n-1 FROM logistics.tms_driver_event_photo WHERE event_id=e.id))
 THEN RAISE EXCEPTION 'Exact ordered photo selection is protected' USING ERRCODE='23503'; END IF;
 IF e.action IN('DEPART','ARRIVE') AND n NOT BETWEEN 1 AND 5 OR e.action='UPLOAD_PHOTO' AND n<>1
  OR e.action IN('ACK','PROGRESS','SUBMIT') AND n<>0
 THEN RAISE EXCEPTION 'Required milestone photo set is missing' USING ERRCODE='23503'; END IF;
 FOR item IN SELECT q.* FROM logistics.tms_driver_photo q JOIN logistics.tms_driver_event_photo l ON l.photo_id=q.id WHERE l.event_id=e.id LOOP
  IF item.assignment_id<>e.assignment_id OR item.task_id<>r.task_id OR item.driver_id<>r.driver_id OR item.generation<>e.generation
   OR item.execution_version<>e.from_version OR item.verified_at>e.occurred_at
   OR(e.action='DEPART' AND (item.purpose<>'DEPARTURE' OR item.exception_id IS NOT NULL))
   OR(e.action='ARRIVE' AND (item.purpose<>'ARRIVAL' OR item.exception_id IS NOT NULL))
   OR(e.action IN('REPORT_EXCEPTION','SUPPLEMENT') AND item.purpose<>'EXCEPTION')
  THEN RAISE EXCEPTION 'Selected photo source and purpose are protected' USING ERRCODE='23503'; END IF;
  IF e.action='UPLOAD_PHOTO' AND (
   c.original_data->'photo'->>'id' IS DISTINCT FROM item.id::text OR c.original_data->'photo'->>'assignmentId' IS DISTINCT FROM item.assignment_id::text
   OR c.original_data->'photo'->>'taskId' IS DISTINCT FROM item.task_id::text OR c.original_data->'photo'->>'generation' IS DISTINCT FROM item.generation::text
   OR c.original_data->'photo'->>'executionVersion' IS DISTINCT FROM item.execution_version::text OR c.original_data->'photo'->>'purpose' IS DISTINCT FROM item.purpose
   OR c.original_data->'photo'->>'contentType' IS DISTINCT FROM item.content_type OR c.original_data->'photo'->>'byteSize' IS DISTINCT FROM item.byte_size::text
   OR c.original_data->'photo'->>'width' IS DISTINCT FROM item.width::text OR c.original_data->'photo'->>'height' IS DISTINCT FROM item.height::text
   OR c.original_data->'photo'->>'sha256' IS DISTINCT FROM item.sha256 OR (c.original_data->'photo'->>'verifiedAt')::timestamptz IS DISTINCT FROM item.verified_at
   OR c.original_data->'photo'->>'exceptionId' IS DISTINCT FROM item.exception_id::text OR c.original_data->'photo'->>'requestId' IS DISTINCT FROM item.request_id::text
   OR c.original_data->'photo'->>'caseVersion' IS DISTINCT FROM item.case_version::text)
  THEN RAISE EXCEPTION 'Uploaded object metadata is sealed by its receipt' USING ERRCODE='23503'; END IF;
 END LOOP;
 IF e.action IN('REPORT_EXCEPTION','SUPPLEMENT') THEN
  SELECT * INTO ce FROM logistics.tms_driver_exception_event WHERE id=e.id;
  SELECT * INTO exception_row FROM logistics.tms_driver_exception WHERE id=ce.exception_id;
  IF ce.id IS NULL OR exception_row.id IS NULL OR exception_row.assignment_id<>e.assignment_id OR exception_row.generation<>e.generation
   OR c.original_data->'exception'->>'id' IS DISTINCT FROM exception_row.id::text
   OR c.original_data->'exception'->>'assignmentId' IS DISTINCT FROM e.assignment_id::text
   OR c.original_data->'exception'->>'generation' IS DISTINCT FROM e.generation::text
   OR c.original_data->'exception'->>'version' IS DISTINCT FROM ce.to_version::text
   OR c.original_data->'exception'->>'reason' IS DISTINCT FROM exception_row.reason
   OR c.original_data->'exception'->>'reportedExecutionVersion' IS DISTINCT FROM exception_row.execution_version::text
   OR (c.original_data->'exception'->>'reportedAt')::timestamptz IS DISTINCT FROM exception_row.reported_at
   OR c.original_data->'event'->>'exceptionId' IS DISTINCT FROM exception_row.id::text
  THEN RAISE EXCEPTION 'Immutable case event scope is required' USING ERRCODE='23503'; END IF;
  IF json_typeof(c.original_data->'exception'->'history') IS DISTINCT FROM 'array' THEN
   RAISE EXCEPTION 'Case history must include its immutable operation' USING ERRCODE='23503';
  END IF;
  SELECT count(*) INTO n FROM json_array_elements(c.original_data->'exception'->'history') AS x(value)
   WHERE value->>'id'=ce.id::text AND value->>'action'=e.action;
  IF n<>1 THEN RAISE EXCEPTION 'Case operation history is required exactly once' USING ERRCODE='23503'; END IF;
  SELECT value INTO history_item FROM json_array_elements(c.original_data->'exception'->'history') AS x(value)
   WHERE value->>'id'=ce.id::text AND value->>'action'=e.action;
  IF history_item->>'reason' IS DISTINCT FROM ce.reason OR history_item->>'fromVersion' IS DISTINCT FROM ce.from_version::text
   OR history_item->>'toVersion' IS DISTINCT FROM ce.to_version::text OR history_item->>'requestId' IS DISTINCT FROM ce.request_id::text
   OR (history_item->>'occurredAt')::timestamptz IS DISTINCT FROM e.occurred_at
   OR history_item->'photoIds' IS NULL
   OR (history_item->'photoIds')::jsonb IS DISTINCT FROM (c.original_data->'event'->'photoIds')::jsonb
  THEN RAISE EXCEPTION 'Case reason and selected evidence history are sealed' USING ERRCODE='23503'; END IF;
  SELECT count(*) INTO n FROM logistics.tms_driver_event_photo WHERE event_id=e.id;
  IF e.action='REPORT_EXCEPTION' THEN
   IF ce.from_version<>0 OR ce.to_version<>0 OR ce.request_id IS NOT NULL OR ce.reason<>exception_row.reason
    OR exception_row.reported_at<>e.occurred_at OR exception_row.actor_id<>e.actor_id OR exception_row.execution_version<>e.from_version
    OR c.original_data->'exception'->>'status' IS DISTINCT FROM 'OPEN'
    OR EXISTS(SELECT 1 FROM logistics.tms_driver_event_photo l JOIN logistics.tms_driver_photo q ON q.id=l.photo_id WHERE l.event_id=e.id AND q.request_id IS NOT NULL)
   THEN RAISE EXCEPTION 'Original driver report is protected' USING ERRCODE='23503'; END IF;
  ELSE
   SELECT * INTO req FROM logistics.tms_driver_exception_request WHERE id=ce.request_id;
   IF req.id IS NULL OR req.exception_id<>exception_row.id OR req.assignment_id<>e.assignment_id OR req.generation<>e.generation
    OR e.occurred_at<req.requested_at
    OR ce.from_version<>req.case_version OR ce.to_version<>ce.from_version+1 OR c.original_data->'exception'->>'status' IS DISTINCT FROM 'OPEN'
    OR n NOT BETWEEN 1 AND 5 OR EXISTS(SELECT 1 FROM logistics.tms_driver_event_photo l JOIN logistics.tms_driver_photo q ON q.id=l.photo_id
      WHERE l.event_id=e.id AND(q.exception_id IS DISTINCT FROM exception_row.id OR q.request_id IS DISTINCT FROM req.id OR q.case_version IS DISTINCT FROM req.case_version))
   THEN RAISE EXCEPTION 'Requested supplement and selected evidence are protected' USING ERRCODE='23503'; END IF;
  END IF;
 ELSIF EXISTS(SELECT 1 FROM logistics.tms_driver_exception_event WHERE id=e.id) THEN
  RAISE EXCEPTION 'Only case commands can create case history' USING ERRCODE='23503';
 END IF;
END; $$;

CREATE FUNCTION logistics.check_driver_run_head() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE e logistics.tms_driver_event%ROWTYPE;
BEGIN
 SELECT * INTO e FROM logistics.tms_driver_event WHERE id=NEW.last_event_id;
 IF e.id IS NULL OR e.assignment_id<>NEW.assignment_id OR e.generation<>NEW.generation
  OR e.to_phase<>NEW.phase OR e.to_version<>NEW.version OR e.occurred_at<>NEW.updated_at
 THEN RAISE EXCEPTION 'Driver current state requires its exact immutable head' USING ERRCODE='23503'; END IF;
 IF TG_OP='INSERT' THEN
  IF e.action<>'ACK' OR e.parent_event_id IS NOT NULL OR e.actor_id<>NEW.actor_id OR e.occurred_at<>NEW.accepted_at THEN
   RAISE EXCEPTION 'Acknowledgement head is required' USING ERRCODE='23503'; END IF;
 ELSE
  IF e.parent_event_id IS DISTINCT FROM OLD.last_event_id OR e.from_phase<>OLD.phase OR e.from_version<>OLD.version THEN
   RAISE EXCEPTION 'Driver state changes must extend the previous head' USING ERRCODE='23503'; END IF;
 END IF;
 PERFORM logistics.validate_driver_event(e.id);
 RETURN NULL;
END; $$;
CREATE CONSTRAINT TRIGGER tms_driver_run_head_proof AFTER INSERT OR UPDATE ON logistics.tms_driver_run
 DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION logistics.check_driver_run_head();
CREATE FUNCTION logistics.check_driver_command_proof() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE e logistics.tms_driver_event%ROWTYPE;
BEGIN
 IF TG_TABLE_NAME='tms_driver_command' THEN
  SELECT * INTO e FROM logistics.tms_driver_event WHERE receipt_id=NEW.id;
  IF e.id IS NULL THEN RAISE EXCEPTION 'Successful driver receipt requires one event' USING ERRCODE='23503'; END IF;
 ELSE SELECT * INTO e FROM logistics.tms_driver_event WHERE id=NEW.id;
 END IF;
 IF NOT EXISTS(WITH RECURSIVE chain(id,parent_event_id) AS (
  SELECT q.id,q.parent_event_id FROM logistics.tms_driver_run r JOIN logistics.tms_driver_event q ON q.id=r.last_event_id WHERE r.assignment_id=e.assignment_id
  UNION SELECT q.id,q.parent_event_id FROM logistics.tms_driver_event q JOIN chain p ON q.id=p.parent_event_id
 ) SELECT 1 FROM chain WHERE id=e.id) THEN
  RAISE EXCEPTION 'Driver events cannot form an unwitnessed side branch' USING ERRCODE='23503';
 END IF;
 PERFORM logistics.validate_driver_event(e.id);
 RETURN NULL;
END; $$;
CREATE CONSTRAINT TRIGGER tms_driver_command_proof AFTER INSERT ON logistics.tms_driver_command
 DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION logistics.check_driver_command_proof();
CREATE CONSTRAINT TRIGGER tms_driver_event_proof AFTER INSERT ON logistics.tms_driver_event
 DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION logistics.check_driver_command_proof();
CREATE FUNCTION logistics.check_driver_photo_proof() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE target uuid; e logistics.tms_driver_event%ROWTYPE; n integer; inserted_xid bigint;
BEGIN
 IF TG_TABLE_NAME='tms_driver_photo' THEN
  SELECT count(*),min(event_id::text)::uuid INTO n,target FROM logistics.tms_driver_event_photo WHERE photo_id=NEW.id AND link_kind='UPLOAD';
  IF n<>1 THEN RAISE EXCEPTION 'Verified photo requires one upload witness' USING ERRCODE='23503'; END IF;
 ELSE
  target:=NEW.event_id;
  SELECT xmin::text::bigint INTO inserted_xid FROM logistics.tms_driver_event WHERE id=target;
  IF inserted_xid IS NULL OR inserted_xid<>(pg_current_xact_id()::text::bigint % 4294967296) THEN
   RAISE EXCEPTION 'Committed photo sets cannot be extended' USING ERRCODE='23503';
  END IF;
 END IF;
 SELECT * INTO e FROM logistics.tms_driver_event WHERE id=target;
 IF TG_TABLE_NAME='tms_driver_photo' AND e.action IS DISTINCT FROM 'UPLOAD_PHOTO' THEN
  RAISE EXCEPTION 'Verified object must originate in its upload command' USING ERRCODE='23503';
 END IF;
 PERFORM logistics.validate_driver_event(target);
 RETURN NULL;
END; $$;
CREATE CONSTRAINT TRIGGER tms_driver_photo_proof AFTER INSERT ON logistics.tms_driver_photo
 DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION logistics.check_driver_photo_proof();
CREATE CONSTRAINT TRIGGER tms_driver_event_photo_proof AFTER INSERT ON logistics.tms_driver_event_photo
 DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION logistics.check_driver_photo_proof();
CREATE FUNCTION logistics.check_driver_protocol_proof() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
 IF NEW.protocol='DRIVER_005' THEN
  IF NOT EXISTS(SELECT 1 FROM logistics.tms_driver_run WHERE assignment_id=NEW.assignment_id)
   OR EXISTS(SELECT 1 FROM logistics.tms_execution WHERE assignment_id=NEW.assignment_id)
   OR EXISTS(SELECT 1 FROM logistics.tms_exception WHERE assignment_id=NEW.assignment_id)
  THEN RAISE EXCEPTION 'Driver protocol ownership requires its exclusive run' USING ERRCODE='23503'; END IF;
 ELSIF NOT EXISTS(SELECT 1 FROM logistics.tms_execution WHERE assignment_id=NEW.assignment_id)
   AND NOT EXISTS(SELECT 1 FROM logistics.tms_exception WHERE assignment_id=NEW.assignment_id) THEN
  RAISE EXCEPTION 'Legacy ownership requires an existing execution or exception fact' USING ERRCODE='23503';
 END IF;
 RETURN NULL;
END; $$;
CREATE CONSTRAINT TRIGGER tms_driver_protocol_proof AFTER INSERT OR UPDATE ON logistics.tms_execution_protocol
 DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION logistics.check_driver_protocol_proof();

CREATE FUNCTION logistics.check_driver_case_state() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE e logistics.tms_driver_event%ROWTYPE; ce logistics.tms_driver_exception_event%ROWTYPE; q logistics.tms_driver_exception_request%ROWTYPE;
BEGIN
 IF NEW.status='NEEDS_SUPPLEMENT' THEN
  SELECT * INTO q FROM logistics.tms_driver_exception_request WHERE id=NEW.active_request_id;
  IF q.id IS NULL OR q.exception_id<>NEW.id OR q.assignment_id<>NEW.assignment_id OR q.generation<>NEW.generation OR q.case_version<>NEW.version THEN
   RAISE EXCEPTION 'Case state requires its exact immutable request' USING ERRCODE='23503';
  END IF;
 ELSE
  SELECT * INTO ce FROM logistics.tms_driver_exception_event WHERE exception_id=NEW.id AND to_version=NEW.version;
  SELECT * INTO e FROM logistics.tms_driver_event WHERE id=ce.id;
  IF ce.id IS NULL OR e.id IS NULL OR(e.action='REPORT_EXCEPTION' AND NEW.version<>0)
    OR(e.action='SUPPLEMENT' AND NEW.version=0) OR e.action NOT IN('REPORT_EXCEPTION','SUPPLEMENT') THEN
   RAISE EXCEPTION 'Case state requires its original report or supplement receipt' USING ERRCODE='23503';
  END IF;
  PERFORM logistics.validate_driver_event(e.id);
 END IF;
 RETURN NULL;
END; $$;
CREATE CONSTRAINT TRIGGER tms_driver_case_state_proof AFTER INSERT OR UPDATE ON logistics.tms_driver_exception
 DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION logistics.check_driver_case_state();
CREATE FUNCTION logistics.check_driver_case_event() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE c logistics.tms_driver_exception%ROWTYPE;
BEGIN
 SELECT * INTO c FROM logistics.tms_driver_exception WHERE id=NEW.exception_id;
 IF c.id IS NULL OR c.version<NEW.to_version OR NOT ((NEW.from_version=0 AND NEW.to_version=0 AND NEW.request_id IS NULL)
   OR(NEW.to_version=NEW.from_version+1 AND NEW.request_id IS NOT NULL)) THEN
  RAISE EXCEPTION 'Case history must be witnessed by its versioned state' USING ERRCODE='23503';
 END IF;
 PERFORM logistics.validate_driver_event(NEW.id);
 RETURN NULL;
END; $$;
CREATE CONSTRAINT TRIGGER tms_driver_case_event_proof AFTER INSERT ON logistics.tms_driver_exception_event
 DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION logistics.check_driver_case_event();
CREATE FUNCTION logistics.check_driver_dependency_request() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE c logistics.tms_driver_exception%ROWTYPE;
BEGIN
 SELECT * INTO c FROM logistics.tms_driver_exception WHERE id=NEW.exception_id;
 IF c.id IS NULL OR c.version<NEW.case_version
  OR(c.version=NEW.case_version AND(c.status<>'NEEDS_SUPPLEMENT' OR c.active_request_id IS DISTINCT FROM NEW.id)) THEN
  RAISE EXCEPTION 'Dependency request must be installed in its case history' USING ERRCODE='23503';
 END IF;
 RETURN NULL;
END; $$;
CREATE CONSTRAINT TRIGGER tms_driver_dependency_request_proof AFTER INSERT ON logistics.tms_driver_exception_request
 DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION logistics.check_driver_dependency_request();
CREATE FUNCTION logistics.validate_driver_submission(target uuid) RETURNS void LANGUAGE plpgsql AS $$
DECLARE s logistics.tms_driver_submission%ROWTYPE; r logistics.tms_driver_run%ROWTYPE;
 e logistics.tms_driver_event%ROWTYPE; arrival logistics.tms_driver_event%ROWTYPE; c logistics.tms_driver_command%ROWTYPE;
BEGIN
 SELECT * INTO s FROM logistics.tms_driver_submission WHERE id=target;
 SELECT * INTO r FROM logistics.tms_driver_run WHERE assignment_id=s.assignment_id;
 SELECT * INTO e FROM logistics.tms_driver_event WHERE receipt_id=s.receipt_id;
 SELECT * INTO c FROM logistics.tms_driver_command WHERE id=s.receipt_id;
 SELECT * INTO arrival FROM logistics.tms_driver_event WHERE id=s.source_arrival_event_id;
 IF s.id IS NULL OR r.assignment_id IS NULL OR e.id IS NULL OR c.id IS NULL OR arrival.id IS NULL
  OR s.generation<>r.generation OR r.phase<>'AWAITING_COMPLETION' OR r.version<>3 OR s.execution_version<>3
  OR e.action<>'SUBMIT' OR e.assignment_id<>s.assignment_id OR e.generation<>s.generation OR e.actor_id<>s.actor_id OR e.occurred_at<>s.submitted_at
  OR arrival.action<>'ARRIVE' OR arrival.assignment_id<>s.assignment_id OR arrival.generation<>s.generation
  OR arrival.to_phase<>'AWAITING_COMPLETION' OR arrival.to_version<>3 OR s.submitted_at<arrival.occurred_at
  OR c.original_data->'submission'->>'id' IS DISTINCT FROM s.id::text
  OR c.original_data->'submission'->>'executionVersion' IS DISTINCT FROM s.execution_version::text
  OR c.original_data->'submission'->>'status' IS DISTINCT FROM 'PENDING_ADMIN_CONFIRMATION'
  OR (c.original_data->'submission'->>'submittedAt')::timestamptz IS DISTINCT FROM s.submitted_at
  OR c.original_data->'execution'->>'submissionStatus' IS DISTINCT FROM 'PENDING_ADMIN_CONFIRMATION'
  OR (c.original_data->'execution'->>'submittedAt')::timestamptz IS DISTINCT FROM s.submitted_at
  -- This seals the facts at this SUBMIT's causal position, not mutable future
  -- case state or tied server timestamps. There is no 005 resolver: any report
  -- in this command's parent chain was unresolved at submission. A later report
  -- remains a new blocker for future 006 checks without rewriting this witness.
  OR EXISTS(WITH RECURSIVE ancestors(id,parent_event_id) AS (
    SELECT first_event.id,first_event.parent_event_id FROM logistics.tms_driver_event first_event WHERE first_event.id=e.id
    UNION
    SELECT previous_event.id,previous_event.parent_event_id FROM logistics.tms_driver_event previous_event
      JOIN ancestors child_event ON previous_event.id=child_event.parent_event_id
   ) SELECT 1 FROM ancestors ancestor_event
      JOIN logistics.tms_driver_event report_event ON report_event.id=ancestor_event.id AND report_event.action='REPORT_EXCEPTION'
      JOIN logistics.tms_driver_exception_event case_event ON case_event.id=report_event.id
      JOIN logistics.tms_driver_exception exception_case ON exception_case.id=case_event.exception_id
    WHERE exception_case.assignment_id=s.assignment_id AND exception_case.generation=s.generation)
  OR EXISTS(SELECT 1 FROM logistics.tms_completion WHERE assignment_id=s.assignment_id)
 THEN RAISE EXCEPTION 'Pending driver submission requires complete unresolved-free provenance and never releases resources' USING ERRCODE='23503'; END IF;
 PERFORM logistics.require_driver_assignment(s.assignment_id,s.generation);
 PERFORM logistics.validate_driver_event(e.id);
 PERFORM logistics.validate_driver_event(arrival.id);
END; $$;
CREATE FUNCTION logistics.check_driver_submission() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN PERFORM logistics.validate_driver_submission(NEW.id); RETURN NULL; END; $$;
CREATE CONSTRAINT TRIGGER tms_driver_submission_proof AFTER INSERT ON logistics.tms_driver_submission
 DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION logistics.check_driver_submission();
CREATE FUNCTION logistics.check_driver_submission_event() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE s uuid;
BEGIN
 IF NEW.action='SUBMIT' THEN
  SELECT id INTO s FROM logistics.tms_driver_submission WHERE receipt_id=NEW.receipt_id;
  IF s IS NULL THEN RAISE EXCEPTION 'Submission event needs its immutable pending witness' USING ERRCODE='23503'; END IF;
  PERFORM logistics.validate_driver_submission(s);
 END IF;
 RETURN NULL;
END; $$;
CREATE CONSTRAINT TRIGGER tms_driver_submission_event_proof AFTER INSERT ON logistics.tms_driver_event
 DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION logistics.check_driver_submission_event();
-- No seeds for customer qualifications, no provider/read policy, no purge, no
-- manager resolution, no resource completion marker, no order closure operation.
