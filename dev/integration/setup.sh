#!/usr/bin/env bash
# Only for a disposable local CI server. Offline authentication must never be used on a public server.
set -euo pipefail
: "${ITEST_DIR:?}"
mkdir -p "$ITEST_DIR/plugins/Geyser-Spigot/extensions" "$ITEST_DIR/world/datapacks"
ua='Hauteur integration test (https://github.com/MaxLananas/Hauteur)'
api=$(curl -fsSL -A "$ua" 'https://fill.papermc.io/v3/projects/paper/versions/26.3/builds/244')
url=$(jq -er '.downloads["server:default"].url' <<<"$api")
sha=$(jq -er '.downloads["server:default"].checksums.sha256' <<<"$api")
curl -fsSL -A "$ua" "$url" -o "$ITEST_DIR/paper.jar"
echo "$sha  $ITEST_DIR/paper.jar" | sha256sum -c -
curl -fsSL 'https://download.geysermc.org/v2/projects/geyser/versions/2.12.2/builds/latest/downloads/spigot' -o "$ITEST_DIR/plugins/Geyser-Spigot.jar"
if [ "${ITEST_MODE:-full}" != "no_hauteur" ] && [ "${ITEST_NO_HAUTEUR:-0}" != "1" ]; then
  cp target/hauteur-2.0.0.jar "$ITEST_DIR/plugins/Geyser-Spigot/extensions/hauteur.jar"
fi
# Select a released 26.3 datapack, and fail rather than silently test the vanilla End.
versions=$(curl -fsSL -A "$ua" 'https://api.modrinth.com/v2/project/nullscape/version?game_versions=%5B%2226.3%22%5D&loaders=%5B%22datapack%22%5D')
null_url=$(jq -er '[.[] | select(.version_type == "release") | .files[] | select(.primary == true) | .url][0]' <<<"$versions")
null_sha=$(jq -er '[.[] | select(.version_type == "release") | .files[] | select(.primary == true) | .hashes.sha512][0]' <<<"$versions")
curl -fsSL "$null_url" -o "$ITEST_DIR/world/datapacks/nullscape.zip"
echo "$null_sha  $ITEST_DIR/world/datapacks/nullscape.zip" | sha512sum -c -
cp dev/integration/bedrock-client.cjs "$ITEST_DIR/"
printf 'eula=true\n' > "$ITEST_DIR/eula.txt"
cat > "$ITEST_DIR/server.properties" <<'PROPERTIES'
online-mode=false
white-list=false
enforce-whitelist=false
enforce-secure-profile=false
server-ip=127.0.0.1
server-port=25565
spawn-protection=0
view-distance=3
simulation-distance=3
max-players=2
motd=Private CI integration test
PROPERTIES
(cd "$ITEST_DIR" && npm install --ignore-scripts --no-audit --no-fund bedrock-protocol@3.61.0)
# raknet-native chooses the prebuild by Linux kernel major, despite the Linux 5 binary also
# targeting x86-64 on this CI runner's Linux 6 kernel. Keep this workaround inside the disposable test.
major=$(uname -r | cut -d. -f1)
if [ "$(uname -s)" = Linux ] && [ "$(uname -m)" = x86_64 ] && [ "$major" != 5 ]; then
  ln -s linux-5-x64 "$ITEST_DIR/node_modules/raknet-native/prebuilds/linux-$major-x64"
fi
