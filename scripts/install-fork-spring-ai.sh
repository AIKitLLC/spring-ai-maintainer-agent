#!/usr/bin/env bash
# Copyright 2026 AI Kit LLC. Apache-2.0.
# Builds and installs AIKitLLC/spring-ai fork modules into ~/.m2/repository
# using only public Maven Central (no private credentials, no upstream writes).
set -euo pipefail

export GIT_TERMINAL_PROMPT=0

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"
SETTINGS_FILE="${MAVEN_SETTINGS_FILE:-${REPO_ROOT}/.mvn/public-maven-settings.xml}"
M2_REPO="${MAVEN_REPO_LOCAL:-${HOME}/.m2/repository}"

SPRING_AI_FORK_REPO="${SPRING_AI_FORK_REPO:-https://github.com/AIKitLLC/spring-ai.git}"
SPRING_AI_FORK_REF="${SPRING_AI_FORK_REF:-main}"
SPRING_AI_FORK_VERSION="${SPRING_AI_FORK_VERSION:-2.0.0-SNAPSHOT}"
SPRING_AI_FORK_MODULES="${SPRING_AI_FORK_MODULES:-spring-ai-client-chat}"

MVN_SETTINGS_ARGS=()
if [[ -f "${SETTINGS_FILE}" ]]; then
  MVN_SETTINGS_ARGS=(-s "${SETTINGS_FILE}")
fi

MVN_HTTP_ARGS=(
  "-Daether.connector.http.retryHandler.count=5"
  "-Daether.connector.http.retryHandler.requestSentEnabled=true"
  "-Daether.connector.http.connectionTimeout=30000"
  "-Daether.connector.http.requestTimeout=120000"
  "-Daether.connector.basic.threads=2"
)

if [[ -n "${SPRING_AI_FORK_DIR:-}" && -d "${SPRING_AI_FORK_DIR}" ]]; then
  WORK_DIR="${SPRING_AI_FORK_DIR}"
  CLEANUP=0
else
  WORK_DIR="$(mktemp -d "${TMPDIR:-/tmp}/spring-ai-fork.XXXXXX")"
  CLEANUP=1
  trap 'if [[ "${CLEANUP}" -eq 1 ]]; then rm -rf "${WORK_DIR}"; fi' EXIT
  echo "Fetching ${SPRING_AI_FORK_REPO} @ ${SPRING_AI_FORK_REF}..."
  git init -q "${WORK_DIR}"
  git -C "${WORK_DIR}" remote add origin "${SPRING_AI_FORK_REPO}"
  git -C "${WORK_DIR}" -c http.lowSpeedLimit=1000 -c http.lowSpeedTime=60 \
    fetch --depth 1 origin "${SPRING_AI_FORK_REF}"
  git -C "${WORK_DIR}" checkout -q FETCH_HEAD
fi

TARGET_SHA="local"
if [[ -d "${WORK_DIR}/.git" ]]; then
  TARGET_SHA="$(git -C "${WORK_DIR}" rev-parse HEAD)"
fi

MOD_HASH="$(printf '%s' "${SPRING_AI_FORK_MODULES}" | cksum | awk '{print $1}')"
STAMP_FILE="${M2_REPO}/org/springframework/ai/.aikit-installed-${SPRING_AI_FORK_VERSION}-${MOD_HASH}"
CHAT_MARKER="${M2_REPO}/org/springframework/ai/spring-ai-client-chat/${SPRING_AI_FORK_VERSION}/spring-ai-client-chat-${SPRING_AI_FORK_VERSION}.jar"

if [[ "${FORCE_INSTALL:-0}" != "1" && -f "${CHAT_MARKER}" && -f "${STAMP_FILE}" ]]; then
  if [[ "$(cat "${STAMP_FILE}")" == "${TARGET_SHA}" ]]; then
    echo "Fork spring-ai (${TARGET_SHA:0:9}) already cached in ${M2_REPO}; skipping rebuild."
    exit 0
  fi
fi

if [[ "${DRY_RUN:-0}" == "1" ]]; then
  echo "DRY-RUN: would build ${SPRING_AI_FORK_MODULES} from ${WORK_DIR} (${TARGET_SHA:0:9})"
  exit 0
fi

BUILD_CMD=("mvn")
if [[ -x "${WORK_DIR}/mvnw" ]]; then
  BUILD_CMD=("${WORK_DIR}/mvnw")
fi

echo "Building AIKitLLC/spring-ai (${TARGET_SHA:0:9}) modules: ${SPRING_AI_FORK_MODULES}"
"${BUILD_CMD[@]}" -B -ntp -T 1C "${MVN_SETTINGS_ARGS[@]}" "${MVN_HTTP_ARGS[@]}" \
  "-Dmaven.repo.local=${M2_REPO}" \
  -f "${WORK_DIR}/pom.xml" \
  -Dmaven.test.skip=true \
  -Dspotless.check.skip=true \
  -Dmaven.javadoc.skip=true \
  -Dmaven.source.skip=true \
  -pl "${SPRING_AI_FORK_MODULES}" -am install

mkdir -p "$(dirname "${STAMP_FILE}")"
printf '%s\n' "${TARGET_SHA}" > "${STAMP_FILE}"
echo "Installed spring-ai fork (${TARGET_SHA:0:9}) into ${M2_REPO}"
