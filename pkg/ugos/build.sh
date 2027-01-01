#!/bin/sh
# Usage: pkg/ugos/build.sh ARCH BUILD NATIVE_BINARY SHA256 NEW_PROJECT_DIR [WEB_DIST]
set -eu
export LC_ALL=C
umask 022
fail() { echo "$*" >&2; exit 1; }
[ $# -ge 5 ] && [ $# -le 6 ] || fail 'Expected ARCH BUILD NATIVE_BINARY SHA256 NEW_PROJECT_DIR [WEB_DIST]'
here=$(CDPATH='' cd "$(dirname "$0")" && pwd)
arch=$1 build=$2 binary=$3 stage=$5 web=${6:-$here/../../web/dist}
case "$arch" in
    amd64) triplet=x86_64-linux-gnu; machine=3e00; loader=ld-linux-x86-64.so.2 ;;
    arm64) triplet=aarch64-linux-gnu; machine=b700; loader=ld-linux-aarch64.so.1 ;;
    *) fail 'Expected amd64 or arm64' ;;
esac
case "$build" in ''|*[!0-9]*) fail 'Expected numeric build number' ;; esac
[ "$build" -gt 0 ] && [ "$build" -le 9999 ] || fail 'Invalid build number'
check() {
    if command -v sha256sum >/dev/null; then sum=$(sha256sum < "$1"); else sum=$(shasum -a 256 < "$1"); fi
    [ "${sum%% *}" = "$2" ] || fail "SHA-256 mismatch for $1"
}
check "$binary" "$4"
header=$(od -An -tx1 -N20 "$binary" | tr -d '[:space:]')
case "$header" in 7f454c460201*0[23]00"$machine") ;; *) fail "Expected Linux $arch Native Image" ;; esac
[ "$(grep -c '<head>' "$web/index.html")" = 1 ] && ! grep -q 'xas-host' "$web/index.html" || fail 'Expected an unmodified web entry'
grep -q 'getThirdToken' "$web"/assets/*.js || fail 'Missing UGOS web support'
mkdir "$stage"
common=$stage/rootfs_common
root=$stage/rootfs_$arch
cache=${XAS_UGOS_CACHE:-$stage/../ugos-cache}
mkdir -p "$common/www" "$root/bin" "$root/lib" "$root/perl" "$root/locale" "$root/licenses" "$cache"
sed "s/^support_arch:.*/support_arch: [$arch]/" "$here/project.yaml" > "$stage/project.yaml"
cp "$here/../fnos/template/ICON_256.PNG" "$common/icon.png"
cp "$here/../../LICENSE" "$common/LICENSE"
cp -R "$web/." "$common/www/"
sed 's|<head>|<head><meta name="xas-host" content="ugos">|' "$web/index.html" > "$common/www/index.html"
cp "$binary" "$root/bin/XiaomiAlbumSyncer"
cp "$here/xas" "$here/exiftool" "$root/bin/"
cp "$here/sources.sha256" "$root/licenses/"

# Extract only pinned inputs. Keep the cache and intermediate files out of the package.
tmp=$(mktemp -d "${TMPDIR:-/tmp}/xas-ugos.XXXXXXXX")
trap 'rm -rf "$tmp"' EXIT
while read -r digest url; do
    case "$digest" in ''|'#'*) continue ;; esac
    case "$url" in *_"$arch".deb|*_all.deb|*/base-files_*|*/gcc-12-base_*|*.tar.gz) ;; *) continue ;; esac
    archive=$cache/${url##*/}
    if [ ! -f "$archive" ]; then
        curl -q -fsSL --proto '=https' --proto-redir '=https' --retry 3 "$url" -o "$tmp/download"
        check "$tmp/download" "$digest"
        mv "$tmp/download" "$archive"
    fi
    check "$archive" "$digest"
    case "$url" in
        *.deb) bsdtar -xOf "$archive" data.tar.xz > "$tmp/data.tar.xz"
               bsdtar -xf "$tmp/data.tar.xz" -C "$tmp" ;;
        *.tar.gz) bsdtar -xf "$archive" -C "$tmp" ;;
    esac
done < "$here/sources.sha256"

lib=$tmp/usr/lib/$triplet
cp "$tmp/bin/busybox" "$tmp/usr/bin/perl" "$root/bin/"
cp "$tmp/lib/$triplet/$loader" "$root/lib/loader"
for name in libc.so.6 libm.so.6 libdl.so.2 libpthread.so.0 libresolv.so.2 librt.so.1 libutil.so.1 libcrypt.so.1 libbz2.so.1.0 libz.so.1 libgcc_s.so.1 libperl.so.5.36 libdb-5.3.so libgdbm.so.6 libgdbm_compat.so.4; do
    src=$tmp/lib/$triplet/$name
    [ -f "$src" ] || src=$lib/$name
    cp -L "$src" "$root/lib/$name"
done
cp -R "$lib/perl-base" "$root/perl/base"
cp -R "$lib/perl/5.36.0" "$root/perl/arch"
cp -R "$tmp/usr/share/perl/5.36.0" "$root/perl/share"
cp -R "$tmp/usr/lib/locale/C.utf8" "$root/locale/C.UTF-8"
mkdir "$root/tool"
cp -R "$tmp"/exiftool-*/exiftool "$tmp"/exiftool-*/lib "$root/tool/"
cp "$tmp"/exiftool-*/LICENSE "$root/licenses/ExifTool"
cp -RL "$tmp/usr/share/common-licenses" "$root/licenses/"
for file in "$tmp"/usr/share/doc/*/copyright; do
    dir=${file%/*}
    cp "$file" "$root/licenses/${dir##*/}"
done
[ -s "$root/licenses/busybox-static" ] && [ -s "$root/licenses/gcc-12-base" ] || fail 'Missing licenses'
[ -z "$(find "$common" "$root" -type l -print)" ] || fail 'Unexpected symlink'
find "$common" "$root" -type d -exec chmod 755 {} +
find "$common" "$root" -type f -exec chmod 644 {} +
chmod 755 "$root"/bin/* "$root/lib/loader"
check "$root/bin/XiaomiAlbumSyncer" "$4"
[ "${STAGE_ONLY:-0}" = 1 ] && exit 0
cd "$stage"
ugcli check
ugcli pack --arch "$arch" --build "$build"
