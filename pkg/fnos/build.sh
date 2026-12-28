#!/bin/bash
# 构建飞牛 fnOS 原生 FPK 安装包。
# 依赖: bash, curl, tar, python3, shasum/sha256sum；fnpack 会自动下载或用 --fnpack/--cache-dir 指定。
set -euo pipefail

APP_NAME="com.coooolfan.xas"
EXIFTOOL_VERSION="13.71"
EXIFTOOL_URL="https://github.com/exiftool/exiftool/archive/refs/tags/${EXIFTOOL_VERSION}.tar.gz"
EXIFTOOL_SHA256="271030b6882de268b7a6b45d62289b549b1560bb2803df135c421b78f62856c7"
FNPACK_VERSION="1.3.4"
FNPACK_URL_LINUX_AMD64="https://static2.fnnas.com/fnpack/fnpack-${FNPACK_VERSION}-linux-amd64"
FNPACK_SHA256_LINUX_AMD64="f1c8579c161b4dea79cbe193343a32a52b238a77312c73ade7672880408a0269"
FNPACK_URL_DARWIN_ARM64="https://static2.fnnas.com/fnpack/fnpack-${FNPACK_VERSION}-darwin-arm64"
FNPACK_SHA256_DARWIN_ARM64="7ebe7f98fd4ace4be29991a4c5c7637de265740d6f19db2177d351e5ed307e6f"

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

err() {
    printf "error: %s\n" "$1" >&2
}

usage() {
    cat <<EOF
usage: build.sh --version <VERSION> --platform <x86|arm> --binary <PATH> --output <PATH>
                [--key <PATH> --cert <PATH> | --nosign]
                [--fnpack <PATH>] [--cache-dir <DIR>]
EOF
}

VERSION=""
PLATFORM=""
BINARY=""
OUTPUT=""
KEY=""
CERT=""
NOSIGN="false"
FNPACK_BIN=""
CACHE_DIR=""

while [ $# -gt 0 ]; do
    case "$1" in
        --version) VERSION="${2:-}"; shift 2 ;;
        --platform) PLATFORM="${2:-}"; shift 2 ;;
        --binary) BINARY="${2:-}"; shift 2 ;;
        --output) OUTPUT="${2:-}"; shift 2 ;;
        --key) KEY="${2:-}"; shift 2 ;;
        --cert) CERT="${2:-}"; shift 2 ;;
        --nosign) NOSIGN="true"; shift ;;
        --fnpack) FNPACK_BIN="${2:-}"; shift 2 ;;
        --cache-dir) CACHE_DIR="${2:-}"; shift 2 ;;
        -h|--help) usage; exit 0 ;;
        *) err "unknown argument: $1"; usage >&2; exit 2 ;;
    esac
done

[ -n "${VERSION}" ] || { err "--version is required"; exit 2; }
[ "${PLATFORM}" = "x86" ] || [ "${PLATFORM}" = "arm" ] || { err "--platform must be x86 or arm"; exit 2; }
[ -n "${BINARY}" ] && [ -f "${BINARY}" ] || { err "--binary must be an existing file"; exit 2; }
[ -n "${OUTPUT}" ] || { err "--output is required"; exit 2; }

if [ "${NOSIGN}" = "true" ]; then
    if [ -n "${KEY}" ] || [ -n "${CERT}" ]; then
        err "--nosign is mutually exclusive with --key/--cert"
        exit 2
    fi
else
    if [ -z "${KEY}" ] && [ -z "${CERT}" ]; then
        err "signing material required: pass --key and --cert, or use --nosign for local debugging"
        exit 2
    fi
    if [ -z "${KEY}" ] || [ -z "${CERT}" ]; then
        err "--key and --cert must be provided together"
        exit 2
    fi
    [ -s "${KEY}" ] || { err "key file missing or empty: ${KEY}"; exit 2; }
    [ -s "${CERT}" ] || { err "cert file missing or empty: ${CERT}"; exit 2; }
    KEY="$(cd "$(dirname "${KEY}")" && pwd)/$(basename "${KEY}")"
    CERT="$(cd "$(dirname "${CERT}")" && pwd)/$(basename "${CERT}")"
fi

sha256_of() {
    if command -v sha256sum >/dev/null 2>&1; then
        sha256sum "$1" | awk '{print $1}'
    else
        shasum -a 256 "$1" | awk '{print $1}'
    fi
}

verify_sha256() {
    local file="$1" expected="$2"
    local actual
    actual="$(sha256_of "${file}")"
    if [ "${actual}" != "${expected}" ]; then
        err "sha256 mismatch for ${file}: expected ${expected}, got ${actual}"
        return 1
    fi
}

download() {
    curl -fSL --retry 3 -o "$2" "$1"
}

WORK_DIR="$(mktemp -d)"
trap 'rm -rf "${WORK_DIR}"' EXIT

CACHE_DIR="${CACHE_DIR:-${WORK_DIR}/cache}"
mkdir -p "${CACHE_DIR}"

# 获取 fnpack
if [ -z "${FNPACK_BIN}" ]; then
    os="$(uname -s)"
    arch="$(uname -m)"
    if [ "${os}" = "Linux" ] && [ "${arch}" = "x86_64" ]; then
        fnpack_url="${FNPACK_URL_LINUX_AMD64}"
        fnpack_sha="${FNPACK_SHA256_LINUX_AMD64}"
        fnpack_file="${CACHE_DIR}/fnpack-${FNPACK_VERSION}-linux-amd64"
    elif [ "${os}" = "Darwin" ] && [ "${arch}" = "arm64" ]; then
        fnpack_url="${FNPACK_URL_DARWIN_ARM64}"
        fnpack_sha="${FNPACK_SHA256_DARWIN_ARM64}"
        fnpack_file="${CACHE_DIR}/fnpack-${FNPACK_VERSION}-darwin-arm64"
    else
        err "unsupported host for automatic fnpack download: ${os}/${arch}; use --fnpack"
        exit 1
    fi
    if [ ! -f "${fnpack_file}" ]; then
        echo "downloading fnpack from ${fnpack_url}"
        download "${fnpack_url}" "${fnpack_file}"
    fi
    verify_sha256 "${fnpack_file}" "${fnpack_sha}"
    chmod 755 "${fnpack_file}"
    FNPACK_BIN="${fnpack_file}"
fi
if [[ "${FNPACK_BIN}" == */* ]]; then
    [ -f "${FNPACK_BIN}" ] || { err "fnpack binary not found: ${FNPACK_BIN}"; exit 2; }
    FNPACK_BIN="$(cd "$(dirname "${FNPACK_BIN}")" && pwd)/$(basename "${FNPACK_BIN}")"
    [ -x "${FNPACK_BIN}" ] || chmod 755 "${FNPACK_BIN}"
elif ! command -v "${FNPACK_BIN}" >/dev/null 2>&1; then
    err "fnpack command not found: ${FNPACK_BIN}"
    exit 2
fi

# 获取并校验 exiftool 源码包
EXIFTOOL_TARBALL="${CACHE_DIR}/exiftool-${EXIFTOOL_VERSION}.tar.gz"
if [ ! -f "${EXIFTOOL_TARBALL}" ]; then
    echo "downloading exiftool from ${EXIFTOOL_URL}"
    download "${EXIFTOOL_URL}" "${EXIFTOOL_TARBALL}"
fi
verify_sha256 "${EXIFTOOL_TARBALL}" "${EXIFTOOL_SHA256}"

# 组装 stage 目录
STAGE="${WORK_DIR}/stage"
cp -R "${SCRIPT_DIR}/template" "${STAGE}"
find "${STAGE}" -name '.gitkeep' -delete
find "${STAGE}" -name '.DS_Store' -delete

python3 - "${STAGE}/manifest.template" "${STAGE}/manifest" "${VERSION}" "${PLATFORM}" <<'PYEOF'
import sys

src, dst, version, platform = sys.argv[1:5]
with open(src, encoding="utf-8") as f:
    content = f.read()
content = content.replace("__VERSION__", version).replace("__PLATFORM__", platform)
with open(dst, "w", encoding="utf-8") as f:
    f.write(content)
PYEOF
rm -f "${STAGE}/manifest.template"

mkdir -p "${STAGE}/app/server"
cp "${BINARY}" "${STAGE}/app/server/xiaomi-album-syncer"
chmod 755 "${STAGE}/app/server/xiaomi-album-syncer"
chmod 755 "${STAGE}/cmd/"*

# 解压 exiftool 运行时
EXIFTOOL_DEST="${STAGE}/app/exiftool"
mkdir -p "${EXIFTOOL_DEST}" "${WORK_DIR}/exiftool-src"
tar -xzf "${EXIFTOOL_TARBALL}" -C "${WORK_DIR}/exiftool-src"
EXIFTOOL_SRC_DIR="${WORK_DIR}/exiftool-src/exiftool-${EXIFTOOL_VERSION}"
cp "${EXIFTOOL_SRC_DIR}/exiftool" "${EXIFTOOL_DEST}/exiftool"
cp -R "${EXIFTOOL_SRC_DIR}/lib" "${EXIFTOOL_DEST}/lib"
cp "${EXIFTOOL_SRC_DIR}/README" "${EXIFTOOL_DEST}/README" 2>/dev/null || true
cp "${EXIFTOOL_SRC_DIR}/LICENSE" "${EXIFTOOL_DEST}/LICENSE" 2>/dev/null || true
chmod 755 "${EXIFTOOL_DEST}/exiftool"

python3 "${SCRIPT_DIR}/patch-exiftool-writer.py" "${EXIFTOOL_DEST}/lib/Image/ExifTool/Writer.pl"

# 打包
mkdir -p "${WORK_DIR}/out"
(
    cd "${WORK_DIR}/out"
    if [ "${NOSIGN}" = "true" ]; then
        "${FNPACK_BIN}" build -d "${STAGE}" --nosign
    else
        "${FNPACK_BIN}" build -d "${STAGE}" --key "${KEY}" --cert "${CERT}"
    fi
)

FPK_FILE="${WORK_DIR}/out/${APP_NAME}.fpk"
if [ ! -f "${FPK_FILE}" ]; then
    err "fnpack did not produce ${FPK_FILE}"
    exit 1
fi

# 验证包内容
entries="$(tar -tzf "${FPK_FILE}")"
for required in manifest ICON.PNG ICON_256.PNG app.tgz cmd/main config/privilege config/resource; do
    if ! printf "%s\n" "${entries}" | grep -q "^${required}$"; then
        err "fpk missing required entry: ${required}"
        exit 1
    fi
done
if [ "${NOSIGN}" != "true" ]; then
    for required in META-INF/signature.json META-INF/checksums.json META-INF/developer.crt; do
        if ! printf "%s\n" "${entries}" | grep -q "^${required}$"; then
            err "signed fpk missing required entry: ${required}"
            exit 1
        fi
    done
fi

mkdir -p "$(dirname "${OUTPUT}")"
mv "${FPK_FILE}" "${OUTPUT}"
echo "built: ${OUTPUT}"
