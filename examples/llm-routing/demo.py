#!/usr/bin/env python3
"""Route a real Clever chat request through two fictional loopback providers."""
import getpass
import http.server
import json
import secrets
import sys
import threading
import time
import urllib.error
import urllib.request


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


class Provider(http.server.BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def do_POST(self):
        body = json.loads(self.rfile.read(int(self.headers['Content-Length'])))
        self.server.calls.append((self.path, body.get('model')))
        if self.path == '/primary/v1/chat/completions':
            status, reply = 429, {'error': 'fixture rate limit'}
        elif self.path == '/backup/v1/chat/completions':
            status, reply = 200, {'id': 'demo', 'object': 'chat.completion', 'created': 1,
                'model': body['model'], 'choices': [{'index': 0, 'finish_reason': 'stop',
                'message': {'role': 'assistant', 'content': 'Hello from the backup provider!'}}],
                'usage': {'prompt_tokens': 2, 'completion_tokens': 3, 'total_tokens': 5}}
        else:
            status, reply = 404, {'error': 'unknown path'}
        raw = json.dumps(reply).encode()
        self.send_response(status)
        self.send_header('Content-Type', 'application/json')
        self.send_header('Content-Length', str(len(raw)))
        self.end_headers()
        self.wfile.write(raw)


def wait_for_alias(opener, caller, alias):
    """Poll only discovery while the freshly issued grant reaches the gateway."""
    request = urllib.request.Request('http://127.0.0.1:6011/v1/models',
                                     headers={'Authorization': 'Bearer ' + caller})
    deadline = time.monotonic() + 15
    while (remaining := deadline - time.monotonic()) > 0:
        try:
            with opener.open(request, timeout=min(5, remaining)) as response:
                body = json.load(response)
            models = body.get('data') if isinstance(body, dict) else None
            if not isinstance(models, list) or not all(
                    isinstance(model, dict) and isinstance(model.get('id'), str) for model in models):
                raise ValueError('Unexpected model discovery response')
            if any(model['id'] == alias for model in models):
                return
        except urllib.error.HTTPError as error:
            error.close()
            if error.code not in (401, 503):
                raise
        time.sleep(min(0.1, max(0, deadline - time.monotonic())))
    raise TimeoutError('The new caller could not discover the demo model within 15 seconds')


def main():
    fixture = http.server.ThreadingHTTPServer(('127.0.0.1', 18082), Provider)
    fixture.calls = []
    threading.Thread(target=fixture.serve_forever, daemon=True).start()
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}), NoRedirect())

    def request(method, path, data, token):
        headers = {'Content-Type': 'application/json', 'Authorization': 'Bearer ' + token}
        req = urllib.request.Request('http://127.0.0.1:6011' + path,
                                     data=json.dumps(data).encode(), headers=headers, method=method)
        with opener.open(req, timeout=15) as response:
            raw = response.read()
            return json.loads(raw) if raw else None

    try:
        password = getpass.getpass('Clever bootstrap admin password: ')
        req = urllib.request.Request('http://127.0.0.1:6011/auth/login',
            data=json.dumps({'username': 'admin', 'password': password}).encode(),
            headers={'Content-Type': 'application/json'})
        with opener.open(req, timeout=15) as response:
            session = json.load(response)['access_token']
        team = request('POST', '/teams', {'name': 'llm-routing-demo'}, session)['id']
        base = f'/teams/{team}/llm/'
        providers = []
        for name in ('primary', 'backup'):
            providers.append(request('POST', base + 'providers', {
                'name': name, 'base_url': f'http://127.0.0.1:18082/{name}/v1',
                'secret': secrets.token_urlsafe(24)}, session)['id'])
        model = request('POST', base + 'models', {'name': 'demo-chat',
            'provider_id': providers[0], 'provider_model': 'primary-model'}, session)['id']
        request('PUT', base + f'models/{model}/fallbacks', {'version': 0,
            'targets': [{'provider_id': providers[1], 'provider_model': 'backup-model'}]}, session)
        request('PUT', base + f'quotas/models/{model}', {'version': 0, 'daily_tokens': 1000}, session)
        caller = request('POST', '/tokens', {'name': 'llm-routing-demo', 'team_id': team,
            'permissions': ['llm.invoke'], 'allowed_model_ids': [model]}, session)['access_token']
        wait_for_alias(opener, caller, 'demo-chat')
        messages = [{'role': 'user', 'content': 'Hello'}]
        if '--sdk' in sys.argv:
            import httpx
            from openai import OpenAI
            with OpenAI(base_url='http://127.0.0.1:6011/v1', api_key=caller, max_retries=0,
                        http_client=httpx.Client(trust_env=False, follow_redirects=False)) as client:
                content = client.chat.completions.create(model='demo-chat', messages=messages).choices[0].message.content
        else:
            reply = request('POST', '/v1/chat/completions', {'model': 'demo-chat', 'messages': messages}, caller)
            content = reply['choices'][0]['message']['content']
        assert content == 'Hello from the backup provider!', content
        assert fixture.calls == [('/primary/v1/chat/completions', 'primary-model'),
                                 ('/backup/v1/chat/completions', 'backup-model')], fixture.calls
        print('Primary provider: HTTP 429 → backup provider: HTTP 200')
        print('Chat:', content)
    finally:
        fixture.shutdown()
        fixture.server_close()


if __name__ == '__main__':
    main()
