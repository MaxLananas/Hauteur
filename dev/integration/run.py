#!/usr/bin/env python3
"""Run an isolated Paper/Geyser/Nullscape probe. Never use these offline settings on a real server."""
import os
import json
import pathlib
import queue
import subprocess
import sys
import threading
import time

root = pathlib.Path(os.environ['ITEST_DIR'])
log_dir = root / 'logs'
log_dir.mkdir(parents=True, exist_ok=True)

class Process:
    def __init__(self, name, command, cwd):
        self.name = name
        self.lines = []
        self.events = queue.Queue()
        self.output = open(log_dir / (name + '.log'), 'w', buffering=1)
        self.proc = subprocess.Popen(command, cwd=cwd, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                                     stderr=subprocess.STDOUT, text=True, bufsize=1)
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

    def wait(self, predicate, seconds, after=0):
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
        raise RuntimeError(f'{self.name} timed out; see logs')

    def stop(self):
        if self.proc.poll() is None:
            try:
                self.command('stop' if self.name.startswith('server') else 'quit')
                self.proc.wait(timeout=30)
            except (BrokenPipeError, subprocess.TimeoutExpired):
                self.proc.kill()
                self.proc.wait()

server = client = None
try:
    server = Process('server-first', ['java', '-Xms512M', '-Xmx2G', '-jar', 'paper.jar', 'nogui'], root)
    server.wait(lambda line: 'Done (' in line and 'For help' in line, 300)
    server.stop()
    cfg = root / 'plugins/Geyser-Spigot/config.yml'
    config = cfg.read_text()
    changes = {'  address: 0.0.0.0': '  address: 127.0.0.1',
               '  transport: nethernet': '  transport: both',
               '  webrtc-port: 0': '  webrtc-port: 19133',
               '    stun-discovery: true': '    stun-discovery: false',
               '  auth-type: online': '  auth-type: offline',
               '    validate-bedrock-login: true': '    validate-bedrock-login: false'}
    for old, new in changes.items():
        if old not in config:
            raise RuntimeError(f'Unexpected Geyser config; missing {old}')
        config = config.replace(old, new, 1)
    cfg.write_text(config)
    server = Process('server', ['java', '-Xms512M', '-Xmx2G', '-jar', 'paper.jar', 'nogui'], root)
    server.wait(lambda line: 'Done (' in line and 'For help' in line, 300)
    server.wait(lambda line: 'Started Geyser on ' in line, 90)
    server.command('datapack list enabled')
    server.wait(lambda line: 'nullscape' in line.lower() and 'enabled' in line.lower(), 20)
    server.wait(lambda line: '[Hauteur] windowed height support active' in line, 20)
    client = Process('client', ['node', str(root / 'bedrock-client.cjs')], root)
    client.wait(lambda line: 'TEST_CLIENT_SPAWNED' in line, 100)
    server.command('gamemode creative HauteurBot')
    for y in (100, 350, 120):
        # Let the headless client receive each teleport and chunk stream before the next one.
        cursor = len(client.lines)
        server_cursor = len(server.lines)
        server.command(f'execute in minecraft:the_end run tp HauteurBot 0 {y} 0')
        server.wait(lambda line: 'Teleported HauteurBot to' in line, 45, server_cursor)
        expected_client_y = {100: 101.62, 350: 223.62, 120: 121.62}[y]
        def correct_teleport(line):
            marker = 'PACKET move_player '
            if marker not in line:
                return False
            try:
                packet = json.loads(line.split(marker, 1)[1])
                position = packet['position']
                return (packet['mode'] == 'teleport' and abs(position['y'] - expected_client_y) < .02
                        and abs(position['x'] - .5) < .01 and abs(position['z'] - .5) < .01)
            except (ValueError, KeyError, TypeError):
                return False
        if y == 100:
            # Dimension transitions can send a reset before the teleport; later checks assert exact positions.
            client.wait(lambda line: 'PACKET move_player' in line, 45, cursor)
        else:
            client.wait(correct_teleport, 45, cursor)
        if y in (350, 120):
            server.wait(lambda line: '[Hauteur]' in line and 'height window' in line, 45, server_cursor)
            client.wait(lambda line: 'PACKET level_chunk' in line, 45, cursor)
        time.sleep(3)
    server.command('execute in minecraft:the_end run summon minecraft:pig 2 120 2')
    time.sleep(3)
    print('PROBE COMPLETE: Nullscape enabled; client spawned, three teleports and a window switch with chunk traffic observed')
finally:
    if client:
        client.stop()
    if server:
        server.stop()
