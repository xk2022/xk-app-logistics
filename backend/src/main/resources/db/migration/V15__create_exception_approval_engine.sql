-- Engineering-only approval ledger. No designated administrators, legal rules, policy seeds or API activation.
-- V1-V14 and their assignment/completion/release proofs remain unchanged.
CREATE FUNCTION logistics.exception_approval_rules_valid(value jsonb) RETURNS boolean
LANGUAGE sql IMMUTABLE STRICT AS $$
 SELECT jsonb_typeof(value)='array' AND jsonb_array_length(value) BETWEEN 1 AND 32
  AND NOT EXISTS(SELECT 1 FROM jsonb_array_elements(value) item
   WHERE jsonb_typeof(item)<>'string' OR (item#>>'{}')!~'^[A-Z][A-Z0-9_]{0,63}$')
  AND (SELECT count(*)=count(DISTINCT item) FROM jsonb_array_elements(value) item)
$$;
CREATE TABLE logistics.tms_exception_approval (
 id uuid PRIMARY KEY,
 company_scope varchar(64) NOT NULL CHECK(company_scope='SINGLE_COMPANY'),
 task_id uuid NOT NULL REFERENCES logistics.tms_task_dispatch(task_id),
 expected_generation bigint NOT NULL CHECK(expected_generation BETWEEN 0 AND 9007199254740990),
 source_order_version bigint NOT NULL CHECK(source_order_version BETWEEN 0 AND 9007199254740991),
 driver_id uuid NOT NULL REFERENCES logistics.fms_driver(id),
 driver_version bigint NOT NULL CHECK(driver_version BETWEEN 0 AND 9007199254740991),
 main_vehicle_id uuid NOT NULL REFERENCES logistics.fms_vehicle(id),
 main_vehicle_version bigint NOT NULL CHECK(main_vehicle_version BETWEEN 0 AND 9007199254740991),
 trailer_id uuid REFERENCES logistics.fms_vehicle(id),
 trailer_version bigint CHECK(trailer_version BETWEEN 0 AND 9007199254740991),
 policy_version varchar(100) NOT NULL CHECK(btrim(policy_version)<>''),
 policy_digest varchar(64) NOT NULL CHECK(policy_digest~'^[0-9a-f]{64}$'),
 rules_json jsonb NOT NULL CHECK(logistics.exception_approval_rules_valid(rules_json)),
 reason varchar(500) NOT NULL CHECK(btrim(reason)<>''),
 approver_id uuid NOT NULL REFERENCES logistics.upms_account(id),
 approver_auth_version bigint NOT NULL CHECK(approver_auth_version>=0),
 designation_version varchar(100) NOT NULL CHECK(btrim(designation_version)<>''),
 whitelist_version varchar(100) NOT NULL CHECK(btrim(whitelist_version)<>''),
 approved_at timestamptz(6) NOT NULL,
 expires_at timestamptz(6) NOT NULL CHECK(expires_at>approved_at AND expires_at<=approved_at+interval '24 hours'),
 payload_digest varchar(64) NOT NULL CHECK(payload_digest~'^[0-9a-f]{64}$'),
 CHECK(trailer_id IS NULL OR trailer_id<>main_vehicle_id),
 CHECK((trailer_id IS NULL)=(trailer_version IS NULL))
);
CREATE INDEX tms_exception_approval_task_idx ON logistics.tms_exception_approval(task_id,approved_at,id);
CREATE TABLE logistics.tms_exception_approval_consumption (
 approval_id uuid PRIMARY KEY REFERENCES logistics.tms_exception_approval(id),
 assignment_id uuid NOT NULL UNIQUE REFERENCES logistics.tms_assignment(id) DEFERRABLE INITIALLY DEFERRED,
 actor_id uuid NOT NULL REFERENCES logistics.upms_account(id),
 consumed_at timestamptz(6) NOT NULL
);
CREATE FUNCTION logistics.protect_exception_approval_history() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN RAISE EXCEPTION 'Exception approval and consumption audit is immutable'; END; $$;
CREATE TRIGGER tms_exception_approval_immutable BEFORE UPDATE OR DELETE ON logistics.tms_exception_approval
 FOR EACH ROW EXECUTE FUNCTION logistics.protect_exception_approval_history();
CREATE TRIGGER tms_exception_approval_consumption_immutable BEFORE UPDATE OR DELETE ON logistics.tms_exception_approval_consumption
 FOR EACH ROW EXECUTE FUNCTION logistics.protect_exception_approval_history();

-- This seal is evaluated on the new consumption only. Later authorized revoke/reassign/history
-- transitions do not rewrite the immutable approval audit or retroactively invalidate old witnesses.
CREATE FUNCTION logistics.seal_exception_approval_consumption() RETURNS trigger LANGUAGE plpgsql AS $$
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
  OR a.source_snapshot->>'taskId' IS DISTINCT FROM p.task_id::text
  OR a.source_snapshot->>'orderId' IS DISTINCT FROM t.order_id::text
  OR a.source_snapshot->>'orderVersion' IS DISTINCT FROM p.source_order_version::text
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
CREATE CONSTRAINT TRIGGER tms_exception_approval_consumption_proof AFTER INSERT ON logistics.tms_exception_approval_consumption
 DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION logistics.seal_exception_approval_consumption();
-- Single use is approval_id's primary key. A rollback removes consumption, assignment and event together.
-- Application authorization, designation, approved whitelist and trusted qualification checks remain mandatory.
-- Direct database administration is a privileged trust boundary; no claim of protection against disabled triggers.
