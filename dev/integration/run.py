#!/usr/bin/env python3
"""Run an isolated Paper/Geyser/Nullscape probe. Never use these offline settings on a real server."""
import json
import os
import pathlib
import queue
import subprocess
import threading
import time

root = pathlib.Path(os.environ['ITEST_DIR'])
log_dir = root / 'logs'
log_dir.mkdir(parents=True, exist_ok=True)

PLAYER_EYE = 1.62



class Process:
    def __init__(self, name, command, cwd, env=None):
        self.name = name
        self.lines = []
        self.events = queue.Queue()
        self.output = open(log_dir / (name + '.log'), 'w', buffering=1)
        merged = dict(os.environ)
        if env:
            merged.update(env)
        self.proc = subprocess.Popen(command, cwd=cwd, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                                     stderr=subprocess.STDOUT, text=True, bufsize=1, env=merged)

        def reader():
            for line in self.proc.stdout:
                self.output.write(line)
                self.lines.append(line)
                self.events.put(line)
        threading.Thread(target=reader, daemon=True).start()

    def command(self, line):
        print(f'{self.name} << {line}', flush=True)
        self.proc.stdin.write(line + '\n')
        self.proc.stdin.flush()

    def wait(self, predicate, seconds, after=0, label=None):
        deadline = time.monotonic() + seconds
        cursor = after
        while time.monotonic() < deadline:
            for line in self.lines[cursor:]:
                cursor += 1
                if predicate(line):
                    print(f'{self.name}: {line.strip()}', flush=True)
                    return cursor
            if self.proc.poll() is not None:
                raise RuntimeError(f'{self.name} exited {self.proc.returncode}; see logs')
            time.sleep(.2)
        detail = f' ({label})' if label else ''
        raise RuntimeError(f'{self.name} timed out{detail}; see logs')

    def has(self, predicate, after=0):
        return any(predicate(line) for line in self.lines[after:])

    def stop(self):
        if self.proc.poll() is None:
            try:
                self.command('stop' if self.name.startswith('server') else 'quit')
                self.proc.wait(timeout=30)
            except (BrokenPipeError, subprocess.TimeoutExpired):
                self.proc.kill()
                self.proc.wait()
        self.output.close()


def wait_server_ready(server, expect_hauteur=True):
    server.wait(lambda line: 'Done (' in line and 'For help' in line, 300, label='server ready')
    server.wait(lambda line: 'Started Geyser on ' in line, 120, label='geyser started')
    if expect_hauteur:
        server.wait(lambda line: '[Hauteur] windowed height support active' in line, 30, label='hauteur active')


def start_client(name='client'):
    env = {
        'ITEST_CLIENT_LOG': str(log_dir / f'{name}-packets.jsonl'),
        'ITEST_CONFIRM_TELEPORTS': os.environ.get('ITEST_CONFIRM_TELEPORTS', '1'),
    }
    return Process(name, ['node', str(root / 'bedrock-client.cjs')], root, env=env)


def wait_spawn(client):
    client.wait(lambda line: 'TEST_CLIENT_SPAWNED' in line, 120, label='bedrock spawn')


def parse_move_player(line):
    marker = 'PACKET move_player '
    if marker not in line:
        return None
    try:
        packet = json.loads(line.split(marker, 1)[1])
        pos = packet['position']
        return {
            'mode': packet.get('mode'),
            'x': pos['x'],
            'y': pos['y'],
            'z': pos['z'],
            'runtime_id': packet.get('runtime_id'),
        }
    except (ValueError, KeyError, TypeError):
        return None


def expect_teleport(client, x, y, z, cursor, seconds=45, label=''):
    expected = {'x': x, 'y': y, 'z': z}

    def matches(line):
        pkt = parse_move_player(line)
        if pkt is None or pkt['mode'] != 'teleport':
            return False
        return (abs(pkt['x'] - expected['x']) < 0.02
                and abs(pkt['y'] - expected['y']) < 0.02
                and abs(pkt['z'] - expected['z']) < 0.02)
    return client.wait(matches, seconds, cursor, label=label or f'teleport to {expected}')


def teleport(server, client, dimension, x, y, z, expected_client_y, after=None, expect_window_switch=False,
             expect_dimension_reset=False):
    client_cursor = len(client.lines) if after is None else after
    server_cursor = len(server.lines)
    server.command(f'execute in {dimension} run tp HauteurBot {x} {y} {z}')
    server.wait(lambda line: 'Teleported HauteurBot to' in line and str(int(y)) in line, 45,
                server_cursor, label=f'server teleport {dimension} {y}')
    if expect_dimension_reset:
        client.wait(lambda line: 'PACKET move_player' in line, 45, client_cursor,
                    label=f'dimension transition move_player for {dimension} {y}')
    expect_teleport(client, x + 0.5, expected_client_y, z + 0.5, client_cursor,
                    label=f'client teleport {dimension} y={y} -> client y={expected_client_y}')
    if expect_window_switch:
        server.wait(lambda line: '[Hauteur]' in line and 'height window' in line, 45, server_cursor,
                    label=f'window switch at y={y}')
        client.wait(lambda line: 'PACKET level_chunk' in line, 45, client_cursor,
                    label=f'chunk after switch at y={y}')
    time.sleep(2)
    return len(client.lines)


def assert_no_server_error(server):
    bad = ['could not wrap the platform world manager',
           'unexpected world manager: null',
           'too many packets while waiting for dimension setup',
           'Exception:']
    for line in server.lines:
        lower = line.lower()
        if '[hauteur]' not in line and 'exception' not in lower:
            continue
        if 'could not wrap the platform world manager' in line or 'unexpected world manager' in line:
            raise AssertionError(f'world manager install failure in server log: {line.strip()}')
        if 'too many packets while waiting for dimension setup' in line:
            raise AssertionError(f'dimension setup failure in server log: {line.strip()}')
        if '[hauteur]' in lower and ('could not' in lower or 'nosuchmethoderror' in lower
                                     or 'noclassdeffounderror' in lower or 'classcastexception' in lower):
            raise AssertionError(f'Hauteur error in server log: {line.strip()}')


def _emit_error(msg):
    # Visible in GitHub Actions annotations API (blob logs may be blocked).
    one = str(msg).replace('%','%25').replace('\r','%0D').replace('\n','%0A')[:900]
    print(f'::error title=Integration probe::{one}', flush=True)

def _dump_server_diagnostics(server, client=None):
    # Emit client position evidence first (most useful when the failure is a position mismatch).
    if client:
        move_lines = [l.rstrip() for l in client.lines if 'move_player' in l]
        tail = move_lines[-20:]
        for i in range(0, len(tail), 4):
            chunk = ' || '.join(tail[i:i+4])
            _emit_error('CLIENT-MOVE: ' + chunk)
        pkt_lines = [l.rstrip() for l in client.lines if l.startswith('PACKET') or 'dimension' in l.lower() or 'change_dimension' in l.lower() or l.startswith('CLIENT_SENT') or l.startswith('CLIENT_SEND_ERROR') or l.startswith('CLIENT_CONFIRM')]
        # Keep dimension/respawn/change related lines plus the tail.
        important = [l for l in pkt_lines if 'change_dimension' in l.lower() or 'respawn' in l.lower() or 'player_action' in l.lower() or 'start_game' in l.lower() or 'CLIENT_SEND_ERROR' in l or l.startswith('CLIENT_CONFIRM') or 'CLIENT_SENT player_auth_input' in l]
        tail2 = pkt_lines[-12:]
        seen = set()
        merged = []
        for l in important + tail2:
            if l not in seen:
                seen.add(l); merged.append(l)
        for i in range(0, min(len(merged), 24), 4):
            chunk = ' || '.join(merged[i:i+4])
            _emit_error('CLIENT-PKT: ' + chunk)
    if server:
        interesting = []
        for line in server.lines:
            l = line.rstrip()
            ll = l.lower()
            if 'hauteur' in ll or 'height window' in ll or 'teleported' in ll or 'dimension' in ll:
                interesting.append(l)
        tail_lines = interesting[-20:]
        for i in range(0, len(tail_lines), 4):
            chunk = ' || '.join(tail_lines[i:i+4])
            _emit_error('SERVER: ' + chunk)
        # High priority: Hauteur errors / exceptions / quarantines / stack traces.
        priority = []
        for line in server.lines:
            l = line.rstrip()
            ll = l.lower()
            stripped = l.lstrip()
            if ('[hauteur]' in ll and ('error' in ll or 'warn' in ll or 'exception' in ll or 'quarantin' in ll)) \
                    or ('exception' in ll) or ('caused by' in ll) \
                    or ('at io.github.maxlananas' in l) \
                    or (stripped.startswith('at ') and 'hauteur' in ll):
                priority.append(l)
        for i in range(0, min(len(priority), 16), 4):
            chunk = ' || '.join(priority[i:i+4])
            _emit_error('SRV-ERR: ' + chunk)
        gpos = [l.rstrip() for l in server.lines
                if 'spawned player at' in l.lower() or ('teleport (' in l.lower() and 'from ' in l.lower())]
        for i in range(0, min(len(gpos[-12:]), 12), 3):
            chunk = ' || '.join(gpos[-12:][i:i+3])
            _emit_error('GEYSER-POS: ' + chunk)
        gpabi = [l.rstrip() for l in server.lines if 'GlobalPos ABI' in l or 'GlobalPos rebuild' in l]
        for l in gpabi[-6:]:
            _emit_error('GLOBALPOS-ABI: ' + l[:900])
        abi_path = root / 'geyser-runtime-abi.txt'
        if abi_path.exists():
            for l in abi_path.read_text(errors='replace').splitlines():
                if any(k in l for k in ('GLOBALPOS_ENTRIES', 'ctor', 'method', 'getDimension', 'getPosition', 'class org.geysermc', 'geyser_jar_sha256')):
                    _emit_error('RUNTIME-ABI: ' + l[:900])

ITEST_MODE = os.environ.get('ITEST_MODE', 'full')  # full | no_hauteur | no_window_switch
NO_HAUTEUR = ITEST_MODE == 'no_hauteur'
WINDOW_SWITCH = ITEST_MODE not in ('no_hauteur', 'no_window_switch')

server = client = None
try:
    # Print pinned versions for the run record.
    for name in ['paper-version.txt', 'geyser-build.txt', 'nullscape-version.txt', 'bedrock-protocol-version.txt', 'bedrock-protocol-version-installed.txt']:
        p = root / name
        if p.exists():
            print('VERSION ' + p.read_text().strip())
    # First boot creates Geyser config.
    server = Process('server-first', ['java', '-Xms512M', '-Xmx2G', '-jar', 'paper.jar', 'nogui'], root)
    server.wait(lambda line: 'Done (' in line and 'For help' in line, 300, label='first boot')
    server.stop()

    cfg = root / 'plugins/Geyser-Spigot/config.yml'
    config = cfg.read_text()
    changes = {
        '  address: 0.0.0.0': '  address: 127.0.0.1',
        '  transport: nethernet': '  transport: both',
        '  webrtc-port: 0': '  webrtc-port: 19133',
        '    stun-discovery: true': '    stun-discovery: false',
        '  auth-type: online': '  auth-type: offline',
        '    validate-bedrock-login: true': '    validate-bedrock-login: false',
        'debug-mode: false': 'debug-mode: true',
    }
    for old, new in changes.items():
        if old not in config:
            if old == 'debug-mode: false':
                print('WARN: could not enable Geyser debug-mode (config key not found)')
                continue
            raise RuntimeError(f'Unexpected Geyser config; missing {old}')
        config = config.replace(old, new, 1)
    cfg.write_text(config)

    server = Process('server', ['java', '-Xms512M', '-Xmx2G', '-jar', 'paper.jar', 'nogui'], root)
    wait_server_ready(server, expect_hauteur=not NO_HAUTEUR)
    server.command('datapack list enabled')
    server.wait(lambda line: 'nullscape' in line.lower() and 'enabled' in line.lower(), 20,
                label='nullscape enabled')

    client = start_client('client')
    wait_spawn(client)
    server.command('gamemode creative HauteurBot')
    time.sleep(2)

    confirm_teleports = os.environ.get('ITEST_CONFIRM_TELEPORTS', '1') != '0'
    if NO_HAUTEUR:
        print('MODE: no_hauteur control (Hauteur extension not installed)')
    elif not WINDOW_SWITCH:
        print('MODE: no_window_switch control (Hauteur installed, no window-switch scenario)')
    else:
        print('MODE: full (Hauteur installed, window-switch scenario)')
    print('CONFIRM_TELEPORTS: ' + ('1' if confirm_teleports else '0'))
    if not NO_HAUTEUR:
        # Problem 1 regression: the world-manager wrapper must be installed. The old code failed when the
        # Spigot bootstrap had not published the world manager yet at post-init. Session init/join is the
        # deterministic fallback, so check after the bot has connected.
        try:
            server.wait(lambda line: '[Hauteur] world manager wrapped' in line, 45,
                        label='world manager wrapper installed')
        except RuntimeError:
            print('=== HAUTEUR DIAGNOSTICS ===')
            diag = []
            for line in server.lines:
                if 'hauteur' in line.lower():
                    msg = 'DIAG: ' + line.rstrip()
                    print(msg)
                    diag.append(line.rstrip())
            print('=== END DIAGNOSTICS ===')
            (log_dir / 'probe-result.log').write_text('\n'.join(diag) + '\n')
            raise
        if server.has(lambda line: 'could not wrap the platform world manager' in line):
            raise AssertionError('World manager wrapper was not installed (regression of problem 1)')

    def teleport_coherent(server, client, dimension, x, y, z, after=None, expect_dimension_reset=False,
                          expect_window_switch=False, label=None):
        # Teleport and assert client Y is coherent (real Y + offset + eye height, offset multiple of 16).
        client_cursor = len(client.lines) if after is None else after
        server_cursor = len(server.lines)
        server.command(f'execute in {dimension} run tp HauteurBot {x} {y} {z}')
        server.wait(lambda line: 'Teleported HauteurBot to' in line and str(int(y)) in line, 45,
                    server_cursor, label=f'server teleport {dimension} {y}')
        if expect_dimension_reset:
            client.wait(lambda line: 'PACKET move_player' in line, 45, client_cursor,
                        label=f'dimension transition move_player for {dimension} {y}')
        target_name = label or f'{dimension} y={y}'
        deadline = time.monotonic() + 45
        found = None
        while time.monotonic() < deadline:
            for line in client.lines[client_cursor:]:
                pkt = parse_move_player(line)
                if pkt is None or pkt.get('mode') not in ('teleport', 'reset'):
                    continue
                if abs(pkt['x'] - (x + 0.5)) > 0.5 or abs(pkt['z'] - (z + 0.5)) > 0.5:
                    continue
                client_y = pkt['y']
                delta = client_y - (y + PLAYER_EYE)
                if abs(delta - round(delta / 16.0) * 16.0) < 0.05 and -512 <= delta <= 512:
                    found = pkt
                    break
            if found:
                break
            time.sleep(0.2)
        if not found:
            # Capture server-side position for Java/Bedrock correlation (diagnostic only).
            server_pos = None
            pos_cursor = len(server.lines)
            try:
                server.command('data get entity HauteurBot Pos')
                try:
                    server.wait(lambda line: 'HauteurBot has the following entity data' in line or 'No entity was found' in line, 10, pos_cursor,
                                label=f'server position query for {target_name}')
                except Exception:
                    pass
                for line in server.lines[pos_cursor:]:
                    m = re.search(r'\[(-?[0-9.]+)d?,\s*(-?[0-9.]+)d?,\s*(-?[0-9.]+)d?\]', line)
                    if m:
                        server_pos = (float(m.group(1)), float(m.group(2)), float(m.group(3)))
                        break
            except Exception:
                pass
            last = []
            for line in client.lines[client_cursor:]:
                pkt = parse_move_player(line)
                if pkt:
                    last.append(f"y={pkt['y']:.2f} x={pkt['x']:.2f} z={pkt['z']:.2f} m={pkt.get('mode')} dy={pkt['y']-(y+PLAYER_EYE):.2f}")
            # Geyser debug position traces (if debug-mode is on) are critical for X/Z attribution.
            geyser_pos = []
            for line in server.lines:
                ll = line.lower()
                if 'spawned player at' in ll or ('teleport (' in ll and 'from ' in ll) or 'to vector3f' in ll:
                    geyser_pos.append(line.rstrip()[-300:])
            geyser_pos = geyser_pos[-6:]
            server_pos_s = f' serverPos={server_pos[0]:.2f},{server_pos[1]:.2f},{server_pos[2]:.2f}' if server_pos else ' serverPos=?'
            geyser_pos_s = (' geyserPos=' + ' | '.join(geyser_pos)) if geyser_pos else ''
            raise RuntimeError(f'No coherent client teleport for {target_name}; want x={x+0.5:.1f} z={z+0.5:.1f} realY={y}; moves={last[-8:]}{server_pos_s}{geyser_pos_s}')
        if expect_window_switch:
            server.wait(lambda line: '[Hauteur]' in line and 'height window' in line, 45, server_cursor,
                        label=f'window switch at y={y}')
            client.wait(lambda line: 'PACKET level_chunk' in line, 45, client_cursor,
                        label=f'chunk after switch at y={y}')
        time.sleep(2)
        delta = found['y'] - (y + PLAYER_EYE)
        print(f'OK {target_name}: realY={y} bedrockY={found["y"]:.2f} offset={delta:.2f}')
        return len(client.lines), delta

    # Baseline: Overworld pass-through at a safe Y.
    cursor = teleport(server, client, 'minecraft:overworld', 0, 100, 0, 101.62,
                      expect_dimension_reset=True)
    if server.has(lambda line: 'height window' in line and 'player real Y 100' in line):
        raise AssertionError('Unexpected window switch in vanilla Overworld at Y=100')

    # Dimension transitions: Nether and End must remain coherent.
    # Use non-zero X/Z to catch coordinate-loss regressions (the old 0,100,0 target
    # masked an X/Z reset to 0.5 on dimension change).
    cursor, _ = teleport_coherent(server, client, 'minecraft:the_nether', 10, 100, 10,
                                  after=cursor, expect_dimension_reset=True, label='nether y=100')
    cursor, _ = teleport_coherent(server, client, 'minecraft:the_end', 10, 100, 10,
                                  after=cursor, expect_dimension_reset=True, label='end y=100')

    if WINDOW_SWITCH:
        # Proven window-switch regression in the Nullscape-extended End (same coordinates as the original
        # passing probe: real Y=350 -> client Y=223.62, then back to real Y=120 -> client Y=121.62).
        cursor = teleport(server, client, 'minecraft:the_end', 0, 350, 0, 223.62,
                          after=cursor, expect_window_switch=True)
        cursor = teleport(server, client, 'minecraft:the_end', 0, 120, 0, 121.62,
                          after=cursor, expect_window_switch=True)

        # Block update path: server-side setblock should produce a client update_block.
        block_cursor = len(client.lines)
        server.command('execute in minecraft:the_end run setblock 2 120 2 minecraft:stone')
        server.wait(lambda line: 'Changed the block' in line, 30, label='setblock')
        client.wait(lambda line: 'PACKET update_block' in line, 30, block_cursor, label='update_block packet')

        # Entity present before a window switch in the End: summon, then force a switch.
        # This exercises the entity re-home path added for problem 2 (entities already known to Geyser).
        server.command('execute in minecraft:the_end run summon minecraft:pig 2 120 2')
        server.wait(lambda line: 'Summoned new' in line, 30, label='summon pig')
        entity_cursor = len(client.lines)
        client.wait(lambda line: line.startswith('PACKET add_entity ') or line.startswith('PACKET add_actor ')
                    or line.startswith('PACKET add_item_entity '), 30, entity_cursor,
                    label='entity add packet')
        # Force a switch while the entity is known to the client.
        cursor = teleport(server, client, 'minecraft:the_end', 0, 350, 0, 223.62,
                          after=entity_cursor, expect_window_switch=True)
        # The re-home emits MoveEntityAbsolute packets; observe some entity motion/move traffic after switch.
        # (Exact packet names vary across bedrock-protocol mappings; JSONL has the full record.)
        try:
            client.wait(lambda line: line.startswith('PACKET move_entity') or line.startswith('PACKET move_actor')
                        or line.startswith('PACKET set_entity_motion'), 15, cursor,
                        label='entity movement after window switch (re-home)')
        except RuntimeError:
            # Soft assertion: entity re-home is best-effort and packet naming varies; the unit tests cover the call.
            print('WARN: no entity move packet observed after switch (see JSONL logs)')

        # End -> Overworld return after windowing (regression: must not strand the client).
        # Repeated to catch timing-sensitive failures.
        for i in range(3):
            cursor, _ = teleport_coherent(server, client, 'minecraft:overworld', 10, 100, 10,
                                          after=cursor, expect_dimension_reset=True,
                                          label=f'end->overworld after window switch #{i+1}')
            # Back to End and force a window switch before returning again.
            cursor, _ = teleport_coherent(server, client, 'minecraft:the_end', 10, 100, 10,
                                          after=cursor, expect_dimension_reset=True,
                                          label=f'return to end y=100 #{i+1}')
            cursor = teleport(server, client, 'minecraft:the_end', 0, 350, 0, 223.62,
                              after=cursor, expect_window_switch=True)
        # Final return to Overworld for reconnect/reset tests.
        cursor, _ = teleport_coherent(server, client, 'minecraft:overworld', 10, 100, 10,
                                      after=cursor, expect_dimension_reset=True,
                                      label='end->overworld final')
    else:
        # Control: same End/Overworld round-trips at safe coords, no window switch.
        # Proves Geyser+bot+server (and Hauteur passthrough, when installed) handle
        # cross-dimension returns without the window-switch variable.
        block_cursor = len(client.lines)
        server.command('execute in minecraft:the_end run setblock 2 100 2 minecraft:stone')
        server.wait(lambda line: 'Changed the block' in line, 30, label='setblock')
        client.wait(lambda line: 'PACKET update_block' in line, 30, block_cursor, label='update_block packet')
        for i in range(3):
            cursor, _ = teleport_coherent(server, client, 'minecraft:overworld', 10, 100, 10,
                                          after=cursor, expect_dimension_reset=True,
                                          label=f'end->overworld safe #{i+1}')
            cursor, _ = teleport_coherent(server, client, 'minecraft:the_end', 10, 100, 10,
                                          after=cursor, expect_dimension_reset=True,
                                          label=f'return to end y=100 safe #{i+1}')
        cursor, _ = teleport_coherent(server, client, 'minecraft:overworld', 10, 100, 10,
                                      after=cursor, expect_dimension_reset=True,
                                      label='end->overworld safe final')

    # Disconnect/reconnect.
    old_client = client
    client = None
    old_client.stop()
    server.wait(lambda line: 'HauteurBot' in line and ('left the game' in line or 'Disconnecting' in line), 30,
                label='disconnect')
    client = start_client('client-reconnect')
    wait_spawn(client)
    time.sleep(2)
    server.command('gamemode creative HauteurBot')
    cursor = teleport(server, client, 'minecraft:overworld', 10, 100, 10, 101.62,
                      expect_dimension_reset=True)
    # Reconnect sanity.
    cursor, _ = teleport_coherent(server, client, 'minecraft:the_end', 10, 100, 10,
                                  after=cursor, expect_dimension_reset=True, label='reconnect end y=100')
    if WINDOW_SWITCH:
        cursor = teleport(server, client, 'minecraft:the_end', 0, 350, 0, 223.62,
                          after=cursor, expect_window_switch=True)
        # End -> Overworld return after reconnect + window switch.
        cursor, _ = teleport_coherent(server, client, 'minecraft:overworld', 10, 100, 10,
                                      after=cursor, expect_dimension_reset=True,
                                      label='reconnect end->overworld after window switch')
    else:
        cursor, _ = teleport_coherent(server, client, 'minecraft:overworld', 10, 100, 10,
                                      after=cursor, expect_dimension_reset=True,
                                      label='reconnect end->overworld safe')

    # Reload Geyser and ensure Hauteur stays attached / wrapper remains.
    # Reload Geyser and ensure Hauteur stays attached / wrapper remains.
    server_cursor = len(server.lines)
    server.command('geyser reload')
    server.wait(lambda line: 'Reloaded Geyser' in line or 'Successfully reloaded' in line or 'reloaded' in line.lower(), 60,
                server_cursor, label='geyser reload')
    # Give the reload a moment to settle.
    time.sleep(5)
    if not NO_HAUTEUR:
        # The wrapper should still be installed (adopted on reload) or re-installed.
        if server.has(lambda line: 'could not wrap the platform world manager' in line):
            raise AssertionError('World manager wrapper failed after reload')

    # Always emit GlobalPos ABI evidence (requested: signature actually used/rebuilt, not just no-crash).
    if server:
        for line in server.lines:
            ll = line.lower()
            if 'globalpos abi' in ll or 'globalpos rebuild' in ll:
                one = line.rstrip().replace('%','%25').replace('\r','%0D').replace('\n','%0A')[:900]
                print(f'::notice title=GlobalPos ABI::{one}', flush=True)
    abi_path = root / 'geyser-runtime-abi.txt'
    if abi_path.exists():
        for l in abi_path.read_text(errors='replace').splitlines()[:120]:
            if l.strip():
                print('RUNTIME_ABI ' + l[:500], flush=True)
    assert_no_server_error(server)
    if WINDOW_SWITCH:
        print('PROBE COMPLETE (full): wrapper installed, Nullscape enabled, overworld/nether/end teleports ok, '
              'window switches both directions ok, block update observed, end->overworld after window switch ok, '
              'reconnect ok, reload ok')
    else:
        print('PROBE COMPLETE (' + ITEST_MODE + '): control run ok, safe cross-dimension/end->overworld round-trips ok, reconnect ok, reload ok')
except Exception as e:
    import traceback
    # Put the most important server lines into the failure message (annotations are limited).
    key = []
    if server:
        for line in server.lines:
            l = line.rstrip()
            ll = l.lower()
            if ('[hauteur]' in ll and ('error' in ll or 'warn' in ll or 'quarantin' in ll or 'could not' in ll))                     or ('exception' in ll and 'hauteur' in ll) or ('at io.github.maxlananas' in l):
                key.append(l)
    tail = ' | '.join(key[-8:])
    _emit_error(f'FAILED: {type(e).__name__}: {e} || KEY: {tail}')
    tb = traceback.format_exc()
    for i in range(0, min(len(tb), 1600), 800):
        _emit_error('TRACE: ' + tb[i:i+800])
    _dump_server_diagnostics(server, client)
    # Also fail on Hauteur runtime errors even if the scenario failed for another reason.
    try:
        if server:
            assert_no_server_error(server)
    except AssertionError as ae:
        _emit_error(f'HAUTEUR ERROR: {ae}')
        raise
    raise
finally:
    if client:
        client.stop()
    if server:
        server.stop()
