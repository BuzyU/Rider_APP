#!/usr/bin/env bash
# This public certificate signed v0.0.3.37 and v0.0.3.38. Changing it requires an Android migration plan.
set -euo pipefail
pin=aecd65c2207ca278da8998a9b1f8d8056b4b1879caa5f1714751f11a8f054cf6
if [[ "${1:-}" != "$pin" ]]; then
  echo "::error::Release keystore differs from the installed production signer. Stop before signing." >&2
  exit 1
fi
if [[ -n "${SECRET_EXPECTED_SIGNER_SHA256:-}" ]]; then
  configured="$(printf '%s' "$SECRET_EXPECTED_SIGNER_SHA256" | tr -d '[:space:]:' | tr '[:upper:]' '[:lower:]')"
  if [[ "$configured" != "$pin" ]]; then
    echo "::error::EXPECTED_SIGNER_SHA256 disagrees with the production certificate." >&2
    exit 1
  fi
fi
printf '%s\n' "$pin"
