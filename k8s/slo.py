"""Verifies the SLOs (docs/slo.md) under load: runs k6 (loadtest/system.js, in Docker) against the deployed system, then
measures each SLI with Prometheus over that time. Exit code 1 if an SLO is not met. Writes evidence/slo.md.

The same load runs first as a warm-up, until the auto-scaler has added its pods: on one machine, a starting instance takes
the CPU of those that answer. What the clients saw meanwhile is in the report too, without a limit.

    python3 k8s/slo.py        DURATION=60 (seconds)  RATE=30 (queries/s)  SAGAS=2 (sagas/s)"""
import json
import os
import subprocess
import time

from system import EDGE, ROOT, clock, kubectl, now, prometheus, secret

SECONDS = int(os.environ.get('DURATION', '60'))
SERVICES = ['flight-operations-service', 'aircraft-maintenance-service', 'airports-routes-service']
WARM_UP = (60, 240)       # at least and at most, in seconds; the token of the load lasts 300 s
API = 'uri=~"/api/.*"'   # the external API: no probes, no calls between instances


def slis(service, window):
    of = f'application="{service}",{API}'
    yield ('Availability (answers that are not 5xx)', 'min', 0.995, '{:.2%}',
           f'1 - (sum(increase(http_server_requests_seconds_count{{{of},status=~"5.."}}[{window}])) or vector(0))'
           f' / sum(increase(http_server_requests_seconds_count{{{of}}}[{window}]))')
    yield ('Latency, p95', 'max', 0.5, '{:.3f} s',
           f'histogram_quantile(0.95, sum by (le) (rate(http_server_requests_seconds_bucket{{{of}}}[{window}])))')
    if service == SERVICES[0]:
        yield ('SFO sagas finished within 5 s', 'min', 0.95, '{:.1%}',
               f'sum(increase(sfo_saga_duration_seconds_bucket{{le="5.0"}}[{window}]))'
               f' / sum(increase(sfo_saga_duration_seconds_count[{window}]))')


def load(seconds, first_day, name, output=subprocess.PIPE):
    """The k6 process, started."""
    k6 = subprocess.Popen(['docker', 'run', '--rm', '-i', '--name', name, '--network', 'host', '-e', f'EDGE_URL={EDGE}',
                           '-e', f'DURATION={seconds}s', '-e', f'RATE={os.environ.get("RATE", "30")}',
                           '-e', f'SAGAS={os.environ.get("SAGAS", "2")}', '-e', f'FIRST_DAY={first_day}',
                           '-e', 'DEMO_USER_PASSWORD', 'grafana/k6:latest', 'run', '--quiet', '-'],
                          stdin=subprocess.PIPE, stdout=output, stderr=output, text=True,
                          encoding='utf-8', env={**os.environ, 'DEMO_USER_PASSWORD': secret('DEMO_USER_PASSWORD')})
    k6.stdin.write((ROOT / 'loadtest' / 'system.js').read_text(encoding='utf-8'))
    k6.stdin.close()
    k6.stdin = None   # communicate() must not use it again
    return k6


def replicas():
    """(pods that exist, pods ready, the most the auto-scaler may create) of Flight Operations."""
    pods = json.loads(kubectl('get', 'statefulset', 'flightops', '-o', 'json'))
    scaler = json.loads(kubectl('get', 'hpa', 'flightops', '-o', 'json'))
    return pods['spec']['replicas'], pods['status'].get('readyReplicas', 0), scaler['spec']['maxReplicas']


def warm_up():
    """The load, until the number of pods is final: all ready, and at the maximum or unchanged for 75 s (the auto-scaler
    adds one per minute). Returns what happened, for the report."""
    least, most = WARM_UP
    k6 = load(most + 30, 1500, 'k6-warm-up', subprocess.DEVNULL)
    start = changed = time.time()
    steps, before, settled = [], None, False
    while time.time() - start < most and not settled:
        if k6.poll() is not None:
            raise SystemExit(f'the warm-up ended by itself (k6: {k6.returncode})')
        time.sleep(3)
        try:
            exist, ready, maximum = replicas()
        except subprocess.CalledProcessError:
            continue   # the API server is busy
        if (exist, ready) != before:
            steps.append(f'`{clock()}` {ready} of {exist} instances ready')
            print(steps[-1], flush=True)
            before, changed = (exist, ready), time.time()
        settled = (ready == exist and time.time() - start >= least
                   and (exist == maximum or time.time() - changed >= 75))
    seconds = round(time.time() - start)
    subprocess.run(['docker', 'stop', 'k6-warm-up'], capture_output=True)
    k6.wait()
    p95 = []
    for service in SERVICES:
        query = next(q for name, _, _, _, q in slis(service, f'{seconds}s') if name.startswith('Latency'))
        result = prometheus(query)
        p95.append(f'{service} {float(result[0]["value"][1]):.3f} s' if result else f'{service}: no data')
    end = 'the number of instances was final' if settled else '**the number of instances was not final yet**'
    return (f'The same load ran for {seconds} s before, until {end}:\n\n' + '\n'.join(f'- {s}' for s in steps)
            + f'\n\nLatency (p95) during the warm-up, not compared with the SLO: {", ".join(p95)}.')


def main():
    print('Warm-up...', flush=True)
    warm = warm_up()
    print(warm, flush=True)
    started = now()
    print(f'Load for {SECONDS} s...', flush=True)
    k6 = load(SECONDS, 11500, 'k6-slo')
    summary, errors = k6.communicate()
    print(summary, errors[-2000:], flush=True)
    time.sleep(15)   # the last scrape (every 10 s)
    window = f'{SECONDS + 15}s'
    rows = ['| Service | SLI | SLO | Measured | |', '|---|---|---|---|---|']
    ok = True
    for service in SERVICES:
        for name, kind, target, shape, query in slis(service, window):
            result = prometheus(query)
            value = float(result[0]['value'][1]) if result else float('nan')
            met = value >= target if kind == 'min' else value <= target   # NaN (no data) is not met
            ok &= met
            rows.append(f'| {service} | {name} | {">=" if kind == "min" else "<="} {shape.format(target)} '
                        f'| {shape.format(value)} | {"met" if met else "**not met**"} |')
    report = '\n'.join(rows)
    print(report)
    folder = ROOT / 'evidence'
    folder.mkdir(exist_ok=True)
    (folder / 'slo.md').write_text(
        f'# SLOs under load, {started:%Y-%m-%d %H:%M} UTC\n\n{os.environ.get("RATE", "30")} queries/s and '
        f'{os.environ.get("SAGAS", "2")} sagas/s for {SECONDS} s; measured with Prometheus over {window}.\n\n{report}\n\n'
        f'## Warm-up\n\n{warm}\n\n## k6\n\n```\n{summary.strip()}\n```\n', encoding='utf-8')
    raise SystemExit(0 if ok and k6.returncode == 0 else 1)


if __name__ == '__main__':
    main()
