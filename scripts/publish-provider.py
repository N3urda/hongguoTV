#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-only
"""Verify a signed rule package; optionally publish its static GitHub channel."""
import argparse
import base64
import json
from pathlib import Path
import struct
import subprocess
import tempfile
import time

ROOT = Path(__file__).resolve().parents[1]
REPO = 'N3urda/hongguoTV'
BRANCH = 'provider-updates'


def github(path, method='GET', payload=None):
    command = ['gh', 'api', f'repos/{REPO}/{path}', '--method', method]
    if payload is not None:
        command += ['--input', '-']
    for attempt in range(3 if method == 'GET' else 1):
        result = subprocess.run(command, input=json.dumps(payload) if payload is not None else None,
                                text=True, capture_output=True)
        if not result.returncode or 'HTTP 404' in result.stderr:
            break
        if method == 'GET' and attempt < 2:
            time.sleep(attempt + 1)
    if result.returncode:
        if 'HTTP 404' in result.stderr:
            return None
        raise RuntimeError(f'GitHub {method} {path} failed: {result.stderr.strip()}')
    return json.loads(result.stdout) if result.stdout else {}


def content_bytes(entry):
    if entry.get('encoding') == 'base64' and entry.get('content'):
        return base64.b64decode(entry['content'])
    blob = github(f"git/blobs/{entry['sha']}")
    if not blob or blob.get('encoding') != 'base64':
        raise RuntimeError('cannot read published package')
    return base64.b64decode(blob['content'])


def verify(package, openssl):
    if not 92 <= len(package) <= 2 * 1024 * 1024:
        raise ValueError('invalid package size')
    magic, abi, revision = struct.unpack('<8sIQ', package[:20])
    if magic != b'HGPWASM1' or abi != 2 or not 1 <= revision <= 2**63-1 or package[20:24] != b'\0asm':
        raise ValueError('incompatible package header')
    key = bytes.fromhex((ROOT/'rust-core/provider-public-key.txt').read_text().strip())
    if len(key) != 32:
        raise ValueError('invalid project public key')
    with tempfile.TemporaryDirectory() as tmp:
        directory = Path(tmp)
        (directory/'public.der').write_bytes(bytes.fromhex('302a300506032b6570032100')+key)
        (directory/'payload').write_bytes(package[:-64])
        (directory/'signature').write_bytes(package[-64:])
        checked = subprocess.run([openssl, 'pkeyutl', '-verify', '-pubin', '-keyform', 'DER',
            '-inkey', str(directory/'public.der'), '-rawin', '-in', str(directory/'payload'),
            '-sigfile', str(directory/'signature')], capture_output=True)
        if checked.returncode:
            raise ValueError('package signature does not match the project publishing key')
    return revision


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('package', type=Path)
    parser.add_argument('--openssl', default='openssl')
    parser.add_argument('--publish', action='store_true', help='Update GitHub stable.hgp after local acceptance')
    args = parser.parse_args()
    package = args.package.read_bytes()
    revision = verify(package, args.openssl)
    if not args.publish:
        print(f'Verified rule revision {revision}; no remote changes.')
        return
    ref = github(f'git/ref/heads/{BRANCH}')
    content = base64.b64encode(package).decode()
    if ref is None:
        # An independent root commit keeps application source out of the distribution channel.
        blob = github('git/blobs', 'POST', {'content': content, 'encoding': 'base64'})
        tree = github('git/trees', 'POST', {'tree': [{'path': 'stable.hgp', 'mode': '100644',
            'type': 'blob', 'sha': blob['sha']}]})
        commit = github('git/commits', 'POST', {'message': f'Publish playback rules {revision}',
            'tree': tree['sha'], 'parents': []})
        github('git/refs', 'POST', {'ref': f'refs/heads/{BRANCH}', 'sha': commit['sha']})
    else:
        prior = github(f'contents/stable.hgp?ref={BRANCH}')
        payload = {'message': f'Publish playback rules {revision}', 'branch': BRANCH, 'content': content}
        if prior:
            old = content_bytes(prior)
            previous = verify(old, args.openssl)
            if package == old:
                print(f'Rule revision {revision} already published.')
                return
            if revision <= previous:
                raise ValueError(f'revision must exceed published revision {previous}')
            payload['sha'] = prior['sha']  # Server rejects a concurrent change instead of overwriting it.
        github('contents/stable.hgp', 'PUT', payload)
    saved = github(f'contents/stable.hgp?ref={BRANCH}')
    if not saved or content_bytes(saved) != package:
        raise RuntimeError('published content verification failed')
    print(f'Published and verified rule revision {revision}.')


if __name__ == '__main__':
    main()
