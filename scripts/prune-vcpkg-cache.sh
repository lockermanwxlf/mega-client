#!/usr/bin/env bash
# Deletes archives from a vcpkg binary cache that the given installs did not use, so a cache
# that is restored, extended and saved again in CI doesn't grow without bound.
# Usage: prune-vcpkg-cache.sh <binary-cache-dir> <vcpkg_installed dir>...
set -Eeuo pipefail

cache_dir="$1"; shift
keep="$(mktemp)"
trap 'rm -f "${keep}"' EXIT
for installed in "$@"; do
    sed -n 's/^Abi: \([0-9a-f]\{64\}\)$/\1/p' "${installed}/vcpkg/status"
done | sort -u > "${keep}"

if [[ ! -s "${keep}" ]]; then
    echo "No installed packages found; leaving ${cache_dir} untouched." >&2
    exit 0
fi

removed=0
while IFS= read -r archive; do
    abi="$(basename "${archive}" .zip)"
    if ! grep -qx "${abi}" "${keep}"; then
        rm -f "${archive}"
        removed=$((removed + 1))
    fi
done < <(find "${cache_dir}" -name '*.zip' -type f)
echo "Kept $(wc -l < "${keep}" | tr -d ' ') packages, removed ${removed} unused archives."
