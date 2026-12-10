#!/usr/bin/env bash
# Only for a disposable local CI server. Offline authentication must never be used on a public server.
set -euo pipefail
: "${ITEST_DIR:?}"
mkdir -p "$ITEST_DIR/plugins/Geyser-Spigot/extensions" "$ITEST_DIR/world/datapacks"
ua='Hauteur integration test (https://github.com/MaxLananas/Hauteur)'
api=$(curl -fsSL -A "$ua" 'https://fill.papermc.io/v3/projects/paper/versions/26.3/builds/244')
url=$(jq -er '.downloads["server:default"].url' <<<"$api")
sha=$(jq -er '.downloads["server:default"].checksums.sha256' <<<"$api")
paper_build=$(jq -er '.id' <<<"$api")
paper_commit=$(jq -er '.commits[0].sha // empty' <<<"$api")
printf 'paper project=paper version=26.3 build=%s commit=%s url=%s sha256=%s\n' "$paper_build" "$paper_commit" "$url" "$sha" > "$ITEST_DIR/paper-version.txt"
curl -fsSL -A "$ua" "$url" -o "$ITEST_DIR/paper.jar"
echo "$sha  $ITEST_DIR/paper.jar" | sha256sum -c -
geyser_api=$(curl -fsSL 'https://download.geysermc.org/v2/projects/geyser/versions/2.12.2/builds/latest')
geyser_build=$(jq -er '.build' <<<"$geyser_api")
geyser_sha=$(jq -er '.downloads.spigot.sha256' <<<"$geyser_api")
geyser_time=$(jq -er '.time' <<<"$geyser_api")
# Commit hash: Geyser download API v2 exposes it under .changes[0].commit (or similar); record best-effort.
geyser_commit=$(jq -er '.changes[0].commit // .commit // .change.commit // empty' <<<"$geyser_api" 2>/dev/null || true)
printf 'geyser project=geyser version=2.12.2 build=%s time=%s sha256=%s commit=%s\n' "$geyser_build" "$geyser_time" "$geyser_sha" "${geyser_commit:-unknown}" > "$ITEST_DIR/geyser-build.txt"
# Keep raw metadata for audit (commit/build identity source of truth).
printf '%s\n' "$geyser_api" > "$ITEST_DIR/geyser-build.json" || true
curl -fsSL 'https://download.geysermc.org/v2/projects/geyser/versions/2.12.2/builds/latest/downloads/spigot' -o "$ITEST_DIR/plugins/Geyser-Spigot.jar"
echo "$geyser_sha  $ITEST_DIR/plugins/Geyser-Spigot.jar" | sha256sum -c -
# Record runtime ABI/signature evidence for GlobalPos (compile vs runtime mismatch investigation).
python3 - <<'PYABI' "$ITEST_DIR/plugins/Geyser-Spigot.jar" "$ITEST_DIR/geyser-runtime-abi.txt"
import hashlib, json, os, subprocess, sys, zipfile
jar, out = sys.argv[1], sys.argv[2]
lines = []
lines.append('geyser_jar_sha256=' + hashlib.sha256(open(jar,'rb').read()).hexdigest())
with zipfile.ZipFile(jar) as z:
    names = z.namelist()
    for meta in ('plugin.yml', 'extension.yml', 'geyser-plugin.yml', 'META-INF/MANIFEST.MF'):
        if meta in names:
            lines.append('--- ' + meta + ' ---')
            lines.append(z.read(meta).decode('utf-8', errors='replace')[:4000])
    globalpos = [n for n in names if n.endswith('GlobalPos.class') or n.endswith('GlobalPos.java')]
    lines.append('GLOBALPOS_ENTRIES=' + json.dumps(globalpos))
    # Dump class bytes for javap if available.
    for entry in globalpos:
        tmp = os.path.join(os.path.dirname(out), os.path.basename(entry))
        with open(tmp, 'wb') as f:
            f.write(z.read(entry))
        for args in (['javap', '-private', '-p', '-cp', jar, entry[:-6].replace('/', '.')], ['javap', '-private', '-p', tmp]):
            try:
                r = subprocess.run(args, capture_output=True, text=True, timeout=30)
                if r.returncode == 0 and r.stdout.strip():
                    lines.append('--- javap ' + ' '.join(args) + ' ---')
                    lines.append(r.stdout[:8000])
                    break
                else:
                    lines.append('--- javap failed ' + ' '.join(args) + ' rc=' + str(r.returncode) + ' ---')
                    lines.append((r.stdout + '\n' + r.stderr)[:2000])
            except Exception as e:
                lines.append('--- javap error ' + str(e) + ' ---')
    # Also look for MCProtocolLib version markers
    mcp_markers = [n for n in names if 'mcprotocollib' in n.lower() and (n.endswith('.properties') or n.endswith('.json') or n.endswith('pom.xml') or n.endswith('MANIFEST.MF'))]
    lines.append('MCPROTOCOLLIB_MARKERS=' + json.dumps(mcp_markers[:50]))
open(out, 'w').write('\n'.join(lines) + '\n')
print('GEYSER_RUNTIME_ABI_RECORDED ' + out)
# Print key lines to stdout for annotations/probe.
for l in lines:
    if ('GLOBALPOS_ENTRIES=' in l or 'MCPROTOCOLLIB_MARKERS=' in l or l.startswith('geyser_jar_sha256=')
            or 'GlobalPos' in l or 'getDimension' in l or 'getPosition' in l or ' ctor ' in l or 'public ' in l):
        print('ABI: ' + l[:500])
        msg = l[:500].replace('%','%25').replace('\r','%0D').replace('\n','%0A')
        print('::notice title=runtime-abi::' + msg)
PYABI
if [ "${ITEST_MODE:-full}" != "no_hauteur" ] && [ "${ITEST_NO_HAUTEUR:-0}" != "1" ]; then
  cp target/hauteur-2.0.0.jar "$ITEST_DIR/plugins/Geyser-Spigot/extensions/hauteur.jar"
fi
# Select a released 26.3 datapack, and fail rather than silently test the vanilla End.
versions=$(curl -fsSL -A "$ua" 'https://api.modrinth.com/v2/project/nullscape/version?game_versions=%5B%2226.3%22%5D&loaders=%5B%22datapack%22%5D')
null_url=$(jq -er '[.[] | select(.version_type == "release") | .files[] | select(.primary == true) | .url][0]' <<<"$versions")
null_sha=$(jq -er '[.[] | select(.version_type == "release") | .files[] | select(.primary == true) | .hashes.sha512][0]' <<<"$versions")
null_name=$(jq -er '[.[] | select(.version_type == "release") | .name][0]' <<<"$versions")
null_version=$(jq -er '[.[] | select(.version_type == "release") | .version_number][0]' <<<"$versions")
printf 'nullscape name=%s version=%s url=%s sha512=%s\n' "$null_name" "$null_version" "$null_url" "$null_sha" > "$ITEST_DIR/nullscape-version.txt"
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
printf 'bedrock-protocol requested=%s\n' '3.61.0' > "$ITEST_DIR/bedrock-protocol-version.txt"
(cd "$ITEST_DIR" && npm install --ignore-scripts --no-audit --no-fund bedrock-protocol@3.61.0)
(cd "$ITEST_DIR" && node -e "try{const p=require('./node_modules/bedrock-protocol/package.json'); console.log('bedrock-protocol installed='+p.version)}catch(e){console.log('bedrock-protocol installed=unknown')}" > "$ITEST_DIR/bedrock-protocol-version-installed.txt")
# raknet-native chooses the prebuild by Linux kernel major, despite the Linux 5 binary also
# targeting x86-64 on this CI runner's Linux 6 kernel. Keep this workaround inside the disposable test.
major=$(uname -r | cut -d. -f1)
if [ "$(uname -s)" = Linux ] && [ "$(uname -m)" = x86_64 ] && [ "$major" != 5 ]; then
  ln -s linux-5-x64 "$ITEST_DIR/node_modules/raknet-native/prebuilds/linux-$major-x64"
fi
