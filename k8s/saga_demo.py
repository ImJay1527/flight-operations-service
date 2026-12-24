"""Two properties of the SFO saga (Assignment 3, WP1), shown on the system deployed by k8s/deploy.sh.

    python3 k8s/saga_demo.py concurrent   sagas that want the same aircraft at the same moment never both succeed
    python3 k8s/saga_demo.py duplicate    every message of a saga is published a second time: nothing changes

Each one writes what was observed to evidence/ and exits with 1 if the property does not hold."""
import base64
import contextlib
import datetime
import json
import random
import subprocess
import sys
import threading
import time
import urllib.request

from experiments import check, event, failed, finish, lines, note, pods, read, reservations
from system import KUBECTL, ROOT, http, kubectl, now, secret, token

AIRCRAFT = 'CS-TPA'
DAYS = iter(random.sample(range(1500, 3000), 100))   # experiments.py uses the days before


def morning():
    return (now() + datetime.timedelta(days=next(DAYS))).replace(hour=9, minute=0, second=0, microsecond=0)


def schedule(planner, departure):
    """One hour on route-opo-lis."""
    return http('POST', '/api/v3/flight-operations', planner, {
        'routeId': 'route-opo-lis', 'aircraftRegistration': AIRCRAFT, 'scheduledDeparture': departure.isoformat(),
        'scheduledArrival': (departure + datetime.timedelta(hours=1)).isoformat()})


# ---- two sagas for the same aircraft

def together(planner, departures):
    """Asks for all of them at the same moment; the answers, in the same order."""
    barrier, answers = threading.Barrier(len(departures)), [None] * len(departures)

    def ask(i):
        barrier.wait()
        answers[i] = schedule(planner, departures[i])

    threads = [threading.Thread(target=ask, args=(i,)) for i in range(len(departures))]
    for thread in threads:
        thread.start()
    for thread in threads:
        thread.join()
    return answers


def concurrent():
    planner, auditor = token('planner.user'), token('auditor.user')
    note('# Concurrent sagas for the same aircraft\n')
    note(f'{now():%Y-%m-%d}, times in UTC. Aircraft {AIRCRAFT}, route-opo-lis, flights of one hour.\n')

    note('## The same window: the semantic lock decides (T1)\n')
    note('Six requests for the same hour, sent at the same moment. The first flight to be `PENDING` holds the aircraft.\n')
    for number in range(1, 4):
        answers = together(planner, [morning()] * 6)
        statuses = sorted(status for status, _, _ in answers)
        ended = finish(planner, [body['sagaId'] for status, _, body in answers if status == 202], 40)
        event(f'round {number}: answers {statuses}, sagas {[s["state"] for s in ended.values()]}')
        check('one saga starts, the others are refused with 409', statuses == [202] + [409] * 5)
        check('the one that started ends SCHEDULED', [s['state'] for s in ended.values()] == ['SCHEDULED'])

    note('\n## 34 minutes apart: the aircraft\'s own data decides (T3)\n')
    note('T1 asks for 30 minutes between two flights and accepts both. T3 asks for 38 (30 + G) and reads the event '
         'stream of the aircraft again before it adds the reservation, at the version it read.\n')
    note('| Round | Flight | Saga | Trace | State | Reason |\n|---|---|---|---|---|---|')
    results = []
    for number in range(1, 6):
        first = morning()
        answers = together(planner, [first, first + datetime.timedelta(minutes=94)])
        accepted = [body['sagaId'] for status, _, body in answers if status == 202]
        ended = finish(planner, accepted, 60)
        for s in ended.values():
            note(f'| {number} | {s["flightNumber"]} | `{s["sagaId"]}` | `{s["traceId"]}` | {s["state"]} | {s["reason"] or ""} |')
        results.append(([status for status, _, _ in answers], list(ended.values())))
    note()
    check('both sagas of every round start', all(statuses == [202, 202] for statuses, _ in results),
          [statuses for statuses, _ in results])
    check('in every round one is SCHEDULED and the other REJECTED',
          all(sorted(s['state'] for s in sagas) == ['REJECTED', 'SCHEDULED'] for _, sagas in results))
    events = reservations(auditor, AIRCRAFT)
    held = [sum(any(s['flightNumber'] in e for e in events) for s in sagas) for _, sagas in results]
    check('the event store holds one reservation per round', held == [1] * len(results), held)
    time.sleep(3)   # the read model follows the write side
    flights = [read(f'/api/v3/flight-operations/{s["flightNumber"]}', planner)['status'] == s['state']
               for _, sagas in results for s in sagas]
    check('each flight has the state of its saga', len(flights) == 10 and all(flights))


# ---- the same message twice

@contextlib.contextmanager
def broker():
    """A function that calls the management API of RabbitMQ, through a port-forward."""
    forward = subprocess.Popen([*KUBECTL, '-n', 'aisafe', 'port-forward', 'svc/rabbitmq', ':15672'],
                               stdout=subprocess.PIPE, text=True)
    try:
        first = forward.stdout.readline()   # Forwarding from 127.0.0.1:40123 -> 15672
        if '->' not in first:
            raise SystemExit('no port-forward to rabbitmq')
        address = 'http://127.0.0.1:' + first.split(' ->')[0].rsplit(':', 1)[1]
        login = base64.b64encode(f'{secret("RABBITMQ_USER")}:{secret("RABBITMQ_PASSWORD")}'.encode()).decode()

        def call(method, path, body=None):
            request = urllib.request.Request(address + '/api' + path, method=method,
                                             data=None if body is None else json.dumps(body).encode(),
                                             headers={'Authorization': f'Basic {login}', 'Content-Type': 'application/json'})
            with urllib.request.urlopen(request, timeout=10) as answer:
                raw = answer.read()
                return json.loads(raw) if raw else None

        yield call
    finally:
        forward.terminate()


class Tap:
    """A temporary queue that receives a copy of every saga message."""
    QUEUE = '/queues/%2F/saga.demo.tap'

    def __init__(self, call):
        self.call = call
        call('PUT', self.QUEUE, {'durable': False, 'auto_delete': False, 'arguments': {'x-expires': 300000}})
        for key in 'saga.sfo.#', 'flight.cancelled':
            call('POST', '/bindings/%2F/e/aisafe.events/q/saga.demo.tap', {'routing_key': key})

    def messages(self, about, count, seconds=30):
        """The next messages about a saga or its flight, until there are `count` and then none for 3 s."""
        found, quiet, deadline = [], 0, time.time() + seconds
        while time.time() < deadline and (len(found) < count or quiet < 3):
            new = self.call('POST', self.QUEUE + '/get',
                            {'count': 50, 'ackmode': 'ack_requeue_false', 'encoding': 'auto'})
            new = [m for m in new if any(a in m['payload'] for a in about)]
            found, quiet = found + new, 0 if new else quiet + 1
            time.sleep(1)
        return found

    def publish_again(self, message):
        return self.call('POST', '/exchanges/%2F/aisafe.events/publish', {
            k: message[k] for k in ('properties', 'routing_key', 'payload', 'payload_encoding')})['routed']


def slots(saga_id):
    """The departure slots of a saga in the database of Airports & Routes, e.g. ['RESERVED']."""
    sql = f"select status from departure_slot_reservations where saga_id = '{saga_id}'"
    return kubectl('exec', 'statefulset/airports-db', '--', 'sh', '-c',
                   f'psql -U "$POSTGRES_USER" -d "$POSTGRES_DB" -tAc "{sql}"').split()


def state(planner, auditor, saga):
    """All that the saga changed, in the three services."""
    aircraft = read(f'/api/v3/aircraft/{AIRCRAFT}/events', auditor)
    return {'saga': read(f'/api/v3/sagas/{saga["sagaId"]}', planner),
            'flight': read(f'/api/v3/flight-operations/{saga["flightNumber"]}', planner),
            'departure slots': slots(saga['sagaId']),
            'events of the aircraft': [e for e in aircraft if saga['sagaId'] in str(e) or saga['flightNumber'] in str(e)]}


def logs():
    """Of every instance of Flight Operations; one that the auto-scaler is still creating has none."""
    text = ''
    for pod in pods():
        with contextlib.suppress(subprocess.CalledProcessError):
            text += kubectl('logs', pod, '-c', 'flightops', '--since=3m')
    return text


def ignored(saga_id, count):
    """How many replies the orchestrator reports as duplicates of this saga; waits up to 20 s for `count`."""
    for _ in range(10):
        seen = sum(saga_id in line and 'is a duplicate or late, ignored' in line for line in logs().splitlines())
        if seen >= count:
            break
        time.sleep(2)
    return seen


def twice(tap, planner, auditor, saga, keys, ignored_before):
    """Publishes again the messages just seen, and compares the three services before and after."""
    about = saga['sagaId'], saga['flightNumber']
    originals = tap.messages(about, len(keys))
    check('the messages seen are those of the contract', sorted(m['routing_key'] for m in originals) == sorted(keys),
          ', '.join(m['routing_key'] for m in originals))
    before = state(planner, auditor, saga)
    for m in originals:
        routed = tap.publish_again(m)
        event(f'`{m["routing_key"]}` published again, eventId `{json.loads(m["payload"])["eventId"]}`'
              + ('' if routed else ' (**not routed**)'))
    # the copies, and one more reply to each repeated command
    commands = [m for m in originals if m['routing_key'].endswith(('.command', '.compensate'))]
    after = tap.messages(about, len(originals) + len(commands))
    replies = {}
    for m in originals + after:
        if m['routing_key'].endswith('.reply'):
            body = json.loads(m['payload'])
            replies.setdefault(body['eventId'], []).append(body['result'])
    check('each repeated command is answered again, with the same result',
          len(replies) == len(commands) and all(len(r) == 3 and len(set(r)) == 1 for r in replies.values()),
          ', '.join('/'.join(r) for r in replies.values()))
    expected = ignored_before + 2 * len(commands)   # the copy of each reply, and the new reply to each copied command
    seen = ignored(saga['sagaId'], expected)
    check('the orchestrator ignores every repeated reply', seen == expected, f'{seen - ignored_before} ignored')
    now_is = state(planner, auditor, saga)
    for what in before:
        check(f'{what}: unchanged', before[what] == now_is[what])
    note(f'\nState before and after: saga {now_is["saga"]["state"]} with {len(now_is["saga"]["steps"])} steps, flight '
         f'{now_is["flight"]["status"]}, slot {now_is["departure slots"]}, '
         f'{len(now_is["events of the aircraft"])} event(s) of this saga in the event store.')
    return expected


def duplicate():
    planner, auditor = token('planner.user'), token('auditor.user')
    note('# Duplicated messages\n')
    note(f'{now():%Y-%m-%d}, times in UTC. The broker delivers at least once. Here every message of a saga is copied '
         'from the exchange and published again as it was, with the same `eventId`.')
    with broker() as call:
        tap = Tap(call)
        try:
            note('\n## A flight is scheduled\n')
            saga = schedule(planner, morning())[2]
            ended = finish(planner, [saga['sagaId']], 40)
            check('the saga ends SCHEDULED', [s['state'] for s in ended.values()] == ['SCHEDULED'], f'`{saga["sagaId"]}`')
            count = twice(tap, planner, auditor, saga,
                          ['saga.sfo.t2.command', 'saga.sfo.t2.reply', 'saga.sfo.t3.command', 'saga.sfo.t3.reply'], 0)

            note('\n## The same flight is cancelled\n')
            http('PATCH', f'/api/v3/flight-operations/{saga["flightNumber"]}/cancel', planner)
            deadline = time.time() + 40
            while time.time() < deadline and \
                    http('GET', f'/api/v3/sagas/{saga["sagaId"]}', planner)[2].get('state') != 'CANCELED':
                time.sleep(0.5)
            twice(tap, planner, auditor, saga, ['flight.cancelled', 'saga.sfo.t3.compensate', 'saga.sfo.t3.reply',
                                                'saga.sfo.t2.compensate', 'saga.sfo.t2.reply'], count)
        finally:
            call('DELETE', Tap.QUEUE)


def main():
    demos = {'concurrent': concurrent, 'duplicate': duplicate}
    if len(sys.argv) != 2 or sys.argv[1] not in demos:
        raise SystemExit(__doc__)
    try:
        demos[sys.argv[1]]()
    finally:
        folder = ROOT / 'evidence'
        folder.mkdir(exist_ok=True)
        (folder / f'saga-{sys.argv[1]}.md').write_text('\n'.join(lines) + '\n', encoding='utf-8')
    raise SystemExit(1 if failed else 0)


if __name__ == '__main__':
    main()
