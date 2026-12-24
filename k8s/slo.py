"""Verifies the SLOs (docs/slo.md) under load: runs k6 (loadtest/system.js, in Docker) against the deployed system, then
measures each SLI with Prometheus over that time. Exit code 1 if an SLO is not met. Writes evidence/slo.md.

    python3 k8s/slo.py        DURATION=60 (seconds)  RATE=30 (queries/s)  SAGAS=2 (sagas/s)"""
import os
import subprocess
import time

from system import EDGE, ROOT, now, prometheus, secret

SECONDS = int(os.environ.get('DURATION', '60'))
SERVICES = ['flight-operations-service', 'aircraft-maintenance-service', 'airports-routes-service']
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


def main():
    started = now()
    print(f'Load for {SECONDS} s...', flush=True)
    k6 = subprocess.run(['docker', 'run', '--rm', '-i', '--network', 'host', '-e', f'EDGE_URL={EDGE}',
                         '-e', f'DURATION={SECONDS}s', '-e', f'RATE={os.environ.get("RATE", "30")}',
                         '-e', f'SAGAS={os.environ.get("SAGAS", "2")}', '-e', 'DEMO_USER_PASSWORD',
                         'grafana/k6:latest', 'run', '--quiet', '-'],
                        input=(ROOT / 'loadtest' / 'system.js').read_text(encoding='utf-8'), text=True,
                        capture_output=True, env={**os.environ, 'DEMO_USER_PASSWORD': secret('DEMO_USER_PASSWORD')})
    print(k6.stdout, k6.stderr[-2000:], flush=True)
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
        f'## k6\n\n```\n{k6.stdout.strip()}\n```\n', encoding='utf-8')
    raise SystemExit(0 if ok and k6.returncode == 0 else 1)


if __name__ == '__main__':
    main()
