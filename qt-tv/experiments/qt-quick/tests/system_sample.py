"""Explicit fixture-only resource snapshots; no measurements are taken in frames."""
import argparse
import json
import math
import urllib.request
from pathlib import Path

p = argparse.ArgumentParser(__doc__)
p.add_argument('--url', default='http://127.0.0.1:54213/')
p.add_argument('--output', type=Path, required=True)
p.add_argument('--require-linux', action='store_true')
p.add_argument('--require-gles', action='store_true')
a = p.parse_args()
checks = []


def get(path):
    return json.load(urllib.request.urlopen(a.url.rstrip('/') + '/' + path, timeout=15))


before = get('state?brief=true')
assert str(before['playingId']).startswith('810000000000000'), 'Explicit fixture required'
snapshot = get('system')
system = snapshot['system']
assert isinstance(system['supported'], bool)
assert math.isfinite(snapshot['probe_collect_ms']) and snapshot['probe_collect_ms'] >= 0
checks.append('Snapshot availability and collection cost are explicit')
assert not any(k in snapshot for k in ['frame_spans_ms', 'gui_ticks_ms', 'input_events'])
assert 'system' not in get('state?brief=true')
checks.append('Resource I/O is isolated from ordinary brief and frame observations')
if a.require_linux:
    assert system['supported']
if system['supported']:
    stat = system['process_stat']
    assert int(stat.split(' ', 1)[0]) > 0 and stat.rfind(')') > 0
    fields = stat.rsplit(')', 1)[1].split()
    assert len(fields) >= 22 and int(fields[11]) >= 0 and int(fields[12]) >= 0
    assert system['clock_ticks_per_second'] > 0
    checks.append('Process CPU counters carry their clock-tick scale')
    assert 'VmRSS' in system['process'] and 'MemTotal' in system['memory']
    assert isinstance(system['rollup'], dict) and isinstance(system['thermal'], list)
    cpus = system['cpu_frequency']
    assert len(cpus) <= 64 and len({c['cpu'] for c in cpus}) == len(cpus)
    assert all(0 <= c['cpu'] < 64 and all(c[k] is None or isinstance(c[k], str) for k in ['current_raw', 'maximum_raw', 'limit_raw']) for c in cpus)
    checks.append('Memory and optional hardware values retain their raw units and missing values')
if a.require_gles:
    assert snapshot['graphics_info']['opengl_context'] and snapshot['graphics_info']['is_gles']
    assert snapshot['graphics_info']['renderer'] and snapshot['graphics_info']['version']
assert isinstance(snapshot['graphics_info'], dict)
assert isinstance(snapshot['graphics_info']['render_thread_is_gui'], bool)
assert isinstance(snapshot['graphics_info']['requested_render_loop'], str)
checks.append('Graphics context details are independently observable')
after = get('state?brief=true')
for key in ['section', 'opened', 'focusedId', 'modalDepth']:
    assert before[key] == after[key], (key, before[key], after[key])
checks.append('Read-only snapshots preserve the active interaction scope')
a.output.parent.mkdir(parents=True, exist_ok=True)
a.output.write_text(json.dumps({'checks': checks, 'snapshot': snapshot}, ensure_ascii=False, indent=2))
print('PASS', len(checks), 'system snapshot checks')
