#!/usr/bin/env python3
"""Build XAS UPKs with Python 3.12+, JDK 25, Yarn 4, Node 24, Go 1.26.x, curl and Linux ugcli.

Run `python3 pkg/ugos/build.py` in the repository. Use --stage-only on a cross-build
host, then run `ugcli check && ugcli pack --arch all --build 12` on Linux in the
printed directory. The default output parent is ../.build/ relative to the repo.
"""
import argparse
import hashlib
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tarfile
import tempfile
import zipfile

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]
CACHE = ROOT.parent / '.build'
JRES = {
    'amd64': ('x64', '12277af4957cd249dc7aa50017ddde967a826fa48971b2411752fefe48e5ca8b'),
    'arm64': ('aarch64', '164c7293bc17dcd21e56f84778cacfe57501a66c7ad3265b7f9f36c4cd9ec1e0'),
}


def run(args, cwd=ROOT, **env):
    subprocess.run(args, check=True, cwd=cwd, env={**os.environ, **env})


def check_go(go):
    # Some UGOS releases pass this setting before main. Go 1.27 exits with status 2.
    probe = subprocess.run([go, 'version'], capture_output=True, text=True, cwd=ROOT,
                           env={**os.environ, 'GOTOOLCHAIN': 'local', 'GODEBUG': 'tlskyber=0'})
    if probe.returncode:
        raise RuntimeError('Go cannot start with UGOS GODEBUG=tlskyber=0. Use Go 1.26.x for both launchers.')
    return probe.stdout.split()[2]


def check_launcher(go, version, binary):
    info = subprocess.check_output([go, 'version', str(binary)], text=True, cwd=ROOT,
                                   env={**os.environ, 'GOTOOLCHAIN': 'local'})
    if info.strip().rsplit(': ', 1)[-1] != version:
        raise ValueError(f'{binary.name} must be built with {version}. Rebuild pkg/ugos/exif.py with --go {go}.')


def copy_jre(arch, dest):
    cpu, digest = JRES[arch]
    stem = f'zulu25.38.201-ca-jre25.0.5.1-linux_{cpu}'
    archive = CACHE / f'{arch}.tar.gz'
    if not archive.exists():
        url = f'https://cdn.azul.com/zulu/bin/{stem}.tar.gz'
        run(['curl', '-fsSL', '--retry', '3', url, '-o', archive])
    with archive.open('rb') as f:
        if hashlib.file_digest(f, 'sha256').hexdigest() != digest:
            raise ValueError(f'Invalid JRE archive: {archive}')
    with tempfile.TemporaryDirectory(dir=CACHE) as tmp, tarfile.open(archive) as z:
        z.extractall(tmp, filter='data')
        shutil.copytree(Path(tmp) / stem, dest)


def modes(root):
    programs = {'bin/xas', 'jre/lib/jspawnhelper', 'jre/lib/jexec', 'exif/exiftool',
                'exif/tool/exiftool', 'exif/runtime/bin/perl'}
    root.chmod(0o755)
    for f in root.rglob('*'):
        name = f.relative_to(root).as_posix()
        if f.is_symlink():
            raise ValueError(f'Unexpected symlink: {f}')
        executable = (name in programs or name.startswith(('jre/bin/', 'exif/runtime/lib/ld-linux-'))
                      or name.endswith('.sh'))
        f.chmod(0o755 if f.is_dir() or executable else 0o644)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--stage-only', action='store_true', help='Prepare the project without running ugcli')
    parser.add_argument('--reuse', action='store_true', help='Use existing server/build/libs, web/dist and ../.build/exif')
    parser.add_argument('--output', type=Path, help='New project directory (must not already exist)')
    parser.add_argument('--build', type=int, default=12, help='UPK build number')
    args = parser.parse_args()
    if not args.stage_only and not sys.platform.startswith('linux'):
        parser.error('Run ugcli pack on Linux or pass --stage-only')
    go = shutil.which('go')
    if not go:
        parser.error('Install Go 1.26.x and add its bin directory to PATH')
    go_version = check_go(go)
    CACHE.mkdir(parents=True, exist_ok=True)
    version = next(x.split(':', 1)[1].strip() for x in (HERE / 'project.yaml').read_text().splitlines()
                   if x.startswith('version:'))
    if not args.reuse:
        run(['./gradlew', f'-PappVersion={version}', 'clean', 'compileKotlin', 'solonJar', 'test'], ROOT / 'server')
        run(['yarn', 'install', '--immutable'], ROOT / 'web')
        run(['yarn', 'build'], ROOT / 'web')
        run([sys.executable, HERE / 'exif.py', '--go', go])
    for arch in JRES:
        check_launcher(go, go_version, CACHE / 'exif' / arch / 'exiftool')
    jar = ROOT / 'server/build/libs' / f'XiaomiAlbumSyncer-{version}.jar'
    with zipfile.ZipFile(jar) as z:
        z.getinfo('com/coooolfan/xiaomialbumsyncer/platform/ugos/UgosGatewayAuthFilter.class')
        if b'Main-Class: com.coooolfan.xiaomialbumsyncer.App' not in z.read('META-INF/MANIFEST.MF'):
            raise ValueError('Expected an executable server JAR')
    web = ROOT / 'web/dist'
    if not (web / 'index.html').is_file() or not any(b'getThirdToken' in f.read_bytes() for f in web.rglob('*.js')):
        raise ValueError('Build the unified web frontend with UGOS support')
    if args.output:
        stage = args.output.resolve()
        stage.mkdir(parents=True)
    else:
        stage = Path(tempfile.mkdtemp(prefix='ugos-', dir=CACHE))
    stage.chmod(0o755)
    shutil.copyfile(HERE / 'project.yaml', stage / 'project.yaml')
    common = stage / 'rootfs_common'
    (common / 'app').mkdir(parents=True)
    shutil.copyfile(jar, common / 'app/xas.jar')
    javac = str(Path(os.environ['JAVA_HOME']) / 'bin/javac') if os.getenv('JAVA_HOME') else 'javac'
    run([javac, '--release', '25', '-d', common / 'app', HERE / 'JitProbe.java'])
    shutil.copyfile(ROOT / 'pkg/fnos/template/ICON_256.PNG', common / 'icon.png')
    shutil.copyfile(ROOT / 'LICENSE', common / 'LICENSE')
    shutil.copytree(web, common / 'www', ignore=shutil.ignore_patterns('.DS_Store'))
    # The first API call also needs host authentication. Only the UGOS package
    # marks its entry page. The shared JS still verifies the server's platform.
    entry = common / 'www/index.html'
    html = entry.read_text(encoding='utf-8')
    if html.count('<head>') != 1 or 'name="xas-host"' in html:
        raise ValueError('Expected a clean unified web entry page')
    entry.write_text(html.replace('<head>', '<head>\n    <meta name="xas-host" content="ugos">'), encoding='utf-8')
    modes(common)
    for arch in JRES:
        dest = stage / f'rootfs_{arch}'
        (dest / 'bin').mkdir(parents=True)
        run([go, 'build', '-buildvcs=false', '-trimpath', f'-ldflags=-s -w -X main.buildTag={version}.{args.build:04d}', '-o', dest / 'bin/xas', HERE / 'launcher.go'],
            CGO_ENABLED='0', GOARCH=arch, GOOS='linux', GOAMD64='v1', GOARM64='v8.0', GOWORK='off', GOTOOLCHAIN='local')
        check_launcher(go, go_version, dest / 'bin/xas')
        copy_jre(arch, dest / 'jre')
        shutil.copytree(CACHE / 'exif' / arch, dest / 'exif')
        modes(dest)
        locale = dest / 'exif/runtime/locale/C.UTF-8/LC_CTYPE'
        if not locale.is_file() or not locale.stat().st_size:
            raise ValueError('Missing glibc locale data. Rebuild pkg/ugos/exif.py before using --reuse.')
        loader = {'amd64': 'ld-linux-x86-64.so.2', 'arm64': 'ld-linux-aarch64.so.1'}[arch]
        for binary in ['bin/xas', 'jre/bin/java', 'jre/lib/jspawnhelper', 'exif/exiftool', 'exif/runtime/bin/perl',
                       'jre/lib/libjli.so', 'jre/lib/server/libjvm.so', f'exif/runtime/lib/{loader}',
                       'exif/runtime/lib/libc.so.6', 'exif/runtime/lib/libz.so.1']:
            with (dest / binary).open('rb') as f:
                header = f.read(20)
            if header[:6] != b'\x7fELF\x02\x01' or int.from_bytes(header[18:20], 'little') != {'amd64': 62, 'arm64': 183}[arch]:
                raise ValueError(f'Unexpected binary architecture: {dest / binary}')
    print('UGOS project:', stage, flush=True)
    if not args.stage_only:
        run(['ugcli', 'check'], stage)
        run(['ugcli', 'pack', '--arch', 'all', '--build', str(args.build)], stage)
        packages = sorted(p for out in ('build_dir/pkgs/upk', 'build') for p in (stage / out).rglob('*.upk'))
        if len(packages) != len(JRES):
            raise RuntimeError('Expected one UPK per architecture')
        for package in packages:
            with package.open('rb') as f:
                print(hashlib.file_digest(f, 'sha256').hexdigest(), package)


if __name__ == '__main__':
    main()
