#!/usr/bin/env bash

set -euo pipefail

readonly PROJECT_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
readonly ENV_FILE="${RELEASE_ENV_FILE:-$HOME/.config/BigImageViewPager/release.env}"
readonly CENTRAL_STATUS_ENDPOINT="${CENTRAL_STATUS_ENDPOINT:-https://central.sonatype.com/api/v1/publisher/status}"
readonly CENTRAL_DEPLOYMENT_ENDPOINT="${CENTRAL_DEPLOYMENT_ENDPOINT:-https://central.sonatype.com/api/v1/publisher/deployment}"
readonly MAVEN_REPOSITORY_BASE="${MAVEN_REPOSITORY_BASE:-https://repo.maven.apache.org/maven2/com/gouqinglin}"
readonly POLL_INTERVAL_SECONDS="${CENTRAL_POLL_INTERVAL_SECONDS:-15}"
readonly POLL_ATTEMPTS="${CENTRAL_POLL_ATTEMPTS:-120}"
readonly API_RETRY_ATTEMPTS="${CENTRAL_API_RETRY_ATTEMPTS:-4}"
readonly API_RETRY_DELAY_SECONDS="${CENTRAL_API_RETRY_DELAY_SECONDS:-3}"
readonly PUBLISH_REQUEST_ATTEMPTS="${CENTRAL_PUBLISH_REQUEST_ATTEMPTS:-3}"
readonly VERIFY_ATTEMPTS="${CENTRAL_VERIFY_ATTEMPTS:-20}"
readonly VERIFY_INTERVAL_SECONDS="${CENTRAL_VERIFY_INTERVAL_SECONDS:-15}"

CENTRAL_CONFIG=""
VERIFY_TMP=""
PUBLISH_TMP=""

die() {
  echo "$*" >&2
  exit 1
}

warn() {
  echo "$*" >&2
}

require_command() {
  command -v "$1" >/dev/null 2>&1 || die "Missing required command: $1"
}

load_credentials() {
  if [[ -f "$ENV_FILE" ]]; then
    set -a
    # shellcheck disable=SC1090
    . "$ENV_FILE"
    set +a
  fi

  CENTRAL_USERNAME="${CENTRAL_USERNAME:-${OSSRH_USERNAME:-}}"
  CENTRAL_PASSWORD="${CENTRAL_PASSWORD:-${OSSRH_PASSWORD:-}}"
  [[ -n "$CENTRAL_USERNAME" && -n "$CENTRAL_PASSWORD" ]] ||
    die "Missing CENTRAL_USERNAME/CENTRAL_PASSWORD (or OSSRH_USERNAME/OSSRH_PASSWORD)"

  require_command curl
  require_command base64
  require_command jq

  CENTRAL_CONFIG="$(mktemp "${TMPDIR:-/tmp}/bigimage-central.XXXXXX")"
  chmod 600 "$CENTRAL_CONFIG"
  printf 'header = "Authorization: Bearer %s"\n' \
    "$(printf '%s:%s' "$CENTRAL_USERNAME" "$CENTRAL_PASSWORD" | base64 | tr -d '\r\n')" \
    >"$CENTRAL_CONFIG"
}

cleanup() {
  if [[ -n "$CENTRAL_CONFIG" ]]; then
    rm -f "$CENTRAL_CONFIG"
  fi
  if [[ -n "$VERIFY_TMP" ]]; then
    rm -rf "$VERIFY_TMP"
  fi
  if [[ -n "$PUBLISH_TMP" ]]; then
    rm -f "$PUBLISH_TMP"
  fi
}
trap cleanup EXIT HUP INT TERM

api_post_json() {
  local url="$1"
  local attempt body

  for ((attempt = 1; attempt <= API_RETRY_ATTEMPTS; attempt++)); do
    body=""
    if body="$(curl \
      --silent \
      --show-error \
      --fail-with-body \
      --connect-timeout 10 \
      --max-time 30 \
      --config "$CENTRAL_CONFIG" \
      --request POST \
      "$url")"; then
      if jq -e 'type == "object" and (.deploymentState | type == "string")' \
        >/dev/null 2>&1 <<<"$body"; then
        printf '%s' "$body"
        return 0
      fi
      warn "Central API returned invalid JSON (attempt $attempt/$API_RETRY_ATTEMPTS): $url"
    else
      warn "Central API request failed (attempt $attempt/$API_RETRY_ATTEMPTS): $url"
    fi

    if [[ -n "$body" ]]; then
      warn "Central API response: $(printf '%s' "$body" | tr '\n' ' ' | cut -c1-500)"
    fi
    if ((attempt < API_RETRY_ATTEMPTS)); then
      sleep "$API_RETRY_DELAY_SECONDS"
    fi
  done

  die "Central API request did not return valid JSON after $API_RETRY_ATTEMPTS attempts: $url"
}

deployment_status() {
  api_post_json "$CENTRAL_STATUS_ENDPOINT?id=$1"
}

print_status() {
  local body="$1"
  printf '%s\n' "$body" | jq '{deploymentId, deploymentName, deploymentState, errors, warnings}'
}

wait_for_validation() {
  local deployment_id="$1"
  local attempt state body errors

  for ((attempt = 1; attempt <= POLL_ATTEMPTS; attempt++)); do
    body="$(deployment_status "$deployment_id")"
    state="$(printf '%s' "$body" | jq -r '.deploymentState')"
    errors="$(printf '%s' "$body" | jq -r '.errors // {} | length')"
    printf 'validation poll=%02d state=%s errors=%s\n' "$attempt" "$state" "$errors"

    case "$state" in
      VALIDATED)
        [[ "$errors" == "0" ]] || die "Central validation reported errors"
        return 0
        ;;
      FAILED | DROPPED)
        print_status "$body" >&2
        die "Central deployment is $state"
        ;;
      PUBLISHED)
        echo "Deployment is already PUBLISHED."
        return 0
        ;;
    esac
    sleep "$POLL_INTERVAL_SECONDS"
  done

  die "Timed out waiting for Central validation"
}

publish_deployment() {
  local deployment_id="$1"
  local assume_yes="${2:-false}"
  local body state errors code curl_exit attempt response_body
  local publish_accepted=false

  body="$(deployment_status "$deployment_id")"
  state="$(printf '%s' "$body" | jq -r '.deploymentState')"
  if [[ "$state" == "PUBLISHED" ]]; then
    echo "Deployment is already PUBLISHED."
    return 0
  fi

  if [[ "$state" != "VALIDATED" ]]; then
    wait_for_validation "$deployment_id"
    body="$(deployment_status "$deployment_id")"
    state="$(printf '%s' "$body" | jq -r '.deploymentState')"
  fi

  if [[ "$state" == "PUBLISHED" ]]; then
    echo "Deployment is already PUBLISHED."
    return 0
  fi

  errors="$(printf '%s' "$body" | jq -r '.errors // {} | length')"
  [[ "$state" == "VALIDATED" && "$errors" == "0" ]] ||
    die "Deployment is not valid for publishing (state=$state, errors=$errors)"

  if [[ "$assume_yes" != "true" ]]; then
    local answer
    read -r -p "Publish deployment $deployment_id to Maven Central? [y/N] " answer ||
      die "Publish confirmation unavailable; rerun with --yes"
    case "$answer" in
      y | Y | yes | YES) ;;
      *) die "Publish cancelled" ;;
    esac
  fi

  PUBLISH_TMP="$(mktemp "${TMPDIR:-/tmp}/bigimage-publish.XXXXXX")"
  for ((attempt = 1; attempt <= PUBLISH_REQUEST_ATTEMPTS; attempt++)); do
    curl_exit=0
    code="$(curl \
      --silent \
      --show-error \
      --fail-with-body \
      --connect-timeout 10 \
      --max-time 30 \
      --config "$CENTRAL_CONFIG" \
      --request POST \
      --output "$PUBLISH_TMP" \
      --write-out '%{http_code}' \
      "$CENTRAL_DEPLOYMENT_ENDPOINT/$deployment_id")" || curl_exit=$?

    if [[ "$curl_exit" == "0" && ("$code" == "200" || "$code" == "204") ]]; then
      publish_accepted=true
      break
    fi

    response_body="$(tr '\n' ' ' <"$PUBLISH_TMP" 2>/dev/null | cut -c1-500 || true)"
    warn "Central publish request failed (attempt $attempt/$PUBLISH_REQUEST_ATTEMPTS, curl=$curl_exit, HTTP=${code:-000})"
    if [[ -n "$response_body" ]]; then
      warn "Central publish response: $response_body"
    fi

    # A dropped connection can happen after Central accepted the request.
    # Query the deployment before retrying so we do not misreport a publish
    # that is already running.
    body="$(deployment_status "$deployment_id")"
    state="$(printf '%s' "$body" | jq -r '.deploymentState')"
    if [[ "$state" == "PUBLISHING" || "$state" == "PUBLISHED" ]]; then
      echo "Central publish request was accepted (state=$state)."
      publish_accepted=true
      break
    fi
    if [[ "$state" != "VALIDATED" ]]; then
      print_status "$body" >&2
      die "Deployment changed unexpectedly while retrying publish (state=$state)"
    fi

    if ((attempt < PUBLISH_REQUEST_ATTEMPTS)); then
      sleep "$API_RETRY_DELAY_SECONDS"
    fi
  done
  [[ "$publish_accepted" == true ]] ||
    die "Central publish request failed after $PUBLISH_REQUEST_ATTEMPTS attempts"

  for ((attempt = 1; attempt <= POLL_ATTEMPTS; attempt++)); do
    body="$(deployment_status "$deployment_id")"
    state="$(printf '%s' "$body" | jq -r '.deploymentState')"
    printf 'publish poll=%02d state=%s\n' "$attempt" "$state"
    case "$state" in
      PUBLISHED)
        print_status "$body"
        return 0
        ;;
      FAILED | DROPPED)
        print_status "$body" >&2
        die "Central deployment is $state"
        ;;
      PUBLISHING | VALIDATED)
        ;;
      *)
        print_status "$body" >&2
        die "Central deployment entered unexpected state: $state"
        ;;
    esac
    sleep "$POLL_INTERVAL_SECONDS"
  done

  die "Timed out waiting for Central publish"
}

public_http_code() {
  local url="$1"
  local code
  code="$(curl \
    --silent \
    --show-error \
    --location \
    --connect-timeout 10 \
    --max-time 30 \
    --output /dev/null \
    --write-out '%{http_code}' \
    "$url" 2>/dev/null)" || code="000"
  printf '%s' "${code:-000}"
}

wait_for_public_url() {
  local url="$1"
  local attempt code

  for ((attempt = 1; attempt <= VERIFY_ATTEMPTS; attempt++)); do
    code="$(public_http_code "$url")"
    if [[ "$code" == "200" ]]; then
      return 0
    fi
    warn "Public artifact not ready (attempt $attempt/$VERIFY_ATTEMPTS, HTTP $code): $url"
    if ((attempt < VERIFY_ATTEMPTS)); then
      sleep "$VERIFY_INTERVAL_SECONDS"
    fi
  done

  die "Public artifact did not become available after $VERIFY_ATTEMPTS attempts: $url"
}

curl_public() {
  curl \
    --silent \
    --show-error \
    --location \
    --fail \
    --retry 5 \
    --retry-all-errors \
    --retry-delay 2 \
    --connect-timeout 10 \
    --max-time 60 \
    "$@"
}

verify_public_artifacts() {
  local version="$1"
  local artifact suffix url remote_sha local_sha local_aar tmp

  [[ "$version" =~ ^[A-Za-z0-9._-]+$ ]] || die "Invalid version: $version"
  require_command curl
  require_command shasum
  require_command gpg

  VERIFY_TMP="$(mktemp -d "${TMPDIR:-/tmp}/bigimage-verify.XXXXXX")"
  tmp="$VERIFY_TMP"

  for artifact in BigImageViewPager BigImageViewPager-media3; do
    for suffix in pom aar pom.asc pom.sha1 aar.sha1; do
      url="$MAVEN_REPOSITORY_BASE/$artifact/$version/$artifact-$version.$suffix"
      wait_for_public_url "$url"
      echo "OK $url"
    done

    curl_public \
      --output "$tmp/$artifact-$version.aar" \
      "$MAVEN_REPOSITORY_BASE/$artifact/$version/$artifact-$version.aar"
    remote_sha="$(curl_public \
      "$MAVEN_REPOSITORY_BASE/$artifact/$version/$artifact-$version.aar.sha1" |
      tr -d '[:space:]')"
    [[ "$remote_sha" =~ ^[0-9A-Fa-f]{40}$ ]] ||
      die "Invalid remote SHA-1 for $artifact: $remote_sha"
    local_aar="$PROJECT_ROOT/build/central-publishing/$version/repository/com/gouqinglin/$artifact/$version/$artifact-$version.aar"
    if [[ -f "$local_aar" ]]; then
      local_sha="$(shasum -a 1 "$local_aar" | awk '{print $1}')"
      [[ "$remote_sha" == "$local_sha" ]] ||
        die "SHA-1 mismatch for $artifact (remote=$remote_sha local=$local_sha)"
      echo "SHA-1 OK $artifact $local_sha"
    else
      echo "WARN local bundle artifact not found for $artifact; remote checksum is $remote_sha"
    fi

    curl_public \
      --output "$tmp/$artifact-$version.pom" \
      "$MAVEN_REPOSITORY_BASE/$artifact/$version/$artifact-$version.pom"
    curl_public \
      --output "$tmp/$artifact-$version.pom.asc" \
      "$MAVEN_REPOSITORY_BASE/$artifact/$version/$artifact-$version.pom.asc"
    gpg --verify "$tmp/$artifact-$version.pom.asc" "$tmp/$artifact-$version.pom" 2>/dev/null ||
      die "PGP verification failed for $artifact POM"
    echo "PGP OK $artifact"
  done
}

usage() {
  cat <<'USAGE'
Usage:
  ./publish-central.sh status <deployment-id>
  ./publish-central.sh publish <deployment-id> [--yes]
  ./publish-central.sh verify <version>

Environment:
  RELEASE_ENV_FILE  Credentials file, default ~/.config/BigImageViewPager/release.env
  CENTRAL_* or OSSRH_USERNAME/OSSRH_PASSWORD
USAGE
}

main() {
  local command="${1:-}"
  case "$command" in
    status)
      [[ -n "${2:-}" ]] || die "Missing deployment ID"
      load_credentials
      print_status "$(deployment_status "$2")"
      ;;
    publish)
      [[ -n "${2:-}" ]] || die "Missing deployment ID"
      # release.sh passes the CLI flag; publish_deployment expects a boolean.
      local assume_yes=false
      case "${3:-}" in
        "") ;;
        --yes) assume_yes=true ;;
        *) die "Unknown publish option: ${3}" ;;
      esac
      load_credentials
      publish_deployment "$2" "$assume_yes"
      ;;
    verify)
      [[ -n "${2:-}" ]] || die "Missing version"
      verify_public_artifacts "$2"
      ;;
    -h | --help | help)
      usage
      ;;
    *)
      usage >&2
      exit 1
      ;;
  esac
}

main "$@"
