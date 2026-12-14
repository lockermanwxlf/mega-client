#!/usr/bin/env bash
# Checks out and bootstraps vcpkg at the baseline the MEGA SDK's vcpkg.json pins.
# Safe to run repeatedly: it does nothing when vcpkg is already at that baseline.
set -Eeuo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
SDK_MANIFEST="${ROOT_DIR}/megasdk/vcpkg.json"
VCPKG_ROOT="${VCPKG_ROOT:-${ROOT_DIR}/.cache/vcpkg}"

if [[ ! -f "${SDK_MANIFEST}" ]]; then
    echo "MEGA SDK submodule is missing. Run: git submodule update --init" >&2
    exit 1
fi

baseline="$(sed -n 's/.*"builtin-baseline"[[:space:]]*:[[:space:]]*"\([0-9a-f]*\)".*/\1/p' "${SDK_MANIFEST}")"
if [[ ! "${baseline}" =~ ^[0-9a-f]{40}$ ]]; then
    echo "Could not read the vcpkg baseline from ${SDK_MANIFEST}" >&2
    exit 1
fi

if [[ -x "${VCPKG_ROOT}/vcpkg" ]] && [[ "$(git -C "${VCPKG_ROOT}" rev-parse HEAD 2>/dev/null)" == "${baseline}" ]]; then
    exit 0
fi

if [[ ! -d "${VCPKG_ROOT}/.git" ]]; then
    mkdir -p "${VCPKG_ROOT}"
    git -C "${VCPKG_ROOT}" init -q
    git -C "${VCPKG_ROOT}" remote add origin https://github.com/microsoft/vcpkg.git
fi
if ! git -C "${VCPKG_ROOT}" cat-file -e "${baseline}^{commit}" 2>/dev/null; then
    git -C "${VCPKG_ROOT}" fetch -q --depth 1 origin "${baseline}"
fi
git -C "${VCPKG_ROOT}" checkout -q --detach "${baseline}"
"${VCPKG_ROOT}/bootstrap-vcpkg.sh" -disableMetrics

echo "vcpkg ${baseline} is ready at ${VCPKG_ROOT}"
