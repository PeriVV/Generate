#!/usr/bin/env bash
set -euo pipefail

PROJECT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd -P)"
DEFAULT_TARGET_ROOT="$(cd "${PROJECT_DIR}/.." && pwd)"
TARGET_ROOT="${1:-${DEFAULT_TARGET_ROOT}}"
mkdir -p "${TARGET_ROOT}"
TARGET_ROOT="$(cd "${TARGET_ROOT}" && pwd -P)"
TIMESTAMP="$(date '+%Y%m%d-%H%M%S')"
PACKAGE_DIR="${TARGET_ROOT}/UnitMind-offline-package-${TIMESTAMP}"
GRADLE_HOME_TO_PACK="${GRADLE_USER_HOME:-${HOME}/.gradle}"

log() {
  printf '[%s] %s\n' "$(date '+%H:%M:%S')" "$*"
}

require_file() {
  if [[ ! -f "$1" ]]; then
    printf 'Missing required file: %s\n' "$1" >&2
    exit 1
  fi
}

require_dir() {
  if [[ ! -d "$1" ]]; then
    printf 'Missing required directory: %s\n' "$1" >&2
    exit 1
  fi
}

cd "${PROJECT_DIR}"

require_file "${PROJECT_DIR}/gradlew"
require_dir "${GRADLE_HOME_TO_PACK}"
GRADLE_HOME_TO_PACK="$(cd "${GRADLE_HOME_TO_PACK}" && pwd -P)"
GRADLE_HOME_NAME="$(basename "${GRADLE_HOME_TO_PACK}")"

WRAPPER_DIST="$(sed -n 's|^distributionUrl=.*/\([^/]*\)\.zip[[:space:]]*$|\1|p' gradle/wrapper/gradle-wrapper.properties)"
if [[ -z "${WRAPPER_DIST}" ]]; then
  printf 'Cannot identify the Gradle distribution in gradle/wrapper/gradle-wrapper.properties.\n' >&2
  exit 1
fi

mkdir "${PACKAGE_DIR}"

log "Project: ${PROJECT_DIR}"
log "Target package: ${PACKAGE_DIR}"
log "Gradle user home to pack: ${GRADLE_HOME_TO_PACK}"

log "Building plugin with Gradle offline mode..."
./gradlew --offline stageOfflinePlugin "-PunitmindOfflinePackageDirectory=${PACKAGE_DIR}"

PLUGIN_ZIPS=("${PACKAGE_DIR}"/*-plugin.zip)
if [[ "${#PLUGIN_ZIPS[@]}" -ne 1 || ! -f "${PLUGIN_ZIPS[0]}" ]]; then
  printf 'Expected one staged plugin zip under %s.\n' "${PACKAGE_DIR}" >&2
  exit 1
fi

PLUGIN_TARGET="${PLUGIN_ZIPS[0]}"

SOURCE_ARCHIVE="${PACKAGE_DIR}/Generate-source-${TIMESTAMP}.tar.gz"
log "Packing source archive..."
SOURCE_INPUTS=(src gradle gradlew gradlew.bat build.gradle.kts settings.gradle.kts gradle.properties package-offline.sh README.md)
for entry in evaluation docs requirements .github .gitignore; do
  if [[ -e "${entry}" ]]; then SOURCE_INPUTS+=("${entry}"); fi
done
SOURCE_EXCLUDES=(
  '--exclude=.DS_Store' '--exclude=._*' '--exclude=.git' '--exclude=.gradle' '--exclude=.idea'
  '--exclude=.claude' '--exclude=.venv' '--exclude=__pycache__' '--exclude=*.iml'
)
if [[ "${PACKAGE_DIR}" == "${PROJECT_DIR}/"* ]]; then
  SOURCE_EXCLUDES+=("--exclude=${PACKAGE_DIR#"${PROJECT_DIR}/"}")
fi
COPYFILE_DISABLE=1 tar "${SOURCE_EXCLUDES[@]}" -czf "${SOURCE_ARCHIVE}" "${SOURCE_INPUTS[@]}"

log "Stopping Gradle daemons before packing cache..."
./gradlew --stop >/dev/null || true

GRADLE_ARCHIVE="${PACKAGE_DIR}/gradle-user-home-${TIMESTAMP}.tar.gz"
log "Packing the Gradle wrapper, dependency cache and installed Gradle toolchains..."
require_dir "${GRADLE_HOME_TO_PACK}/wrapper/dists/${WRAPPER_DIST}"
require_dir "${GRADLE_HOME_TO_PACK}/caches/modules-2/files-2.1"
CACHE_INPUTS=("${GRADLE_HOME_NAME}/wrapper/dists/${WRAPPER_DIST}"
              "${GRADLE_HOME_NAME}/caches/modules-2/files-2.1")
for path in "${GRADLE_HOME_TO_PACK}"/caches/modules-2/{metadata-*,resources-*}; do
  if [[ -d "${path}" ]]; then CACHE_INPUTS+=("${GRADLE_HOME_NAME}/${path#"${GRADLE_HOME_TO_PACK}/"}"); fi
done
for path in "${GRADLE_HOME_TO_PACK}"/jdks/*; do
  if [[ -f "${path}/bin/java" || -f "${path}/bin/java.exe" || -f "${path}/Contents/Home/bin/java" ]]; then
    CACHE_INPUTS+=("${GRADLE_HOME_NAME}/jdks/${path##*/}")
  fi
done
CACHE_EXCLUDES=('--exclude=*.lck' '--exclude=*.lock' '--exclude=gc.properties' '--exclude=.DS_Store' '--exclude=._*')
if [[ "${PACKAGE_DIR}" == "${GRADLE_HOME_TO_PACK}/"* ]]; then
  CACHE_EXCLUDES+=("--exclude=${GRADLE_HOME_NAME}/${PACKAGE_DIR#"${GRADLE_HOME_TO_PACK}/"}")
fi
COPYFILE_DISABLE=1 tar -C "$(dirname "${GRADLE_HOME_TO_PACK}")" "${CACHE_EXCLUDES[@]}" -czf "${GRADLE_ARCHIVE}" "${CACHE_INPUTS[@]}"

README_FILE="${PACKAGE_DIR}/README-offline.md"
log "Writing README..."
cat > "${README_FILE}" <<EOF_README
# UnitMind 离线包使用说明

本目录用于把当前可联网/已有依赖环境迁移到不联网机器。

## 文件说明

- \`$(basename "${PLUGIN_TARGET}")\`：已经构建好的 IntelliJ IDEA 插件安装包。
- \`$(basename "${SOURCE_ARCHIVE}")\` 包含插件源码、构建脚本、评测用例和项目文档。
- \`$(basename "${GRADLE_ARCHIVE}")\` 包含项目使用的 Gradle 发行版、模块依赖及其解析元数据（含 Gradle 插件、IntelliJ SDK），以及 Gradle 已安装的本机工具链。模块缓存可能包含其他项目下载的私有依赖；跨团队分发可使用专为 UnitMind 准备的 Gradle 用户目录生成迁移包。

## 内网机器使用

1. 解压源码包到目标目录。
2. 解压 Gradle 缓存包到 Gradle 用户目录所在位置，使归档内的 \`$(basename "${GRADLE_HOME_TO_PACK}")\` 目录恢复为实际 Gradle 用户目录。
   - Linux/macOS/WSL 默认通常是 \`~/.gradle\`。
   - Windows 默认通常是 \`C:\\Users\\<用户名>\\.gradle\`。
3. 进入源码目录后执行：

\`\`\`bash
./gradlew --offline buildPlugin
\`\`\`

Windows CMD/PowerShell 可执行：

\`\`\`bat
gradlew.bat --offline buildPlugin
\`\`\`

构建成功后，插件包位于 \`build/distributions/$(basename "${PLUGIN_TARGET%-plugin.zip}").zip\`。

## 直接安装插件

在 IntelliJ IDEA 中选择 \`Settings/Preferences -> Plugins -> Install Plugin from Disk...\`，选择本目录中的插件 zip。

## 环境要求

- 在目标机配置可运行的 JDK 17。Gradle 管理的工具链受操作系统与 CPU 架构限制；系统单独安装的 JDK、用户级初始化脚本、私服配置及 Maven 本地仓库需按目标环境单独提供。
- IntelliJ IDEA 插件目标平台由源码中的 \`build.gradle.kts\` 配置控制，当前为 IDEA Community \`2022.2.5\`。
EOF_README

log "Generating SHA-256 checksums..."
ARTIFACTS=("$(basename "${PLUGIN_TARGET}")" "$(basename "${SOURCE_ARCHIVE}")" "$(basename "${GRADLE_ARCHIVE}")" "$(basename "${README_FILE}")")
if command -v sha256sum >/dev/null 2>&1; then
  (cd "${PACKAGE_DIR}" && sha256sum -- "${ARTIFACTS[@]}" > SHA256SUMS.txt)
elif command -v shasum >/dev/null 2>&1; then
  (cd "${PACKAGE_DIR}" && shasum -a 256 -- "${ARTIFACTS[@]}" > SHA256SUMS.txt)
else
  log "sha256sum/shasum not found; skipped checksum file."
fi

log "Verifying tar.gz archives..."
gzip -t "${SOURCE_ARCHIVE}" "${GRADLE_ARCHIVE}"

log "Done."
ls -lh "${PACKAGE_DIR}"
