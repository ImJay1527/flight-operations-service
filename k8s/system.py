"""What experiments.py and slo.py need: kubectl, access tokens and HTTPS calls to the deployed system."""
import datetime
import json
import os
import pathlib
import shutil
import ssl
import subprocess
import urllib.error
import urllib.parse
import urllib.request

ROOT = pathlib.Path(__file__).resolve().parent.parent
EDGE = os.environ.get('EDGE_URL', 'https://localhost')
TLS = ssl.create_default_context(cafile=str(ROOT / 'certs' / 'ca.crt'))
KUBECTL = ['sudo', 'k3s', 'kubectl'] if shutil.which('k3s') else ['kubectl']


def kubectl(*args):
    return subprocess.run([*KUBECTL, '-n', 'aisafe', *args], check=True, capture_output=True, text=True).stdout


def secret(name):
    for line in (ROOT / '.env').read_text(encoding='utf-8').splitlines():
        if line.startswith(name + '='):
            return line.split('=', 1)[1]
    raise SystemExit(f'{name} is not in .env')


def http(method, path, token=None, body=None, form=None):
    """(status, headers, JSON or text). Status 0: no answer."""
    headers = {'Authorization': f'Bearer {token}'} if token else {}
    data = None
    if body is not None:
        data, headers['Content-Type'] = json.dumps(body).encode(), 'application/json'
    if form is not None:
        data = urllib.parse.urlencode(form).encode()
    request = urllib.request.Request(EDGE + path, data=data, headers=headers, method=method)
    try:
        with urllib.request.urlopen(request, timeout=10, context=TLS) as answer:
            return answer.status, answer.headers, parsed(answer.read())
    except urllib.error.HTTPError as error:
        return error.code, error.headers, parsed(error.read())
    except OSError as error:
        return 0, {}, str(error)


def parsed(raw):
    try:
        return json.loads(raw)
    except ValueError:
        return raw.decode(errors='replace')


def token(user):
    status, _, body = http('POST', '/realms/aisafe/protocol/openid-connect/token', form={
        'grant_type': 'password', 'client_id': 'aisafe-public-cli', 'username': user,
        'password': secret('DEMO_USER_PASSWORD')})
    if status != 200:
        raise SystemExit(f'no token for {user}: {status} {body}')
    return body['access_token']


def prometheus(query):
    """The result of an instant query, asked through the API server; [] if Prometheus is not deployed."""
    path = '/api/v1/namespaces/aisafe/services/prometheus:9090/proxy/api/v1/query?query=' + urllib.parse.quote(query)
    try:
        return json.loads(kubectl('get', '--raw', path))['data']['result']
    except (subprocess.CalledProcessError, ValueError, KeyError):
        return []


def now():
    return datetime.datetime.now(datetime.timezone.utc)


def clock(at=None):
    return (at or now()).strftime('%H:%M:%S')
