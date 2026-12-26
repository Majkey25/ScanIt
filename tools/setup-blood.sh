#!/usr/bin/env bash
# Install only into the ephemeral Linux x64 runner.
set -euo pipefail
dir="$(mktemp -d "$RUNNER_TEMP/blood.XXXXXXXX")"
archive="$dir/blood.tar.gz"
curl --fail --location --retry 3 --proto '=https' \
  https://github.com/anomalyco/blood/releases/download/v0.0.23/blood-0.0.23-linux-x86_64.tar.gz \
  --output "$archive"
echo "22bc7b4896607dfc0d69dab91db54416b94367b81646e77d12054f682866ec9a  $archive" | sha256sum --check
tar -xzf "$archive" -C "$dir"
"$dir/blood" --version
echo "$dir" >> "$GITHUB_PATH"
if [[ ${1:-} != --web && ! -d "$ANDROID_HOME/ndk/28.2.13676358" ]]; then
  "$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager" "ndk;28.2.13676358"
fi
