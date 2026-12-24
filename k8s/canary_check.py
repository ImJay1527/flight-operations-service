"""Is the canary within the limits? Compares two scrapes of the pod's /actuator/prometheus (before, after).

Exit code 0: yes. 1: too many errors, too slow, or too few requests to tell. Limits: MAX_ERROR_RATE, MAX_P95_MS and
MIN_REQUESTS (environment). Used by canary.sh."""
import os
import re
import sys

LINE = re.compile(r'^http_server_requests_seconds_(count|bucket)\{(.*)\} (\S+)')
LABEL = re.compile(r'(\w+)="((?:[^"\\]|\\.)*)"')


def read(path):
    """(requests, errors 5xx, {upper bound in seconds: requests}) since the pod started, without the actuator's."""
    total = errors = 0.0
    buckets = {}
    with open(path, encoding='utf-8') as scrape:
        for line in scrape:
            match = LINE.match(line)
            if not match:
                continue
            labels, value = dict(LABEL.findall(match[2])), float(match[3])
            if labels.get('uri', '').startswith('/actuator'):
                continue
            if match[1] == 'count':
                total += value
                errors += value if labels.get('status', '').startswith('5') else 0
            else:
                bound = float(labels['le'].replace('+Inf', 'inf'))
                buckets[bound] = buckets.get(bound, 0) + value
    return total, errors, buckets


def main():
    before, after = read(sys.argv[1]), read(sys.argv[2])
    requests, errors = after[0] - before[0], after[1] - before[1]
    minimum = int(os.environ.get('MIN_REQUESTS', '20'))
    if requests < minimum:
        print(f'            only {requests:.0f} requests (at least {minimum} are needed to decide)')
        return 1
    rate, max_rate = errors / requests, float(os.environ.get('MAX_ERROR_RATE', '0.05'))
    counts = sorted((bound, count - before[2].get(bound, 0)) for bound, count in after[2].items())
    p95 = next((bound for bound, count in counts if count >= 0.95 * requests), float('inf')) * 1000
    max_p95 = float(os.environ.get('MAX_P95_MS', '500'))
    ok = rate <= max_rate and p95 <= max_p95
    print(f'            {requests:.0f} requests, {rate:.1%} errors (limit {max_rate:.0%}), '
          f'p95 up to {p95:.0f} ms (limit {max_p95:.0f} ms): {"OK" if ok else "NOT OK"}')
    return 0 if ok else 1


if __name__ == '__main__':
    sys.exit(main())
