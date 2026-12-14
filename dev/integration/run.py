#!/usr/bin/env python3
"""Run an isolated Paper/Geyser/Nullscape probe. Never use these offline settings on a real server."""
import json
import os
import re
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


def parse_packet_line(line, name):
    marker = f'PACKET {name} '
    if marker not in line:
        return None
    try:
        return json.loads(line.split(marker, 1)[1])
    except (ValueError, TypeError):
        return None


def extract_entity_runtime_id(packet):
    if not isinstance(packet, dict):
        return None
    for k in ('runtime_entity_id', 'runtime_id', 'entity_id_runtime', 'entity_runtime_id', 'entity_id', 'unique_entity_id'):
        v = packet.get(k)
        if v is not None:
            return str(v)
    return None


def extract_entity_position(packet):
    if not isinstance(packet, dict):
        return None
    pos = packet.get('position')
    if isinstance(pos, dict):
        try:
            return (float(pos['x']), float(pos['y']), float(pos['z']))
        except (KeyError, TypeError, ValueError):
            pass
    # Some packet shapes flatten coordinates.
    try:
        if 'x' in packet and 'y' in packet and 'z' in packet:
            return (float(packet['x']), float(packet['y']), float(packet['z']))
    except (TypeError, ValueError):
        pass
    return None


def find_entity_packet(client, names, after=0, runtime_id=None, predicate=None):
    for idx in range(after, len(client.lines)):
        line = client.lines[idx]
        for name in names:
            pkt = parse_packet_line(line, name)
            if pkt is None:
                continue
            rid = extract_entity_runtime_id(pkt)
            pos = extract_entity_position(pkt)
            if runtime_id is not None and rid != str(runtime_id):
                continue
            if predicate is not None and not predicate(name, pkt, rid, pos):
                continue
            return {'index': idx, 'name': name, 'packet': pkt, 'runtime_id': rid, 'position': pos, 'line': line.rstrip()}
    return None


def wait_entity_position(client, names, after, runtime_id, seconds, label, predicate=None):
    deadline = time.monotonic() + seconds
    cursor = after
    while time.monotonic() < deadline:
        found = find_entity_packet(client, names, cursor, runtime_id=runtime_id, predicate=predicate)
        if found and found.get('position') is not None:
            print(f"client: entity {found['name']} rid={found['runtime_id']} pos={found['position']}", flush=True)
            return found
        cursor = len(client.lines)
        time.sleep(0.2)
    # Diagnostic: show what entity packets we did see.
    seen = []
    for idx in range(after, len(client.lines)):
        line = client.lines[idx]
        for name in names:
            pkt = parse_packet_line(line, name)
            if pkt is None:
                continue
            rid = extract_entity_runtime_id(pkt)
            pos = extract_entity_position(pkt)
            seen.append(f'{name} rid={rid} pos={pos}')
    raise RuntimeError(f'client timed out ({label}); candidates={seen[-12:]}; see logs')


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


def assert_server_position(server, x, y, z, label, timeout=15):
    cursor = len(server.lines)
    server.command('data get entity HauteurBot Pos')
    server.wait(lambda line: 'HauteurBot has the following entity data' in line or 'No entity was found' in line, timeout, cursor, label=label)
    for line in server.lines[cursor:]:
        m = re.search(r'\[(-?[0-9.]+)d?,\s*(-?[0-9.]+)d?,\s*(-?[0-9.]+)d?\]', line)
        if m:
            sx, sy, sz = float(m.group(1)), float(m.group(2)), float(m.group(3))
            if abs(sx - x) > 1.5 or abs(sy - y) > 1.5 or abs(sz - z) > 1.5:
                raise AssertionError(f'Server position mismatch ({label}): expected ({x},{y},{z}) got ({sx},{sy},{sz})')
            print(f'OK server pos {label}: ({sx:.2f},{sy:.2f},{sz:.2f})', flush=True)
            return (sx, sy, sz)
    raise AssertionError(f'Could not read server position ({label})')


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
    assert_server_position(server, x, y, z, f'{dimension} y={y} (post-teleport)')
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
        # The server must still hold the real commanded position (ack/frame translation correctness).
        assert_server_position(server, x, y, z, f'{target_name} (post-teleport)')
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

        # Entity present before a window switch in the End: summon, then force switches.
        # This exercises the entity re-home path (problem 2: entities already known to Geyser).
        # The entity is placed at real Y=200, which stays inside both windows used below:
        #   offset 0   (player at real Y=120, bedrock 121.62) => entity bedrock Y ~= 200 + entityOffset
        #   offset 128 (player at real Y=350, bedrock 223.62) => entity bedrock Y ~= 72  + entityOffset
        # The assertion is on the bedrock-Y delta (must match -offset_delta), not on a guessed entity offset.
        server_cursor_before_pig = len(server.lines)
        entity_cursor = len(client.lines)
        server.command('execute in minecraft:the_end run summon minecraft:pig 2 200 2 {NoAI:1b,Silent:1b}')
        server.wait(lambda line: 'Summoned new' in line, 30, server_cursor_before_pig, label='summon pig')
        add_pkt = wait_entity_position(client, ['add_entity', 'add_actor', 'add_item_entity'],
                                       after=entity_cursor, runtime_id=None, seconds=30,
                                       label='entity add packet with position',
                                       predicate=lambda n,p,rid,pos: (
                                           rid is not None and pos is not None
                                           and abs(pos[0] - 2.5) < 3.0 and abs(pos[2] - 2.5) < 3.0
                                           and abs(pos[1] - 200.0) < 12.0))
        entity_rid = add_pkt.get('runtime_id')
        entity_pos_before = add_pkt.get('position')
        if entity_rid is None or entity_pos_before is None:
            raise AssertionError(f'Could not capture summoned entity id/position: {add_pkt}')
        # Sanity: summoned at real Y=200 while offset is 0 (window around y=120) => bedrock Y near 200.
        if abs(entity_pos_before[1] - 200.0) > 12.0:
            raise AssertionError(f'Unexpected summoned entity Y before switch (expected near real Y=200 at offset 0): {entity_pos_before}')
        print(f'OK entity spawned: rid={entity_rid} bedrockPos={entity_pos_before}', flush=True)

        # Force a switch while the entity is known to the client (offset 0 -> 128).
        cursor = teleport(server, client, 'minecraft:the_end', 0, 350, 0, 223.62,
                          after=entity_cursor, expect_window_switch=True)
        expected_after_350 = (entity_pos_before[0], entity_pos_before[1] - 128.0, entity_pos_before[2])
        # Search from entity_cursor (before the switch): rehome packets are emitted during the switch.
        # Match by expected position (authoritative) — runtime-id mapping can differ across packet types.
        try:
            moved = wait_entity_position(client, ['move_entity', 'move_actor_absolute', 'move_entity_absolute'],
                                         after=entity_cursor, runtime_id=entity_rid, seconds=30,
                                         label='entity absolute move after window switch (re-home)',
                                         predicate=lambda n,p,rid,pos: (
                                             pos is not None
                                             and abs(pos[0] - expected_after_350[0]) < 2.0
                                             and abs(pos[1] - expected_after_350[1]) < 3.0
                                             and abs(pos[2] - expected_after_350[2]) < 2.0))
        except RuntimeError:
            moved = wait_entity_position(client, ['move_entity', 'move_actor_absolute', 'move_entity_absolute'],
                                         after=entity_cursor, runtime_id=None, seconds=10,
                                         label='entity absolute move after window switch (re-home, by position)',
                                         predicate=lambda n,p,rid,pos: (
                                             pos is not None
                                             and abs(pos[0] - expected_after_350[0]) < 2.0
                                             and abs(pos[1] - expected_after_350[1]) < 3.0
                                             and abs(pos[2] - expected_after_350[2]) < 2.0))
            print(f'WARN-LEVEL-INFO: entity rehome matched by position, not rid (rid_spawn={entity_rid} rid_move={moved.get("runtime_id")})', flush=True)
        entity_pos_after_350 = moved['position']
        delta_y = entity_pos_after_350[1] - entity_pos_before[1]
        if abs(delta_y - (-128.0)) > 2.0:
            raise AssertionError(
                f'Entity rehome Y delta wrong after 120->350 switch: before={entity_pos_before} after={entity_pos_after_350} deltaY={delta_y} expected=-128')
        if abs(entity_pos_after_350[0] - entity_pos_before[0]) > 2.0 or abs(entity_pos_after_350[2] - entity_pos_before[2]) > 2.0:
            raise AssertionError(
                f'Entity rehome changed X/Z unexpectedly: before={entity_pos_before} after={entity_pos_after_350}')
        print(f'OK entity rehoused on 120->350 switch: deltaY={delta_y:.3f} pos={entity_pos_after_350}', flush=True)

        # Second switch back (offset 128 -> 0): entity must return to original bedrock Y.
        cursor_before_back = moved['index'] + 1
        cursor = teleport(server, client, 'minecraft:the_end', 0, 120, 0, 121.62,
                          after=cursor_before_back, expect_window_switch=True)
        try:
            moved_back = wait_entity_position(client, ['move_entity', 'move_actor_absolute', 'move_entity_absolute'],
                                              after=cursor_before_back, runtime_id=entity_rid, seconds=30,
                                              label='entity absolute move after switch back (re-home)',
                                              predicate=lambda n,p,rid,pos: (
                                                  pos is not None
                                                  and abs(pos[0] - entity_pos_before[0]) < 2.0
                                                  and abs(pos[1] - entity_pos_before[1]) < 3.0
                                                  and abs(pos[2] - entity_pos_before[2]) < 2.0))
        except RuntimeError:
            moved_back = wait_entity_position(client, ['move_entity', 'move_actor_absolute', 'move_entity_absolute'],
                                              after=cursor_before_back, runtime_id=None, seconds=10,
                                              label='entity absolute move after switch back (re-home, by position)',
                                              predicate=lambda n,p,rid,pos: (
                                                  pos is not None
                                                  and abs(pos[0] - entity_pos_before[0]) < 2.0
                                                  and abs(pos[1] - entity_pos_before[1]) < 3.0
                                                  and abs(pos[2] - entity_pos_before[2]) < 2.0))
            print(f'WARN-LEVEL-INFO: entity rehome(back) matched by position, not rid', flush=True)
        entity_pos_back_120 = moved_back['position']
        delta_back = entity_pos_back_120[1] - entity_pos_after_350[1]
        if abs(delta_back - 128.0) > 2.0:
            raise AssertionError(
                f'Entity rehome Y delta wrong after 350->120 switch: before={entity_pos_after_350} after={entity_pos_back_120} deltaY={delta_back} expected=+128')
        if abs(entity_pos_back_120[1] - entity_pos_before[1]) > 2.0:
            raise AssertionError(
                f'Entity did not return to original bedrock Y after 350->120 switch: original={entity_pos_before} after={entity_pos_back_120}')
        print(f'OK entity rehoused on 350->120 switch: deltaY={delta_back:.3f} pos={entity_pos_back_120}', flush=True)

        # End -> Overworld return after windowing (regression: must not strand the client).
        # Repeated to catch timing-sensitive failures.
        cursor_before_last_350 = cursor
        for i in range(3):
            cursor, _ = teleport_coherent(server, client, 'minecraft:overworld', 10, 100, 10,
                                          after=cursor, expect_dimension_reset=True,
                                          label=f'end->overworld after window switch #{i+1}')
            # Back to End and force a window switch before returning again.
            cursor, _ = teleport_coherent(server, client, 'minecraft:the_end', 10, 100, 10,
                                          after=cursor, expect_dimension_reset=True,
                                          label=f'return to end y=100 #{i+1}')
            cursor_before_last_350 = cursor
            cursor = teleport(server, client, 'minecraft:the_end', 0, 350, 0, 223.62,
                              after=cursor, expect_window_switch=True)
        # After repeated switches the rehomed entity must still be at the expected window position.
        # Last loop iteration ended at End real Y=350 (offset 128), so entity bedrock Y must be ~original-128.
        # Scan from BEFORE the last switch (rehome packets are emitted during the switch).
        expected_repeat = (entity_pos_before[0], entity_pos_before[1] - 128.0, entity_pos_before[2])
        moved_repeat = None
        for idx in range(cursor_before_last_350, len(client.lines)):
            line = client.lines[idx]
            for name in ['move_entity', 'move_actor_absolute', 'move_entity_absolute']:
                pkt = parse_packet_line(line, name)
                if pkt is None:
                    continue
                pos = extract_entity_position(pkt)
                if pos is None:
                    continue
                if abs(pos[0] - expected_repeat[0]) < 2.0 and abs(pos[1] - expected_repeat[1]) < 3.0 and abs(pos[2] - expected_repeat[2]) < 2.0:
                    moved_repeat = {'index': idx, 'name': name, 'packet': pkt, 'runtime_id': extract_entity_runtime_id(pkt), 'position': pos}
        if moved_repeat is None:
            # Diagnostic
            seen = []
            for idx in range(max(cursor_before_last_350, len(client.lines)-400), len(client.lines)):
                line = client.lines[idx]
                for name in ['move_entity', 'move_actor_absolute', 'move_entity_absolute']:
                    pkt = parse_packet_line(line, name)
                    if pkt is None:
                        continue
                    seen.append(f"{name} rid={extract_entity_runtime_id(pkt)} pos={extract_entity_position(pkt)}")
            raise RuntimeError(f'Entity not at expected position after repeated switches: expected={expected_repeat} candidates={seen[-15:]}')
        print(f"OK entity still rehoused after repeated switches: pos={moved_repeat['position']} rid={moved_repeat['runtime_id']}", flush=True)

        # Vehicle (boat) — same re-home code path, different entity category.
        # Summon at real Y=200 (overlap window). Assert absolute move on switch.
        server_cursor_before_boat = len(server.lines)
        boat_cursor = len(client.lines)
        server.command('execute in minecraft:the_end run summon minecraft:oak_boat 20 200 20 {NoGravity:1b,Invulnerable:1b}')
        server.wait(lambda line: 'Summoned new' in line, 30, server_cursor_before_boat, label='summon boat')
        boat_add = wait_entity_position(client, ['add_entity', 'add_actor'],
                                        after=boat_cursor, runtime_id=None, seconds=30,
                                        label='boat add packet with position',
                                        predicate=lambda n,p,rid,pos: (
                                            rid is not None and str(rid) != str(entity_rid) and pos is not None
                                            and abs(pos[0] - 20.5) < 3.0 and abs(pos[2] - 20.5) < 3.0
                                            and abs(pos[1] - 72.0) < 12.0))
        boat_rid = boat_add['runtime_id']
        boat_pos_before = boat_add['position']
        # We are currently at End y=350 (offset 128). Boat summoned at real Y=200 should be at bedrock ~72.
        if abs(boat_pos_before[1] - 72.0) > 12.0:
            raise AssertionError(f'Unexpected boat Y before switch (expected near realY=200 minus offset 128 => ~72): {boat_pos_before}')
        # Switch to y=120 (offset 0) and assert delta +128.
        cursor = teleport(server, client, 'minecraft:the_end', 0, 120, 0, 121.62,
                          after=boat_cursor, expect_window_switch=True)
        expected_boat = (boat_pos_before[0], boat_pos_before[1] + 128.0, boat_pos_before[2])
        # Search from boat_cursor (before switch): rehome packets are emitted during the switch.
        try:
            boat_moved = wait_entity_position(client, ['move_entity', 'move_actor_absolute', 'move_entity_absolute'],
                                              after=boat_cursor, runtime_id=boat_rid, seconds=30,
                                              label='boat absolute move after window switch (re-home)',
                                              predicate=lambda n,p,rid,pos: (
                                                  pos is not None
                                                  and abs(pos[0] - expected_boat[0]) < 3.0
                                                  and abs(pos[1] - expected_boat[1]) < 3.0
                                                  and abs(pos[2] - expected_boat[2]) < 3.0))
        except RuntimeError:
            boat_moved = wait_entity_position(client, ['move_entity', 'move_actor_absolute', 'move_entity_absolute'],
                                              after=boat_cursor, runtime_id=None, seconds=10,
                                              label='boat absolute move after window switch (re-home, by position)',
                                              predicate=lambda n,p,rid,pos: (
                                                  pos is not None
                                                  and abs(pos[0] - expected_boat[0]) < 3.0
                                                  and abs(pos[1] - expected_boat[1]) < 3.0
                                                  and abs(pos[2] - expected_boat[2]) < 3.0))
            print(f'WARN-LEVEL-INFO: boat rehome matched by position, not rid', flush=True)
        boat_delta = boat_moved['position'][1] - boat_pos_before[1]
        if abs(boat_delta - 128.0) > 2.0:
            raise AssertionError(f'Boat rehome Y delta wrong after 350->120: before={boat_pos_before} after={boat_moved["position"]} deltaY={boat_delta} expected=+128')
        print(f'OK vehicle (boat) rehoused: rid={boat_rid} deltaY={boat_delta:.3f} pos={boat_moved["position"]}', flush=True)

        # Vehicle WITH PASSENGER (pig riding boat) — required category.
        # Summon boat + pig at same position, mount pig on boat, then verify both rehoused on switch.
        mount_cursor = len(client.lines)
        server_cursor_before = len(server.lines)
        server.command('execute in minecraft:the_end run summon minecraft:oak_boat 30 200 30 {NoGravity:1b,Invulnerable:1b}')
        server.wait(lambda line: 'Summoned new' in line, 30, server_cursor_before, label='summon mount boat')
        boat2_add = wait_entity_position(client, ['add_entity', 'add_actor'],
                                         after=mount_cursor, runtime_id=None, seconds=30,
                                         label='mount-boat add packet',
                                         predicate=lambda n,p,rid,pos: (
                                             rid is not None and pos is not None
                                             and abs(pos[0] - 30.5) < 3.0 and abs(pos[2] - 30.5) < 3.0
                                             and abs(pos[1] - 200.0) < 12.0))
        server_cursor_before = len(server.lines)
        pig2_cursor = len(client.lines)
        server.command('execute in minecraft:the_end run summon minecraft:pig 30 200 30 {NoAI:1b,Silent:1b,Invulnerable:1b,Age:0}')
        server.wait(lambda line: 'Summoned new' in line, 30, server_cursor_before, label='summon passenger pig')
        pig2_add = wait_entity_position(client, ['add_entity', 'add_actor'],
                                        after=pig2_cursor, runtime_id=None, seconds=30,
                                        label='passenger pig add packet',
                                        predicate=lambda n,p,rid,pos: (
                                            rid is not None and str(rid) != str(boat2_add['runtime_id']) and pos is not None
                                            and abs(pos[0] - 30.5) < 3.0 and abs(pos[2] - 30.5) < 3.0
                                            and abs(pos[1] - 200.0) < 12.0))
        server_cursor_before = len(server.lines)
        server.command('execute in minecraft:the_end run ride @e[type=minecraft:pig,x=30,y=200,z=30,distance=..6,limit=1,sort=nearest] mount @e[type=minecraft:oak_boat,x=30,y=200,z=30,distance=..6,limit=1,sort=nearest]')
        time.sleep(1)
        # Confirm mount server-side (Passengers[0] exists on the boat).
        server_cursor_before = len(server.lines)
        server.command('execute in minecraft:the_end run execute as @e[type=minecraft:oak_boat,x=30,y=200,z=30,distance=..6,limit=1,sort=nearest] if data entity @s Passengers[0] run say HAUTEUR_MOUNT_OK')
        server.wait(lambda line: 'HAUTEUR_MOUNT_OK' in line, 10, server_cursor_before, label='mount confirmed (Passengers[0])')
        print('OK vehicle+passenger mount confirmed by server', flush=True)
        # Switch 120 (offset 0) -> 350 (offset 128) to observe rehome for both mounted entities.
        before_mount_switch = len(client.lines)
        cursor = teleport(server, client, 'minecraft:the_end', 0, 350, 0, 223.62,
                          after=before_mount_switch, expect_window_switch=True)
        expected_boat2 = (boat2_add['position'][0], boat2_add['position'][1] - 128.0, boat2_add['position'][2])
        expected_pig2 = (pig2_add['position'][0], pig2_add['position'][1] - 128.0, pig2_add['position'][2])
        boat2_rid = boat2_add['runtime_id']
        pig2_rid = pig2_add['runtime_id']
        for label, rid in [('mount_boat', boat2_rid), ('passenger_pig', pig2_rid)]:
            if str(rid) in (str(entity_rid), str(boat_rid)):
                raise AssertionError(f'{label} runtime_id collides with previous test entity: rid={rid} entity_rid={entity_rid} boat_rid={boat_rid}')
        if str(boat2_rid) == str(pig2_rid):
            raise AssertionError(f'mount boat and passenger pig have same runtime_id: {boat2_rid}')
        boat2_moved = None
        pig2_moved = None
        deadline = time.time() + 30
        while time.time() < deadline and (boat2_moved is None or pig2_moved is None):
            for idx in range(before_mount_switch, len(client.lines)):
                line = client.lines[idx]
                for name in ['move_entity', 'move_actor_absolute', 'move_entity_absolute']:
                    pkt = parse_packet_line(line, name)
                    if pkt is None:
                        continue
                    pos = extract_entity_position(pkt)
                    rid = extract_entity_runtime_id(pkt)
                    if pos is None or rid is None:
                        continue
                    near_boat2 = abs(pos[0]-expected_boat2[0]) < 3.0 and abs(pos[1]-expected_boat2[1]) < 3.0 and abs(pos[2]-expected_boat2[2]) < 3.0
                    near_pig2 = abs(pos[0]-expected_pig2[0]) < 3.0 and abs(pos[1]-expected_pig2[1]) < 3.0 and abs(pos[2]-expected_pig2[2]) < 3.0
                    # Prefer stable runtime_id identity; require position to match too.
                    if boat2_moved is None and str(rid) == str(boat2_rid) and near_boat2:
                        boat2_moved = {'index': idx, 'name': name, 'runtime_id': rid, 'position': pos, 'matched': 'rid'}
                    if pig2_moved is None and str(rid) == str(pig2_rid) and near_pig2:
                        pig2_moved = {'index': idx, 'name': name, 'runtime_id': rid, 'position': pos, 'matched': 'rid'}
            if boat2_moved is None or pig2_moved is None:
                time.sleep(0.25)
        # Fallback: match by known runtime_id even if position tolerance needs to be wider (should not happen).
        if boat2_moved is None or pig2_moved is None:
            for idx in range(before_mount_switch, len(client.lines)):
                line = client.lines[idx]
                for name in ['move_entity', 'move_actor_absolute', 'move_entity_absolute']:
                    pkt = parse_packet_line(line, name)
                    if pkt is None:
                        continue
                    pos = extract_entity_position(pkt)
                    rid = extract_entity_runtime_id(pkt)
                    if pos is None or rid is None:
                        continue
                    near_any = (abs(pos[0]-expected_boat2[0]) < 3.0 and abs(pos[1]-expected_boat2[1]) < 3.0 and abs(pos[2]-expected_boat2[2]) < 3.0)
                    if not near_any:
                        continue
                    if boat2_moved is None and str(rid) == str(boat2_rid):
                        boat2_moved = {'index': idx, 'name': name, 'runtime_id': rid, 'position': pos, 'matched': 'rid-late'}
                    if pig2_moved is None and str(rid) == str(pig2_rid):
                        pig2_moved = {'index': idx, 'name': name, 'runtime_id': rid, 'position': pos, 'matched': 'rid-late'}
        if boat2_moved is None or pig2_moved is None:
            seen = []
            for idx in range(max(before_mount_switch, len(client.lines)-400), len(client.lines)):
                line = client.lines[idx]
                for name in ['move_entity', 'move_actor_absolute', 'move_entity_absolute']:
                    pkt = parse_packet_line(line, name)
                    if pkt is None:
                        continue
                    seen.append(f"{name} rid={extract_entity_runtime_id(pkt)} pos={extract_entity_position(pkt)}")
            raise RuntimeError(
                f'Passenger/vehicle rehome missing after window switch: boat2={boat2_moved} pig2={pig2_moved} '
                f'expected_boat2={expected_boat2} expected_pig2={expected_pig2} '
                f'boat2_rid={boat2_rid} pig2_rid={pig2_rid} candidates={seen[-20:]}')
        if str(boat2_moved['runtime_id']) == str(pig2_moved['runtime_id']):
            raise AssertionError(
                f'Passenger/vehicle rehome matched same runtime_id (ambiguous identity): boat2={boat2_moved} pig2={pig2_moved}')
        if str(boat2_moved['runtime_id']) != str(boat2_rid) or str(pig2_moved['runtime_id']) != str(pig2_rid):
            print(f'WARN-LEVEL-INFO: passenger/vehicle rehome matched by position fallback (boat rid expected={boat2_rid} got={boat2_moved["runtime_id"]}, pig rid expected={pig2_rid} got={pig2_moved["runtime_id"]})', flush=True)
        print(f"OK vehicle+passenger rehoused (switch to 350): boat rid={boat2_moved['runtime_id']} pos={boat2_moved['position']} "
              f"passenger rid={pig2_moved['runtime_id']} pos={pig2_moved['position']} "
              f"boat_match={boat2_moved['matched']} passenger_match={pig2_moved['matched']}", flush=True)

        # Switch back to 120 (offset 0) and verify both return (identity + position after each switch).
        before_mount_back = len(client.lines)
        cursor = teleport(server, client, 'minecraft:the_end', 0, 120, 0, 121.62,
                          after=before_mount_back, expect_window_switch=True)
        back_boat2 = None
        back_pig2 = None
        deadline = time.time() + 30
        while time.time() < deadline and (back_boat2 is None or back_pig2 is None):
            for idx in range(before_mount_back, len(client.lines)):
                line = client.lines[idx]
                for name in ['move_entity', 'move_actor_absolute', 'move_entity_absolute']:
                    pkt = parse_packet_line(line, name)
                    if pkt is None:
                        continue
                    pos = extract_entity_position(pkt)
                    rid = extract_entity_runtime_id(pkt)
                    if pos is None or rid is None:
                        continue
                    near_boat2_back = abs(pos[0]-boat2_add['position'][0]) < 3.0 and abs(pos[1]-boat2_add['position'][1]) < 3.0 and abs(pos[2]-boat2_add['position'][2]) < 3.0
                    near_pig2_back = abs(pos[0]-pig2_add['position'][0]) < 3.0 and abs(pos[1]-pig2_add['position'][1]) < 3.0 and abs(pos[2]-pig2_add['position'][2]) < 3.0
                    if back_boat2 is None and str(rid) == str(boat2_rid) and near_boat2_back:
                        back_boat2 = {'index': idx, 'name': name, 'runtime_id': rid, 'position': pos}
                    if back_pig2 is None and str(rid) == str(pig2_rid) and near_pig2_back:
                        back_pig2 = {'index': idx, 'name': name, 'runtime_id': rid, 'position': pos}
            if back_boat2 is None or back_pig2 is None:
                time.sleep(0.25)
        if back_boat2 is None or back_pig2 is None:
            seen = []
            for idx in range(max(before_mount_back, len(client.lines)-400), len(client.lines)):
                line = client.lines[idx]
                for name in ['move_entity', 'move_actor_absolute', 'move_entity_absolute']:
                    pkt = parse_packet_line(line, name)
                    if pkt is None:
                        continue
                    seen.append(f"{name} rid={extract_entity_runtime_id(pkt)} pos={extract_entity_position(pkt)}")
            raise RuntimeError(
                f'Passenger/vehicle rehome missing on switch back: boat2={back_boat2} pig2={back_pig2} '
                f'expected_boat2={boat2_add["position"]} expected_pig2={pig2_add["position"]} candidates={seen[-20:]}')
        print(f"OK vehicle+passenger rehoused back (switch to 120): boat rid={back_boat2['runtime_id']} pos={back_boat2['position']} "
              f"passenger rid={back_pig2['runtime_id']} pos={back_pig2['position']}", flush=True)

        # Item frame (hanging/block-entity representation) — must be rehoused or safely hidden, never left at wrong Y.
        frame_cursor = len(client.lines)
        server_cursor_before = len(server.lines)
        server.command('execute in minecraft:the_end run setblock 40 200 40 minecraft:stone')
        server.wait(lambda line: 'Changed the block' in line, 30, server_cursor_before, label='setblock for item frame')
        server_cursor_before = len(server.lines)
        server.command('execute in minecraft:the_end run summon minecraft:item_frame 40 201 40 {Facing:1b,Fixed:1b,Item:{id:"minecraft:stone",count:1}}')
        server.wait(lambda line: 'Summoned new' in line, 30, server_cursor_before, label='summon item frame')
        # Observe block_entity_data/update_block at expected bedrock position (offset 0 => y around 201).
        frame_seen = None
        deadline = time.time() + 20
        while time.time() < deadline and frame_seen is None:
            for idx in range(frame_cursor, len(client.lines)):
                line = client.lines[idx]
                for pkt_name in ('block_entity_data', 'update_block'):
                    pkt = parse_packet_line(line, pkt_name)
                    if pkt is None:
                        continue
                    pos = pkt.get('position') or pkt.get('block_position') or {}
                    x, y, z = pos.get('x'), pos.get('y'), pos.get('z')
                    if x == 40 and z == 40 and y is not None and abs(int(y) - 201) <= 2:
                        frame_seen = {'index': idx, 'name': pkt_name, 'pos': (int(x), int(y), int(z)), 'packet': pkt}
                        break
                if frame_seen is not None:
                    break
            if frame_seen is None:
                time.sleep(0.25)
        if frame_seen is None:
            # Fallback: observe any block_entity_data near the target XZ
            cands = []
            for idx in range(frame_cursor, len(client.lines)):
                line = client.lines[idx]
                for pkt_name in ('block_entity_data', 'update_block'):
                    pkt = parse_packet_line(line, pkt_name)
                    if pkt is None:
                        continue
                    pos = pkt.get('position') or pkt.get('block_position') or {}
                    if pos.get('x') == 40 and pos.get('z') == 40:
                        cands.append((pkt_name, pos))
            raise RuntimeError(f'Item frame Bedrock block not observed at expected position before switch; candidates_xz40_40={cands[-10:]}')
        print(f"OK item frame observed before switch: {frame_seen['name']} pos={frame_seen['pos']}", flush=True)

        # Switch to 350 (offset 128). Correct rehome => representation at y ~ 73 (201-128).
        before_frame_switch = len(client.lines)
        cursor = teleport(server, client, 'minecraft:the_end', 0, 350, 0, 223.62,
                          after=before_frame_switch, expect_window_switch=True)
        frame_new = None
        deadline = time.time() + 30
        while time.time() < deadline and frame_new is None:
            for idx in range(before_frame_switch, len(client.lines)):
                line = client.lines[idx]
                for pkt_name in ('block_entity_data', 'update_block'):
                    pkt = parse_packet_line(line, pkt_name)
                    if pkt is None:
                        continue
                    pos = pkt.get('position') or pkt.get('block_position') or {}
                    x, y, z = pos.get('x'), pos.get('y'), pos.get('z')
                    if x == 40 and z == 40 and y is not None and abs(int(y) - 73) <= 2:
                        frame_new = {'index': idx, 'name': pkt_name, 'pos': (int(x), int(y), int(z))}
                        break
                if frame_new is not None:
                    break
            if frame_new is None:
                time.sleep(0.25)
        if frame_new is None:
            cands = []
            for idx in range(before_frame_switch, len(client.lines)):
                line = client.lines[idx]
                for pkt_name in ('block_entity_data', 'update_block'):
                    pkt = parse_packet_line(line, pkt_name)
                    if pkt is None:
                        continue
                    pos = pkt.get('position') or pkt.get('block_position') or {}
                    if pos.get('x') == 40 and pos.get('z') == 40:
                        cands.append((pkt_name, pos))
            raise RuntimeError(
                f'Item frame NOT rehoused to expected bedrock position after window switch '
                f'(expected y~73 at x=40,z=40, offset 128): candidates_xz40_40={cands[-15:]}')
        print(f"OK item frame rehoused after switch: {frame_new['name']} pos={frame_new['pos']}", flush=True)

        # Switch back to 120 (offset 0) and verify frame returns to original y.
        before_frame_back = len(client.lines)
        cursor = teleport(server, client, 'minecraft:the_end', 0, 120, 0, 121.62,
                          after=before_frame_back, expect_window_switch=True)
        frame_back = None
        deadline = time.time() + 30
        while time.time() < deadline and frame_back is None:
            for idx in range(before_frame_back, len(client.lines)):
                line = client.lines[idx]
                for pkt_name in ('block_entity_data', 'update_block'):
                    pkt = parse_packet_line(line, pkt_name)
                    if pkt is None:
                        continue
                    pos = pkt.get('position') or pkt.get('block_position') or {}
                    x, y, z = pos.get('x'), pos.get('y'), pos.get('z')
                    if x == 40 and z == 40 and y is not None and abs(int(y) - 201) <= 2:
                        frame_back = {'index': idx, 'name': pkt_name, 'pos': (int(x), int(y), int(z))}
                        break
                if frame_back is not None:
                    break
            if frame_back is None:
                time.sleep(0.25)
        if frame_back is None:
            cands = []
            for idx in range(before_frame_back, len(client.lines)):
                line = client.lines[idx]
                for pkt_name in ('block_entity_data', 'update_block'):
                    pkt = parse_packet_line(line, pkt_name)
                    if pkt is None:
                        continue
                    pos = pkt.get('position') or pkt.get('block_position') or {}
                    if pos.get('x') == 40 and pos.get('z') == 40:
                        cands.append((pkt_name, pos))
            raise RuntimeError(f'Item frame NOT restored after switch back: candidates_xz40_40={cands[-15:]}')
        print(f"OK item frame restored after switch back: {frame_back['name']} pos={frame_back['pos']}", flush=True)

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
    globalpos_abi_lines = []
    globalpos_rebuild_lines = []
    if server:
        for line in server.lines:
            ll = line.lower()
            if 'globalpos abi' in ll or 'globalpos rebuild' in ll:
                one = line.rstrip().replace('%','%25').replace('\r','%0D').replace('\n','%0A')[:900]
                print(f'::notice title=GlobalPos ABI::{one}', flush=True)
                if 'globalpos abi' in ll:
                    globalpos_abi_lines.append(line.rstrip())
                if 'globalpos rebuild' in ll:
                    globalpos_rebuild_lines.append(line.rstrip())
    abi_path = root / 'geyser-runtime-abi.txt'
    if abi_path.exists():
        for l in abi_path.read_text(errors='replace').splitlines()[:120]:
            if l.strip():
                print('RUNTIME_ABI ' + l[:500], flush=True)
    if not NO_HAUTEUR:
        # The full/no_window_switch modes must exercise the real GlobalPos rebuild path.
        # Log presence alone is not enough: require the rebuilt dimension/position to be logged.
        if not globalpos_abi_lines:
            raise AssertionError('Missing GlobalPos ABI runtime log (GlobalPos path was not exercised)')
        if not globalpos_rebuild_lines:
            raise AssertionError('Missing GlobalPos rebuild runtime log (GlobalPos rebuild path was not exercised)')
        rebuild = globalpos_rebuild_lines[-1]
        for required in ('originalDimension=', 'originalPosition=', 'rebuiltDimension=', 'rebuiltPosition='):
            if required not in rebuild:
                raise AssertionError(f'GlobalPos rebuild log missing {required}: {rebuild[:500]}')
        # Dimension must be preserved across rebuild.
        import re as _re
        m_orig = _re.search(r'originalDimension=([^ ]+)', rebuild)
        m_reb = _re.search(r'rebuiltDimension=([^ ]+)', rebuild)
        if not m_orig or not m_reb:
            raise AssertionError(f'GlobalPos rebuild log missing dimension values: {rebuild[:500]}')
        if m_orig.group(1) != m_reb.group(1):
            raise AssertionError(f'GlobalPos rebuild changed dimension: {m_orig.group(1)} -> {m_reb.group(1)}')
        # Position must be present and differ only as expected by offset application (Y shifted, X/Z preserved).
        m_op = _re.search(r'originalPosition=\(([-0-9]+), ([-0-9]+), ([-0-9]+)\)', rebuild)
        m_rp = _re.search(r'rebuiltPosition=\(([-0-9]+), ([-0-9]+), ([-0-9]+)\)', rebuild)
        if not m_op or not m_rp:
            raise AssertionError(f'GlobalPos rebuild log missing parseable positions: {rebuild[:500]}')
        ox, oy, oz = map(int, m_op.groups())
        rx, ry, rz = map(int, m_rp.groups())
        if (ox, oz) != (rx, rz):
            raise AssertionError(f'GlobalPos rebuild changed X/Z: ({ox},{oy},{oz}) -> ({rx},{ry},{rz})')
        if oy == ry:
            # A rebuild that keeps Y identical means either no offset was applied or the wrong value was copied.
            # This is only acceptable if the active offset is actually 0; but rebuild is logged only when a
            # SetDefaultSpawnPosition was transformed (offset != 0 at apply() entry). Treat as suspicious.
            raise AssertionError(f'GlobalPos rebuild did not change Y (offset not applied?): ({ox},{oy},{oz}) -> ({rx},{ry},{rz})')
        if (ry - oy) % 16 != 0:
            raise AssertionError(f'GlobalPos rebuild deltaY is not a 16-block multiple (unexpected offset): ({ox},{oy},{oz}) -> ({rx},{ry},{rz}) deltaY={ry-oy}')
        print(f'OK GlobalPos rebuild verified: dim={m_orig.group(1)} pos=({ox},{oy},{oz})->({rx},{ry},{rz}) deltaY={ry-oy}')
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
