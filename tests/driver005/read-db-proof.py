#!/usr/bin/env python3
"""Read-only, assignment-scoped PostgreSQL proof for the actual005 browser cohort."""
from __future__ import annotations
import argparse
import datetime as dt
import hashlib
import json
import os
from pathlib import Path
import re
import shlex
import subprocess
import sys
import time

OWNED = Path('/tmp/xk-lg-prd-005-owned')
TOOLS = Path('/workspace/xk-lg-prd-005-runtime-tools')
ARTIFACTS = Path('/workspace/artifacts/lg-prd-005-private')

SQL = r"""
BEGIN ISOLATION LEVEL REPEATABLE READ READ ONLY;
SELECT json_build_object(
 'database',current_database(),'user',current_user,
 'serverVersionNum',current_setting('server_version_num'),
 'dataDirectory',current_setting('data_directory'),
 'transactionReadOnly',current_setting('transaction_read_only'),
 'assignmentId',a.id,'taskId',a.task_id,'assignmentStatus',a.status,
 'assignedGeneration',a.assigned_generation,'currentGeneration',t.generation,
 'expectedResources',CASE WHEN a.trailer_id IS NULL THEN 2 ELSE 3 END,
 'reservationCount',(SELECT count(*) FROM logistics.tms_resource_reservation r WHERE r.assignment_id=a.id),
 'effectiveReservations',(SELECT count(*) FROM logistics.tms_resource_reservation r WHERE r.assignment_id=a.id
     AND r.released_at IS NULL AND r.release_reason IS NULL AND r.completion_id IS NULL),
 'releaseMarkers',(SELECT count(*) FROM logistics.tms_resource_reservation r WHERE r.assignment_id=a.id
     AND (r.released_at IS NOT NULL OR r.release_reason IS NOT NULL OR r.completion_id IS NOT NULL)),
 'conflictingOtherActiveReservations',(SELECT count(*) FROM logistics.tms_resource_reservation mine
     JOIN logistics.tms_resource_reservation other ON other.resource_kind=mine.resource_kind AND other.resource_id=mine.resource_id
     AND other.id<>mine.id AND other.released_at IS NULL AND other.completion_id IS NULL
     WHERE mine.assignment_id=a.id),
 'protocol',(SELECT protocol FROM logistics.tms_execution_protocol WHERE assignment_id=a.id),
 'runPhase',(SELECT phase FROM logistics.tms_driver_run WHERE assignment_id=a.id),
 'runVersion',(SELECT version FROM logistics.tms_driver_run WHERE assignment_id=a.id),
 'runGeneration',(SELECT generation FROM logistics.tms_driver_run WHERE assignment_id=a.id),
 'submissions',(SELECT count(*) FROM logistics.tms_driver_submission WHERE assignment_id=a.id),
 'submissionId',(SELECT id FROM logistics.tms_driver_submission WHERE assignment_id=a.id),
 'blockingExceptions',(SELECT count(*) FROM logistics.tms_driver_exception WHERE assignment_id=a.id AND status<>'RESOLVED'),
 'legacyExecutions',(SELECT count(*) FROM logistics.tms_execution WHERE assignment_id=a.id),
 'legacyCompletions',(SELECT count(*) FROM logistics.tms_completion WHERE assignment_id=a.id),
 'managerConfirmations',(SELECT count(*) FROM logistics.tms_completion_confirmation m
     JOIN logistics.tms_completion c ON c.id=m.completion_id WHERE c.assignment_id=a.id),
 'orderClosures',(SELECT count(*) FROM logistics.tom_order_closure WHERE order_id=a.order_id),
 'photoCount',(SELECT count(*) FROM logistics.tms_driver_photo WHERE assignment_id=a.id),
 'commandCount',(SELECT count(*) FROM logistics.tms_driver_command WHERE assignment_id=a.id),
 'photoMetadataSha256',encode(sha256(convert_to(COALESCE((SELECT string_agg(row_to_json(p)::text,'' ORDER BY p.id)
     FROM logistics.tms_driver_photo p WHERE p.assignment_id=a.id),''),'UTF8')),'hex'),
 'originalReceiptDataSha256',encode(sha256(convert_to(COALESCE((SELECT string_agg(c.original_data::text,'' ORDER BY c.id)
     FROM logistics.tms_driver_command c WHERE c.assignment_id=a.id),''),'UTF8')),'hex'),
 'submissionRowSha256',encode(sha256(convert_to(COALESCE((SELECT row_to_json(s)::text
     FROM logistics.tms_driver_submission s WHERE s.assignment_id=a.id),''),'UTF8')),'hex')
)
FROM logistics.tms_assignment a JOIN logistics.tms_task_dispatch t ON t.task_id=a.task_id
WHERE a.id=:'assignment'::uuid;
COMMIT;
"""


def safe(path: Path, *, existing: bool = True):
    value = Path(os.path.abspath(path))
    for component in (value, *value.parents):
        if component.is_symlink():
            raise ValueError('Symbolic-link005 proof paths are refused')
    if existing and not value.is_file():
        raise ValueError('Explicit005 private environment is unavailable')
    return value


def settings(path: Path):
    source = safe(path)
    if not source.is_relative_to(OWNED) or source.stat().st_mode & 0o077:
        raise ValueError('Private005 input permissions are invalid')
    result = {}
    for line in source.read_text().splitlines():
        line = line.strip()
        if not line or line.startswith('#'):
            continue
        if line.startswith('export '):
            line = line[7:]
        key, separator, value = line.partition('=')
        if not separator or not re.fullmatch(r'[A-Z][A-Z0-9_]*', key) or key in result:
            raise ValueError('Invalid private005 environment syntax')
        words = shlex.split(value, comments=False)
        if len(words) != 1:
            raise ValueError('Invalid private005 environment value')
        result[key] = words[0]
    required = {'LG_005_DB_URL', 'LG_005_DB_USER', 'LG_005_DB_PASSWORD', 'LG_005_OWNED_PGDATA'}
    if not required <= result.keys():
        raise ValueError('Missing explicit005 environment fields')
    match = re.fullmatch(r'jdbc:postgresql://127\.0\.0\.1:([0-9]{4,5})/xk_logistics_e2e', result['LG_005_DB_URL'])
    if not match or not 1024 <= int(match[1]) <= 65535:
        raise ValueError('005 proof may only use its explicit loopback database')
    if not re.fullmatch(r'xk005_[a-z0-9_]{1,40}', result['LG_005_DB_USER']):
        raise ValueError('005 proof requires its owned database role')
    data = Path(result['LG_005_OWNED_PGDATA'])
    if not data.is_relative_to(OWNED) or any(component.is_symlink() for component in (data, *data.parents)):
        raise ValueError('Unexpected005 native database directory')
    if not data.is_dir() or data.stat().st_mode & 0o077:
        raise ValueError('005 database data directory must remain private')
    return result, match[1], data.resolve()


def write_once(path: Path, data: bytes):
    target = safe(path, existing=False)
    fd = os.open(target, os.O_CREAT | os.O_EXCL | os.O_WRONLY | os.O_NOFOLLOW, 0o600)
    with os.fdopen(fd, 'wb') as output:
        output.write(data)
        output.flush()
        os.fsync(output.fileno())


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--assignment', required=True)
    parser.add_argument('--mode', choices=('pending', 'unresolved', 'departed'), required=True)
    parser.add_argument('--output', type=Path, required=True)
    parser.add_argument('--source-env', type=Path, default=OWNED/'source.env')
    args = parser.parse_args()
    os.umask(0o077)
    if not re.fullmatch(r'[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}', args.assignment):
        raise ValueError('Invalid005 assignment identity')
    prefix = safe(args.output, existing=False)
    if not prefix.is_relative_to(ARTIFACTS) or not prefix.parent.is_dir():
        raise ValueError('005 proof output must be in a new private browser result directory')
    suffixes = ('.sql', '.stdout.txt', '.stderr.txt', '.command.json', '.json')
    if any(Path(str(prefix) + suffix).exists() or Path(str(prefix) + suffix).is_symlink() for suffix in suffixes):
        raise ValueError('Original005 proof output must never be overwritten')
    config, port, data = settings(args.source_env)
    sql_file = Path(str(prefix) + '.sql')
    write_once(sql_file, SQL.encode())
    argv = [str(TOOLS/'usr/lib/postgresql/17/bin/psql'), '--no-psqlrc', '--quiet', '--tuples-only', '--no-align',
            '--set=ON_ERROR_STOP=1', '--host=127.0.0.1', f'--port={port}', f'--username={config["LG_005_DB_USER"]}',
            '--dbname=xk_logistics_e2e', f'--set=assignment={args.assignment}', f'--file={sql_file}']
    environment = os.environ.copy()
    environment.update({'PGPASSWORD': config['LG_005_DB_PASSWORD'], 'PGCONNECT_TIMEOUT': '5',
                        'LD_LIBRARY_PATH': str(TOOLS/'usr/lib/x86_64-linux-gnu') + ':' + str(TOOLS/'usr/lib/postgresql/17/lib')})
    started = dt.datetime.now(dt.timezone.utc).isoformat()
    begin = time.monotonic()
    timed_out, launch_error, child_exit = False, None, None
    stdout, stderr = b'', b''
    try:
        child = subprocess.Popen(argv, env=environment, stdin=subprocess.DEVNULL, stdout=subprocess.PIPE, stderr=subprocess.PIPE)
        try:
            stdout, stderr = child.communicate(timeout=20)
        except subprocess.TimeoutExpired:
            timed_out = True
            try:
                child.kill()  # This helper's own psql child only; never a server/listener.
            except ProcessLookupError:
                pass
            stdout, stderr = child.communicate()
        child_exit = child.returncode
    except OSError as error:
        launch_error = {'type': type(error).__name__, 'errno': error.errno}
    write_once(Path(str(prefix) + '.stdout.txt'), stdout)
    write_once(Path(str(prefix) + '.stderr.txt'), stderr)
    receipt = {'argv': argv, 'startedUtc': started, 'finishedUtc': dt.datetime.now(dt.timezone.utc).isoformat(),
               'elapsedSeconds': round(time.monotonic() - begin, 6), 'exitCode': child_exit,
               'outcome': 'NOT_STARTED' if launch_error else 'TIMEOUT_CHILD_TERMINATED' if timed_out else 'EXITED',
               'launchError': launch_error, 'timedOut': timed_out,
               'sqlSha256': hashlib.sha256(SQL.encode()).hexdigest(),
               'stdout': {'bytes': len(stdout), 'sha256': hashlib.sha256(stdout).hexdigest()},
               'stderr': {'bytes': len(stderr), 'sha256': hashlib.sha256(stderr).hexdigest()},
               'scope': 'Read-only REPEATABLE READ assignment-scoped observation; no business/API command is rerun.'}
    write_once(Path(str(prefix) + '.command.json'), (json.dumps(receipt, indent=2) + '\n').encode())
    if launch_error or timed_out or child_exit != 0:
        print(json.dumps({'result': 'FAIL', 'childExitCode': child_exit, 'outcome': receipt['outcome']}), file=sys.stderr)
        return child_exit if child_exit is not None and 0 < child_exit <= 255 else 1
    observed = json.loads(stdout)
    common = observed['database'] == 'xk_logistics_e2e' and observed['user'] == config['LG_005_DB_USER'] \
        and observed['serverVersionNum'] == '170012' and Path(observed['dataDirectory']).resolve() == data \
        and observed['transactionReadOnly'] == 'on' and observed['assignmentId'] == args.assignment \
        and observed['assignmentStatus'] == 'ASSIGNED' \
        and observed['assignedGeneration'] == observed['currentGeneration'] == observed['runGeneration'] \
        and observed['reservationCount'] == observed['effectiveReservations'] == observed['expectedResources'] \
        and observed['releaseMarkers'] == observed['conflictingOtherActiveReservations'] == 0 \
        and observed['legacyExecutions'] == observed['legacyCompletions'] == observed['managerConfirmations'] == observed['orderClosures'] == 0 \
        and observed['protocol'] == 'DRIVER_005'
    valid = common and (args.mode == 'pending' and observed['runPhase'] == 'AWAITING_COMPLETION'
        and observed['runVersion'] == 3 and observed['submissions'] == 1 and observed['blockingExceptions'] == 0
        or args.mode == 'unresolved' and observed['runPhase'] == 'AWAITING_COMPLETION'
        and observed['runVersion'] == 3 and observed['submissions'] == 0 and observed['blockingExceptions'] > 0
        or args.mode == 'departed' and observed['runPhase'] == 'DEPARTED'
        and observed['runVersion'] == 1 and observed['submissions'] == 0)
    report = {'result': 'PASS' if valid else 'FAIL', 'mode': args.mode, 'observation': observed,
              'sourceReceiptSha256': hashlib.sha256(Path(str(prefix) + '.command.json').read_bytes()).hexdigest(),
              'scope': 'Actual native PostgreSQL observation, not a concurrency test or blanket database zero-DML claim.'}
    write_once(Path(str(prefix) + '.json'), (json.dumps(report, indent=2) + '\n').encode())
    print(json.dumps({'result': report['result'], 'mode': args.mode, 'activeResourceCount': observed['effectiveReservations'],
                      'submissions': observed['submissions'], 'legacyCompletions': observed['legacyCompletions'],
                      'managerConfirmations': observed['managerConfirmations'], 'orderClosures': observed['orderClosures']}))
    return 0 if valid else 1


if __name__ == '__main__':
    try:
        sys.exit(main())
    except (ValueError, OSError, subprocess.SubprocessError):
        print('005 read-only database proof failed; preserve its original receipts and inspect owned inputs.', file=sys.stderr)
        sys.exit(1)
