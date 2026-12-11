'use strict'
// Headless protocol probe, not the official Bedrock client. Runs only against the isolated CI server.
const fs = require('fs')
const bedrock = require('bedrock-protocol')

const out = fs.createWriteStream(process.env.ITEST_CLIENT_LOG || 'client-packets.jsonl', { flags: 'a' })
const CONFIRM_TELEPORTS = process.env.ITEST_CONFIRM_TELEPORTS !== '0'
const client = bedrock.createClient({
  host: '127.0.0.1',
  port: 19132,
  username: 'HauteurBot',
  offline: true,
  version: '1.26.60',
  raknetBackend: 'raknet-native',
  skipPing: true,
  connectTimeout: 60000
})

let spawned = false
let runtimeEntityId = null
const timer = setTimeout(() => { console.error('TIMEOUT'); client.close(); process.exit(1) }, 300000)

function log(obj) {
  const line = JSON.stringify(obj, (_, v) => typeof v === 'bigint' ? v.toString() : v)
  console.log(line)
  out.write(line + '\n')
}

function queueSafe(name, params) {
  try {
    client.queue(name, params)
    console.log('CLIENT_SENT ' + name + ' ' + JSON.stringify(params, (_, v) => typeof v === 'bigint' ? v.toString() : v))
  } catch (e) {
    console.error('CLIENT_SEND_ERROR ' + name + ' ' + (e && e.stack || e))
  }
}

client.on('spawn', () => { spawned = true; console.log('TEST_CLIENT_SPAWNED') })

client.on('packet', (packet) => {
  const name = packet?.data?.name
  if (!name) return
  const p = packet.data.params
  if (name === 'start_game') {
    runtimeEntityId = p.runtime_entity_id
    const runtimeEntityIdStr = p.runtime_entity_id?.toString?.() ?? p.runtime_entity_id
    log({ type: 'packet', name, runtime_entity_id: runtimeEntityIdStr, position: p.player_position, dimension: p.dimension })
    return
  }
  // Dimension change: Geyser sends ChangeDimensionPacket, then (after empty chunks)
  // a PlayerActionPacket with action=dimension_change_ack (DIMENSION_CHANGE_SUCCESS, wire 14).
  // The real Bedrock client responds to that server PlayerActionPacket with the same ack.
  // Geyser's BedrockPlayerActionTranslator then sends PlayStatus.PLAYER_SPAWN.
  // Do NOT ack on change_dimension itself: that is too early (before empty chunks / server's
  // DIMENSION_CHANGE_SUCCESS) and causes premature PLAYER_SPAWN (wrong trigger vs Geyser source).
  if (name === 'change_dimension') {
    log({ type: 'packet', name, params: p })
    console.log('PACKET', name, JSON.stringify(p, (_, v) => typeof v === 'bigint' ? v.toString() : v))
    return
  }
  // Geyser sends player_action DIMENSION_CHANGE_SUCCESS to the client; reply with the same ack.
  if (name === 'player_action' && p && (p.action === 'dimension_change_ack' || p.action === 'dimension_change_success' || p.action === 14)) {
    log({ type: 'packet', name, params: p })
    console.log('PACKET', name, JSON.stringify(p, (_, v) => typeof v === 'bigint' ? v.toString() : v))
    if (runtimeEntityId !== null && runtimeEntityId !== undefined) {
      queueSafe('player_action', {
        runtime_entity_id: runtimeEntityId,
        action: p.action, // echo the action name the protocol uses
        position: { x: 0, y: 0, z: 0 },
        result_position: { x: 0, y: 0, z: 0 },
        face: 0
      })
    }
    return
  }
  // Respawn: Geyser sends RespawnPacket SERVER_READY during spawn/dimension spawn.
  // Real client responds with CLIENT_READY (state 2); Geyser translates it to ServerboundClientCommandPacket.
  if (name === 'respawn' && p && p.state === 1) {
    log({ type: 'packet', name, params: p })
    queueSafe('respawn', {
      position: p.position || { x: 0, y: 0, z: 0 },
      state: 2,
      runtime_entity_id: p.runtime_entity_id ?? runtimeEntityId ?? 0
    })
    return
  }
  // Confirm server teleports so Geyser can clear unconfirmedTeleport.
  // Geyser BedrockMovePlayer.translate() (PlayerAuthInput path) does:
  //   if (session.getUnconfirmedTeleport() != null) {
  //     session.confirmTeleport(packet.getPosition().down(VanillaEntities.PLAYER_ENTITY_OFFSET));
  //     return;
  //   }
  // confirmTeleport() clears only when reported position matches TeleportCache.adjustedPosition
  // (tolerance 0.1). SessionPlayerEntity.bedrockPosition() returns
  // unconfirmedTeleport.adjustedPosition.up(getOffset()) while pending; the move_player packet
  // we receive carries that same bedrock position. Echoing it as PlayerAuthInput.position makes
  // down(PLAYER_ENTITY_OFFSET) match adjustedPosition and clears the stale teleport.
  // Without this, stale unconfirmedTeleport leaks across dimension changes (Bug B/A symptom).
  // Geyser 2.12.2 handles movement via PlayerAuthInput (no BedrockMovePlayer packet translator).
  if (CONFIRM_TELEPORTS && name === 'move_player' && p && (p.mode === 'teleport' || p.mode === 'reset')) {
    const rid = p.runtime_id ?? p.runtime_entity_id
    const myRid = runtimeEntityId
    if (myRid === null || myRid === undefined || String(rid) === String(myRid)) {
      const pos = p.position || { x: 0, y: 0, z: 0 }
      const pitch = Number(p.pitch ?? 0)
      const yaw = Number(p.yaw ?? 0)
      const headYaw = Number(p.head_yaw ?? yaw)
      const tick = BigInt(p.tick ?? 0)
      queueSafe('player_auth_input', {
        pitch,
        yaw,
        position: pos,
        move_vector: { x: 0, z: 0 },
        head_yaw: headYaw,
        input_data: [],
        input_mode: 'mouse',
        play_mode: 'normal',
        interaction_model: 'crosshair',
        interact_rotation: { x: 0, z: 0 },
        tick,
        delta: { x: 0, y: 0, z: 0 },
        transaction: null,
        item_stack_request: null,
        block_action: null,
        vehicle_rotation: null,
        predicted_vehicle: null,
        analogue_move_vector: { x: 0, z: 0 },
        camera_orientation: { x: pitch, y: yaw, z: 0 },
        raw_move_vector: { x: 0, z: 0 }
      })
    }
  }
  const interesting = ['start_game', 'change_dimension', 'move_player', 'level_chunk', 'disconnect',
    'update_block', 'block_entity_data', 'network_chunk_publisher_update', 'respawn', 'set_player_game_type',
    'add_player', 'set_entity_data', 'player_action', 'play_status'].includes(name)
    || name.includes('entity') || name.includes('actor') || name.includes('block') || name.includes('chunk')
  if (!interesting) return

  if (name === 'level_chunk') {
    console.log('PACKET level_chunk')
    return
  }
  log({ type: 'packet', name, params: p })
  // Keep the old text line format for the existing grep/wait checks.
  if (['change_dimension', 'move_player', 'disconnect', 'update_block', 'add_entity', 'add_actor',
       'move_entity', 'move_entity_delta', 'move_actor_absolute', 'move_actor_delta', 'set_entity_motion',
       'remove_entity', 'remove_actor', 'block_entity_data', 'player_action', 'play_status'].includes(name)) {
    console.log('PACKET', name, JSON.stringify(p, (_, v) => typeof v === 'bigint' ? v.toString() : v))
  }
})

client.on('error', e => { console.error('CLIENT_ERROR', e.stack || e); process.exit(1) })
client.on('disconnect', p => { console.error('CLIENT_DISCONNECT', JSON.stringify(p)); process.exit(1) })
process.stdin.on('data', data => {
  const cmd = String(data).trim()
  if (cmd === 'quit' || cmd === '') {
    clearTimeout(timer)
    client.close()
    process.exit(spawned ? 0 : 1)
  }
  if (cmd === 'ping') {
    console.log('TEST_CLIENT_PING')
  }
})
