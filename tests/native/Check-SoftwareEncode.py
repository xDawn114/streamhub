"""Validate probe output offline. FFmpeg decodes after all timing runs have finished."""
import argparse
import csv
import hashlib
import json
import math
from pathlib import Path
from statistics import median
import subprocess
import tempfile


def require(condition, message):
    if not condition:
        raise ValueError(message)


def sha(file):
    return hashlib.sha256(file.read_bytes()).hexdigest().upper()


def p95(values):
    return sorted(values)[math.ceil(.95 * len(values)) - 1]


def decode(stream, rows):
    # Sample a uniform horizontal scanline through the moving window (no title or text).
    with tempfile.TemporaryDirectory() as out:
        line = Path(out) / 'line.y'
        cmd = ['ffmpeg', '-nostdin', '-v', 'error', '-xerror', '-threads', '2', '-i', str(stream),
               '-map', '0:v', '-f', 'framehash', '-hash', 'sha256', '-',
               '-map', '0:v', '-vf', 'extractplanes=y,crop=2258:1:0:320', '-f', 'rawvideo', str(line)]
        result = subprocess.check_output(cmd, text=True, timeout=120)
        data = line.read_bytes()
    require('#dimensions 0: 2258x1360' in result, 'unexpected size')
    hashes = [s.split(',')[-1].strip() for s in result.splitlines() if not s.startswith('#')]
    require(len(hashes) == len(rows) and len(data) == len(rows) * 2258, 'incomplete decode')
    mask = bytes(1 if y > 160 else 0 for y in range(256))
    last = -1
    for index, row in enumerate(rows):
        if row['input'] >= 0:
            last = row['input']
        expected = 100 + 96 * abs(last % 22 - 11)
        pixels = data[2258 * index:2258 * (index + 1)].translate(mask)
        left, right = pixels.find(b'\1'), pixels.rfind(b'\1')
        require(abs(left - expected) <= 2 and abs(right - expected - 919) <= 2 and pixels.count(1) >= 916,
                f'{stream} packet {index + 1}: expected {expected}, got {left}..{right}')
    return hashes


def measure(items):
    delays = [t for run in items for t in run['delays']]
    late = [t for run in items for t in run['late']]
    sent = sum(run['sent'] for run in items)
    wall = sum(run['wall'] for run in items)
    cpu = sum(run['cpu'] for run in items)
    return dict(sent=sent, unique=len(delays), overwritten=sent - len(delays),
                repeats=sum(run['repeats'] for run in items), decoded=sum(run['decoded'] for run in items),
                median_ms=median(delays) / 1000, p95_ms=p95(delays) / 1000, max_ms=max(delays) / 1000,
                over_16ms67=sum(x * 60 > 1000000 for x in delays), feed_late_p95_ms=p95(late) / 1000,
                feed_late_max_ms=max(late) / 1000, reported_cpu_ms_per_unique=round(cpu / 1000 / len(delays), 4),
                fps_including_drain=round(len(delays) * 1000000 / wall, 3))


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('folder', type=Path)
    parser.add_argument('output', type=Path)
    args = parser.parse_args()
    root = args.folder
    args.output.mkdir()
    system = json.loads((root / 'machine.json').read_text(encoding='utf-8-sig'))
    runs = [json.loads(s) for s in (root / 'runs.jsonl').read_text(encoding='utf-8-sig').splitlines()]
    versions = ['pinned10', 'pinned11']
    expected = [f'{mode}-{i}-{v}' for mode in ['verify', 'serial', 'paced']
                for i in range(1, 1 + (1 if mode == 'verify' else system['rounds']))
                for v in (versions if i % 2 else versions[::-1])]
    require([r['label'] for r in runs] == expected, 'missing, duplicate or out-of-order runs')
    results = dict(machine=system, build=sha(root / 'build-encode.json'),
                   ffmpeg=subprocess.check_output(['ffmpeg', '-version'], text=True).splitlines()[0], runs={})
    groups = {}
    before, after = {}, {}
    for run in runs:
        key = run['label']
        mode, _, ver = key.split('-')
        stream = root / (key + '.h264')
        require(run['code'] == 0 and sha(stream) == run['stream'], key + ' stream integrity')
        warmup, count, cpu, wall = map(int, (root / (key + '.txt')).read_text().split())
        require(warmup == 16 and count == (44 if mode == 'verify' else system['frames']), 'wrong duration')
        feed = list(map(int, (root / (key + '.feed')).read_text().split()))
        require(len(feed) == count and feed == sorted(set(feed)), 'invalid feed')
        with (root / (key + '.csv')).open(newline='') as f:
            rows = [{k: int(v) for k, v in row.items()} for row in csv.DictReader(f)]
        require([r['index'] for r in rows] == list(range(1, len(rows) + 1)), 'packet gap')
        require(rows[0]['idr'] and rows[0]['input'] == 0 and rows[-1]['input'] == warmup + count - 1, 'endpoints')
        require(stream.stat().st_size == sum(r['bytes'] for r in rows), 'truncated H264')
        inputs = [r['input'] for r in rows if r['input'] >= 0]
        require(inputs == sorted(set(inputs)) and inputs[:warmup] == list(range(warmup)), 'stale timestamps')
        require(mode == 'paced' or len(inputs) == count + warmup, 'serial input missing')
        samples = [r for r in rows if r['input'] >= warmup]
        require(all(r['submit_us'] == feed[r['input'] - warmup] for r in samples), 'unmatched timestamps')
        delays = [r['receive_us'] - r['submit_us'] for r in samples]
        require(min(delays) > 0 and samples[-1]['receive_us'] == wall, 'invalid clock')
        late = [t - i * 1000000 // 60 for i, t in enumerate(feed)] if mode == 'paced' else [0]
        hashes = decode(stream, rows)
        if mode == 'verify':
            raw = (root / (key + '.yuvsha')).read_bytes()
            require(len(raw) == 32 * len(rows), 'missing input digest')
            before[ver] = [raw[i:i+32].hex() for i in range(0, len(raw), 32)]
            after[ver] = hashes
            require(len(set(before[ver])) == 12 and len(rows) == len(inputs), 'position set or repeats')
        info = dict(delays=delays, late=late, sent=count, cpu=cpu, wall=wall,
                    repeats=len(rows)-len(inputs), decoded=len(rows))
        results['runs'][key] = dict(measure([info]), stream=run['stream'],
                                    frame_hash_list=hashlib.sha256(''.join(hashes).encode()).hexdigest(),
                                    first_ms=(rows[0]['receive_us']-rows[0]['submit_us'])/1000)
        if mode != 'verify':
            groups.setdefault(mode + '-' + ver, []).append(info)
    require(before['pinned10'] == before['pinned11'], 'converted YUV differs at x264 boundary')
    results['verify'] = dict(yuv_identical=len(before['pinned10']), positions=12,
                             decoded_identical=sum(a == b for a, b in zip(after['pinned10'], after['pinned11'])))
    results['groups'] = {key: measure(items) for key, items in groups.items()}
    for name, value in [('summary', results), ('verify-hashes', dict(yuv=before, decoded=after))]:
        (args.output / (name + '.json')).write_text(json.dumps(value, indent=2, ensure_ascii=False), encoding='utf-8')
    print(json.dumps(results['groups'], indent=2), results['verify'])


if __name__ == '__main__':
    main()
