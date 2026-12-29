#!/usr/bin/env bash
# Package the current sources without replacing images used by the full kind lab.
set -euo pipefail
cd "$(dirname "$0")/.."
export JAVA_TOOL_OPTIONS="-XX:ActiveProcessorCount=2 -XX:TieredStopAtLevel=1 -Xmx256m"
apps=(orders fulfillment control-plane)
if [[ "${1:-}" == --network ]]; then
  apps=(orders fulfillment)
  mvn -B -ntp -DskipTests -pl services/orders,services/fulfillment -am package
else
  mvn -B -ntp -DskipTests package
fi
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
for app in "${apps[@]}"; do
  module="services/$app"
  if [[ $app == control-plane ]]; then module=control-plane; fi
  cp "$module/target/$app-"*.jar "$tmp/application.jar"
  if [[ "${1:-}" == --network ]]; then
    # Reuse the local runtime only when its JAR matches the current Maven build.
    local_hash="$(python3 -c 'import hashlib,sys; print(hashlib.sha256(open(sys.argv[1],"rb").read()).hexdigest())' "$tmp/application.jar")"
    cached="$(docker run --pull=never --network none --rm --entrypoint sha256sum \
      "release-controller/$app:compact" /app/application.jar 2>/dev/null || true)"
    if [[ "${cached%% *}" == "$local_hash" ]]; then
      echo "Verified $app JAR in compact image: $local_hash"
      continue
    fi
  fi
  sed -n '/^FROM eclipse-temurin/,$p' deploy/Dockerfile | sed 's/--from=build --chown=10001:10001 \/application.jar/--chown=10001:10001 application.jar/' > "$tmp/Dockerfile"
  docker build -t "release-controller/$app:compact" "$tmp"
done
if [[ "${1:-}" == --network ]]; then exit 0; fi
printf 'FROM release-controller/orders:compact\nLABEL io.releasecontroller.scenario="healthy-candidate"\n' > "$tmp/Dockerfile"
docker build -t release-controller/orders:compact-good "$tmp"
