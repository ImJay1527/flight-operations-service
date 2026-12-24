"""The two failure experiments of Assignment 3 (WP3), on the system deployed by k8s/deploy.sh.

    python3 k8s/experiments.py participant   1. Aircraft & Maintenance (step T3) stops in the middle of SFO sagas:
                                                first one of its two instances, then both for 40 s
    python3 k8s/experiments.py airports      2. variant F3: no instance of Airports & Routes for 2 minutes

Each one checks its hypothesis (exit code 1 if it does not hold) and writes what was observed, with times, saga ids
and trace ids, to evidence/. The stopped service is always started again."""
import concurrent.futures
import datetime
import random
import statistics
import sys
import threading
import time

from system import ROOT, clock, http, kubectl, now, prometheus, token

lines, failed = [], []


def note(text=''):
    print(text, flush=True)
    lines.append(text)


def event(text):
    note(f'- `{clock()}` {text}')


def check(what, ok, seen=''):
    note(f'- {"PASS" if ok else "**FAIL**"}: {what}' + (f' ({seen})' if seen != '' else ''))
    if not ok:
        failed.append(what)


def pods():
    """{pod: ready or not} of Flight Operations."""
    rows = kubectl('get', 'pods', '-l', 'app=flightops', '-o', 'jsonpath={range .items[*]}{.metadata.name} '
                   '{.metadata.deletionTimestamp} {.status.conditions[?(@.type=="Ready")].status}{"\\n"}{end}')
    return {row.split()[0]: 'leaving' if len(row.split()) > 2 else 'ready' if row.endswith('True') else 'not ready'
            for row in rows.splitlines() if row.strip()}


def watch_pods():
    """Notes when the auto-scaler adds or removes instances of Flight Operations: it works during the experiments too."""
    last = None
    while True:
        try:
            seen = pods()
            if seen != last:
                event('Flight Operations: ' + ', '.join(f'{pod} {state}' for pod, state in sorted(seen.items())))
                last = seen
        except Exception as error:   # the experiment goes on without this information
            print(f'watch_pods: {error}', flush=True)
        time.sleep(2)


# Every saga on its own day, so they never compete; each experiment has its own days, since they run one after the other.
FIRST_DAY = {'participant': 40, 'airports': 720}.get(sys.argv[1] if len(sys.argv) > 1 else '', 40)
DAYS = iter(random.sample(range(FIRST_DAY, FIRST_DAY + 680), 680))


def schedule(planner, aircraft='CS-TPA'):
    departure = (now() + datetime.timedelta(days=next(DAYS))).replace(hour=9, minute=0, second=0, microsecond=0)
    return http('POST', '/api/v3/flight-operations', planner, {
        'routeId': 'route-opo-lis', 'aircraftRegistration': aircraft,
        'scheduledDeparture': departure.isoformat(), 'scheduledArrival': (departure + datetime.timedelta(hours=1)).isoformat()})


def saga(planner, saga_id):
    status, _, body = http('GET', f'/api/v3/sagas/{saga_id}', planner)
    return body if status == 200 else {}


def finish(planner, ids, seconds):
    """Waits until every saga ends; {id: saga}."""
    ended, deadline = {}, time.time() + seconds
    while len(ended) < len(ids) and time.time() < deadline:
        for i in ids:
            if i not in ended and (s := saga(planner, i)).get('finished'):
                ended[i] = s
        time.sleep(0.5)
    return ended


def took(s):
    """Seconds from the start of a saga to its last step."""
    return (parse(s['steps'][-1]['at']) - parse(s['startedAt'])).total_seconds()


def parse(instant):
    whole, _, fraction = instant.rstrip('Z').partition('.')
    return datetime.datetime.fromisoformat(f'{whole}.{(fraction + "000000")[:6]}+00:00')


def steady(planner):
    note('\n## Steady state\n')
    answers = [schedule(planner) for _ in range(5)]
    for status, _, body in answers:
        if status != 202:
            event(f'saga not accepted: {status} {body}')
    ended = finish(planner, [body['sagaId'] for status, _, body in answers if status == 202], 40)
    check('5 sagas end SCHEDULED', len(ended) == 5 and all(s['state'] == 'SCHEDULED' for s in ended.values()),
          f'median {statistics.median(took(s) for s in ended.values()):.2f} s' if ended else 'none ended')


def table(sagas):
    note('\n| Saga | Trace | Flight | State | Time |\n|---|---|---|---|---|')
    for s in sagas:
        note(f'| `{s["sagaId"]}` | `{s.get("traceId")}` | {s["flightNumber"]} | {s["state"]} | {took(s):.1f} s |')
    note()


def ready(deployment):
    return int(kubectl('get', 'deployment', deployment, '-o', 'jsonpath={.status.readyReplicas}') or 0)


def read(path, token):
    """The answer of a query. A service that has just started may not get requests yet, so it is asked again for 60 s: no
    answer must not look like an empty one."""
    deadline = time.time() + 60
    while True:
        status, _, body = http('GET', path, token)
        if status == 200:
            return body
        if time.time() > deadline:
            raise RuntimeError(f'GET {path}: {status} {body}')
        time.sleep(1)


def reservations(auditor, aircraft):
    """The reservation events of the aircraft's stream, as text."""
    events = read(f'/api/v3/aircraft/{aircraft}/events', auditor)
    return [str(e) for e in events if 'RESERVED' in str(e).upper().replace('_', '')]


def reserved_once(auditor, sagas, aircraft):
    events = reservations(auditor, aircraft)
    counts = [sum(s['flightNumber'] in e for e in events) for s in sagas]
    check('each flight is reserved exactly once in the event store', bool(counts) and set(counts) == {1},
          f'reservation events per flight: {sorted(set(counts))}')


def participant():
    deployment, aircraft = 'aircraft-maintenance-service', 'CS-TPC'
    planner, auditor = token('planner.user'), token('auditor.user')
    note('# Experiment 1: a participant stops in the middle of an SFO saga\n')
    note(f'{now():%Y-%m-%d}, times in UTC. Participant: Aircraft & Maintenance (T3), 2 instances.\n')
    note('**Hypothesis.** Stopping one instance is not noticed: the other one handles its commands. With no instance, '
         'the sagas wait in `AWAITING_T3` (the command waits in a durable queue) and end by themselves when one is '
         'back. In both cases no aircraft is reserved twice and no flight stays `PENDING`.')
    steady(planner)

    note('\n## Fault A: one instance killed while sagas are running\n')
    pod = kubectl('get', 'pods', '-l', f'app={deployment}', '-o', 'jsonpath={.items[0].metadata.name}')
    with concurrent.futures.ThreadPoolExecutor(4) as pool:
        starts = []
        for i in range(20):
            starts.append(pool.submit(schedule, planner, aircraft))
            if i == 6:
                pool.submit(kubectl, 'delete', 'pod', pod, '--grace-period=0', '--force')
                event(f'pod `{pod}` killed, with sagas starting every 0.25 s')
            time.sleep(0.25)
        answers = [s.result() for s in starts]
    accepted = [body['sagaId'] for status, _, body in answers if status == 202]
    ended = finish(planner, accepted, 90)
    event(f'{len(ended)} of {len(accepted)} sagas ended')
    check('all 20 are accepted and end SCHEDULED',
          len(ended) == 20 and all(s['state'] == 'SCHEDULED' for s in ended.values()),
          f'slowest {max(map(took, ended.values())):.1f} s' if ended else '')
    reserved_once(auditor, list(ended.values()), aircraft)

    note('\n## Fault B: no instance for 40 s\n')
    kubectl('rollout', 'status', f'deployment/{deployment}', '--timeout=3m')
    try:
        kubectl('scale', f'deployment/{deployment}', '--replicas=0')
        kubectl('wait', '--for=delete', 'pod', '-l', f'app={deployment}', '--timeout=90s')
        event('both instances stopped')
        stopped = time.time()
        answers = [schedule(planner, aircraft) for _ in range(5)]
        ids = [body['sagaId'] for status, _, body in answers if status == 202]
        for status, _, body in answers:
            if status != 202:
                event(f'a saga was not accepted: {status} {body}')
        time.sleep(5)
        states = [saga(planner, i).get('state') for i in ids]
        event(f'5 sagas started: {states}')
        check('they are accepted and wait in AWAITING_T3', states == ['AWAITING_T3'] * 5)
        time.sleep(max(0, 40 - (time.time() - stopped)))
        states = [saga(planner, i).get('state') for i in ids]
        check('40 s later they still wait: nothing was lost or given up', states == ['AWAITING_T3'] * 5)
    finally:
        kubectl('scale', f'deployment/{deployment}', '--replicas=2')
        event('instances started again')
    ended = finish(planner, ids, 240)
    event(f'{len(ended)} of 5 sagas ended')
    planner, auditor = token('planner.user'), token('auditor.user')
    check('they end SCHEDULED by themselves', len(ended) == 5 and all(s['state'] == 'SCHEDULED' for s in ended.values()))
    table(ended.values())
    kubectl('rollout', 'status', f'deployment/{deployment}', '--timeout=5m')
    reserved_once(auditor, list(ended.values()), aircraft)


def breaker():
    states = [r['metric']['state'] for r in prometheus('resilience4j_circuitbreaker_state{name="airports-routes"} == 1')]
    return ', '.join(f'{states.count(s)} {s}' for s in sorted(set(states))) or 'no data'


def airports():
    deployment, outage = 'airports-routes-service', 120
    planner = token('planner.user')
    note('# Experiment 2 (F3): Airports & Routes completely unavailable for 2 minutes\n')
    note(f'{now():%Y-%m-%d}, times in UTC. Both instances of Airports & Routes are stopped.\n')
    note('**Hypothesis.** The queries of Flight Operations go on answering `200` with the last known data, marked '
         '`X-Data-Stale`; new SFO sagas are refused with `503` and leave no flight behind; when the service is back, '
         'both return to normal without anybody doing anything.')
    steady(planner)
    status, headers, _ = http('GET', '/api/v3/flight-operations?aircraft=CS-TPA', planner)
    check('queries answer 200 and are not marked', status == 200 and not headers.get('X-Data-Stale'))

    note(f'\n## Fault: 0 instances for {outage} s\n')
    seen, last = [], None

    def observe(phase):
        nonlocal last
        q_status, q_headers, flights = http('GET', '/api/v3/flight-operations?aircraft=CS-TPA', planner)
        c_status, c_headers, c_body = schedule(planner)
        stale = q_headers.get('X-Data-Stale')
        seen.append((phase, time.time(), q_status, stale, c_status, len(flights) if q_status == 200 else None, c_body))
        for status, body in ((q_status, flights), (c_status, c_body)):
            if status not in (200, 202, 503):
                event(f'unexpected answer: {status} {body}')
        what = (q_status, stale, c_status)
        if what != last:
            event(f'query {q_status}, X-Data-Stale: {stale}'
                  + (f' (since {q_headers.get("X-Data-Stale-Since")})' if stale else '')
                  + f'; new saga {c_status}' + (f', Retry-After: {c_headers.get("Retry-After")}' if c_status == 503 else ''))
            last = what

    try:
        kubectl('scale', f'deployment/{deployment}', '--replicas=0')
        kubectl('wait', '--for=delete', 'pod', '-l', f'app={deployment}', '--timeout=90s')
        stopped = time.time()
        event('both instances stopped')
        half = False
        while time.time() - stopped < outage:
            observe('down')
            if not half and time.time() - stopped > outage - 6:   # the alert needs 1 minute of open circuit
                half = True
                event(f'circuit breaker in Prometheus: {breaker()}')
                alerts = {f"{r['metric']['alertname']} {r['metric']['alertstate']}" for r in prometheus('ALERTS')}
                event(f'alerts: {", ".join(sorted(alerts)) or "none"}')
            time.sleep(1)
    finally:
        kubectl('scale', f'deployment/{deployment}', '--replicas=2')
        event('instances started again')
    planner = token('planner.user')
    back, deadline = None, time.time() + 240
    while back is None and time.time() < deadline:
        observe('starting')
        if seen[-1][4] == 202 and seen[-1][3] is None:
            back = time.time()
        time.sleep(2)

    down = [s for s in seen if s[0] == 'down']
    settled = [s for s in down if s[1] - stopped > 15]
    note('\n## Result\n')
    check('every query during the outage answers 200', all(s[2] == 200 for s in down), f'{len(down)} queries')
    check('marked as stale (after the first 15 s, the time to notice)', all(s[3] == 'airports-routes-service' for s in settled),
          f'first mark after {next((s[1] - stopped for s in down if s[3]), -1):.0f} s')
    check('every new saga is refused with 503', all(s[4] == 503 for s in settled), f'{len(settled)} attempts')
    counts = {s[5] for s in settled if s[5] is not None}
    check('no refused saga leaves a flight behind', len(counts) == 1, f'flights in the answers: {sorted(counts)}')
    check('back to normal by itself', back is not None, f'{back - stopped - outage:.0f} s after starting it' if back else '')
    started = [s[6]['sagaId'] for s in seen if s[4] == 202]
    ended = finish(planner, started, 120)
    check('the sagas accepted afterwards end', len(ended) == len(started),
          ', '.join(sorted({s['state'] for s in ended.values()})))
    table(ended.values())


def main():
    experiments = {'participant': participant, 'airports': airports}
    if len(sys.argv) != 2 or sys.argv[1] not in experiments:
        raise SystemExit(__doc__)
    threading.Thread(target=watch_pods, daemon=True).start()
    try:
        experiments[sys.argv[1]]()
    finally:
        folder = ROOT / 'evidence'
        folder.mkdir(exist_ok=True)
        (folder / f'experiment-{sys.argv[1]}.md').write_text('\n'.join(lines) + '\n', encoding='utf-8')
    raise SystemExit(1 if failed else 0)


if __name__ == '__main__':
    main()
