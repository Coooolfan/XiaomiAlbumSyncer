#!/usr/bin/env python3
"""Build relocatable Linux ExifTool trees under workspace .build/exif/ (Python 3.9+, curl, Go 1.26.x)."""

import argparse
from concurrent.futures import ThreadPoolExecutor
from contextlib import contextmanager
import hashlib
import io
import os
from pathlib import Path
import shutil
import subprocess
import tarfile
import tempfile


WORKSPACE = Path(__file__).resolve().parents[3]
BUILD = WORKSPACE / '.build/exif'
DEBIAN = 'https://deb.debian.org/'
EXIF_VERSION = '13.71'
EXIF_URL = f'https://github.com/exiftool/exiftool/archive/refs/tags/{EXIF_VERSION}.tar.gz'
EXIF_SHA256 = '271030b6882de268b7a6b45d62289b549b1560bb2803df135c421b78f62856c7'
TRIPLETS = {'amd64': 'x86_64-linux-gnu', 'arm64': 'aarch64-linux-gnu'}
LOADERS = {'amd64': 'ld-linux-x86-64.so.2', 'arm64': 'ld-linux-aarch64.so.1'}

# Binary archive paths and SHA256 from Debian 12 bookworm and bookworm-security Packages.
# An identical pair of digests identifies an architecture-independent Debian package.
PACKAGES = {
    'perl-base': ('debian-security/pool/updates/main/p/perl/perl-base_5.36.0-7+deb12u4_{arch}.deb',
                  'd7d1943aec9597629bf73075efcc5ef6dc9bda96d78e80d843156ecd448478b8',
                  '03d979b849a1a0a8955eee28b988dbc25a407fd3a0581df5c94e6ae7bcc01ddf'),
    'libperl5.36': ('debian-security/pool/updates/main/p/perl/libperl5.36_5.36.0-7+deb12u4_{arch}.deb',
                    'ed8480b621ad574c25aea30d36194d0133ea74093756ecbe3dff157d0510ef7f',
                    '35013c8ce9c319abd608d27719d71ff5d2090002e5a424708df26c11d18bffb3'),
    'perl-modules-5.36': ('debian-security/pool/updates/main/p/perl/perl-modules-5.36_5.36.0-7+deb12u4_all.deb',
                         '3ed38ffa8320e9bf7597cefa01b6a6ace4a08ccc77cdfd15ef7d8b711dea7166',
                         '3ed38ffa8320e9bf7597cefa01b6a6ace4a08ccc77cdfd15ef7d8b711dea7166'),
    'libc6': ('debian-security/pool/updates/main/g/glibc/libc6_2.36-9+deb12u15_{arch}.deb',
              '292f3899f35d62b04d97a519d099ed474bcf8208b4c2a367a80ed577810c2064',
              'dff0a62dbb82a2ddb37dfd8e5726e283aa69c8fae4863effb06256a3989d154d'),
    'libc-bin': ('debian-security/pool/updates/main/g/glibc/libc-bin_2.36-9+deb12u15_{arch}.deb',
                 '3459e7cff90df2252857d38839cd19260b770e92dacca5696a8be4833a726a5f',
                 'd3791b6e1a392ec4599093eaa97a6c6adcfefb2016d63bd620327bf3aab089f4'),
    'libcrypt1': ('debian/pool/main/libx/libxcrypt/libcrypt1_4.4.33-2_{arch}.deb',
                  'f5f60a5cdfd4e4eaa9438ade5078a57741a7a78d659fcb0c701204f523e8bd29',
                  'eea0ad76ea5eb507127fea0c291622ea4ecdbb71c4b9a8ed9c76ae33fc1a0127'),
    'libbz2-1.0': ('debian/pool/main/b/bzip2/libbz2-1.0_1.0.8-5+b1_{arch}.deb',
                   '54149da3f44b22d523b26b692033b84503d822cc5122fed606ea69cc83ca5aeb',
                   'd3a96ece03326498b39ff093a76800dfcbcb1d4049d6ae6e9f6fa1aa7a590ad6'),
    'libdb5.3': ('debian/pool/main/d/db5.3/libdb5.3_5.3.28+dfsg2-1_{arch}.deb',
                 '7dc5127b8dd0da80e992ba594954c005ae4359d839a24eb65d0d8129b5235c84',
                 '344367608d622298a3d916f4cee3dc3173286f3b21f8f497ab21e7178ba930f9'),
    'libgdbm-compat4': ('debian/pool/main/g/gdbm/libgdbm-compat4_1.23-3_{arch}.deb',
                       '4af36a590b68d415a78d9238b932b6a4579f515ec8a8016597498acff5b515a4',
                       'acc13a12acbf3b17dbacc77e3c22c6c273a552150cd50fdc9bd70cdb5169af73'),
    'libgdbm6': ('debian/pool/main/g/gdbm/libgdbm6_1.23-3_{arch}.deb',
                 '95fe4a1336532450e67bd067892f46eaa484139919ea8d067a9ffcbf5a4bf883',
                 '3c704feaf89c5f2709a76b84126ac8affe4ddff69dc0b91af0ca9910c7e75714'),
    'zlib1g': ('debian-security/pool/updates/main/z/zlib/zlib1g_1.2.13.dfsg-1+deb12u1_{arch}.deb',
               'ad9f1ea0537a32c9eaecc619563a9db596a5dee33afce8393b1083f22d301e1d',
               '61477d8059daf1765683a73099cc17941e1970acb520fd238646dedf99eb16f6'),
    'libgcc-s1': ('debian/pool/main/g/gcc-12/libgcc-s1_12.2.0-14+deb12u1_{arch}.deb',
                  '3016e62cb4b7cd8038822870601f5ed131befe942774d0f745622cc77d8a88f7',
                  '576926b283613db80168ddf76380a3bd877602778cf0d226caa7bfbfa71eacf3'),
    'gcc-12-base': ('debian/pool/main/g/gcc-12/gcc-12-base_12.2.0-14+deb12u1_arm64.deb',
                    '674cf6cba6d432bd200c45fe866c1652c7a53523cc2e7a613e05bc4abf7b5440',
                    '674cf6cba6d432bd200c45fe866c1652c7a53523cc2e7a613e05bc4abf7b5440'),
    'base-files': ('debian/pool/main/b/base-files/base-files_12.4+deb12u15_arm64.deb',
                   'b1272fbdc197f7d5bd22c05b741a03840f8bec66ca68c8d797f567ff2c99d42d',
                   'b1272fbdc197f7d5bd22c05b741a03840f8bec66ca68c8d797f567ff2c99d42d'),
}
SOURCE_DESCRIPTORS = (
    'debian-security/pool/updates/main/p/perl/perl_5.36.0-7+deb12u4.dsc',
    'debian-security/pool/updates/main/g/glibc/glibc_2.36-9+deb12u15.dsc',
    'debian/pool/main/libx/libxcrypt/libxcrypt_4.4.33-2.dsc',
    'debian/pool/main/b/bzip2/bzip2_1.0.8-5.dsc',
    'debian/pool/main/d/db5.3/db5.3_5.3.28+dfsg2-1.dsc',
    'debian/pool/main/g/gdbm/gdbm_1.23-3.dsc',
    'debian-security/pool/updates/main/z/zlib/zlib_1.2.13.dfsg-1+deb12u1.dsc',
    'debian/pool/main/g/gcc-12/gcc-12_12.2.0-14+deb12u1.dsc',
    'debian/pool/main/b/base-files/base-files_12.4+deb12u15.dsc',
)
LIBRARIES = {
    'libc6': ('libc.so.6', 'libm.so.6', 'libdl.so.2', 'libpthread.so.0',
              'libresolv.so.2', 'librt.so.1', 'libutil.so.1'),
    'libcrypt1': ('libcrypt.so.1',),
    'libbz2-1.0': ('libbz2.so.1.0',),
    'libdb5.3': ('libdb-5.3.so',),
    'libgdbm-compat4': ('libgdbm_compat.so.4',),
    'libgdbm6': ('libgdbm.so.6',),
    'zlib1g': ('libz.so.1',),
    'libgcc-s1': ('libgcc_s.so.1',),
    'libperl5.36': ('libperl.so.5.36',),
}

LAUNCHER = r'''
package main

import (
    "fmt"
    "os"
    "path/filepath"
    "strings"
    "syscall"
)

var loaderName string

func run() error {
    // UGOS may expose the JVM loader at /proc/self/exe even in a child process.
    install := os.Getenv("UGAPP_INSTALL_DIR")
    var root string
    if filepath.IsAbs(install) {
        root = filepath.Join(install, "exif")
    } else {
        executable, err := os.Executable()
        if err != nil {
            return err
        }
        root = filepath.Dir(executable)
    }
    runtime := filepath.Join(root, "runtime")
    lib := filepath.Join(runtime, "lib")
    loader := filepath.Join(lib, loaderName)
    modules := filepath.Join(runtime, "perl")
    args := []string{loader, "--inhibit-cache", "--library-path", lib,
        filepath.Join(runtime, "bin", "perl"), filepath.Join(root, "tool", "exiftool")}
    env := make([]string, 0, len(os.Environ())+2)
    for _, entry := range os.Environ() {
        name, _, _ := strings.Cut(entry, "=")
        switch name {
        case "PERL5LIB", "PERLLIB", "PERL5OPT", "PERLIO", "PERL_UNICODE", "LC_ALL", "GLIBC_TUNABLES", "GCONV_PATH", "LOCPATH":
            continue
        }
        if !strings.HasPrefix(name, "LD_") {
            env = append(env, entry)
        }
    }
    env = append(env, "LC_ALL=C", "PERL5LIB="+strings.Join([]string{
        filepath.Join(modules, "arch"), filepath.Join(modules, "share"), filepath.Join(modules, "base"),
    }, string(os.PathListSeparator)))
    return syscall.Exec(loader, append(args, os.Args[1:]...), env)
}

func main() {
    if err := run(); err != nil {
        fmt.Fprintln(os.Stderr, "exiftool:", err)
        os.Exit(126)
    }
}
'''


def sha256(path):
    digest = hashlib.sha256()
    with path.open('rb') as stream:
        for block in iter(lambda: stream.read(1024 * 1024), b''):
            digest.update(block)
    return digest.hexdigest()


def download(url, expected):
    cached = BUILD / 'cache' / url.rsplit('/', 1)[-1]
    if cached.is_file() and sha256(cached) == expected:
        return cached
    with tempfile.TemporaryDirectory(prefix='download-', dir=BUILD / 'tmp') as scratch:
        pending = Path(scratch) / cached.name
        subprocess.run(['curl', '-fsSL', '--retry', '2', '--connect-timeout', '15',
                        '-o', str(pending), url], check=True)
        actual = sha256(pending)
        if actual != expected:
            raise ValueError(f'SHA256 mismatch for {url}: expected {expected}, got {actual}')
        pending.replace(cached)
    return cached


@contextmanager
def deb_data(path):
    with path.open('rb') as source:
        if source.read(8) != b'!<arch>\n':
            raise ValueError(f'Invalid Debian package: {path}')
        while header := source.read(60):
            name = header[:16].decode('ascii').strip().rstrip('/')
            size = int(header[48:58])
            if name.startswith('data.tar'):
                with tarfile.open(fileobj=io.BytesIO(source.read(size)), mode='r:*') as archive:
                    yield archive
                return
            source.seek(size + size % 2, os.SEEK_CUR)
    raise ValueError(f'Missing data.tar in {path}')


def copy_member(archive, member, dest):
    dest.parent.mkdir(parents=True, exist_ok=True)
    with archive.extractfile(member) as source, dest.open('wb') as target:
        shutil.copyfileobj(source, target)
    dest.chmod(0o755 if member.mode & 0o111 else 0o644)


def copy_file(archive, source, dest):
    copy_member(archive, archive.getmember(source), dest)


def copy_subtree(archive, source, dest):
    members = [member for member in archive if member.name.startswith(source + '/')
               and (member.isfile() or member.issym() or member.islnk())]
    if not members:
        raise ValueError(f'Missing files under {source}')
    for member in members:
        relative = Path(member.name[len(source) + 1:])
        if relative.is_absolute() or '..' in relative.parts:
            raise ValueError(f'Invalid member path: {member.name}')
        copy_member(archive, member, dest / relative)


def install_debian(dest, arch, packages):
    triplet = TRIPLETS[arch]
    runtime = dest / 'runtime'
    copyright_dir = dest / 'licenses' / 'debian'
    module_trees = {
        'perl-base': (f'./usr/lib/{triplet}/perl-base', 'base'),
        'libperl5.36': (f'./usr/lib/{triplet}/perl/5.36.0', 'arch'),
        'perl-modules-5.36': ('./usr/share/perl/5.36.0', 'share'),
    }
    for package, path in packages.items():
        with deb_data(path) as archive:
            if package != 'libgcc-s1':  # Its Debian copyright directory links to gcc-12-base.
                copy_file(archive, f'./usr/share/doc/{package}/copyright', copyright_dir / f'{package}.txt')
            if package in module_trees:
                source, namespace = module_trees[package]
                copy_subtree(archive, source, runtime / 'perl' / namespace)
            if package == 'perl-base':
                copy_file(archive, './usr/bin/perl', runtime / 'bin' / 'perl')
            if package == 'libc-bin':
                copy_subtree(archive, './usr/lib/locale/C.utf8', runtime / 'locale' / 'C.UTF-8')
            if package == 'base-files':
                copy_subtree(archive, './usr/share/common-licenses', copyright_dir / 'common-licenses')
            libraries = LIBRARIES.get(package, ())
            if package == 'libc6':
                libraries += (LOADERS[arch],)
            members = {member.name: member for member in archive}
            for library in libraries:
                for prefix in ('./lib', './usr/lib'):
                    member = members.get(f'{prefix}/{triplet}/{library}')
                    if member is not None:
                        copy_member(archive, member, runtime / 'lib' / library)
                        break
                else:
                    raise ValueError(f'Missing {library} in {path.name}')


def build_arch(go, source, dest, arch, inputs, exif):
    dest.mkdir()
    packages = {name: inputs[url] for name, url, _ in package_inputs(arch)}
    install_debian(dest, arch, packages)
    with tarfile.open(exif, mode='r:gz') as archive:
        prefix = f'exiftool-{EXIF_VERSION}'
        copy_file(archive, f'{prefix}/exiftool', dest / 'tool' / 'exiftool')
        copy_subtree(archive, f'{prefix}/lib', dest / 'tool' / 'lib')
        copy_file(archive, f'{prefix}/LICENSE', dest / 'licenses' / 'ExifTool.txt')
    env = dict(os.environ, GOOS='linux', GOARCH=arch, GOAMD64='v1', GOARM64='v8.0', CGO_ENABLED='0',
               GOTOOLCHAIN='local', GOWORK='off', GOENV='off', GOFLAGS='', GOEXPERIMENT='',
               GOCACHE=str(BUILD / 'go-cache'), GOPATH=str(BUILD / 'go-path'),
               GOMODCACHE=str(BUILD / 'go-mod-cache'), TMPDIR=str(BUILD / 'tmp'))
    env.pop('GOROOT', None)
    subprocess.run([str(go), 'build', '-trimpath', '-buildvcs=false', '-ldflags',
                    f'-s -w -X main.loaderName={LOADERS[arch]}', '-o', str(dest / 'exiftool'), str(source)],
                   cwd=source.parent, env=env, check=True)
    goroot = subprocess.check_output([str(go), 'env', 'GOROOT'], cwd=source.parent, env=env, text=True).strip()
    shutil.copyfile(Path(goroot) / 'LICENSE', dest / 'licenses' / 'Go.txt')
    manifest = [(EXIF_URL, EXIF_SHA256), *((url, digest) for _, url, digest in package_inputs(arch))]
    provenance = ('ExifTool and Debian package inputs (SHA256 and URL)\n\n'
                  + ''.join(f'{digest}  {url}\n' for url, digest in manifest)
                  + '\nDebian corresponding source descriptors and archive locations\n\n'
                  + ''.join(f'{DEBIAN}{path}\n' for path in SOURCE_DESCRIPTORS)
                  + '\nThe Go launcher source is embedded in pkg/ugos/exif.py.\n')
    (dest / 'licenses' / 'SOURCES.txt').write_text(provenance, encoding='utf-8')


def package_inputs(arch):
    for name, (path, amd64_sha, arm64_sha) in PACKAGES.items():
        yield name, DEBIAN + path.format(arch=arch), amd64_sha if arch == 'amd64' else arm64_sha


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--go', type=Path, default=shutil.which('go'), help='Go 1.26.x executable')
    args = parser.parse_args()
    if args.go is None:
        parser.error('Provide Go 1.26.x with --go or PATH')
    go = args.go.resolve(strict=True)
    probe = subprocess.run([go, 'version'], capture_output=True,
                           env={**os.environ, 'GOTOOLCHAIN': 'local', 'GODEBUG': 'tlskyber=0'})
    if probe.returncode:
        parser.error('Go cannot start with UGOS GODEBUG=tlskyber=0. Use Go 1.26.x.')
    for directory in ('cache', 'tmp'):
        (BUILD / directory).mkdir(parents=True, exist_ok=True)
    urls = {url: digest for arch in TRIPLETS for _, url, digest in package_inputs(arch)}
    urls[EXIF_URL] = EXIF_SHA256
    with ThreadPoolExecutor(max_workers=8) as pool:
        paths = pool.map(lambda item: download(*item), urls.items())
        inputs = dict(zip(urls, paths))
    with tempfile.TemporaryDirectory(prefix='build-', dir=BUILD / 'tmp') as scratch:
        scratch = Path(scratch)
        source = scratch / 'main.go'
        source.write_text(LAUNCHER, encoding='utf-8')
        with ThreadPoolExecutor(max_workers=2) as pool:
            jobs = [pool.submit(build_arch, go, source, scratch / arch, arch, inputs, inputs[EXIF_URL])
                    for arch in TRIPLETS]
            for job in jobs:
                job.result()
        for arch in TRIPLETS:
            target = BUILD / arch
            previous = scratch / f'previous-{arch}'
            if target.exists():
                target.rename(previous)
            try:
                (scratch / arch).rename(target)
            except OSError:
                if previous.exists():
                    previous.rename(target)
                raise
            print(target)


if __name__ == '__main__':
    main()
