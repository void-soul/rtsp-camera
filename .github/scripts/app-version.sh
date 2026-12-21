#!/usr/bin/env bash
# Works out the app version for this CI run and exports it to later steps via $GITHUB_ENV.
#   Tag build (v1.2.3):  APP_VERSION=1.2.3          MARKETING_VERSION=1.2.3
#   Any other build:     APP_VERSION=1.2.3-dev.N    MARKETING_VERSION=1.2.3
# where 1.2.3 is the latest v* tag (0.0.0 if none) and N the run number. The build
# number (versionCode / CFBundleVersion) is always BUILD_NUMBER, the run number.
# Needs the tags fetched (actions/checkout with fetch-depth: 0).
set -euo pipefail

semver='^[0-9]+\.[0-9]+\.[0-9]+$'

if [[ "${GITHUB_REF:-}" == refs/tags/v* ]]; then
  base="${GITHUB_REF_NAME#v}"
  if ! [[ "$base" =~ $semver ]]; then
    echo "::error::Release tags must look like v1.2.3 (got ${GITHUB_REF_NAME})"
    exit 1
  fi
  app_version="$base"
else
  last_tag=$(git describe --tags --abbrev=0 --match 'v[0-9]*.[0-9]*.[0-9]*' 2>/dev/null || echo v0.0.0)
  base="${last_tag#v}"
  app_version="${base}-dev.${BUILD_NUMBER}"
fi

echo "App version: ${app_version} (marketing ${base}, build ${BUILD_NUMBER})"
{
  echo "APP_VERSION=${app_version}"
  echo "MARKETING_VERSION=${base}"
} >> "$GITHUB_ENV"
