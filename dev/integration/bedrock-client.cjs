'use strict'
// Headless protocol probe, not the official Bedrock client. Runs only against the isolated CI server.
const bedrock = require('bedrock-protocol')
const client = bedrock.createClient({ host: '127.0.0.1', port: 19132, username: 'HauteurBot',
  offline: true, version: '1.26.60', raknetBackend: 'raknet-native', skipPing: true, connectTimeout: 60000 })
let spawned = false
const timer = setTimeout(() => { console.error('TIMEOUT'); client.close(); process.exit(1) }, 150000)
client.on('spawn', () => { spawned = true; console.log('TEST_CLIENT_SPAWNED') })
client.on('packet', (packet) => {
  const name = packet?.data?.name
  if (['start_game', 'change_dimension', 'move_player', 'level_chunk', 'disconnect'].includes(name)) {
    const p = packet.data.params
    if (name === 'level_chunk') console.log('PACKET level_chunk')
    else console.log('PACKET', name, JSON.stringify(p, (_, v) => typeof v === 'bigint' ? v.toString() : v))
  }
})
client.on('error', e => { console.error('CLIENT_ERROR', e.stack || e); process.exit(1) })
client.on('disconnect', p => { console.error('CLIENT_DISCONNECT', JSON.stringify(p)); process.exit(1) })
process.stdin.on('data', () => { clearTimeout(timer); client.close(); process.exit(spawned ? 0 : 1) })
