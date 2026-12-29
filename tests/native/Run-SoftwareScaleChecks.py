"""Link the RAM regression against the candidate's objects; never run Sunshine main."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess


def sha(path):
    return hashlib.sha256(path.read_bytes()).hexdigest().upper()


def encode_declarations(src):
    # The handoff type is private to video.cpp. Both builds must agree on its definition.
    video = (src / 'video.cpp').read_text()
    start = video.index('  class capture_display_t {')
    handoff = video[start:video.index('\n  };', start) + 5]
    start = video.index('  encode_e encode_run(')
    signature = video[start:video.index(') {', start) + 1]
    return ('#include <condition_variable>\nnamespace video {\n  using encode_e = platf::capture_e;\n'
            + handoff + '\n' + signature + ';\n}\n')


def main():
    args = argparse.ArgumentParser()
    args.add_argument('root', type=Path, help='Native workspace containing cmake-build-display-target and msys64')
    args.add_argument('version', help='Candidate directory, e.g. pinned11')
    args.add_argument('output', type=Path)
    args.add_argument('--zlib', type=Path, required=True)
    args.add_argument('--control', help='Optional pre-change build for a red run with the same main object')
    args.add_argument('--rounds', type=int, default=2)
    args.add_argument('--build-encode', action='store_true', help='Only build offline x264 probes for separate runs')
    opt = args.parse_args()
    root = opt.root.resolve()
    out = opt.output.resolve()
    out.mkdir()
    work = root / 'cmake-build-display-target'
    tools = root / 'msys64/ucrt64/bin'
    env = dict(os.environ, PATH=str(tools) + os.pathsep + os.environ['PATH'], TEMP=str(out), TMP=str(out))
    exe = str(tools / 'c++.exe')
    src = root / ('source-' + opt.version) / 'src'
    stage = 'Encode' if opt.build_encode else 'Scale'
    test = Path(__file__).with_name('Software' + stage + 'Checks.cpp')
    prefix, sep, _ = (src / 'main.cpp').read_text().partition('int main(int argc, char *argv[]) {')
    if not sep or 'Run the main application' not in prefix or ' ' in str(out):
        raise ValueError('Expected Sunshine main and a new output path without spaces')
    if opt.build_encode:
        declarations = encode_declarations(src)
        if opt.control and declarations != encode_declarations(root / ('source-' + opt.control) / 'src'):
            raise ValueError('Encoder entry points differ')
        prefix += declarations
    source = out / (stage + 'Main.cpp')
    source.write_text(prefix + test.read_text(encoding='utf-8'), encoding='utf-8')
    original = 'CMakeFiles/sunshine.dir/src/main.cpp.obj'
    obj = (out / (stage + 'Main.obj')).as_posix()

    def build(line, label):
        if not line.startswith(exe + ' ') or '&&' in line:
            raise ValueError('Expected one compiler command')
        (out / (label + '.txt')).write_text(line)
        with (out / (label + '.log')).open('wb') as log:
            proc = subprocess.run(line, executable=exe, cwd=work, env=env, stdout=log, stderr=subprocess.STDOUT)
        if proc.returncode:
            raise RuntimeError((out / (label + '.log')).read_text(errors='replace')[-2500:])

    db = json.loads(subprocess.check_output([tools / 'ninja.exe', '-t', 'compdb', '-x'], cwd=work, env=env))
    cmd = next(row['command'] for row in db if row['output'] == original)
    cmd = cmd.replace('/source-candidate', '/source-' + opt.version)
    cmd = cmd.replace(original, obj).replace(original.replace('/', '\\'), obj)
    old_main = (src / 'main.cpp').as_posix()
    if not cmd.endswith(old_main) or cmd.count(obj) != 3:
        raise ValueError('Unexpected Ninja command layout')
    build(cmd[:-len(old_main)] + source.as_posix() + ' -iquote ' + src.as_posix(), 'compile')
    shutil.copyfile(opt.zlib, out / 'zlib1.dll')
    meta = {'test': sha(test), 'object': sha(Path(obj)), 'zlib': sha(out / 'zlib1.dll')}
    for ver in filter(None, [opt.control, opt.version]):
        candidate = root / ver
        info = json.loads((candidate / 'build.json').read_text())
        if info['code'] or info['binarySha256'] != sha(candidate / 'sunshine.exe'):
            raise ValueError('Unverified build: ' + ver)
        for entry in info['changes']:
            if sha(root / ('source-' + ver) / entry['path']) != entry['sha256']:
                raise ValueError('Source changed: ' + entry['path'])
        probe = out / (ver + '-' + stage.lower() + '.exe')
        link = (candidate / 'link.command.txt').read_text()
        link = link.replace(original, obj).replace((candidate / 'sunshine.exe').as_posix(), probe.as_posix())
        link = link.replace((candidate / 'libsunshine.dll.a').as_posix(), (out / (ver + '.dll.a')).as_posix())
        if link.count(obj) != 1 or ' -o ' + probe.as_posix() not in link or 'libsunshine.dll.a' in link:
            raise ValueError('Unexpected link layout')
        if opt.build_encode:
            # No mouse accessibility changes, even on headless guests.
            build(link + ' -Wl,--wrap=_ZN5platf17enable_mouse_keysEv,--wrap=avcodec_send_frame', ver)
            meta[ver] = {'exe': sha(probe), 'build': info['binarySha256'], 'patch': info['patchSha256'],
                         'objects': {f.name: sha(f) for f in sorted(candidate.glob('*.cpp.obj'))}}
            (out / 'build-encode.json').write_text(json.dumps(meta, indent=2))
            continue
        wrappers = ['av_image_copy', 'av_frame_ref', 'av_buffer_allocz', 'av_buffer_ref', 'sws_scale_frame']
        build(link + ' -Wl,' + ','.join('--wrap=' + f for f in wrappers), ver)
        result = subprocess.run([probe, str(opt.rounds)], cwd=out, capture_output=True, timeout=240)
        (out / (ver + '.csv')).write_bytes(result.stdout)
        (out / (ver + '.stderr')).write_bytes(result.stderr)
        meta[ver] = {'exe': sha(probe), 'build': info['binarySha256'], 'patch': info['patchSha256'],
                     'exit': result.returncode, 'log': sha(out / (ver + '.csv'))}
        (out / 'results.json').write_text(json.dumps(meta, indent=2))
        print(ver, result.returncode, result.stderr[-250:], flush=True)
        if ver == opt.control:
            if result.returncode != 1 or b'FAIL: one source ref and no RAM deep copy' not in result.stderr:
                raise RuntimeError('Control did not reproduce full-frame copy')
        elif result.returncode or not result.stdout.strip().endswith(b'PASS'):
            raise RuntimeError('Scale regression failed')


if __name__ == '__main__':
    main()
