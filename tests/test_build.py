"""Тесты build.py: updatePlugins.xml, проверки перед релизом, токен, порядок шагов публикации.

  python -I -m unittest discover -s tests -t . -v
"""
import json
import os
import subprocess
import sys
import unittest
import xml.etree.ElementTree as ET

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
import build  # noqa: E402


def fake_run(outputs):
    """subprocess.run, отвечающий по первому слову после git: {'status': '...', ...}."""
    calls = []

    def run(cmd, **kw):
        calls.append(cmd)
        key = cmd[1] if cmd[0] == 'git' else cmd[0]
        return subprocess.CompletedProcess(cmd, 0, stdout=outputs.get(key, ''), stderr='')

    run.calls = calls
    return run


class UpdateXml(unittest.TestCase):
    def test_since_build(self):
        self.assertEqual(build.since_build('<idea-plugin><idea-version since-build="243"/></idea-plugin>'), '243')

    def test_update_xml_is_valid_and_escaped(self):
        root = ET.fromstring(build.update_xml('1.0.1', '243', 'A&B', 'x < y'))
        plugin = root.find('plugin')
        self.assertEqual(plugin.get('id'), 'local.cc-gui-tweaks')
        self.assertEqual(plugin.get('version'), '1.0.1')
        self.assertEqual(plugin.get('url'), 'https://github.com/Uximy/cc-gui-tweaks/releases/download/v1.0.1/cc-gui-tweaks.jar')
        self.assertEqual(plugin.find('idea-version').get('since-build'), '243')
        self.assertEqual(plugin.find('name').text, 'A&B')
        self.assertEqual(plugin.find('description').text, 'x < y')


class Preflight(unittest.TestCase):
    def test_preflight_refuses_dirty(self):
        run = fake_run({'status': ' M build.py\n', 'branch': '  origin/main\n'})
        with self.assertRaises(SystemExit):
            build.preflight(run)

    def test_preflight_refuses_unpushed(self):
        run = fake_run({'status': '', 'branch': ''})
        with self.assertRaises(SystemExit):
            build.preflight(run)

    def test_preflight_ok(self):
        build.preflight(fake_run({'status': '', 'branch': '  origin/main\n'}))


class Token(unittest.TestCase):
    def test_token_from_env(self):
        self.assertEqual(build.github_token({'GITHUB_TOKEN': 'abc'}, fake_run({})), 'abc')

    def test_token_from_credential(self):
        run = fake_run({'credential': 'protocol=https\nhost=github.com\nusername=u\npassword=tok\n'})
        self.assertEqual(build.github_token({}, run), 'tok')

    def test_token_missing(self):
        with self.assertRaises(SystemExit):
            build.github_token({}, fake_run({'credential': ''}))


class Api(unittest.TestCase):
    """Запросы идут через curl (системное хранилище сертификатов), токен — только через stdin."""

    def run_api(self, stdout, code=0, body=b'{"x": 1}'):
        seen = {}

        def run(cmd, **kw):
            seen['cmd'], seen['input'] = cmd, kw.get('input')
            data_arg = [a for a in cmd if a.startswith('@')]
            seen['body'] = open(data_arg[0][1:], 'rb').read() if data_arg else None
            return subprocess.CompletedProcess(cmd, code, stdout=stdout, stderr=b'curl: (22) boom')

        return seen, run

    def test_api_token_only_in_stdin(self):
        seen, run = self.run_api(b'{"id": 5}')
        out = build._api('POST', 'https://api.github.com/x', 'SECRET', b'{"a":1}', 'application/json', run=run)
        self.assertEqual(out, {'id': 5})
        self.assertEqual(seen['cmd'][0], 'curl')
        self.assertNotIn('SECRET', ' '.join(seen['cmd']))
        self.assertIn(b'SECRET', seen['input'])
        self.assertIn('POST', seen['cmd'])
        self.assertIn('https://api.github.com/x', seen['cmd'])
        self.assertEqual(seen['body'], b'{"a":1}')

    def test_api_error_raises_without_token(self):
        seen, run = self.run_api(b'{"message": "Bad credentials"}', code=22)
        with self.assertRaises(RuntimeError) as cm:
            build._api('GET', 'https://api.github.com/x', 'SECRET', None, 'application/json', run=run)
        self.assertIn('Bad credentials', str(cm.exception))
        self.assertNotIn('SECRET', str(cm.exception))


class Publish(unittest.TestCase):
    def make_api(self, fail_on_upload=None):
        calls = []

        def api(method, url, token, body, content_type):
            calls.append((method, url, body))
            if method == 'POST' and url.endswith('/releases'):
                return {'id': 7, 'upload_url': 'https://uploads.github.com/repos/Uximy/cc-gui-tweaks/releases/7/assets{?name,label}',
                        'html_url': 'https://github.com/Uximy/cc-gui-tweaks/releases/tag/untagged-123'}
            if 'uploads.github.com' in url and fail_on_upload and fail_on_upload in url:
                raise OSError('upload failed')
            if method == 'PATCH':
                return {'html_url': 'https://github.com/Uximy/cc-gui-tweaks/releases/tag/v1.0.1'}
            return {}

        api.calls = calls
        return api

    def files(self):
        jar = os.path.abspath(__file__)  # содержимое не важно
        return [(jar, 'cc-gui-tweaks.jar', 'application/java-archive'), (jar, 'updatePlugins.xml', 'application/xml')]

    def test_release_steps_order(self):
        api = self.make_api()
        url = build.publish('1.0.1', 'abc123', self.files(), 'tok', api)
        self.assertEqual(url, 'https://github.com/Uximy/cc-gui-tweaks/releases/tag/v1.0.1')
        methods = [(m, u) for m, u, _ in api.calls]
        self.assertEqual(methods[0], ('POST', 'https://api.github.com/repos/Uximy/cc-gui-tweaks/releases'))
        first = json.loads(api.calls[0][2])
        self.assertTrue(first['draft'])
        self.assertEqual(first['tag_name'], 'v1.0.1')
        self.assertEqual(first['target_commitish'], 'abc123')
        self.assertEqual(methods[1], ('POST', 'https://uploads.github.com/repos/Uximy/cc-gui-tweaks/releases/7/assets?name=cc-gui-tweaks.jar'))
        self.assertEqual(methods[2], ('POST', 'https://uploads.github.com/repos/Uximy/cc-gui-tweaks/releases/7/assets?name=updatePlugins.xml'))
        self.assertEqual(methods[3], ('PATCH', 'https://api.github.com/repos/Uximy/cc-gui-tweaks/releases/7'))
        self.assertFalse(json.loads(api.calls[3][2])['draft'])
        self.assertEqual(len(methods), 4)

    def test_release_failure_deletes_draft(self):
        api = self.make_api(fail_on_upload='updatePlugins.xml')
        with self.assertRaises(OSError):
            build.publish('1.0.1', 'abc123', self.files(), 'tok', api)
        self.assertEqual(api.calls[-1][:2], ('DELETE', 'https://api.github.com/repos/Uximy/cc-gui-tweaks/releases/7'))
        self.assertNotIn('PATCH', [m for m, _, _ in api.calls])


if __name__ == '__main__':
    unittest.main()
